package com.cgparanoia.giveawaytracker

import android.app.*
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.*
import android.view.*
import android.view.Gravity
import android.widget.*
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.util.Base64
import android.media.AudioManager
import android.media.ToneGenerator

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
 private val ignoredNames by lazy {
  settings.getStringSet("ignored_streams", emptySet())?.toMutableSet() ?: mutableSetOf()
 }
 private var ticker:CountDownTimer?=null
 private var lastAlertAt=0L
 private val alertCooldownMs=30_000L
 data class Entry(var name:String,var millis:Long,var expiredAt:Long=0L,var thumbnail:Bitmap?=null,var alertFired:Boolean=false,var lastObservedMillis:Long=millis)
 private fun normalizedName(value:String)=value.lowercase().filter { it.isLetterOrDigit() }
 private fun loadThumbnail(key:String):Bitmap? {
  return try {
   val encoded=settings.getString("thumbnail_$key",null) ?: return null
   val bytes=Base64.decode(encoded,Base64.NO_WRAP)
   BitmapFactory.decodeByteArray(bytes,0,bytes.size)
  } catch(_:Exception){null}
 }
 private fun saveThumbnail(key:String,bytes:ByteArray) {
  try {
   val encoded=Base64.encodeToString(bytes,Base64.NO_WRAP)
   val keys=settings.getStringSet("thumbnail_cache_keys",emptySet())?.toMutableSet() ?: mutableSetOf()
   keys.add(key)
   while(keys.size>100) {
    val oldest=keys.first()
    keys.remove(oldest)
    settings.edit().remove("thumbnail_$oldest").apply()
   }
   settings.edit().putString("thumbnail_$key",encoded).putStringSet("thumbnail_cache_keys",keys).apply()
  } catch(_:Exception){}
 }
 private fun ignoreStream(name:String) {
  val key=normalizedName(name)
  if(key.isBlank())return
  ignoredNames.add(key)
  settings.edit().putStringSet("ignored_streams",ignoredNames.toSet())
   .putString("ignored_display_$key",name).apply()
  active.removeAll { normalizedName(it.name)==key }
  refresh()
 }

 private val timerReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   val seconds=intent?.getIntExtra(ScreenCaptureService.EXTRA_SECONDS,0) ?: 0
   val detectedName=intent?.getStringExtra(ScreenCaptureService.EXTRA_STREAMER)?.trim().orEmpty()
   val nameKey=normalizedName(detectedName)
   if(nameKey.isNotBlank() && nameKey in ignoredNames)return
   val thumbnailBytes=intent?.getByteArrayExtra(ScreenCaptureService.EXTRA_THUMBNAIL)
   if(thumbnailBytes!=null && nameKey.isNotBlank())saveThumbnail(nameKey,thumbnailBytes)
   val thumbnail=thumbnailBytes?.let { BitmapFactory.decodeByteArray(it,0,it.size) }
   // Never route a timer to a different channel through fuzzy name matching.
   // If OCR has not identified a channel, skip this update rather than risk
   // assigning one stream's countdown to another stream.
   if(seconds>0 && detectedName.isNotBlank()) {
    val label=detectedName
    val existing=active.firstOrNull { namesReferToSameChannel(it.name,label) }
    if(existing!=null) {
     // OCR may refresh the overlay's countdown, but alerts are evaluated
     // against the overlay value before and after this update.
     val previousMillis=existing.millis
     val newMillis=seconds*1000L
     existing.millis=newMillis
     existing.lastObservedMillis=newMillis
     if(thumbnail!=null)existing.thumbnail=thumbnail
     maybeFireAlert(existing,previousMillis,newMillis,false)
    } else {
     val newEntry=Entry(label,seconds*1000L,thumbnail=thumbnail ?: loadThumbnail(nameKey))
     active.add(newEntry)
     maybeFireAlert(newEntry,Long.MAX_VALUE,newEntry.millis,true)
    }
    refresh()
   }
  }
 }

 // OCR can append a tiny stray token (for example "gg") to a real
 // channel name. Treat a short trailing addition as the same channel,
 // while requiring a substantial exact prefix to avoid merging unrelated users.
 private fun maybeFireAlert(entry:Entry,previousMillis:Long,newMillis:Long,isNewEntry:Boolean) {
  val thresholdMs=settings.getInt("alert_threshold_seconds",20).coerceIn(10,30)*1000L
  val crossed=(isNewEntry && newMillis<=thresholdMs) || (previousMillis>thresholdMs && newMillis<=thresholdMs)
  if(!crossed || entry.alertFired)return
  // Suppressed alerts are not queued; this giveaway can alert only once.
  entry.alertFired=true
  val soundEnabled=settings.getBoolean("alert_sound_enabled",true)
  val vibrationEnabled=settings.getBoolean("alert_vibration_enabled",true)
  if(settings.getBoolean("alerts_muted",false) || (!soundEnabled && !vibrationEnabled))return
  val now=SystemClock.elapsedRealtime()
  if(lastAlertAt!=0L && now-lastAlertAt<alertCooldownMs)return
  lastAlertAt=now
  playConfiguredAlert(soundEnabled,vibrationEnabled)
 }

 private fun playConfiguredAlert(soundEnabled:Boolean,vibrationEnabled:Boolean) {
  if(soundEnabled) {
   try {
    val tone=ToneGenerator(AudioManager.STREAM_ALARM,80)
    val toneChoice=settings.getInt("alert_tone_choice",0).coerceIn(0,2)
    val toneType=when(toneChoice) {
     1 -> ToneGenerator.TONE_PROP_ACK
     2 -> ToneGenerator.TONE_DTMF_0
     else -> ToneGenerator.TONE_PROP_BEEP
    }
    val duration=settings.getInt("alert_sound_duration_ms",500).coerceIn(100,1500)
    tone.startTone(toneType,duration)
    Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },duration.toLong()+200L)
   } catch(_:Exception){}
  }
  if(vibrationEnabled) {
   try {
    val vibrator=getSystemService(android.os.Vibrator::class.java)
    val duration=settings.getInt("alert_vibration_duration_ms",400).coerceIn(100,1500).toLong()
    if(vibrator==null) throw IllegalStateException("Vibrator service unavailable")
    vibrator.vibrate(VibrationEffect.createOneShot(duration,VibrationEffect.DEFAULT_AMPLITUDE))
   } catch(error:Exception){ android.util.Log.e("GivvyGoblin","Alert vibration failed",error) }
  }
 }

 private fun testConfiguredAlert() {
  val soundEnabled=settings.getBoolean("alert_sound_enabled",true)
  val vibrationEnabled=settings.getBoolean("alert_vibration_enabled",true)
  if(!soundEnabled && !vibrationEnabled) {
   Toast.makeText(this,"Turn on sound or vibration to test alerts",Toast.LENGTH_SHORT).show()
   return
  }
  // Manual preview bypasses mute and cooldown, but respects individual switches.
  Toast.makeText(this,"Test alert started",Toast.LENGTH_SHORT).show()
  playConfiguredAlert(soundEnabled,vibrationEnabled)
 }
 private fun namesReferToSameChannel(first:String,second:String):Boolean {
  val a=first.lowercase().filter { it.isLetterOrDigit() }
  val b=second.lowercase().filter { it.isLetterOrDigit() }
  if(a==b)return true
  // Merge only a one-character OCR slip on longer names. Avoid prefix-based
  // matching, which can accidentally merge different creators.
  if(a.length<7 || b.length<7 || kotlin.math.abs(a.length-b.length)>1)return false
  var previous=IntArray(b.length+1){it}
  for(i in a.indices) {
   val current=IntArray(b.length+1)
   current[0]=i+1
   var rowMin=current[0]
   for(j in b.indices) {
    val cost=if(a[i]==b[j])0 else 1
    current[j+1]=minOf(current[j]+1,previous[j+1]+1,previous[j]+cost)
    rowMin=minOf(rowMin,current[j+1])
   }
   if(rowMin>1)return false
   previous=current
  }
  return previous[b.length]<=1
 }

 override fun onCreate(){ super.onCreate(); loadSettings(); wm=getSystemService(WINDOW_SERVICE) as WindowManager
  val filter=IntentFilter(ScreenCaptureService.ACTION_TIMER_DETECTED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(timerReceiver,filter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(timerReceiver,filter)
  if(Build.VERSION.SDK_INT>=26){ val nm=getSystemService(NOTIFICATION_SERVICE) as NotificationManager; nm.createNotificationChannel(NotificationChannel("giveaway","Giveaway overlay",NotificationManager.IMPORTANCE_LOW)); startForeground(1,Notification.Builder(this,"giveaway").setContentTitle("Givvy Goblin v1.0 running").setSmallIcon(android.R.drawable.ic_menu_recent_history).build()) }
  val b=TextView(this).apply {
   val appIcon=packageManager.getApplicationIcon(packageName)
   appIcon.setBounds(0,0,dp(30),dp(30))
   text=""
   gravity=Gravity.CENTER
   setPadding(dp(12),dp(8),dp(12),dp(8))
   setCompoundDrawables(appIcon,null,null,null)
   contentDescription="Open Givvy Goblin v1.0"
   background=rounded(0xFF4055AA.toInt(),opacity)
  }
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
  // Launch directly into the giveaway panel; the floating app icon is only for minimizing later.
  expand()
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
  val settings=TextView(this).apply { text="⚙"; textSize=22f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(10),dp(2),dp(10),dp(2)); contentDescription="Settings"; setOnClickListener { showSettings() } }
  val minimize=TextView(this).apply { text="−"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(10),0,dp(10),0); contentDescription="Minimize overlay"; setOnClickListener { collapse() } }; toolbar.addView(minimize); toolbar.addView(settings); box.addView(toolbar)
  val params=lp(panelWidth,panelHeight,false).apply{x=panelX;y=panelY}; panelParams=params
  val rows=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; tag="rows" }
  val scroll=ScrollView(this).apply { isFillViewport=true; addView(rows) }; box.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  panel=box; wm.addView(box,params); bubble?.visibility=View.GONE; attachDrag(toolbar,params); refresh()
 }
 private fun showSettings(){
  val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(8),dp(18),dp(4)) }
  content.addView(TextView(this).apply {
   text="Choose a settings category"
   textSize=14f
   setPadding(0,0,0,dp(8))
  })
  content.addView(Button(this).apply {
   text="Goblin Alerts"
   setOnClickListener { showAlertSettingsDialog() }
  })
  content.addView(Button(this).apply {
   text="Overlay Size & Appearance"
   setOnClickListener { showOverlaySizeDialog() }
  })
  content.addView(Button(this).apply {
   text="Ignored Streams (${ignoredNames.size})"
   setOnClickListener { showIgnoredStreamsDialog() }
  })
  content.addView(Button(this).apply {
   text="TikTok Navigation"
   setOnClickListener { openAccessibilitySettings() }
  })
  val dialog=AlertDialog.Builder(this)
   .setTitle("Givvy Goblin v1.0 Options")
   .setView(content)
   .setNegativeButton("Done",null)
   .setPositiveButton("Close tracker"){_,_->stopSelf()}
   .create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun showOverlaySizeDialog(){
  val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(8),dp(18),dp(4)) }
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
  val scroll=ScrollView(this).apply { addView(content) }
  val dialog=AlertDialog.Builder(this).setTitle("Overlay Size & Appearance").setView(scroll).setPositiveButton("Done",null).create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun showAlertSettingsDialog(){
  val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(18),dp(8),dp(18),dp(4)) }
  val thresholdGroup=RadioGroup(this).apply { orientation=RadioGroup.HORIZONTAL }
  val selectedThreshold=settings.getInt("alert_threshold_seconds",20).coerceIn(10,30)
  listOf(30,20,10).forEach { seconds ->
   val option=RadioButton(this).apply { text="${seconds}s"; id=View.generateViewId(); isChecked=seconds==selectedThreshold }
   thresholdGroup.addView(option)
   option.setOnCheckedChangeListener { _,checked -> if(checked)settings.edit().putInt("alert_threshold_seconds",seconds).apply() }
  }
  content.addView(TextView(this).apply { text="Alert when a giveaway reaches"; setPadding(0,dp(4),0,0) })
  content.addView(thresholdGroup)
  content.addView(Switch(this).apply {
   text="Sound"
   isChecked=settings.getBoolean("alert_sound_enabled",true)
   setOnCheckedChangeListener { _,checked -> settings.edit().putBoolean("alert_sound_enabled",checked).apply() }
  })
  content.addView(Switch(this).apply {
   text="Vibration"
   isChecked=settings.getBoolean("alert_vibration_enabled",true)
   setOnCheckedChangeListener { _,checked -> settings.edit().putBoolean("alert_vibration_enabled",checked).apply() }
  })
  content.addView(Switch(this).apply {
   text="Mute all alerts"
   isChecked=settings.getBoolean("alerts_muted",false)
   setOnCheckedChangeListener { _,checked -> settings.edit().putBoolean("alerts_muted",checked).apply() }
  })
  content.addView(TextView(this).apply { text="Alert tone"; setPadding(0,dp(6),0,0) })
  val toneOptions=listOf("Classic beep","Two-tone chime","High-pitched beep")
  content.addView(Spinner(this).apply {
   adapter=ArrayAdapter(this@OverlayService,android.R.layout.simple_spinner_dropdown_item,toneOptions)
   setSelection(settings.getInt("alert_tone_choice",0).coerceIn(0,2))
   onItemSelectedListener=object:AdapterView.OnItemSelectedListener {
    override fun onNothingSelected(parent:AdapterView<*>?){}
    override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long) {
     settings.edit().putInt("alert_tone_choice",position).apply()
    }
   }
  })
  val soundDurationLabel=TextView(this).apply { text="Sound length: ${"%.1f".format(settings.getInt("alert_sound_duration_ms",500)/1000f)}s"; setPadding(0,dp(6),0,0) }
  content.addView(soundDurationLabel)
  content.addView(SeekBar(this).apply {
   max=14; progress=((settings.getInt("alert_sound_duration_ms",500).coerceIn(100,1500)-100)/100).coerceIn(0,14)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(seek:SeekBar?,value:Int,user:Boolean) {
     if(user) { val duration=100+value*100; settings.edit().putInt("alert_sound_duration_ms",duration).apply(); soundDurationLabel.text="Sound length: ${"%.1f".format(duration/1000f)}s" }
    }
    override fun onStartTrackingTouch(seek:SeekBar?){}
    override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  val vibrationDurationLabel=TextView(this).apply { text="Vibration length: ${"%.1f".format(settings.getInt("alert_vibration_duration_ms",400)/1000f)}s"; setPadding(0,dp(6),0,0) }
  content.addView(vibrationDurationLabel)
  content.addView(SeekBar(this).apply {
   max=14; progress=((settings.getInt("alert_vibration_duration_ms",400).coerceIn(100,1500)-100)/100).coerceIn(0,14)
   setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(seek:SeekBar?,value:Int,user:Boolean) {
     if(user) { val duration=100+value*100; settings.edit().putInt("alert_vibration_duration_ms",duration).apply(); vibrationDurationLabel.text="Vibration length: ${"%.1f".format(duration/1000f)}s" }
    }
    override fun onStartTrackingTouch(seek:SeekBar?){}
    override fun onStopTrackingTouch(seek:SeekBar?){}
   })
  })
  content.addView(Button(this).apply {
   text="Test Alert"
   setOnClickListener { testConfiguredAlert() }
  })
  content.addView(TextView(this).apply { text="30-second cooldown · no delayed alerts"; textSize=12f; setPadding(0,0,0,dp(6)) })
  val scroll=ScrollView(this).apply { addView(content) }
  val dialog=AlertDialog.Builder(this).setTitle("Goblin Alerts").setView(scroll).setPositiveButton("Done",null).create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun showIgnoreConfirmation(name:String) {
  val dialog=AlertDialog.Builder(this)
   .setTitle("Ignore this stream?")
   .setMessage("Hide \"$name\" from the overlay until you remove it from Ignored Streams in Settings.")
   .setNegativeButton("Cancel",null)
   .setPositiveButton("Ignore") { _,_ -> ignoreStream(name) }
   .create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun showIgnoredStreamsDialog() {
  val content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(16),dp(8),dp(16),dp(8)) }
  val names=ignoredNames.toList().sorted()
  var ignoredDialog:AlertDialog?=null
  if(names.isEmpty()) {
   content.addView(TextView(this).apply { text="No ignored streams"; setPadding(0,dp(12),0,dp(12)) })
  } else names.forEach { key ->
   val line=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
   val displayName=settings.getString("ignored_display_$key",key) ?: key
   line.addView(TextView(this).apply { text=displayName; setTextColor(Color.BLACK) },LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
   line.addView(Button(this).apply {
    text="Remove"
    setOnClickListener {
     ignoredNames.remove(key)
     settings.edit().putStringSet("ignored_streams",ignoredNames.toSet()).remove("ignored_display_$key").apply()
     ignoredDialog?.dismiss()
     showIgnoredStreamsDialog()
    }
   })
   content.addView(line)
  }
  val scroll=ScrollView(this).apply { addView(content) }
  ignoredDialog=AlertDialog.Builder(this).setTitle("Ignored Streams").setView(scroll).setPositiveButton("Done",null).create()
  ignoredDialog?.window?.setType(if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  ignoredDialog?.show()
 }
 private fun collapse(){ panel?.let{try{wm.removeView(it)}catch(_:Exception){}};panel=null;panelParams=null;expanded=false; bubble?.let { b -> val appIcon=packageManager.getApplicationIcon(packageName); appIcon.setBounds(0,0,dp(30),dp(30)); b.text=""; b.setCompoundDrawables(appIcon,null,null,null); b.contentDescription="Open Givvy Goblin"; b.visibility=View.VISIBLE } }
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
   entry.thumbnail?.let { image ->
    line.addView(ImageView(this).apply {
     setImageDrawable(BitmapDrawable(resources,image))
     scaleType=ImageView.ScaleType.CENTER_CROP
     background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(Color.DKGRAY) }
     clipToOutline=true
     contentDescription="Thumbnail for ${entry.name}"
    },LinearLayout.LayoutParams(dp(30),dp(30)).apply { rightMargin=dp(6) })
   }
   val nameView=TextView(this).apply {
    text=entry.name
    textSize=overlayTextSize
    setTextColor(Color.WHITE)
    maxLines=1
    ellipsize=android.text.TextUtils.TruncateAt.END
   }
   nameView.contentDescription="Open TikTok channel ${entry.name}"
   nameView.setOnClickListener { openStreamInTikTok(entry.name) }
   nameView.setOnLongClickListener { showIgnoreConfirmation(entry.name); true }
   line.isClickable=true
   line.isFocusable=true
   line.setOnClickListener { openStreamInTikTok(entry.name) }
   line.setOnLongClickListener { showIgnoreConfirmation(entry.name); true }
   line.addView(nameView,LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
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
    setOnClickListener { active.remove(entry); refresh() }
   })
   rows.addView(line,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
  }
 }
 private fun isTikTokNavigationEnabled():Boolean {
  val enabled=Settings.Secure.getString(contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
  val component=ComponentName(this,TikTokNavigationService::class.java).flattenToString()
  return enabled.split(':').any { it.equals(component,true) }
 }
 private fun openAccessibilitySettings() {
  try {
   startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch(_:Exception) {
   Toast.makeText(this,"Open Android Settings > Accessibility to enable Givvy Goblin navigation",Toast.LENGTH_LONG).show()
  }
 }
 private fun openStreamInTikTok(name:String) {
  val channel=name.trim().removePrefix("@").trim()
  if(channel.isBlank()) {
   Toast.makeText(this,"No channel name is available yet",Toast.LENGTH_SHORT).show()
   return
  }
  if(!isTikTokNavigationEnabled()) {
   Toast.makeText(this,"Enable Givvy Goblin under Android Accessibility to use channel navigation",Toast.LENGTH_LONG).show()
   openAccessibilitySettings()
   return
  }
  // Send the recognized stream name to the accessibility controller. It
  // navigates TikTok's own Inbox LIVE list; no profile URL or browser is used.
  val request=Intent(TikTokNavigationService.ACTION_NAVIGATE)
   .setPackage(packageName)
   .putExtra(TikTokNavigationService.EXTRA_NAME,channel)
  sendBroadcast(request)
 }
 private fun fmt(ms:Long):String{val s=ms.coerceAtLeast(0)/1000;return "%02d:%02d".format(s/60,s%60)}
 private fun startTicker(){ticker=object:CountDownTimer(Long.MAX_VALUE,1000){
  override fun onTick(m:Long){
   // This ticker owns the visible overlay countdown. Alert checks run here,
   // so they continue even when the panel is collapsed/minimized.
   active.forEach { entry ->
    val previousMillis=entry.millis
    val nextMillis=(previousMillis-1000L).coerceAtLeast(0L)
    entry.millis=nextMillis
    maybeFireAlert(entry,previousMillis,nextMillis,false)
   }
   // Remove completed channels immediately; no expired rows are retained.
   active.removeAll{it.millis<=0}
   refresh()
  }
  override fun onFinish(){}
 }.start()}
 override fun onDestroy(){ticker?.cancel();try{unregisterReceiver(timerReceiver)}catch(_:Exception){};collapse();bubble?.let{try{wm.removeView(it)}catch(_:Exception){}};bubble=null;super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}
