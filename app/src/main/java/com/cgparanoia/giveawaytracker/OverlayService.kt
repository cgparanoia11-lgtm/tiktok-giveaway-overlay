package com.cgparanoia.giveawaytracker

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.*
import android.view.*
import android.view.Gravity
import android.widget.*
import android.graphics.Color

class OverlayService : Service() {
 private lateinit var wm:WindowManager
 private var bubble:TextView?=null
 private var panel:LinearLayout?=null
 private var panelParams:WindowManager.LayoutParams?=null
 private var bubbleParams:WindowManager.LayoutParams?=null
 private var expanded=false
 private var opacity=210
 private var panelWidth=300
 private var panelHeight=420
 private var overlayTextSize=15f
 private var bubbleX=18
 private var bubbleY=180
 private var panelX=18
 private var panelY=180
 private val settings by lazy { getSharedPreferences("overlay_settings", Context.MODE_PRIVATE) }
 private fun saveSetting(key:String,value:Int){ settings.edit().putInt(key,value).apply() }
 private fun loadSettings(){
  opacity=settings.getInt("opacity",opacity).coerceIn(70,255)
  panelWidth=settings.getInt("panel_width",panelWidth).coerceIn(160,440)
  panelHeight=settings.getInt("panel_height",panelHeight).coerceIn(180,660)
  overlayTextSize=settings.getInt("text_size",overlayTextSize.toInt()).coerceIn(10,24).toFloat()
  bubbleX=settings.getInt("bubble_x",bubbleX).coerceAtLeast(0)
  bubbleY=settings.getInt("bubble_y",bubbleY).coerceAtLeast(0)
  panelX=settings.getInt("panel_x",panelX).coerceAtLeast(0)
  panelY=settings.getInt("panel_y",panelY).coerceAtLeast(0)
 }
 private val active=mutableListOf<Entry>()
 private val manuallyDismissedUntil=mutableMapOf<String,Long>()
 private var ticker:CountDownTimer?=null
 data class Entry(var name:String,var millis:Long,var expiredAt:Long=0L)

 private val timerReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   val seconds=intent?.getIntExtra(ScreenCaptureService.EXTRA_SECONDS,0) ?: 0
   val detectedName=intent?.getStringExtra(ScreenCaptureService.EXTRA_STREAMER)?.trim().orEmpty()
   if(seconds>0) {
    val label=detectedName.ifBlank { "TikTok Live" }.trim()
    val key=channelKey(label)
    val now=SystemClock.elapsedRealtime()
    manuallyDismissedUntil.entries.removeAll { it.value<=now }
    // A just-cleared row stays dismissed while delayed OCR broadcasts arrive.
    if(manuallyDismissedUntil[key]?.let { it>now } == true) return
    // Match by channel identity, not exact countdown value: the ticker and OCR
    // can be a second or two apart when revisiting an already-listed Live.
    val existing=active.firstOrNull {
     namesReferToSameChannel(it.name,label) ||
      (it.name=="TikTok Live" && label=="TikTok Live" && kotlin.math.abs(it.millis-seconds*1000L)<=3000L)
    }
    if(existing!=null) {
     existing.millis=seconds*1000L
    } else {
     active.add(Entry(label,seconds*1000L))
    }
    refresh()
   }
  }
 }

 // OCR can append a tiny stray token (for example "gg") to a real
 // channel name. Treat a short trailing addition as the same channel,
 // while requiring a substantial exact prefix to avoid merging unrelated users.
 private fun channelKey(value:String):String = value.lowercase().filter { it.isLetterOrDigit() }

 private fun namesReferToSameChannel(first:String,second:String):Boolean {
  val a=channelKey(first)
  val b=channelKey(second)
  if(a==b)return true
  val shorter=minOf(a,b);val longer=maxOf(a,b)
  return shorter.length>=8 && longer.startsWith(shorter) && (longer.length-shorter.length) in 1..2
 }

 override fun onCreate(){ super.onCreate(); loadSettings(); wm=getSystemService(WINDOW_SERVICE) as WindowManager
  val filter=IntentFilter(ScreenCaptureService.ACTION_TIMER_DETECTED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(timerReceiver,filter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(timerReceiver,filter)
  if(Build.VERSION.SDK_INT>=26){ val nm=getSystemService(NOTIFICATION_SERVICE) as NotificationManager; nm.createNotificationChannel(NotificationChannel("giveaway","Giveaway overlay",NotificationManager.IMPORTANCE_LOW)); startForeground(1,Notification.Builder(this,"giveaway").setContentTitle("Giveaway Tracker running").setSmallIcon(android.R.drawable.ic_menu_recent_history).build()) }
  val b=TextView(this).apply { text="🎁"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(12),dp(8),dp(12),dp(8)); contentDescription="Open Giveaway Tracker"; background=rounded(0xFF4055AA.toInt(),opacity) }
  bubble=b; bubbleParams=lp(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT).apply{x=bubbleX;y=bubbleY}; wm.addView(b,bubbleParams)
  var downX=0f; var downY=0f; var startX=0; var startY=0; var moved=false; var downAt=0L
  b.setOnTouchListener { _,event ->
   val p=bubbleParams ?: return@setOnTouchListener false
   when(event.action){
    MotionEvent.ACTION_DOWN -> { downX=event.rawX; downY=event.rawY; startX=p.x; startY=p.y; moved=false; downAt=SystemClock.elapsedRealtime(); true }
    MotionEvent.ACTION_MOVE -> { val dx=(event.rawX-downX).toInt(); val dy=(event.rawY-downY).toInt(); if(kotlin.math.abs(dx)>5||kotlin.math.abs(dy)>5)moved=true; p.x=(startX+dx).coerceAtLeast(0); p.y=(startY+dy).coerceAtLeast(0); wm.updateViewLayout(b,p); true }
    MotionEvent.ACTION_UP -> { if(moved){saveSetting("bubble_x",p.x);saveSetting("bubble_y",p.y)} else { if(SystemClock.elapsedRealtime()-downAt>650L) showSettings() else if(expanded)collapse() else expand() }; true }
    else -> true
   }
  }
  startTicker()
 }
 private fun rounded(color:Int,alpha:Int)=android.graphics.drawable.GradientDrawable().apply { setColor(Color.argb(alpha,Color.red(color),Color.green(color),Color.blue(color))); cornerRadius=18f }
 private fun dp(value:Int):Int = (value * resources.displayMetrics.density).toInt()
 private fun lp(w:Int,h:Int,focusable:Boolean=false)=WindowManager.LayoutParams(
  if(w==WindowManager.LayoutParams.WRAP_CONTENT) w else dp(w),
  if(h==WindowManager.LayoutParams.WRAP_CONTENT) h else dp(h),
  if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
  if(focusable) WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
  PixelFormat.TRANSLUCENT
 ).apply { gravity=Gravity.TOP or Gravity.START; x=18; y=180; if(focusable) softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE }
 private fun attachDrag(view:View, params:WindowManager.LayoutParams){
  val target=panel ?: return
  var downX=0f; var downY=0f; var startX=0; var startY=0
  view.setOnTouchListener { _,e -> when(e.action){
   MotionEvent.ACTION_DOWN -> { downX=e.rawX; downY=e.rawY; startX=params.x; startY=params.y; true }
   MotionEvent.ACTION_MOVE -> { params.x=(startX+(e.rawX-downX)).toInt().coerceAtLeast(0); params.y=(startY+(e.rawY-downY)).toInt().coerceAtLeast(0); try{wm.updateViewLayout(target,params)}catch(_:Exception){}; true }
   MotionEvent.ACTION_UP -> { if(target===panel){panelX=params.x;panelY=params.y;saveSetting("panel_x",panelX);saveSetting("panel_y",panelY)}; true }
   else -> true
  } }
 }
 private fun expand(){ if(expanded)return; expanded=true
  val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; isFocusable=true; isFocusableInTouchMode=true; setPadding(dp(10),dp(6),dp(10),dp(10)); background=rounded(0xFF202432.toInt(),opacity) }
  val toolbar=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.END; setPadding(0,0,0,dp(3)) }
  val settings=TextView(this).apply { text="Settings"; textSize=14f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(8),dp(3),dp(8),dp(3)); setOnClickListener { showSettings() } }
  val minimize=TextView(this).apply { text="−"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(10),0,dp(10),0); contentDescription="Minimize overlay"; setOnClickListener { collapse() } }; toolbar.addView(minimize); toolbar.addView(settings); box.addView(toolbar)
  val params=lp(panelWidth,panelHeight,false).apply{x=panelX;y=panelY}; panelParams=params
  val rows=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; tag="rows" }
  val scroll=ScrollView(this).apply { isFillViewport=true; addView(rows) }; box.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  panel=box; wm.addView(box,params); bubble?.visibility=View.GONE; attachDrag(toolbar,params); refresh()
 }
 private fun showSettings(){
  val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(8),dp(18),dp(4)) }
  val channel=EditText(this).apply { hint="Streamer / channel name"; setSingleLine() }
  val secs=EditText(this).apply { hint="Seconds remaining"; inputType=2; setSingleLine() }
  content.addView(channel); content.addView(secs)
  content.addView(Button(this).apply { text="Add timer manually"; setOnClickListener {
   val n=channel.text.toString().trim(); val s=secs.text.toString().toLongOrNull()
   if(n.isNotEmpty()&&s!=null&&s>0){active.add(Entry(n,s*1000));channel.text.clear();secs.text.clear();refresh();Toast.makeText(this@OverlayService,"Timer added",Toast.LENGTH_SHORT).show()}
   else Toast.makeText(this@OverlayService,"Enter a name and seconds",Toast.LENGTH_SHORT).show()
  } })
  content.addView(TextView(this).apply { text="Text size"; setPadding(0,dp(8),0,0) })
  content.addView(SeekBar(this).apply {
   max=14; progress=(overlayTextSize.toInt()-10).coerceIn(0,14)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
    override fun onProgressChanged(seek:SeekBar?,v:Int,user:Boolean){if(user){overlayTextSize=(10+v).toFloat();saveSetting("text_size",overlayTextSize.toInt());refresh()}}
    override fun onStartTrackingTouch(seek:SeekBar?){};override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  val widthLabel=TextView(this).apply { text="Window width: ${panelWidth} dp"; setPadding(0,dp(8),0,0) }
  content.addView(widthLabel)
  content.addView(SeekBar(this).apply {
   max=100; progress=((panelWidth-160)*100/280).coerceIn(0,100)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
    override fun onProgressChanged(seek:SeekBar?,v:Int,user:Boolean){if(user){panelWidth=160+v*280/100;saveSetting("panel_width",panelWidth);widthLabel.text="Window width: ${panelWidth} dp";panelParams?.let{it.width=dp(panelWidth);try{panel?.let{view->wm.updateViewLayout(view,it)} }catch(_:Exception){}}}}
    override fun onStartTrackingTouch(seek:SeekBar?){};override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  val heightLabel=TextView(this).apply { text="Window height: ${panelHeight} dp"; setPadding(0,dp(8),0,0) }
  content.addView(heightLabel)
  content.addView(SeekBar(this).apply {
   max=100; progress=((panelHeight-180)*100/480).coerceIn(0,100)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
    override fun onProgressChanged(seek:SeekBar?,v:Int,user:Boolean){if(user){panelHeight=180+v*480/100;saveSetting("panel_height",panelHeight);heightLabel.text="Window height: ${panelHeight} dp";panelParams?.let{it.height=dp(panelHeight);try{panel?.let{view->wm.updateViewLayout(view,it)} }catch(_:Exception){}}}}
    override fun onStartTrackingTouch(seek:SeekBar?){};override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  content.addView(TextView(this).apply { text="Transparency"; setPadding(0,dp(8),0,0) })
  content.addView(SeekBar(this).apply {
   max=100;progress=((opacity-70)*100/185).coerceIn(0,100)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
    override fun onProgressChanged(seek:SeekBar?,v:Int,user:Boolean){if(user){opacity=70+v*185/100;saveSetting("opacity",opacity);panel?.background=rounded(0xFF202432.toInt(),opacity);bubble?.background=rounded(0xFF4055AA.toInt(),opacity)}}
    override fun onStartTrackingTouch(seek:SeekBar?){};override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  val dialog=AlertDialog.Builder(this).setTitle("Giveaway Tracker Settings").setView(content).setNegativeButton("Done",null).setPositiveButton("Close tracker"){_,_->stopSelf()}.create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun collapse(){ panel?.let{try{wm.removeView(it)}catch(_:Exception){}};panel=null;panelParams=null;expanded=false; bubble?.let { b -> val appIcon=packageManager.getApplicationIcon(packageName); appIcon.setBounds(0,0,dp(30),dp(30)); b.text=""; b.setCompoundDrawables(appIcon,null,null,null); b.contentDescription="Open Giveaway Tracker"; b.visibility=View.VISIBLE } }
 private fun refresh(){
  val rows=panel?.findViewWithTag<LinearLayout>("rows")?:return
  rows.removeAllViews()
  // Soonest giveaway first; each channel gets its own fixed row.
  active.sortedBy { it.millis }.forEach { entry ->
   val line=LinearLayout(this).apply {
    orientation=LinearLayout.HORIZONTAL
    gravity=Gravity.CENTER_VERTICAL
    val verticalPadding = if(overlayTextSize <= 10f) 0 else 2
    setPadding(dp(4),dp(verticalPadding),dp(4),dp(verticalPadding))
   }
   line.addView(TextView(this).apply {
    text=entry.name
    textSize=overlayTextSize
    setTextColor(Color.WHITE)
    maxLines=1
    ellipsize=android.text.TextUtils.TruncateAt.END
   },LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
   line.addView(TextView(this).apply {
    text=fmt(entry.millis)
    textSize=overlayTextSize+1f
    setTextColor(Color.WHITE)
    gravity=Gravity.END
   })
   line.addView(TextView(this).apply {
    text="×"
    textSize=20f
    setTextColor(Color.WHITE)
    gravity=Gravity.CENTER
    setPadding(dp(10),0,dp(4),0)
    contentDescription="Remove ${entry.name}"
    setOnClickListener {
     active.remove(entry)
     // Suppress re-adds for 60 seconds while the screen reader catches up.
     manuallyDismissedUntil[channelKey(entry.name)]=SystemClock.elapsedRealtime()+60_000L
     refresh()
    }
   })
   rows.addView(line,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
  }
 }
 private fun fmt(ms:Long):String{val s=ms.coerceAtLeast(0)/1000;return "%02d:%02d".format(s/60,s%60)}
 private fun startTicker(){ticker=object:CountDownTimer(Long.MAX_VALUE,1000){
  override fun onTick(m:Long){
   active.forEach{it.millis-=1000}
   // Remove completed channels immediately; no expired rows are retained.
   active.removeAll{it.millis<=0}
   refresh()
  }
  override fun onFinish(){}
 }.start()}
 override fun onDestroy(){ticker?.cancel();try{unregisterReceiver(timerReceiver)}catch(_:Exception){};collapse();bubble?.let{try{wm.removeView(it)}catch(_:Exception){}};bubble=null;super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}
