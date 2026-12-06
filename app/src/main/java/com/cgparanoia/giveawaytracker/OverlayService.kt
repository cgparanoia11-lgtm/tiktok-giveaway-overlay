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
 private var panelHeight=560
 private val active=mutableListOf<Entry>()
 private val expired=mutableListOf<Entry>()
 private var autoEntry:Entry?=null
 private var ticker:CountDownTimer?=null
 data class Entry(val name:String,var millis:Long,var expiredAt:Long=0L)

 private val timerReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   val seconds=intent?.getIntExtra(ScreenCaptureService.EXTRA_SECONDS,0) ?: 0
   if(seconds>0) {
    var entry=autoEntry
    if(entry==null) {
     entry=Entry("TikTok giveaway",seconds*1000L)
     autoEntry=entry
    } else {
     entry.millis=seconds*1000L
    }
    if(!active.contains(entry)) active.add(entry)
    refresh()
   }
  }
 }

 override fun onCreate(){ super.onCreate(); wm=getSystemService(WINDOW_SERVICE) as WindowManager
  val filter=IntentFilter(ScreenCaptureService.ACTION_TIMER_DETECTED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(timerReceiver,filter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(timerReceiver,filter)
  if(Build.VERSION.SDK_INT>=26){ val nm=getSystemService(NOTIFICATION_SERVICE) as NotificationManager; nm.createNotificationChannel(NotificationChannel("giveaway","Giveaway overlay",NotificationManager.IMPORTANCE_LOW)); startForeground(1,Notification.Builder(this,"giveaway").setContentTitle("Giveaway Tracker running").setSmallIcon(android.R.drawable.ic_menu_recent_history).build()) }
  val b=TextView(this).apply { text="🎁"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(18,12,18,12); background=rounded(0xFF4055AA.toInt(),opacity) }
  bubble=b; bubbleParams=lp(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT); wm.addView(b,bubbleParams)
  var downX=0f; var downY=0f; var startX=0; var startY=0; var moved=false
  b.setOnTouchListener { _,event ->
   val p=bubbleParams ?: return@setOnTouchListener false
   when(event.action){
    MotionEvent.ACTION_DOWN -> { downX=event.rawX; downY=event.rawY; startX=p.x; startY=p.y; moved=false; true }
    MotionEvent.ACTION_MOVE -> { val dx=(event.rawX-downX).toInt(); val dy=(event.rawY-downY).toInt(); if(kotlin.math.abs(dx)>5||kotlin.math.abs(dy)>5)moved=true; p.x=(startX+dx).coerceAtLeast(0); p.y=(startY+dy).coerceAtLeast(0); wm.updateViewLayout(b,p); true }
    MotionEvent.ACTION_UP -> { if(!moved){ if(expanded)collapse() else expand() }; true }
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
   else -> true
  } }
 }
 private fun expand(){ if(expanded)return; expanded=true
  val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; isFocusable=true; isFocusableInTouchMode=true; setPadding(dp(12),dp(12),dp(12),dp(12)); background=rounded(0xFF202432.toInt(),opacity) }
  val header=TextView(this).apply { text="GIVEAWAY TIMERS  •  DRAG TO MOVE"; textSize=14f; setTextColor(Color.WHITE); setPadding(4,8,4,12) }
  box.addView(header); val params=lp(panelWidth,panelHeight,true); panelParams=params
  val channel=EditText(this).apply { hint="Streamer / channel"; setSingleLine(); isFocusable=true; isFocusableInTouchMode=true; textSize=16f }; val secs=EditText(this).apply { hint="Seconds remaining"; inputType=2; setSingleLine(); isFocusable=true; isFocusableInTouchMode=true; textSize=16f }
  box.addView(channel); box.addView(secs)
  box.addView(Button(this).apply { text="Add giveaway"; setOnClickListener { val n=channel.text.toString().trim(); val s=secs.text.toString().toLongOrNull(); if(n.isNotEmpty()&&s!=null&&s>0){active.add(Entry(n,s*1000));channel.text.clear();secs.text.clear();refresh()}else Toast.makeText(this@OverlayService,"Enter channel and seconds",Toast.LENGTH_SHORT).show() } })
  val sizeLabel=TextView(this).apply { text="Window size"; setTextColor(Color.WHITE) }; box.addView(sizeLabel)
  box.addView(SeekBar(this).apply {
   max=100
   progress=40
   setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(seek:SeekBar?, value:Int, user:Boolean) {
     if(user) {
      panelWidth=240+value*2
      panelHeight=300+value*3
      params.width=dp(panelWidth)
      params.height=dp(panelHeight)
      try { wm.updateViewLayout(box,params) } catch(_:Exception) {}
     }
    }
    override fun onStartTrackingTouch(seek:SeekBar?) {}
    override fun onStopTrackingTouch(seek:SeekBar?) {}
   })
  })
  box.addView(TextView(this).apply { text="Transparency"; setTextColor(Color.WHITE) })
  box.addView(SeekBar(this).apply {
   max=100
   progress=70
   setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(seek:SeekBar?, value:Int, user:Boolean) {
     opacity=70+value*185/100
     box.background=rounded(0xFF202432.toInt(),opacity)
     bubble?.background=rounded(0xFF4055AA.toInt(),opacity)
    }
    override fun onStartTrackingTouch(seek:SeekBar?) {}
    override fun onStopTrackingTouch(seek:SeekBar?) {}
   })
  })
  val rows=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; tag="rows" }
  val scroll=ScrollView(this).apply { addView(rows) }; box.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  box.addView(Button(this).apply { text="Close tracker"; setOnClickListener { stopSelf() } })
  panel=box; wm.addView(box,params); attachDrag(header,params); refresh()
 }
 private fun collapse(){ panel?.let{try{wm.removeView(it)}catch(_:Exception){}};panel=null;panelParams=null;expanded=false }
 private fun refresh(){ val rows=panel?.findViewWithTag<LinearLayout>("rows")?:return; rows.removeAllViews()
  active.forEach { entry -> rows.addView(TextView(this).apply { text=entry.name+"  •  "+fmt(entry.millis); textSize=15f; setTextColor(Color.WHITE); setPadding(3,7,3,7) }) }
  if(expired.isNotEmpty()){rows.addView(TextView(this).apply{text="EXPIRED (30 sec)";setTextColor(0xFFFFCC66.toInt())});expired.forEach{entry->rows.addView(TextView(this).apply{text=entry.name+"  •  00:00";setTextColor(Color.LTGRAY)})}}
 }
 private fun fmt(ms:Long):String{val s=ms.coerceAtLeast(0)/1000;return "%02d:%02d".format(s/60,s%60)}
 private fun startTicker(){ticker=object:CountDownTimer(Long.MAX_VALUE,1000){override fun onTick(m:Long){active.forEach{it.millis-=1000};val done=active.filter{it.millis<=0};active.removeAll(done.toSet());val now=System.currentTimeMillis();done.forEach{it.millis=0;it.expiredAt=now;expired.add(it)};expired.removeAll{now-it.expiredAt>=30000};refresh()};override fun onFinish(){}}.start()}
 override fun onDestroy(){ticker?.cancel();try{unregisterReceiver(timerReceiver)}catch(_:Exception){};collapse();bubble?.let{try{wm.removeView(it)}catch(_:Exception){}};bubble=null;super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}
