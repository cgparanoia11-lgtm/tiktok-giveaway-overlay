package com.cgparanoia.giveawaytracker

import android.app.*
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.graphics.PixelFormat
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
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

private class GoblinHeaderArtView(context:Context):View(context) {
 private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
 private fun p(color:Int,style:Paint.Style=Paint.Style.FILL)=paint.apply { this.color=color; this.style=style; strokeWidth=2.5f; clearShadowLayer() }
 override fun onDraw(canvas:Canvas) {
  super.onDraw(canvas)
  val sx=width/104f; val sy=height/70f
  canvas.save(); canvas.scale(sx,sy)
  val slime=0xFF8EFF19.toInt()
  p(slime); canvas.drawRoundRect(3f,0f,101f,8f,4f,4f,paint)
  canvas.drawOval(7f,4f,17f,23f,paint); canvas.drawOval(85f,3f,94f,19f,paint)
  canvas.drawRoundRect(18f,3f,24f,15f,5f,5f,paint); canvas.drawRoundRect(75f,1f,81f,12f,4f,4f,paint)
  // Goblin ears and head silhouette
  p(0xFF4C9F19.toInt()); val ears=Path().apply { moveTo(25f,24f);lineTo(8f,13f);lineTo(17f,35f);lineTo(27f,39f);close();moveTo(65f,24f);lineTo(86f,12f);lineTo(75f,38f);lineTo(64f,40f);close() }; canvas.drawPath(ears,paint)
  p(0xFF7EDB22.toInt()); canvas.drawOval(19f,15f,77f,66f,paint)
  // brow ridges and eyes
  p(0xFF245016.toInt()); canvas.drawRoundRect(26f,29f,45f,35f,4f,4f,paint); canvas.drawRoundRect(52f,29f,70f,35f,4f,4f,paint)
  p(0xFFFFF4B8.toInt()); canvas.drawOval(29f,32f,43f,44f,paint); canvas.drawOval(54f,32f,67f,44f,paint)
  p(0xFF111018.toInt()); canvas.drawCircle(37f,38f,4f,paint); canvas.drawCircle(60f,38f,4f,paint)
  // crooked grin
  p(0xFF17340F.toInt()); val mouth=Path().apply { moveTo(31f,48f);quadTo(48f,59f,68f,46f);lineTo(64f,57f);quadTo(48f,64f,35f,56f);close() };canvas.drawPath(mouth,paint)
  p(0xFFF3F1D5.toInt()); val teeth=Path().apply { moveTo(35f,50f);lineTo(43f,53f);lineTo(40f,58f);close();moveTo(55f,53f);lineTo(64f,49f);lineTo(61f,57f);close() };canvas.drawPath(teeth,paint)
  // glossy slime drips and splashes around mascot
  p(0xFFB7FF45.toInt()); canvas.drawCircle(12f,57f,3f,paint);canvas.drawCircle(89f,51f,2.5f,paint)
  canvas.drawRoundRect(5f,0f,10f,17f,3f,3f,paint);canvas.drawRoundRect(92f,0f,97f,12f,3f,3f,paint)
  p(0xFFDAFF9A.toInt());canvas.drawCircle(14f,7f,1.6f,paint);canvas.drawCircle(89f,6f,1.4f,paint)
  canvas.restore()
 }
}

internal const val ACTION_FETCH_AUTO_SELECT_SHORTEST =
 "com.cgparanoia.giveawaytracker.FETCH_AUTO_SELECT_SHORTEST"
internal const val ACTION_MONITOR_PRESS_FETCH =
 "com.cgparanoia.giveawaytracker.MONITOR_PRESS_HUD_FETCH"

// Build 380 keeps Fetch shutdown handling and main-alert cooldown isolated from scanning.
class OverlayService : Service() {
 private lateinit var wm:WindowManager
 private var bubble:TextView?=null
 private var panel:LinearLayout?=null
 private var panelParams:WindowManager.LayoutParams?=null
 private var bubbleParams:WindowManager.LayoutParams?=null
 private var expanded=false
 private var settingsDialog:AlertDialog?=null
 private var notificationListWindow:View?=null
 private var fetchRunningUi=false
 private var fetchStatusView:TextView?=null
 private var fetchButtonView:FrameLayout?=null
 private var lifetimeStatsView:TextView?=null
 private var runStatsView:TextView?=null
 private var runSuccessStatsView:TextView?=null
  private var monitorStatusView:TextView?=null
  private var monitorButtonView:FrameLayout?=null
  private var monitorEnabledUi=false
 private var opacity=210
 private var panelWidth=300
 private var panelHeight=420
 private var overlayTextSize=15f
 private var bubbleX=18
 private var bubbleY=180
 private var panelX=18
 private var panelY=180
 private val settings by lazy { getSharedPreferences("overlay_settings", Context.MODE_PRIVATE) }
 private var targetingView: View?=null
 private fun saveSetting(key:String,value:Int){ settings.edit().putInt(key,value).apply() }
 private fun loadSettings(){
  // One-time migration: the previous default was 100%. Make the newly approved
  // 75% swipe distance the default while preserving existing custom choices.
  if(!settings.getBoolean("automation_swipe_distance_default_migrated",false)) {
   val savedDistance=settings.getInt("automation_swipe_distance_percent",100)
   val migratedDistance=if(savedDistance==100) 75 else savedDistance.coerceIn(45,105)
   settings.edit().putInt("automation_swipe_distance_percent",migratedDistance)
    .putBoolean("automation_swipe_distance_default_migrated",true).apply()
  }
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
 // A manually removed stream is suppressed from automatic re-adds briefly.
 private val removedStreamCooldowns=mutableMapOf<String,Long>()
 // Manual and automatic HUD removals share the approved five-second re-add block.
 private val removedStreamCooldownMs=5_000L
 private val ignoredNames by lazy {
  settings.getStringSet("ignored_streams", emptySet())?.toMutableSet() ?: mutableSetOf()
 }
 private val favoriteNames by lazy {
  settings.getStringSet("favorite_streams", emptySet())?.toMutableSet() ?: mutableSetOf()
 }
 private var ticker:CountDownTimer?=null
 private var lastAlertAt=0L
 // The main alert cooldown follows the selected threshold, measured from the
 // moment a main alarm is actually started—not when a timer first crosses it.
 private fun mainAlertCooldownSeconds():Int =
  settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)+5
 private fun canFireMainAlertNow():Boolean {
  val cooldownMs=mainAlertCooldownSeconds()*1000L
  val now=SystemClock.elapsedRealtime()
  return lastAlertAt==0L || now-lastAlertAt>=cooldownMs
 }
 data class Entry(var name:String,var millis:Long,var expiredAt:Long=0L,var thumbnail:Bitmap?=null,var alertFired:Boolean=false,var criticalAlertFired:Boolean=false,var monitorSequenceTriggered:Boolean=false,var deadlineElapsedRealtime:Long=SystemClock.elapsedRealtime()+millis)
 private fun normalizedName(value:String)=value.lowercase().filter { it.isLetterOrDigit() }
 private fun isFavorite(name:String):Boolean = normalizedName(name) in favoriteNames
 private fun loadThumbnail(key:String):Bitmap? {
  return try {
   val encoded=settings.getString("thumbnail_v4_$key",null) ?: return null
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
    settings.edit().remove("thumbnail_v3_$oldest").apply()
   }
   settings.edit().putString("thumbnail_v4_$key",encoded).putStringSet("thumbnail_cache_keys",keys).apply()
  } catch(_:Exception){}
 }
 private fun setFavoriteStream(name:String,favorite:Boolean) {
  val key=normalizedName(name)
  if(key.isBlank())return
  if(favorite) favoriteNames.add(key) else favoriteNames.remove(key)
  val editor=settings.edit().putStringSet("favorite_streams",favoriteNames.toSet())
  if(favorite) editor.putString("favorite_display_$key",name) else editor.remove("favorite_display_$key")
  editor.apply()
  refresh()
 }
 private fun removeStreamFromHud(name:String) {
  val key=normalizedName(name)
  if(key.isBlank())return
  removedStreamCooldowns[key]=SystemClock.elapsedRealtime()+removedStreamCooldownMs
  active.removeAll { normalizedName(it.name)==key }
  refresh()
  GoblinNotice.show(this, "$name removed from the HUD for now.", Toast.LENGTH_SHORT)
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

 private val statsReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) { refreshStatisticsViews() }
 }
 private fun refreshStatisticsViews() {
  lifetimeStatsView?.text=settings.getInt("stats_lifetime_entered",0).coerceAtLeast(0).toString()
  val savedElapsed=settings.getLong("stats_run_elapsed_ms",0L).coerceAtLeast(0L)
  val startedAt=settings.getLong("stats_run_started_at_wall_ms",0L)
  val running=settings.getBoolean("stats_run_active",false)
  val liveElapsed=if(running && startedAt>0L)
   (System.currentTimeMillis()-startedAt).coerceAtLeast(0L) else 0L
  val totalSeconds=(savedElapsed+liveElapsed)/1000L
  runStatsView?.text="%02d:%02d".format(totalSeconds/60L,totalSeconds%60L)
  runSuccessStatsView?.text=settings.getInt("stats_run_entered",0).coerceAtLeast(0).toString()
 }
 private val fetchStateReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   fetchRunningUi=intent?.getBooleanExtra(TikTokNavigationService.EXTRA_FETCH_RUNNING,false) ?: false
   settings.edit().putBoolean("fetch_running",fetchRunningUi).apply()
   applyFetchButtonAppearance()
  }
 }
 private val fetchAutoSelectReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   if(intent?.action != ACTION_FETCH_AUTO_SELECT_SHORTEST)return
   autoSelectShortestHudEntry()
  }
 }
 private val monitorPressFetchReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   if(intent?.action != ACTION_MONITOR_PRESS_FETCH)return
   // Start Fetch through its existing command instead of clicking the visual HUD
   // button, which is detached whenever the HUD is minimized/collapsed.
   GoblinNotice.show(this@OverlayService, "Monitor finished. Restarting Fetch…", Toast.LENGTH_SHORT)
   sendBroadcast(
    Intent(TikTokNavigationService.ACTION_FETCH_START)
     .setPackage(packageName)
     .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
   )
  }
 }
 private fun autoSelectShortestHudEntry() {
  val now=SystemClock.elapsedRealtime()
  active.forEach { it.millis=(it.deadlineElapsedRealtime-now).coerceAtLeast(0L) }
  active.removeAll { it.millis<=0L }
  // Select the actual shortest active timer. If its thumbnail is unavailable,
  // do nothing rather than silently navigating to a different channel.
  val selected=active.minByOrNull { it.millis }
  if(selected==null) {
   refresh()
   GoblinNotice.show(this, "Fetch finished. No active HUD timers remain.", Toast.LENGTH_LONG)
   return
  }
  if(selected.thumbnail==null) selected.thumbnail=loadThumbnail(normalizedName(selected.name))
  refresh()
  if(selected.thumbnail==null) {
   GoblinNotice.show(this, "Fetch finished, but the shortest-timer stream has no thumbnail to select.", Toast.LENGTH_LONG)
   return
  }
  GoblinNotice.show(this, "Fetch finished. Selecting ${selected.name}, the shortest remaining timer…", Toast.LENGTH_LONG)
  // Use the same navigation action as tapping this row's thumbnail.
  openStreamInTikTok(selected.name)
 }
 private fun applyMonitorButtonAppearance() {
  val label=monitorStatusView ?: return
  label.text="Cancel"
  label.setTextColor(0xFFFFFFFF.toInt())
  label.alpha=1f
  monitorButtonView?.contentDescription="Cancel all automation; HUD timers will continue"
  label.background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
   intArrayOf(0xFFFF8A80.toInt(),0xFFE53935.toInt(),0xFFB71C1C.toInt())).apply {
   cornerRadius=dp(5).toFloat()
   setStroke(dp(1),0xFFFFB3AE.toInt())
  }
 }
 private fun applyFetchButtonAppearance() {
  fetchRunningUi=settings.getBoolean("fetch_running",fetchRunningUi)
  val view=fetchStatusView ?: return
  view.text="Fetch"
  view.contentDescription=if(fetchRunningUi)"Stop Fetch automation" else "Start Fetch automation"
  view.setTextColor(0xFF17300B.toInt())
  view.alpha=1f
  view.background=GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
   if(fetchRunningUi) intArrayOf(0xFFFF8A80.toInt(),0xFFE53935.toInt(),0xFFB71C1C.toInt())
   else intArrayOf(0xFFD5FF85.toInt(),0xFF8FF52D.toInt(),0xFF4DAD16.toInt())).apply {
   cornerRadius=dp(5).toFloat()
   setStroke(dp(1),if(fetchRunningUi)0xFFFFB3AE.toInt() else 0xFFCCFF8A.toInt())
  }
 }
 private fun updateHudNotification(status:String) {
  val notification=Notification.Builder(this,"giveaway")
   .setContentTitle("Givvy Goblin running")
   .setContentText(status)
   .setSmallIcon(android.R.drawable.ic_menu_recent_history)
   .setOngoing(true)
   .build()
  (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1,notification)
 }
 private val timerReceiver = object : BroadcastReceiver() {
  override fun onReceive(context:Context?, intent:Intent?) {
   val seconds=intent?.getIntExtra(ScreenCaptureService.EXTRA_SECONDS,0) ?: 0
   val capturedAt=intent?.getLongExtra(ScreenCaptureService.EXTRA_CAPTURED_AT,SystemClock.elapsedRealtime())
    ?: SystemClock.elapsedRealtime()
   val detectedName=intent?.getStringExtra(ScreenCaptureService.EXTRA_STREAMER)?.trim().orEmpty()
   val nameKey=normalizedName(detectedName)
   val fetchActive=settings.getBoolean("fetch_running",false)
   val alarmThresholdSeconds=settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)
   val alreadyTracked=active.any { namesReferToSameChannel(it.name,detectedName) }
   // During Fetch, only timers strictly above the active Goblin Alerts threshold
   // may become new HUD rows. Shorter timers are handled by Fetch's Monitor
   // handoff rule; boundary/gap timers are skipped without entering the HUD.
   if(fetchActive && !alreadyTracked && seconds <= alarmThresholdSeconds) {
    updateHudNotification("HUD skipped $detectedName: timer did not exceed the ${alarmThresholdSeconds}-second transfer threshold")
    return
   }
   if(fetchActive && !alreadyTracked && seconds > alarmThresholdSeconds &&
      settings.getBoolean("smart_conflict_resolution_enabled",true)) {
    val candidateDeadline=capturedAt+seconds*1000L
    val now=SystemClock.elapsedRealtime()
    val conflictWindowMs=mainAlertCooldownSeconds()*1000L
    val conflict=active.firstOrNull { existing ->
     existing.deadlineElapsedRealtime>now &&
      kotlin.math.abs(existing.deadlineElapsedRealtime-candidateDeadline)<=conflictWindowMs
    }
    if(conflict!=null) {
     updateHudNotification("Fetch blocked $detectedName: Smart Conflict Resolution found a nearby HUD timer")
     android.util.Log.i("GivvyFetch","Blocked HUD transfer for $detectedName: conflicts with ${conflict.name} inside the ${mainAlertCooldownSeconds()}s alert-plus-buffer window")
     return
    }
   }
   if(nameKey.isNotBlank() && nameKey in ignoredNames) {
    updateHudNotification("HUD skipped an ignored stream")
    return
   }
   if(nameKey.isNotBlank()) {
    val blockedUntil=removedStreamCooldowns[nameKey] ?: 0L
    val now=SystemClock.elapsedRealtime()
    if(now<blockedUntil) {
     updateHudNotification("HUD skipped a recently removed stream")
     return
    }
    if(blockedUntil!=0L)removedStreamCooldowns.remove(nameKey)
   }
   val thumbnailBytes=intent?.getByteArrayExtra(ScreenCaptureService.EXTRA_THUMBNAIL)
   if(thumbnailBytes!=null && nameKey.isNotBlank())saveThumbnail(nameKey,thumbnailBytes)
   val thumbnail=thumbnailBytes?.let { BitmapFactory.decodeByteArray(it,0,it.size) }
   // Never route a timer to a different channel through fuzzy name matching.
   // If OCR has not identified a channel, skip this update rather than risk
   // assigning one stream's countdown to another stream.
   if(seconds>0 && detectedName.isNotBlank()) {
    val label=detectedName
    val existing=active.firstOrNull { namesReferToSameChannel(it.name,label) }
    var thumbnailReady=false
    if(existing!=null) {
     // Re-anchor the monotonic deadline to fresh, channel-confirmed screen reads.
     // A narrow tolerance filters OCR jumps while correcting drift accumulated
     // during minimized/background operation. The frame timestamp avoids adding
     // ML Kit processing latency to the displayed countdown.
     val observedDeadline=capturedAt+seconds*1000L
     val correction=observedDeadline-existing.deadlineElapsedRealtime
     if(kotlin.math.abs(correction)<=2000L) {
      existing.deadlineElapsedRealtime=observedDeadline
      existing.millis=(observedDeadline-SystemClock.elapsedRealtime()).coerceAtLeast(0L)
     }
     if(thumbnail!=null)existing.thumbnail=thumbnail
     thumbnailReady=existing.thumbnail!=null
    } else {
     val newEntry=Entry(label,seconds*1000L,thumbnail=thumbnail ?: loadThumbnail(nameKey),
      deadlineElapsedRealtime=capturedAt+seconds*1000L)
     active.add(newEntry)
     thumbnailReady=newEntry.thumbnail!=null
     requestStreamIdentity(label)
     maybeFireAlert(newEntry,Long.MAX_VALUE,newEntry.millis,true)
     maybeFireMonitorThresholdFallback(newEntry,Long.MAX_VALUE,newEntry.millis,true)
     maybeFireCriticalAlert(newEntry,Long.MAX_VALUE,newEntry.millis,true)
    }
    refresh()
    updateHudNotification("HUD received timer for $label")
    // A confirmed stream name plus a positive giveaway timer is sufficient
    // for Fetch to advance. Thumbnail capture may finish later or be unavailable;
    // it must not leave Fetch stuck on a valid giveaway.
    sendBroadcast(Intent(TikTokNavigationService.ACTION_FETCH_STREAM_ADDED).setPackage(packageName)
     .putExtra(TikTokNavigationService.EXTRA_FETCH_STREAM_NAME,label)
     .putExtra(TikTokNavigationService.EXTRA_FETCH_STREAM_ALREADY_PRESENT,existing!=null)
     .putExtra(ScreenCaptureService.EXTRA_SECONDS,seconds))
   } else {
    updateHudNotification("HUD received an incomplete timer event")
   }
  }
 }

 // OCR can append a tiny stray token (for example "gg") to a real
 // channel name. Treat a short trailing addition as the same channel,
 // while requiring a substantial exact prefix to avoid merging unrelated users.
 // Both the normal main alarm and the independent HUD-threshold backup use this
 // single claim point. The per-entry flag prevents either path from launching
 // a second Monitor handoff for the same giveaway.
 private fun startMonitorSequenceIfEligible(entry:Entry) {
  if(entry.monitorSequenceTriggered)return
  val fetchThresholdHandoff=settings.getBoolean("fetch_threshold_enabled",false) &&
   settings.getBoolean("fetch_running",fetchRunningUi)
  // A main-alarm threshold is itself the Monitor activation signal. Do not
  // gate this handoff on the legacy monitor_enabled preference: V3 resets that
  // preference during overlay startup and no longer exposes a separate enable
  // control. Fetch's configured threshold handoff still takes priority.
  // Claim before sending any broadcast so a second trigger cannot race it.
  entry.monitorSequenceTriggered=true
  if(fetchThresholdHandoff) {
   sendBroadcast(Intent(TikTokNavigationService.ACTION_FETCH_THRESHOLD_ALERT)
    .setPackage(packageName)
    .putExtra(TikTokNavigationService.EXTRA_FETCH_THRESHOLD_STREAM_NAME,entry.name)
    .putExtra(TikTokNavigationService.EXTRA_FETCH_THRESHOLD_DEADLINE,entry.deadlineElapsedRealtime))
  } else {
   openStreamInTikTok(entry.name,monitorAutoOpen=true,
    monitorDeadlineElapsedRealtime=entry.deadlineElapsedRealtime)
  }
 }

 // Backup check follows the displayed HUD countdown second, not just the
 // millisecond deadline. It therefore catches an exact threshold display and
 // also a skipped OCR/ticker value (for example 00:31 -> 00:29).
 private fun maybeFireMonitorThresholdFallback(
  entry:Entry,previousMillis:Long,newMillis:Long,isNewEntry:Boolean
 ) {
  val thresholdSeconds=settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)
  val previousDisplayedSeconds=(previousMillis.coerceAtLeast(0L)/1000L).toInt()
  val currentDisplayedSeconds=(newMillis.coerceAtLeast(0L)/1000L).toInt()
  val reachedThreshold=(isNewEntry && currentDisplayedSeconds<=thresholdSeconds) ||
   (previousDisplayedSeconds>thresholdSeconds && currentDisplayedSeconds<=thresholdSeconds)
  if(reachedThreshold) startMonitorSequenceIfEligible(entry)
 }
 private fun maybeFireAlert(entry:Entry,previousMillis:Long,newMillis:Long,isNewEntry:Boolean) {
  val thresholdMs=settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)*1000L
  // Fire only when this stream first reaches the configured threshold.
  // A stream discovered already below threshold is treated as having reached it.
  val reachedThreshold=(isNewEntry && newMillis<=thresholdMs) ||
   (previousMillis>thresholdMs && newMillis<=thresholdMs)
  if(!reachedThreshold || entry.alertFired)return

  // Consume this stream's one main-alert opportunity immediately. If the global
  // cooldown is active, skip it permanently; this stream cannot replay later.
  entry.alertFired=true

  // Start Monitor from the threshold event itself, independently of whether
  // the user muted the alert, disabled sound/vibration, or is in alert cooldown.
  // Audible/vibration settings control notification only, never automation.
  startMonitorSequenceIfEligible(entry)

  val soundEnabled=settings.getBoolean("alert_sound_enabled",true)
  val vibrationEnabled=settings.getBoolean("alert_vibration_enabled",true)
  if(settings.getBoolean("alerts_muted",false) || (!soundEnabled && !vibrationEnabled))return

  // One global cooldown applies to all streams. It starts only for an alert
  // that is actually allowed to play, and lasts threshold + five seconds.
  if(!canFireMainAlertNow())return

  if(soundEnabled) playMainAlertSound()
  if(vibrationEnabled) vibrateMainAlert()
  lastAlertAt=SystemClock.elapsedRealtime()
 }
 private fun maybeFireCriticalAlert(entry:Entry,previousMillis:Long,newMillis:Long,isNewEntry:Boolean) {
  if(!settings.getBoolean("critical_timer_enabled",false) || entry.criticalAlertFired)return
  val thresholdMs=settings.getInt("critical_timer_seconds",5).coerceIn(5,10)*1000L
  val crossed=(isNewEntry && newMillis<=thresholdMs) || (previousMillis>thresholdMs && newMillis<=thresholdMs)
  if(!crossed)return
  entry.criticalAlertFired=true
  if(settings.getBoolean("alerts_muted",false))return
  if(!settings.getBoolean("critical_sound_enabled",true) &&
     !settings.getBoolean("critical_vibration_enabled",true))return
  // Critical alerts bypass the main-alert cooldown and never reset it.
  playCriticalAlert()
 }
 private fun playMainAlertSound() {
  val volume=settings.getInt("main_sound_volume",80).coerceIn(0,100)
  if(volume==0)return
  val duration=800
  val style=settings.getInt("main_sound_style",0).coerceIn(0,2)
  try {
   val tone=ToneGenerator(AudioManager.STREAM_ALARM,volume)
   when(style) {
    1 -> {
     val first=(duration/2).coerceAtLeast(200)
     tone.startTone(ToneGenerator.TONE_PROP_BEEP,first)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.startTone(ToneGenerator.TONE_PROP_BEEP,(duration-first).coerceAtLeast(200))}catch(_:Exception){} },(first+100).toLong())
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+700).toLong())
    }
    2 -> {
     tone.startTone(ToneGenerator.TONE_PROP_PROMPT,duration)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+200).toLong())
    }
    else -> {
     tone.startTone(ToneGenerator.TONE_PROP_BEEP,duration)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+200).toLong())
    }
   }
  } catch(_:Exception){}
 }
 private fun playCriticalAlertSound() {
  val volume=settings.getInt("critical_sound_volume",90).coerceIn(0,100)
  if(volume==0)return
  val duration=800
  val style=settings.getInt("critical_sound_style",0).coerceIn(0,2)
  try {
   val tone=ToneGenerator(AudioManager.STREAM_ALARM,volume)
   when(style) {
    1 -> {
     val first=(duration/2).coerceAtLeast(200)
     tone.startTone(ToneGenerator.TONE_PROP_BEEP,first)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.startTone(ToneGenerator.TONE_PROP_BEEP,(duration-first).coerceAtLeast(200))}catch(_:Exception){} },(first+100).toLong())
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+700).toLong())
    }
    2 -> {
     tone.startTone(ToneGenerator.TONE_PROP_PROMPT,duration)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+200).toLong())
    }
    else -> {
     tone.startTone(ToneGenerator.TONE_PROP_BEEP,duration)
     Handler(Looper.getMainLooper()).postDelayed({ try{tone.release()}catch(_:Exception){} },(duration+200).toLong())
    }
   }
  } catch(_:Exception){}
 }
 private fun vibrateMainAlert() {
  val duration=settings.getInt("main_vibration_duration_ms",300).coerceIn(100,1500).toLong()
  try {
   val vibrator=getSystemService(android.os.Vibrator::class.java)
   vibrator?.vibrate(VibrationEffect.createOneShot(duration,VibrationEffect.DEFAULT_AMPLITUDE))
  } catch(_:Exception){}
 }
 private fun vibrateCriticalAlert() {
  val duration=settings.getInt("critical_vibration_duration_ms",500).coerceIn(100,1500).toLong()
  try {
   val vibrator=getSystemService(android.os.Vibrator::class.java)
   vibrator?.vibrate(VibrationEffect.createOneShot(duration,VibrationEffect.DEFAULT_AMPLITUDE))
  } catch(_:Exception){}
 }
 private fun playCriticalAlert() {
  val soundEnabled=settings.getBoolean("critical_sound_enabled",true)
  val vibrationEnabled=settings.getBoolean("critical_vibration_enabled",true)
  if(soundEnabled) playCriticalAlertSound()
  if(vibrationEnabled) vibrateCriticalAlert()
 }
 private fun requestStreamIdentity(name:String) {
  val value=name.trim()
  if(value.isBlank())return
  sendBroadcast(Intent(TikTokNavigationService.ACTION_CAPTURE_IDENTITY).setPackage(packageName).putExtra(TikTokNavigationService.EXTRA_NAME,value))
 }
 private fun namesReferToSameChannel(first:String,second:String):Boolean {
  // Distinct creator names must always have independent rows. OCR name
  // stabilization happens upstream; the overlay never fuzzy-merges channels.
  return normalizedName(first)==normalizedName(second)
 }

 override fun onCreate(){ super.onCreate(); loadSettings(); fetchRunningUi=settings.getBoolean("fetch_running",false); monitorEnabledUi=false; settings.edit().putBoolean("monitor_enabled",false).apply(); wm=getSystemService(WINDOW_SERVICE) as WindowManager
  val fetchStateFilter=IntentFilter(TikTokNavigationService.ACTION_FETCH_STATE_CHANGED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(fetchStateReceiver,fetchStateFilter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(fetchStateReceiver,fetchStateFilter)
  val autoSelectFilter=IntentFilter(ACTION_FETCH_AUTO_SELECT_SHORTEST)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(fetchAutoSelectReceiver,autoSelectFilter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(fetchAutoSelectReceiver,autoSelectFilter)
  val monitorPressFetchFilter=IntentFilter(ACTION_MONITOR_PRESS_FETCH)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(monitorPressFetchReceiver,monitorPressFetchFilter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(monitorPressFetchReceiver,monitorPressFetchFilter)
  val statsFilter=IntentFilter(TikTokNavigationService.ACTION_STATS_UPDATED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(statsReceiver,statsFilter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(statsReceiver,statsFilter)
  val filter=IntentFilter(ScreenCaptureService.ACTION_TIMER_DETECTED)
  if(Build.VERSION.SDK_INT>=33) registerReceiver(timerReceiver,filter,Context.RECEIVER_NOT_EXPORTED) else registerReceiver(timerReceiver,filter)
  if(Build.VERSION.SDK_INT>=26){ val nm=getSystemService(NOTIFICATION_SERVICE) as NotificationManager; nm.createNotificationChannel(NotificationChannel("giveaway","Giveaway overlay",NotificationManager.IMPORTANCE_LOW)); startForeground(1,Notification.Builder(this,"giveaway").setContentTitle("Givvy Goblin running").setSmallIcon(android.R.drawable.ic_menu_recent_history).build()) }
  val b=TextView(this).apply {
   val appIcon=packageManager.getApplicationIcon(packageName)
   appIcon.setBounds(0,0,dp(30),dp(30))
   text=""
   gravity=Gravity.CENTER
   setPadding(dp(12),dp(8),dp(12),dp(8))
   setCompoundDrawables(appIcon,null,null,null)
   contentDescription="Open Givvy Goblin"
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
  val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; isFocusable=true; isFocusableInTouchMode=true; setPadding(dp(10),dp(6),0,dp(10)); background=rounded(0xFF202432.toInt(),opacity) }
  val toolbar=FrameLayout(this).apply { minimumHeight=dp(53); setPadding(0,0,0,dp(3)) }
  val toolbarContent=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
  // Build 399: compact 40x25dp Fetch and Monitor buttons with one-line labels.
  val fetchVisual=TextView(this).apply {
   text="Fetch"; textSize=8f; gravity=Gravity.CENTER; maxLines=1; isSingleLine=true; includeFontPadding=false
   typeface=android.graphics.Typeface.create("sans-serif-condensed",android.graphics.Typeface.BOLD)
   setPadding(0,0,0,0); isClickable=false; isFocusable=false
  }
  fetchStatusView=fetchVisual
  applyFetchButtonAppearance()
  val fetch=FrameLayout(this).apply {
   contentDescription=if(fetchRunningUi)"Stop Fetch automation" else "Start Fetch automation"
   minimumWidth=dp(40); minimumHeight=dp(25); isClickable=true; isFocusable=true
   addView(fetchVisual,FrameLayout.LayoutParams(-1,-1))
   setOnClickListener {
    if(fetchRunningUi) {
     GoblinNotice.show(this@OverlayService, "Stopping Fetch…", Toast.LENGTH_SHORT)
     sendBroadcast(Intent(TikTokNavigationService.ACTION_FETCH_STOP).setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
     return@setOnClickListener
    }
    if(!TikTokNavigationService.isConnected) {
     GoblinNotice.show(this@OverlayService, "Enable Givvy Goblin's TikTok navigation Accessibility service to use Fetch.", Toast.LENGTH_LONG)
     return@setOnClickListener
    }
    GoblinNotice.show(this@OverlayService, "Fetch requested…", Toast.LENGTH_SHORT)
    sendBroadcast(Intent(TikTokNavigationService.ACTION_FETCH_START).setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
   }
  }
  fetchButtonView=fetch
  val monitorLabel=TextView(this).apply {
   text="Cancel"; textSize=8f; maxLines=1; isSingleLine=true; includeFontPadding=false
   typeface=android.graphics.Typeface.create("sans-serif-black",android.graphics.Typeface.BOLD)
   gravity=Gravity.CENTER; setPadding(0,0,0,0)
   isClickable=false; isFocusable=false
  }
  val monitor=FrameLayout(this).apply {
   contentDescription="Cancel all automation; HUD timers will continue"
   minimumWidth=dp(40); minimumHeight=dp(25); isClickable=true; isFocusable=true
   addView(monitorLabel,FrameLayout.LayoutParams(-1,-1))
   setOnClickListener {
    GoblinNotice.show(this@OverlayService, "Cancelling all automation…", Toast.LENGTH_SHORT)
    this@OverlayService.settings.edit().putBoolean("monitor_enabled",false).putBoolean("fetch_running",false).apply()
    monitorEnabledUi=false
    fetchRunningUi=false
    applyMonitorButtonAppearance()
    applyFetchButtonAppearance()
    sendBroadcast(Intent(TikTokNavigationService.ACTION_CANCEL_AUTOMATIONS).setPackage(packageName).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
   }
  }
  monitorStatusView=monitorLabel
  monitorButtonView=monitor
  applyMonitorButtonAppearance()
  val settings=TextView(this).apply { text="⚙"; textSize=22f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(10),dp(2),dp(10),dp(2)); contentDescription="Settings"; setOnClickListener { showSettings() } }
  val minimize=TextView(this).apply { text="−"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(10),0,dp(10),0); contentDescription="Minimize overlay"; setOnClickListener { collapse() } }
  val dragHandleLeft=View(this).apply { contentDescription="Drag left blank toolbar space to move overlay"; minimumHeight=dp(53) }
  val dragHandleRight=View(this).apply { contentDescription="Drag right blank toolbar space to move overlay"; minimumHeight=dp(53) }
  toolbarContent.addView(dragHandleLeft,LinearLayout.LayoutParams(0,dp(53),1f))
  toolbarContent.addView(dragHandleRight,LinearLayout.LayoutParams(0,dp(53),1f))
  toolbarContent.addView(minimize)
  toolbarContent.addView(settings)
  toolbar.addView(toolbarContent,FrameLayout.LayoutParams(-1,dp(53)))
  toolbar.addView(fetch,FrameLayout.LayoutParams(dp(40),dp(25),Gravity.TOP or Gravity.START))
  toolbar.addView(monitor,FrameLayout.LayoutParams(dp(40),dp(25),Gravity.TOP or Gravity.START))
  // Keep the compact button group centered in the space left of Minimize.
  // Its right edge is explicitly kept clear of Minimize so neither control is covered.
  toolbar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
   val groupWidth=dp(40+4+40).toFloat()
   val availableRight=(minimize.left-dp(8)).coerceAtLeast(0).toFloat()
   val groupLeft=((availableRight-groupWidth)/2f).coerceAtLeast(0f)
   fetch.x=groupLeft
   monitor.x=groupLeft+dp(44)
   fetch.y=dp(14).toFloat()
   monitor.y=dp(14).toFloat()
  }
  fetch.bringToFront()
  monitor.bringToFront()
  box.addView(toolbar)
  val params=lp(panelWidth,panelHeight,false).apply{x=panelX;y=panelY}; panelParams=params
  val rows=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; tag="rows" }
  val scroll=ScrollView(this).apply { isFillViewport=true; addView(rows) }; box.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  panel=box; wm.addView(box,params); bubble?.visibility=View.GONE; attachDrag(dragHandleLeft,params); attachDrag(dragHandleRight,params); refresh()
 }

 private fun showNotificationListWindow(){
  if(notificationListWindow!=null)return
  val d=resources.displayMetrics.density
  fun px(v:Int)=(v*d+0.5f).toInt()
  val root=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(px(12),px(10),px(12),px(10));background=GradientDrawable().apply{setColor(0xF20B0911.toInt());cornerRadius=px(15).toFloat();setStroke(px(1),0xFF7BDB27.toInt())}}
  val header=TextView(this).apply{text="NOTIFICATION LIST  ⋮⋮";textSize=16f;typeface=android.graphics.Typeface.DEFAULT_BOLD;setTextColor(0xFFB5FF39.toInt());gravity=Gravity.CENTER;setPadding(px(8),px(8),px(8),px(10));contentDescription="Drag to move notification list"}
  root.addView(header,LinearLayout.LayoutParams(-1,px(44)))
  val rows=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
  root.addView(ScrollView(this).apply{isFillViewport=true;addView(rows)},LinearLayout.LayoutParams(-1,0,1f))
  val history=GoblinNotice.getHistory(this)
  if(history.isEmpty())rows.addView(TextView(this).apply{text="No debug notifications have been recorded yet.";textSize=13f;setTextColor(0xFFBDB1D0.toInt());gravity=Gravity.CENTER;setPadding(px(8),px(24),px(8),px(24))})
  else history.forEachIndexed{index,e->
   if(index>0)rows.addView(View(this).apply{setBackgroundColor(0xFF493B55.toInt())},LinearLayout.LayoutParams(-1,px(1)).apply{topMargin=px(5);bottomMargin=px(5)})
   rows.addView(TextView(this).apply{text=java.text.SimpleDateFormat("MM/dd/yyyy hh:mm:ss a",java.util.Locale.getDefault()).format(java.util.Date(e.timestamp));textSize=10f;typeface=android.graphics.Typeface.DEFAULT_BOLD;setTextColor(0xFFB5FF39.toInt())})
   rows.addView(TextView(this).apply{text=e.message;textSize=13f;setTextColor(Color.WHITE);setPadding(0,px(2),0,px(3))})
  }
  val actions=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER;setPadding(0,px(8),0,0)}
  fun action(label:String,click:()->Unit)=TextView(this).apply{text=label;textSize=13f;typeface=android.graphics.Typeface.DEFAULT_BOLD;gravity=Gravity.CENTER;setTextColor(Color.WHITE);background=GradientDrawable().apply{cornerRadius=px(9).toFloat();setColor(0xFF21172D.toInt());setStroke(px(1),0xFF7BDB27.toInt())};setPadding(px(10),px(9),px(10),px(9));setOnClickListener{click()}}
  actions.addView(action("Copy Notifications"){
   val copy=buildString{append("GIVVY GOBLIN - DEBUG NOTIFICATIONS\\n\\n");history.forEach{e->append(java.text.SimpleDateFormat("MM/dd/yyyy hh:mm:ss a",java.util.Locale.getDefault()).format(java.util.Date(e.timestamp))).append(" - ").append(e.message).append("\\n")}}.trimEnd()
   try{val cb=getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager;cb.setPrimaryClip(android.content.ClipData.newPlainText("Givvy Goblin debug notifications",copy));Toast.makeText(this@OverlayService,"Notification history copied",Toast.LENGTH_SHORT).show()}catch(_:Exception){Toast.makeText(this@OverlayService,"Couldn't copy notification history",Toast.LENGTH_SHORT).show()}
  },LinearLayout.LayoutParams(0,px(42),1f).apply{rightMargin=px(5)})
  actions.addView(action("Close"){try{notificationListWindow?.let{wm.removeView(it)}}catch(_:Exception){};notificationListWindow=null},LinearLayout.LayoutParams(0,px(42),0.65f).apply{leftMargin=px(5)})
  root.addView(actions)
  val type=if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
  val sw=resources.displayMetrics.widthPixels;val sh=resources.displayMetrics.heightPixels
  val lp=WindowManager.LayoutParams(px(330),px(430),type,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,PixelFormat.TRANSLUCENT).apply{gravity=Gravity.TOP or Gravity.START;x=((sw-width)/2).coerceAtLeast(0);y=((sh-height)/2).coerceAtLeast(0)}
  var downX=0f;var downY=0f;var sx=0;var sy=0
  header.setOnTouchListener{_,ev->when(ev.actionMasked){
   MotionEvent.ACTION_DOWN->{downX=ev.rawX;downY=ev.rawY;sx=lp.x;sy=lp.y;true}
   MotionEvent.ACTION_MOVE->{lp.x=(sx+(ev.rawX-downX).toInt()).coerceIn(0,(sw-root.width).coerceAtLeast(0));lp.y=(sy+(ev.rawY-downY).toInt()).coerceIn(0,(sh-root.height).coerceAtLeast(0));try{wm.updateViewLayout(root,lp)}catch(_:Exception){};true}
   MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->true
   else->true
  }}
  notificationListWindow=root
  try{wm.addView(root,lp)}catch(_:Exception){notificationListWindow=null;Toast.makeText(this,"Couldn't open Notification List",Toast.LENGTH_SHORT).show()}
 }

 private fun showSettings(){
  val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(12),dp(8),dp(12),dp(8)); setBackgroundColor(0xFF0B0911.toInt()) }
  val settingsHeader=FrameLayout(this).apply {
   background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xFF120A20.toInt(),0xFF21102D.toInt(),0xFF0B1110.toInt())).apply {
    cornerRadius=dp(15).toFloat()
    setStroke(dp(1),0xFF7BDB27.toInt())
   }
   val slime=GoblinHeaderArtView(this@OverlayService)
   addView(slime,FrameLayout.LayoutParams(dp(104),-1,Gravity.START or Gravity.CENTER_VERTICAL))
   val title=TextView(this@OverlayService).apply {
    text="GOBLIN v2.0"
    textSize=21f
    typeface=android.graphics.Typeface.create("sans-serif-black",android.graphics.Typeface.BOLD)
    tag="settingsHeaderTitle"
    setTextColor(0xFFB5FF39.toInt())
    gravity=Gravity.CENTER_VERTICAL or Gravity.START
    setShadowLayer(dp(7).toFloat(),0f,0f,0xFF53F000.toInt())
    setPadding(dp(96),0,dp(38),dp(13))
   }
   addView(title,FrameLayout.LayoutParams(-1,-1))
   val subtitle=TextView(this@OverlayService).apply {
    text="SETTINGS"
    textSize=9f
    letterSpacing=0.24f
    typeface=android.graphics.Typeface.DEFAULT_BOLD
    setTextColor(0xFFB9A5D2.toInt())
    gravity=Gravity.BOTTOM or Gravity.START
    setPadding(dp(98),0,dp(36),dp(9))
   }
   addView(subtitle,FrameLayout.LayoutParams(-1,-1))
   val info=TextView(this@OverlayService).apply {
    text="i"; textSize=16f; setTextColor(0xFFB5FF39.toInt()); gravity=Gravity.CENTER
    typeface=android.graphics.Typeface.DEFAULT_BOLD
    background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(0xFF100D18.toInt()); setStroke(dp(1),0xFF8DEB35.toInt()) }
    contentDescription="Givvy Goblin information"
    setOnClickListener { showInfoDialog() }
   }
   addView(info,FrameLayout.LayoutParams(dp(28),dp(28),Gravity.END or Gravity.TOP).apply { rightMargin=dp(7); topMargin=dp(6) })
  }
  val tabs=LinearLayout(this).apply {
   orientation=LinearLayout.VERTICAL
   setBackgroundColor(Color.TRANSPARENT)
   setPadding(dp(1),dp(2),dp(1),dp(4))
  }
  val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(12),dp(12),dp(12),dp(10)); setBackgroundColor(0xFF100D18.toInt()) }
  val scroll=ScrollView(this).apply { setBackgroundColor(0xFF0D110E.toInt()); isFillViewport=true; addView(body) }
  root.addView(settingsHeader,LinearLayout.LayoutParams(-1,dp(70)).apply { bottomMargin=dp(8) })
  root.addView(tabs)
  root.addView(scroll,LinearLayout.LayoutParams(-1,dp(430)))
  lateinit var renderTab:(String)->Unit
  fun solidButton(label:String, selected:Boolean=false, onClick:()->Unit):TextView {
   return TextView(this).apply {
    text=label
    textSize=12f
    setTextColor(Color.WHITE)
    gravity=Gravity.CENTER
    setPadding(dp(5),dp(7),dp(5),dp(7))
    minHeight=dp(48)
    elevation=dp(2).toFloat()
    maxLines=2
    includeFontPadding=true
    background=GradientDrawable().apply {
     cornerRadius=dp(12).toFloat()
     setColor(if(selected)0xFF302044.toInt() else 0xFF111018.toInt())
     setStroke(dp(1),if(selected)0xFF9CFF36.toInt() else 0xFF563A70.toInt())
    }
    setTextColor(if(selected)0xFFB8FF42.toInt() else 0xFFE9E1F5.toInt())
    typeface=android.graphics.Typeface.DEFAULT_BOLD
    isClickable=true
    isFocusable=true
    setOnClickListener { onClick() }
   }
  }
  val tabButtons=mutableMapOf<String,TextView>()
  val tabNames=listOf("Goblin Alerts","Favored / Ignored","Timer Options","Smart Conflict Removal","Automation","Fetch","Adjustments","Targeting","Statistics","Debug Notifications")
  tabNames.chunked(2).forEach { pair ->
   val tabRow=LinearLayout(this).apply {
    orientation=LinearLayout.HORIZONTAL
    gravity=Gravity.CENTER
   }
   pair.forEach { label ->
    val button=solidButton(label) { renderTab(label) }
    val params=LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f).apply {
     leftMargin=dp(4)
     rightMargin=dp(4)
     topMargin=dp(3)
     bottomMargin=dp(3)
    }
    tabRow.addView(button,params)
    tabButtons[label]=button
   }
   tabs.addView(tabRow,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
  }
  fun heading(value:String) { body.addView(TextView(this).apply { text=value; textSize=16f; typeface=android.graphics.Typeface.DEFAULT_BOLD; setTextColor(0xFFB5FF39.toInt()); setPadding(0,dp(12),0,dp(5)) }) }
  fun description(value:String) { body.addView(TextView(this).apply { text=value; textSize=12f; setTextColor(0xFFBDB1D0.toInt()); setPadding(0,dp(2),0,dp(6)) }) }
  fun toggle(label:String,key:String,initial:Boolean) {
   val states=arrayOf(intArrayOf(android.R.attr.state_checked),intArrayOf())
   body.addView(Switch(this).apply {
    text=label; tag="alertWhiteText"; setTextColor(0xFFF0EAF7.toInt())
    isChecked=settings.getBoolean(key,initial)
    thumbTintList=android.content.res.ColorStateList(states,intArrayOf(0xFF9BFF36.toInt(),0xFF77717E.toInt()))
    trackTintList=android.content.res.ColorStateList(states,intArrayOf(0xFF29451F.toInt(),0xFF17131D.toInt()))
    setPadding(dp(2),dp(5),dp(2),dp(5))
    setOnCheckedChangeListener { _,checked ->
     settings.edit().putBoolean(key,checked).apply()
     if(key=="colored_threshold_enabled" || key=="smart_conflict_removal_enabled") refresh()
     if(key=="debug_notifications_enabled") GoblinNotice.setEnabled(checked)
    }
   })
  }
  fun slider(label:String,key:String,minValue:Int,maxValue:Int,initial:Int,suffix:String) {
   fun shown(number:Int):String = when(key) {
    "main_vibration_duration_ms","critical_vibration_duration_ms" -> String.format("%.1f s",number/1000f)
    "opacity" -> (number*100/255).toString()+"%"
    else -> number.toString()+suffix
   }
   // Put the setting name on its own full-width line above the slider.
   // This avoids the label collapsing or disappearing in the narrow overlay settings dialog.
   val title=TextView(this).apply {
    text=label
    textSize=14f
    setTextColor(Color.WHITE)
    setPadding(0,dp(5),0,0)
   }
   val value=TextView(this).apply {
    text=shown(settings.getInt(key,initial).coerceIn(minValue,maxValue))
    textSize=13f
    setTextColor(0xFFB5FF39.toInt())
    gravity=Gravity.END
   }
   body.addView(title,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
   body.addView(SeekBar(this).apply {
    progressTintList=android.content.res.ColorStateList.valueOf(0xFF9BFF36.toInt())
    progressBackgroundTintList=android.content.res.ColorStateList.valueOf(0xFF403449.toInt())
    thumbTintList=android.content.res.ColorStateList.valueOf(0xFFC4FF58.toInt())
    max=maxValue-minValue
    progress=settings.getInt(key,initial).coerceIn(minValue,maxValue)-minValue
    contentDescription=label
    setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
     override fun onProgressChanged(seek:SeekBar?,v:Int,user:Boolean) {
      if(user) {
       val selected=minValue+v
       settings.edit().putInt(key,selected).apply()
       value.text=shown(selected)
       when(key) {
        "text_size" -> { overlayTextSize=selected.toFloat(); refresh() }
        "panel_width" -> {
         panelWidth=selected
         panelParams?.let { params -> params.width=dp(panelWidth); try{panel?.let{wm.updateViewLayout(it,params)}}catch(_:Exception){} }
        }
        "panel_height" -> {
         panelHeight=selected
         panelParams?.let { params -> params.height=dp(panelHeight); try{panel?.let{wm.updateViewLayout(it,params)}}catch(_:Exception){} }
        }
        "opacity" -> {
         opacity=selected
         panel?.background=rounded(0xFF202432.toInt(),opacity)
         bubble?.background=rounded(0xFF4055AA.toInt(),opacity)
        }
        "competing_timer_threshold_seconds" -> refresh()
       }
      }
     }
     override fun onStartTrackingTouch(seek:SeekBar?){}
     override fun onStopTrackingTouch(seek:SeekBar?){}
    })
   })
   body.addView(value,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
  }
  renderTab = { selected ->
   body.removeAllViews()
   lifetimeStatsView=null
   runStatsView=null
   tabButtons.forEach { (name,button) ->
    val isSelected=name==selected
    button.background=GradientDrawable().apply {
     cornerRadius=dp(12).toFloat()
     setColor(if(isSelected)0xFF38224F.toInt() else 0xFF111018.toInt())
     setStroke(dp(1),if(isSelected)0xFF9CFF36.toInt() else 0xFF563A70.toInt())
    }
    button.alpha=1f
    if(isSelected) { button.setTextColor(0xFFB8FF42.toInt()); button.typeface=android.graphics.Typeface.DEFAULT_BOLD }
    else { button.setTextColor(0xFFE9E1F5.toInt()); button.typeface=android.graphics.Typeface.DEFAULT_BOLD }
   }
   when(selected) {
    "Debug Notifications" -> {
     heading("Debug Notifications")
     description("Control the existing popup notifications and review the 20 most recent messages Goblin has generated.")
     toggle("Show debug notification window","debug_notifications_enabled",true)
     body.addView(solidButton("Notification List") { showNotificationListWindow() },LinearLayout.LayoutParams(-1,dp(48)).apply { topMargin=dp(8) })
    }
    "Statistics" -> {
     fun statRow(label:String,valueView:TextView) {
      val row=LinearLayout(this).apply {
       orientation=LinearLayout.HORIZONTAL
       gravity=Gravity.CENTER_VERTICAL
       setPadding(0,dp(5),0,dp(5))
      }
      row.addView(TextView(this).apply {
       text=label
       textSize=18f
       typeface=android.graphics.Typeface.DEFAULT_BOLD
       setTextColor(Color.WHITE)
      },LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
      valueView.textSize=22f
      valueView.typeface=android.graphics.Typeface.DEFAULT_BOLD
      valueView.setTextColor(0xFFB8FF42.toInt())
      row.addView(valueView)
      body.addView(row)
     }
     lifetimeStatsView=TextView(this).apply {
      text=settings.getInt("stats_lifetime_entered",0).coerceAtLeast(0).toString()
     }
     runStatsView=TextView(this).apply { text="00:00" }
     runSuccessStatsView=TextView(this).apply {
      text=settings.getInt("stats_run_entered",0).coerceAtLeast(0).toString()
     }
     statRow("This Run -",runStatsView!!)
     statRow("Value",runSuccessStatsView!!)
     statRow("Lifetime",lifetimeStatsView!!)
     refreshStatisticsViews()
    }
    "Goblin Alerts" -> {
     toggle("Mute all alerts","alerts_muted",false)
     heading("Main Alert")
     description("Choose when the main alert triggers and how it sounds.")
     val thresholdGroup=RadioGroup(this).apply { orientation=RadioGroup.HORIZONTAL }
     val threshold=settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)
     listOf(20,30,40,50,60).forEach { seconds ->
      val option=RadioButton(this).apply { text=seconds.toString()+"s"; tag="alertWhiteText"; setTextColor(Color.WHITE); id=View.generateViewId(); isChecked=seconds==threshold }
      thresholdGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked -> if(checked) { settings.edit().putInt("alert_threshold_seconds",seconds).apply(); refresh() } }
     }
     body.addView(TextView(this).apply { text="Alert when a giveaway reaches"; setTextColor(Color.WHITE) })
     body.addView(thresholdGroup)
     toggle("Colored threshold","colored_threshold_enabled",true)
     toggle("Main alert sound","alert_sound_enabled",true)
     toggle("Main alert vibration","alert_vibration_enabled",true)
     body.addView(TextView(this).apply { text="Main alert sound style"; setTextColor(Color.WHITE); setPadding(0,dp(6),0,0) })
     val styleGroup=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
     val style=settings.getInt("main_sound_style",0).coerceIn(0,2)
     listOf("Beep","Double Beep","High Beep").forEachIndexed { index,label ->
      val option=RadioButton(this).apply { text=label; tag="alertWhiteText"; setTextColor(Color.WHITE); id=View.generateViewId(); isChecked=index==style }
      styleGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked -> if(checked)settings.edit().putInt("main_sound_style",index).apply() }
     }
     body.addView(styleGroup)
     slider("Main alert vibration length","main_vibration_duration_ms",100,1500,300,"")
     slider("Main alert sound volume","main_sound_volume",0,100,80,"%")
     body.addView(solidButton("Test Main") {
      if(settings.getBoolean("alert_sound_enabled",true)) playMainAlertSound()
      if(settings.getBoolean("alert_vibration_enabled",true)) vibrateMainAlert()
      GoblinNotice.show(this@OverlayService, "Testing main alert", Toast.LENGTH_SHORT)
     },LinearLayout.LayoutParams(dp(150),dp(44)).apply {
      gravity=Gravity.CENTER_HORIZONTAL
      topMargin=dp(6)
     })
     heading("Critical Alert")
     toggle("Enable critical timer alert","critical_timer_enabled",false)
     val criticalGroup=RadioGroup(this).apply { orientation=RadioGroup.HORIZONTAL }
     val criticalSeconds=settings.getInt("critical_timer_seconds",5).coerceIn(5,10)
     listOf(5,10).forEach { seconds ->
      val option=RadioButton(this).apply { text=seconds.toString()+"s"; tag="alertWhiteText"; id=View.generateViewId(); isChecked=seconds==criticalSeconds }
      criticalGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked -> if(checked)settings.edit().putInt("critical_timer_seconds",seconds).apply() }
     }
     body.addView(TextView(this).apply { text="Critical alert before giveaway ends"; setTextColor(Color.WHITE) })
     body.addView(criticalGroup)
     toggle("Critical alert sound","critical_sound_enabled",true)
     toggle("Critical alert vibration","critical_vibration_enabled",true)
     body.addView(TextView(this).apply { text="Critical alert sound style"; setTextColor(Color.WHITE); setPadding(0,dp(6),0,0) })
     val criticalStyleGroup=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
     val criticalStyle=settings.getInt("critical_sound_style",0).coerceIn(0,2)
     listOf("Beep","Double Beep","High Beep").forEachIndexed { index,label ->
      val option=RadioButton(this).apply { text=label; tag="alertWhiteText"; id=View.generateViewId(); isChecked=index==criticalStyle }
      criticalStyleGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked -> if(checked)settings.edit().putInt("critical_sound_style",index).apply() }
     }
     body.addView(criticalStyleGroup)
     slider("Critical alert vibration length","critical_vibration_duration_ms",100,1500,500,"")
     slider("Critical alert sound volume","critical_sound_volume",0,100,90,"%")
     body.addView(solidButton("Test Critical") {
      if(settings.getBoolean("critical_sound_enabled",true)) playCriticalAlertSound()
      if(settings.getBoolean("critical_vibration_enabled",true)) vibrateCriticalAlert()
      GoblinNotice.show(this@OverlayService, "Testing critical alert", Toast.LENGTH_SHORT)
     },LinearLayout.LayoutParams(dp(150),dp(44)).apply {
      gravity=Gravity.CENTER_HORIZONTAL
      topMargin=dp(6)
     })
    }
    "Timer Options" -> {
     heading("Competing Timer Highlight")
     description("Highlight countdowns when another active giveaway is within the Main Alert cooldown window.")
     body.addView(TextView(this).apply {
      text="Automatic threshold: ${mainAlertCooldownSeconds()}s (Main Alert threshold + 5s)"
      textSize=14f
      setTextColor(0xFFB5FF39.toInt())
      setPadding(0,dp(4),0,dp(8))
     })
     heading("Highlight color")
     val colorGroup=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
     val selectedColor=settings.getInt("competing_timer_color",0).coerceIn(0,2)
     listOf("● Yellow","● Purple","● Green").forEachIndexed { index,label ->
      val option=RadioButton(this).apply {
       text=label
       tag="alertWhiteText"
       setTextColor(Color.WHITE)
       id=View.generateViewId()
       isChecked=index==selectedColor
      }
      colorGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked ->
       if(checked) {
        settings.edit().putInt("competing_timer_color",index).apply()
        refresh()
       }
      }
     }
     body.addView(colorGroup)
     description("Every timer with at least one other timer inside this threshold is highlighted. When that is no longer true, its countdown returns to white.")
     heading("Smart Conflict Resolution")
     description("Only suggest removals inside a connected conflict block of 3 or more timers. Separate pairs do not trigger suggestions.")
     toggle("Enable Smart Conflict Resolution","smart_conflict_resolution_enabled",true)
     heading("Suggested removal color")
     val suggestionColorGroup=RadioGroup(this).apply { orientation=RadioGroup.VERTICAL }
     val selectedSuggestionColor=settings.getInt("smart_conflict_suggestion_color",0).coerceIn(0,2)
     listOf("● Red","● Orange","● Blue").forEachIndexed { index,label ->
      val option=RadioButton(this).apply {
       text=label
       tag="alertWhiteText"
       setTextColor(Color.WHITE)
       id=View.generateViewId()
       isChecked=index==selectedSuggestionColor
      }
      suggestionColorGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked ->
       if(checked) {
        settings.edit().putInt("smart_conflict_suggestion_color",index).apply()
        refresh()
       }
      }
     }
     body.addView(suggestionColorGroup)
     description("Suggested streams appear in your selected color and bold text. All remaining conflicts retain the regular highlight color until resolved.")
    }
    "Smart Conflict Removal" -> {
     heading("Smart Conflict Removal")
     description("Automatically resolve timer collisions inside the Main Alert's internal cooldown window.")
     toggle("Enable Smart Conflict Removal","smart_conflict_removal_enabled",false)
     description("Conflicting stream rows are removed from the HUD only. They are not added to the Ignore List and may be detected again later.")
    }
    "Automation" -> {
     heading("Watchdog Protection")
     toggle("Enable Watchdog","fetch_watchdog_enabled",true)
     description("Watchdog starts only when you start Fetch. It monitors meaningful activity across Fetch and Monitor, and performs the agreed recovery if automation stalls. Cancel stops Watchdog along with all other automation.")
     val watchdogGroup=RadioGroup(this).apply { orientation=RadioGroup.HORIZONTAL }
     val watchdogSeconds=settings.getInt("fetch_watchdog_interval_seconds",60).let { if(it<=30) 30 else 60 }
     listOf(30,60).forEach { seconds ->
      val option=RadioButton(this).apply { text=seconds.toString()+" seconds"; tag="alertWhiteText"; setTextColor(Color.WHITE); id=View.generateViewId(); isChecked=seconds==watchdogSeconds }
      watchdogGroup.addView(option)
      option.setOnCheckedChangeListener { _,checked ->
       if(checked) settings.edit().putInt("fetch_watchdog_interval_seconds",seconds).apply()
      }
     }
     body.addView(watchdogGroup)
     description("If there are two automatic recoveries within 10 minutes, Watchdog pauses Fetch and notifies you instead of looping.")
     heading("Fetch Detection")
     description("When enabled, Fetch first watches for giveaway animation for 3 seconds, then uses the existing 8-second giveaway timer detection window. When disabled, Fetch skips the animation check and uses only the 8-second timer detection window.")
     toggle("3-Second Animation Detection","fetch_giveaway_animation_detection_enabled",false)
     heading("Carousel Automation")
     description("Adjust carousel movement. Wait Time is the fallback only when TikTok doesn't expose a detectable refresh indicator; otherwise Goblin scans as soon as refresh finishes.")
     slider("Wait Time","automation_wait_time_seconds",1,5,3,"s")
     description("Fallback wait if TikTok's refresh indicator isn't exposed to Accessibility. A detected refresh skips this wait.")
     slider("Swipe Speed","automation_swipe_speed_ms",70,270,170,"ms")
     description("Gesture duration. Lower values swipe faster; higher values swipe slower.")
     slider("Swipe Distance","automation_swipe_distance_percent",45,105,75,"%")
     description("75% is the slider midpoint and default: 25% shorter than the previous swipe. Changes save immediately and apply to the next swipe.")
     body.addView(solidButton("Default Settings") {
      val confirm=AlertDialog.Builder(this@OverlayService)
       .setTitle("Restore automation defaults?")
       .setMessage("This resets Wait Time, Swipe Speed, and Swipe Distance to their defaults.")
       .setNegativeButton("Cancel",null)
       .setPositiveButton("Restore") { _,_ ->
        settings.edit()
         .putInt("automation_wait_time_seconds",3)
         .putInt("automation_swipe_speed_ms",170)
         .putInt("automation_swipe_distance_percent",75)
         .putBoolean("automation_swipe_distance_default_migrated",true)
         .apply()
        renderTab("Automation")
       }
       .create()
      confirm.window?.setType(if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
      confirm.show()
     })
    }
    "Fetch" -> {
     heading("Goblin Alarm Filter")
     description("When enabled during Fetch, streams with a detected giveaway timer shorter than the Main Alert threshold are skipped instead of being added to the HUD. Equal or longer timers continue through the normal HUD and conflict-resolution process.")
     toggle("Skip streams below Goblin Alarm timer","fetch_skip_below_alarm_enabled",false)
     heading("Fetch Threshold")
     description("When enabled, a main threshold alert stops an active Fetch session and switches to that stream. Fetch is not affected while idle.")
     toggle("Stop Fetch on threshold alert","fetch_threshold_enabled",false)
    }
    "Targeting" -> {
     heading("Carousel Targeting")
     description("Set the green box over TikTok's horizontal LIVE carousel in Inbox. Goblin will use this exact area for both carousel scanning and horizontal swipes.")
     body.addView(solidButton("Carousel Swipe Location") {
      settingsDialog?.dismiss()
      showCarouselTargeting()
     },LinearLayout.LayoutParams(-1,dp(48)).apply { topMargin=dp(8) })
     val saved=settings.getBoolean("carousel_target_saved",false)
     description(if(saved) "A carousel location is saved. You can reopen the box to adjust it." else "No location saved yet. Set and lock the box before using thumbnail navigation.")
     body.addView(solidButton("Stream Targeting") {
      settingsDialog?.dismiss()
      showStreamTargeting()
     },LinearLayout.LayoutParams(-1,dp(48)).apply { topMargin=dp(10) })
     heading("Monitor Giveaway Detection")
     description("Monitor automatically finds the pink giveaway bag beside its countdown and taps the detected bag. No saved giveaway target box is needed.")
     val streamSaved=settings.getBoolean("stream_target_saved",false)
     description(if(streamSaved) "A stream name and thumbnail scan area is saved. Only text and thumbnail data inside this box can identify a stream." else "No stream scan area saved. Until one is set, the existing name scan behavior remains unchanged.")
     body.addView(solidButton("Clear Stream Targeting") {
      settings.edit().remove("stream_target_left").remove("stream_target_top")
       .remove("stream_target_right").remove("stream_target_bottom")
       .putBoolean("stream_target_saved",false).apply()
      renderTab("Targeting")
     })
     body.addView(solidButton("Clear Saved Location") {
      settings.edit().remove("carousel_target_left").remove("carousel_target_top")
       .remove("carousel_target_right").remove("carousel_target_bottom")
       .putBoolean("carousel_target_saved",false).apply()
      renderTab("Targeting")
     })
    }
    "Favored / Ignored" -> {
     heading("Favored Streams")
     description("Favorited streams receive priority in Smart Conflict Resolution. Remove a stream here to clear its Favorite status.")
     val favoredKeys=favoriteNames.toList().sorted()
     if(favoredKeys.isEmpty())description("No favored streams yet.")
     favoredKeys.forEach { key ->
      val line=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
      val activeName=active.firstOrNull { normalizedName(it.name)==key }?.name
      val displayName=settings.getString("favorite_display_$key",null)?.takeIf { it.isNotBlank() } ?: activeName ?: key
      line.addView(TextView(this).apply { text=displayName; setTextColor(Color.WHITE) },LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
      line.addView(solidButton("Remove") {
       favoriteNames.remove(key)
       settings.edit().putStringSet("favorite_streams",favoriteNames.toSet()).remove("favorite_display_$key").apply()
       refresh()
       renderTab("Favored / Ignored")
      })
      body.addView(line)
     }
     heading("Ignored Streams")
     description("Streams listed here are hidden from the giveaway overlay.")
     val ignoredKeys=ignoredNames.toList().sorted()
     if(ignoredKeys.isEmpty())description("No ignored streams yet.")
     ignoredKeys.forEach { key ->
      val line=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
      val displayName=settings.getString("ignored_display_"+key,key) ?: key
      line.addView(TextView(this).apply { text=displayName; setTextColor(Color.WHITE) },LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
      line.addView(solidButton("Remove") { ignoredNames.remove(key); settings.edit().putStringSet("ignored_streams",ignoredNames.toSet()).remove("ignored_display_"+key).apply(); renderTab("Favored / Ignored") })
      body.addView(line)
     }
    }
    "Adjustments" -> {
     heading("Overlay Adjustments")
     slider("Overlay text size","text_size",10,24,overlayTextSize.toInt()," sp")
     slider("Overlay window width","panel_width",160,440,panelWidth," dp")
     slider("Overlay window height","panel_height",180,660,panelHeight," dp")
     heading("Appearance")
     slider("Panel opacity","opacity",70,255,opacity,"")
     body.addView(solidButton("Default Settings") {
      val confirm=AlertDialog.Builder(this@OverlayService)
       .setTitle("Restore default adjustments?")
       .setMessage("This will reset only the Overlay Adjustments settings to their defaults.")
       .setNegativeButton("Cancel",null)
       .setPositiveButton("Restore") { _,_ ->
        overlayTextSize=15f
        panelWidth=300
        panelHeight=420
        opacity=210
        settings.edit()
         .putInt("text_size",15)
         .putInt("panel_width",300)
         .putInt("panel_height",420)
         .putInt("opacity",210)
         .apply()
        panel?.background=rounded(0xFF202432.toInt(),opacity)
        bubble?.background=rounded(0xFF4055AA.toInt(),opacity)
        panelParams?.let { params ->
         params.width=dp(panelWidth)
         params.height=dp(panelHeight)
         try{panel?.let{wm.updateViewLayout(it,params)}}catch(_:Exception){}
        }
        refresh()
        renderTab("Adjustments")
       }
       .create()
      confirm.window?.setType(if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
      confirm.show()
     })
    }
   }
  }
  renderTab("Goblin Alerts")
  fun applyOptionTextColor(view:View) {
   // Preserve black text on ordinary buttons and choices; alert controls are white.
   if(view is TextView) {
    if(view.tag=="settingsHeaderTitle") view.setTextColor(0xFF63F542.toInt())
    else if(view.tag=="alertWhiteText") view.setTextColor(Color.WHITE)
    else if(view.tag=="testButtonBlackText" || view is Button || view is CompoundButton) view.setTextColor(Color.BLACK)
    else view.setTextColor(Color.WHITE)
   }
   if(view is ViewGroup) for(index in 0 until view.childCount) applyOptionTextColor(view.getChildAt(index))
  }
  applyOptionTextColor(root)
  val dialog=AlertDialog.Builder(this).setView(root).setNegativeButton("Done",null).setPositiveButton("Close tracker",null).create()
  settingsDialog=dialog
  dialog.setOnDismissListener { if(settingsDialog===dialog) settingsDialog=null }
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.setOnShowListener {
   val window=dialog.window
   val decor=window?.decorView
   val headerColor=0xFF170F22.toInt()
   // Android's AlertDialog has a separate title-template strip above the title.
   // Color every header layer (and the status-bar strip) so no white sliver remains.
   window?.statusBarColor=0xFF070907.toInt()
   window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF0B0911.toInt()))
   decor?.setBackgroundColor(0xFF070907.toInt())
   val topPanelId=resources.getIdentifier("topPanel","id","android")
   decor?.findViewById<View>(topPanelId)?.setBackgroundColor(headerColor)
   val titleTemplateId=resources.getIdentifier("title_template","id","android")
   decor?.findViewById<View>(titleTemplateId)?.setBackgroundColor(headerColor)
   val titleDividerId=resources.getIdentifier("titleDivider","id","android")
   decor?.findViewById<View>(titleDividerId)?.setBackgroundColor(headerColor)
   val titleId=resources.getIdentifier("alertTitle","id","android")
   decor?.findViewById<TextView>(titleId)?.visibility=View.GONE
   val buttonPanelId=resources.getIdentifier("buttonPanel","id","android")
   decor?.findViewById<View>(buttonPanelId)?.setBackgroundColor(headerColor)
   decor?.let { applyOptionTextColor(it) }
   dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.WHITE)
   dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
    setTextColor(0xFFFF5252.toInt())
    setOnClickListener {
     // Overlay-service dialogs must use the application-overlay window type.
     // Build and configure the window before show() adds it to WindowManager.
     val confirmDialog=AlertDialog.Builder(this@OverlayService)
      .setTitle("Close Givvy Goblin?")
      .setMessage("This will close the tracker and stop its countdowns. You can start it again from the app.")
      .setNegativeButton("Cancel",null)
      .setPositiveButton("Close tracker",null)
      .create()
     confirmDialog.window?.setType(
      if(Build.VERSION.SDK_INT>=26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
      else WindowManager.LayoutParams.TYPE_PHONE
     )
     confirmDialog.setOnShowListener {
      confirmDialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.apply {
       setTextColor(Color.WHITE)
       setOnClickListener { confirmDialog.dismiss() }
      }
      confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.apply {
       setTextColor(0xFFFF5252.toInt())
       setOnClickListener {
        confirmDialog.dismiss()
        // Stop screen capture first so MediaProjection, VirtualDisplay, and its foreground service are released.
        stopService(Intent(this@OverlayService, ScreenCaptureService::class.java))
        // Close the parent Settings window as well as the confirmation dialog.
        settingsDialog?.dismiss()
        stopSelf()
       }
      }
     }
     confirmDialog.show()
    }
   }
  }
  dialog.show()
 }
 private fun showCarouselTargeting() {
  if(targetingView!=null)return
  val saved=settings.getBoolean("carousel_target_saved",false)
  val left=if(saved)settings.getInt("carousel_target_left",700) else 700
  val top=if(saved)settings.getInt("carousel_target_top",1200) else 1200
  val right=if(saved)settings.getInt("carousel_target_right",9300) else 9300
  val bottom=if(saved)settings.getInt("carousel_target_bottom",3000) else 3000
  val selection=CarouselTargetView(this,left/10000f,top/10000f,right/10000f,bottom/10000f)
  val frame=FrameLayout(this).apply { setBackgroundColor(0x33000000) }
  frame.addView(selection,FrameLayout.LayoutParams(-1,-1))
  val instructions=TextView(this).apply {
   text="Move the green box over TikTok's top LIVE carousel. Drag inside to move; drag the bottom-right handle to resize."
   textSize=14f;setTextColor(Color.WHITE);gravity=Gravity.CENTER
   setPadding(dp(12),dp(10),dp(12),dp(10));background=rounded(0xFF202432.toInt(),245)
  }
  frame.addView(instructions,FrameLayout.LayoutParams(-1,dp(76),Gravity.TOP))
  val controls=LinearLayout(this).apply {
   orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER
   setPadding(dp(10),dp(8),dp(10),dp(8));setBackgroundColor(0xEE202432.toInt())
  }
  controls.addView(Button(this).apply { text="Cancel";setOnClickListener { closeCarouselTargeting() } },LinearLayout.LayoutParams(0,dp(52),1f).apply { rightMargin=dp(8) })
  controls.addView(Button(this).apply { text="Lock Location";setOnClickListener {
   val b=selection.normalizedBounds()
   settings.edit().putInt("carousel_target_left",b[0]).putInt("carousel_target_top",b[1])
    .putInt("carousel_target_right",b[2]).putInt("carousel_target_bottom",b[3])
    .putBoolean("carousel_target_saved",true).apply()
   GoblinNotice.show(this@OverlayService, "Carousel location saved", Toast.LENGTH_LONG)
   closeCarouselTargeting()
  } },LinearLayout.LayoutParams(0,dp(52),1f))
  frame.addView(controls,FrameLayout.LayoutParams(-1,dp(68),Gravity.BOTTOM))
  val params=WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT,
   if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
   WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT
  ).apply { gravity=Gravity.TOP or Gravity.START }
  targetingView=frame
  try { wm.addView(frame,params) } catch(e:Exception) {
   targetingView=null
   GoblinNotice.show(this, "Couldn't open carousel targeting overlay", Toast.LENGTH_LONG)
  }
 }
 private fun showStreamTargeting() {
  if(targetingView!=null)return
  val saved=settings.getBoolean("stream_target_saved",false)
  val left=if(saved)settings.getInt("stream_target_left",0) else 0
  val top=if(saved)settings.getInt("stream_target_top",0) else 0
  val right=if(saved)settings.getInt("stream_target_right",6000) else 6000
  val bottom=if(saved)settings.getInt("stream_target_bottom",2500) else 2500
  val selection=CarouselTargetView(this,left/10000f,top/10000f,right/10000f,bottom/10000f,"STREAM NAME + THUMBNAIL")
  val frame=FrameLayout(this).apply { setBackgroundColor(0x33000000) }
  frame.addView(selection,FrameLayout.LayoutParams(-1,-1))

  // Keep the targeting guidance and actions together in a Settings-styled footer.
  val controls=LinearLayout(this).apply {
   orientation=LinearLayout.VERTICAL
   gravity=Gravity.CENTER
   setPadding(dp(12),dp(10),dp(12),dp(12))
   background=GradientDrawable().apply {
    cornerRadius=dp(15).toFloat()
    setColor(0xFF100D18.toInt())
    setStroke(dp(1),0xFF563A70.toInt())
   }
   elevation=dp(4).toFloat()
  }
  controls.addView(TextView(this).apply {
   text="Place the green box around BOTH the stream name and its thumbnail. Drag inside to move; drag the bottom-right handle to resize. Goblin ignores identification text and thumbnail areas outside this box."
   textSize=12f
   setTextColor(0xFFBDB1D0.toInt())
   gravity=Gravity.CENTER
   setPadding(dp(4),dp(2),dp(4),dp(10))
  },LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))

  val buttonRow=LinearLayout(this).apply {
   orientation=LinearLayout.HORIZONTAL
   gravity=Gravity.CENTER
  }
  fun targetingButton(label:String,selected:Boolean,onClick:()->Unit):TextView {
   return TextView(this).apply {
    text=label
    textSize=12f
    setTextColor(if(selected)0xFFB8FF42.toInt() else 0xFFE9E1F5.toInt())
    typeface=android.graphics.Typeface.DEFAULT_BOLD
    gravity=Gravity.CENTER
    setPadding(dp(5),dp(7),dp(5),dp(7))
    minHeight=dp(48)
    maxLines=2
    elevation=dp(2).toFloat()
    background=GradientDrawable().apply {
     cornerRadius=dp(12).toFloat()
     setColor(if(selected)0xFF302044.toInt() else 0xFF111018.toInt())
     setStroke(dp(1),if(selected)0xFF9CFF36.toInt() else 0xFF563A70.toInt())
    }
    isClickable=true
    isFocusable=true
    setOnClickListener { onClick() }
   }
  }
  buttonRow.addView(targetingButton("Cancel",false) {
   closeCarouselTargeting()
  },LinearLayout.LayoutParams(0,dp(48),1f).apply { rightMargin=dp(8) })
  buttonRow.addView(targetingButton("Lock Stream Area",true) {
   // Save the selected box in full-display coordinates, matching MediaProjection.
   val b=selection.screenNormalizedBounds()
   settings.edit().putInt("stream_target_left",b[0]).putInt("stream_target_top",b[1])
    .putInt("stream_target_right",b[2]).putInt("stream_target_bottom",b[3])
    .putBoolean("stream_target_saved",true).apply()
   // A newly locked region changes the source pixels for creator thumbnails.
   // Drop cached crops so the next confirmed giveaway entry captures from this box.
   val cachedThumbnailKeys=settings.getStringSet("thumbnail_cache_keys",emptySet())?.toSet() ?: emptySet()
   val cacheEditor=settings.edit()
   cachedThumbnailKeys.forEach { key ->
    cacheEditor.remove("thumbnail_v4_$key").remove("thumbnail_v3_$key")
   }
   cacheEditor.remove("thumbnail_cache_keys")
    .putInt("stream_target_revision",settings.getInt("stream_target_revision",0)+1)
    .apply()
   GoblinNotice.show(this@OverlayService, "Stream targeting area saved", Toast.LENGTH_LONG)
   closeCarouselTargeting()
  },LinearLayout.LayoutParams(0,dp(48),1f))
  controls.addView(buttonRow,LinearLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT))
  frame.addView(controls,FrameLayout.LayoutParams(-1,WindowManager.LayoutParams.WRAP_CONTENT,Gravity.BOTTOM))

  val params=WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,WindowManager.LayoutParams.MATCH_PARENT,
   if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,
   WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT
  ).apply { gravity=Gravity.TOP or Gravity.START }
  targetingView=frame
  try { wm.addView(frame,params) } catch(e:Exception) {
   targetingView=null
   GoblinNotice.show(this, "Couldn't open stream targeting overlay", Toast.LENGTH_LONG)
  }
 }
 private fun closeCarouselTargeting() {
  targetingView?.let { try{wm.removeView(it)}catch(_:Exception){} }
  targetingView=null
 }
 private inner class CarouselTargetView(context:Context,private var l:Float,private var t:Float,private var r:Float,private var b:Float,private val targetLabel:String="CAROUSEL TARGET"):View(context) {
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0x334CAF50 }
  private val stroke=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xFF39FF65.toInt();style=Paint.Style.STROKE;strokeWidth=dp(3).toFloat() }
  private val handle=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=0xFF39FF65.toInt();style=Paint.Style.FILL }
  private var lastX=0f;private var lastY=0f;private var resizing=false
  override fun onDraw(canvas:Canvas) {
   super.onDraw(canvas)
   val rect=android.graphics.RectF(l*width,t*height,r*width,b*height)
   canvas.drawRect(rect,fill);canvas.drawRect(rect,stroke);canvas.drawCircle(rect.right,rect.bottom,dp(16).toFloat(),handle)
   val label=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.WHITE;textSize=dp(13).toFloat();setShadowLayer(3f,1f,1f,Color.BLACK) }
   canvas.drawText(targetLabel,rect.left+dp(8),rect.top+dp(24),label)
  }
  override fun onTouchEvent(event:android.view.MotionEvent):Boolean {
   when(event.action) {
    android.view.MotionEvent.ACTION_DOWN -> { lastX=event.x;lastY=event.y;resizing=kotlin.math.abs(event.x-r*width)<dp(34)&&kotlin.math.abs(event.y-b*height)<dp(34);return true }
    android.view.MotionEvent.ACTION_MOVE -> {
     val dx=(event.x-lastX)/width.coerceAtLeast(1);val dy=(event.y-lastY)/height.coerceAtLeast(1)
     if(resizing){r=(r+dx).coerceIn(l+0.12f,0.99f);b=(b+dy).coerceIn(t+0.06f,0.94f)}
     else {val bw=r-l;val bh=b-t;l=(l+dx).coerceIn(0f,1f-bw);r=l+bw;t=(t+dy).coerceIn(0f,1f-bh);b=t+bh}
     lastX=event.x;lastY=event.y;invalidate();return true
    }
    android.view.MotionEvent.ACTION_UP -> return true
   }
   return true
  }
  fun normalizedBounds():IntArray=intArrayOf((l*10000).toInt(),(t*10000).toInt(),(r*10000).toInt(),(b*10000).toInt())
  fun screenNormalizedBounds():IntArray {
   val location=IntArray(2)
   getLocationOnScreen(location)
   val metrics=android.util.DisplayMetrics()
   @Suppress("DEPRECATION")
   (getContext().getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
   val sw=metrics.widthPixels.coerceAtLeast(1).toFloat()
   val sh=metrics.heightPixels.coerceAtLeast(1).toFloat()
   val left=location[0]+l*width
   val top=location[1]+t*height
   val right=location[0]+r*width
   val bottom=location[1]+b*height
   return intArrayOf((left/sw*10000f).toInt().coerceIn(0,10000),(top/sh*10000f).toInt().coerceIn(0,10000),(right/sw*10000f).toInt().coerceIn(0,10000),(bottom/sh*10000f).toInt().coerceIn(0,10000))
  }
 }
 private fun showInfoDialog() {
  val content=LinearLayout(this).apply {
   orientation=LinearLayout.VERTICAL
   setPadding(dp(18),dp(12),dp(18),dp(12))
   setBackgroundColor(0xFF202432.toInt())
  }
  fun infoLine(label:String,value:String) {
   content.addView(TextView(this).apply {
    text=label
    textSize=12f
    setTextColor(0xFFBBBBBB.toInt())
    setPadding(0,dp(6),0,0)
   })
   content.addView(TextView(this).apply {
    text=value
    textSize=16f
    setTextColor(Color.WHITE)
   })
  }
  infoLine("App","Goblin v2.0")
  infoLine("Version",BuildConfig.VERSION_NAME)
  infoLine("Build",BuildConfig.GOBLIN_BUILD_NUMBER)
  content.addView(TextView(this).apply {
   text="Taking over the world, one givvy at a time"
   textSize=12f
   setTextColor(0xFFBBBBBB.toInt())
   setPadding(0,dp(14),0,0)
  })
  val dialog=AlertDialog.Builder(this)
   .setTitle("About Goblin v2.0")
   .setView(content)
   .setPositiveButton("Done",null)
   .create()
  dialog.window?.setType(if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE)
  dialog.show()
 }
 private fun showStreamOptions(name:String, anchor:View) {
  // Menu is attached only to the selected stream name. The thumbnail keeps
  // its existing TikTok navigation click behavior.
  val menu=PopupMenu(this,anchor)
  menu.menu.add(Menu.NONE,1,0,if(isFavorite(name)) "Unfavorite" else "Favorite")
  menu.menu.add(Menu.NONE,2,1,"Ignore")
  menu.menu.add(Menu.NONE,3,2,"Remove")
  menu.setOnMenuItemClickListener { item ->
   when(item.itemId) {
    1 -> { setFavoriteStream(name,!isFavorite(name)); true }
    2 -> { showIgnoreConfirmation(name); true }
    3 -> { removeStreamFromHud(name); true }
    else -> false
   }
  }
  menu.show()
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
  // Derive remaining time from a monotonic deadline so the display stays
  // accurate through minimization, UI pauses, and delayed ticker callbacks.
  val now=SystemClock.elapsedRealtime()
  active.forEach { it.millis=(it.deadlineElapsedRealtime-now).coerceAtLeast(0L) }
  // A timer competes when another active timer is within the Main Alert's
  // actual global cooldown window (selected alert threshold plus five seconds).
  val competingThresholdMs=mainAlertCooldownSeconds()*1000L

  // Build connected conflict blocks. A chain of timers is one block when
  // each adjacent pair falls inside the Main Alert cooldown window.
  val unvisited=active.toMutableSet()
  val conflictBlocks=mutableListOf<List<Entry>>()
  while(unvisited.isNotEmpty()) {
   val seed=unvisited.first()
   unvisited.remove(seed)
   val component=mutableListOf<Entry>()
   val queue=ArrayDeque<Entry>()
   queue.add(seed)
   while(queue.isNotEmpty()) {
    val current=queue.removeFirst()
    component.add(current)
    val neighbors=unvisited.filter { other ->
     kotlin.math.abs(current.millis-other.millis)<=competingThresholdMs
    }
    neighbors.forEach { neighbor ->
     unvisited.remove(neighbor)
     queue.add(neighbor)
    }
   }
   if(component.size>=2) conflictBlocks.add(component)
  }

  // Within blocks of three or more, prioritize favorites first, then retain
  // the shortest non-conflicting timers and mark competing entries for removal.
  val redConflictEntries=mutableSetOf<Entry>()
  conflictBlocks.filter { it.size>=3 }.forEach { block ->
   val keptForResolution=mutableListOf<Entry>()
   block.sortedWith(compareByDescending<Entry> { isFavorite(it.name) }
    .thenBy { it.millis }.thenBy { it.name.lowercase() }).forEach { candidate ->
    if(keptForResolution.none { kept ->
      kotlin.math.abs(candidate.millis-kept.millis)<=competingThresholdMs
     }) {
     keptForResolution.add(candidate)
    } else {
     redConflictEntries.add(candidate)
    }
   }
  }
  val suggestedRemovals=if(settings.getBoolean("smart_conflict_resolution_enabled",true))
   redConflictEntries.toMutableSet() else mutableSetOf()

  // Automatic cleanup is deliberately HUD-only. For a pair, keep the
  // favorite when only one is marked; otherwise keep the shortest timer.
  // For larger blocks, apply favorite priority before the existing timer rules.
  if(settings.getBoolean("smart_conflict_removal_enabled",false)) {
   val entriesToRemove=mutableListOf<Entry>()
   conflictBlocks.forEach { block ->
    if(block.size==2) {
     val favorites=block.filter { isFavorite(it.name) }
     if(favorites.size==1) {
      entriesToRemove.add(block.first { !isFavorite(it.name) })
     } else {
      // Keep the existing longer-timer removal and tie behavior when both
      // streams have the same favorite status.
      entriesToRemove.add(block.maxBy { it.millis })
     }
    } else {
     val remaining=block.filterNot { candidate ->
      redConflictEntries.any { it===candidate }
     }
     if(remaining.size>1) {
      val keep=remaining.minWith(compareByDescending<Entry> { isFavorite(it.name) }
       .thenBy { it.millis }.thenBy { it.name.lowercase() })
      remaining.filter { it!==keep }.forEach { entriesToRemove.add(it) }
     }
    }
   }
   if(entriesToRemove.isNotEmpty()) {
    val suppressUntil=SystemClock.elapsedRealtime()+removedStreamCooldownMs
    entriesToRemove.forEach { entry ->
     val key=normalizedName(entry.name)
     if(key.isNotBlank())removedStreamCooldowns[key]=suppressUntil
    }
    active.removeAll { candidate -> entriesToRemove.any { it===candidate } }
    // Rebuild the HUD snapshot and conflict groups after the removals.
    refresh()
    return
   }
  }

  // Keep Fetch's duplicate-detection snapshot synchronized even while the
  // floating panel is minimized and no row views are attached.
  settings.edit().putStringSet("active_hud_names",
   active.map { normalizedName(it.name) }.filter { it.isNotBlank() }.toSet()).apply()
  val rows=panel?.findViewWithTag<LinearLayout>("rows")?:return
  rows.removeAllViews()
  val alertThresholdMs=settings.getInt("alert_threshold_seconds",20).coerceIn(20,60)*1000L
  val competingColor=when(settings.getInt("competing_timer_color",0).coerceIn(0,2)) {
   1 -> 0xFFB388FF.toInt()
   2 -> 0xFF00C853.toInt()
   else -> 0xFFFFFF00.toInt()
  }
  val suggestionColor=when(settings.getInt("smart_conflict_suggestion_color",0).coerceIn(0,2)) {
   1 -> 0xFFFF9800.toInt()
   2 -> 0xFF40C4FF.toInt()
   else -> 0xFFFF5252.toInt()
  }
  // Soonest giveaway first; each channel gets its own fixed row.
  active.sortedBy { it.millis }.forEach { entry ->
   val line=LinearLayout(this).apply {
    orientation=LinearLayout.HORIZONTAL
    gravity=Gravity.CENTER_VERTICAL
    val verticalPadding = if(overlayTextSize <= 10f) 0 else 2
    // Use the full row width: move thumbnail and name 4dp closer to the left edge.
    setPadding(0,dp(verticalPadding),0,dp(verticalPadding))
   }
   // The thumbnail is the only tap target for opening this creator's LIVE.
   // Keep a placeholder hit target when OCR has not produced a thumbnail yet.
   val thumbnailView=ImageView(this).apply {
    entry.thumbnail?.let { setImageDrawable(BitmapDrawable(resources,it)) }
    scaleType=ImageView.ScaleType.CENTER_CROP
    background=GradientDrawable().apply { shape=GradientDrawable.OVAL; setColor(Color.DKGRAY) }
    clipToOutline=true
    contentDescription="Open ${entry.name}'s TikTok LIVE"
    isClickable=true
    isFocusable=true
    setOnClickListener { openStreamInTikTok(entry.name) }
   }
   line.addView(thumbnailView,LinearLayout.LayoutParams(dp(30),dp(30)).apply { rightMargin=dp(6) })
   val nameView=TextView(this).apply {
    text=entry.name
    textSize=overlayTextSize
    setTextColor(Color.WHITE)
    maxLines=1
    ellipsize=android.text.TextUtils.TruncateAt.END
   }
   nameView.contentDescription="Stream options for ${entry.name}"
   nameView.isLongClickable=true
   nameView.setOnClickListener { showStreamOptions(entry.name,nameView) }
   nameView.setOnLongClickListener { showIgnoreConfirmation(entry.name); true }
   line.addView(nameView,LinearLayout.LayoutParams(0,WindowManager.LayoutParams.WRAP_CONTENT,1f))
   line.addView(TextView(this).apply {
    text=if(isFavorite(entry.name)) "★" else ""
    // Keep the favorite indicator at half its previous rendered size.
    textSize=(overlayTextSize-2f).coerceAtLeast(8f)
    setTextColor(0xFFFFD54F.toInt())
    gravity=Gravity.CENTER
    contentDescription=if(isFavorite(entry.name)) "Favorite stream" else null
   },LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT).apply { rightMargin=dp(1) })
   line.addView(TextView(this).apply {
    text=fmt(entry.millis)
    textSize=overlayTextSize+1f
    val hasCompetitor=active.any { other -> other !== entry && kotlin.math.abs(entry.millis-other.millis)<=competingThresholdMs }
    val suggestedForRemoval=suggestedRemovals.any { it===entry }
    val atOrBelowAlertThreshold=settings.getBoolean("colored_threshold_enabled",true) && entry.millis<=alertThresholdMs
    setTextColor(when {
     atOrBelowAlertThreshold -> 0xFF00C853.toInt()
     suggestedForRemoval -> suggestionColor
     hasCompetitor -> competingColor
     else -> Color.WHITE
    })
    val isHighlighted=atOrBelowAlertThreshold || suggestedForRemoval || hasCompetitor
    setTypeface(null,if(isHighlighted)android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    gravity=Gravity.END or Gravity.CENTER_VERTICAL
   },LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT))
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
   GoblinNotice.show(this, "Open Android Settings > Accessibility to enable Givvy Goblin navigation", Toast.LENGTH_LONG)
  }
 }
 private fun openStreamInTikTok(
  name:String,
  monitorAutoOpen:Boolean=false,
  monitorDeadlineElapsedRealtime:Long=0L
 ) {
  val channel=name.trim().removePrefix("@").trim()
  if(channel.isBlank()) {
   GoblinNotice.show(this, "No channel name is available yet", Toast.LENGTH_SHORT)
   return
  }
  if(!isTikTokNavigationEnabled()) {
   GoblinNotice.show(this, "Enable Givvy Goblin under Android Accessibility to use channel navigation", Toast.LENGTH_LONG)
   openAccessibilitySettings()
   return
  }
  if(!TikTokNavigationService.isConnected) {
   GoblinNotice.show(this, "Goblin navigation isn't connected. Turn its Accessibility service off and back on, then try again.", Toast.LENGTH_LONG)
   return
  }
  GoblinNotice.show(this, "Goblin received the thumbnail tap. Switching to $channel…", Toast.LENGTH_LONG)
  val request=Intent(TikTokNavigationService.ACTION_NAVIGATE)
   .setPackage(packageName)
   .putExtra(TikTokNavigationService.EXTRA_NAME,channel)
   .putExtra(TikTokNavigationService.EXTRA_MONITOR_AUTO_OPEN,monitorAutoOpen)
  if(monitorAutoOpen) request.putExtra(
   TikTokNavigationService.EXTRA_MONITOR_DEADLINE_ELAPSED_REALTIME,
   monitorDeadlineElapsedRealtime
  )
  sendBroadcast(request)
 }
 private fun fmt(ms:Long):String{val s=ms.coerceAtLeast(0)/1000;return "%02d:%02d".format(s/60,s%60)}
 private fun startTicker(){ticker=object:CountDownTimer(Long.MAX_VALUE,1000){
  override fun onTick(m:Long){
   // This ticker owns the visible overlay countdown. Alert checks run here,
   // so they continue even when the panel is collapsed/minimized.
   val now=SystemClock.elapsedRealtime()
   active.forEach { entry ->
    val previousMillis=entry.millis
    val nextMillis=(entry.deadlineElapsedRealtime-now).coerceAtLeast(0L)
    entry.millis=nextMillis
    maybeFireAlert(entry,previousMillis,nextMillis,false)
    maybeFireMonitorThresholdFallback(entry,previousMillis,nextMillis,false)
    maybeFireCriticalAlert(entry,previousMillis,nextMillis,false)
   }
   // Remove completed channels immediately; no expired rows are retained.
   // Notify navigation only for timer-driven expiry, never manual HUD removal.
   val expiredEntries=active.filter { it.millis<=0L }
   active.removeAll { it.millis<=0L }
   expiredEntries.forEach { entry ->
    val name=entry.name.trim()
    if(name.isNotBlank()) sendBroadcast(Intent(TikTokNavigationService.ACTION_HUD_TIMER_EXPIRED)
     .setPackage(packageName)
     .putExtra(TikTokNavigationService.EXTRA_HUD_EXPIRED_STREAM_NAME,name))
   }
   refresh()
   refreshStatisticsViews()
  }
  override fun onFinish(){}
 }.start()}
 override fun onDestroy(){ticker?.cancel();settingsDialog?.dismiss();settingsDialog=null;try{notificationListWindow?.let{wm.removeView(it)}}catch(_:Exception){};notificationListWindow=null;try{unregisterReceiver(timerReceiver)}catch(_:Exception){};try{unregisterReceiver(statsReceiver)}catch(_:Exception){};try{unregisterReceiver(fetchStateReceiver)}catch(_:Exception){};try{unregisterReceiver(fetchAutoSelectReceiver)}catch(_:Exception){};try{unregisterReceiver(monitorPressFetchReceiver)}catch(_:Exception){};fetchButtonView=null;collapse();bubble?.let{try{wm.removeView(it)}catch(_:Exception){}};bubble=null;super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}