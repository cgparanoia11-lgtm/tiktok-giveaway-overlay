package com.cgparanoia.giveawaytracker

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/** Persistent history plus the existing movable debug popup. */
object GoblinNotice {
 data class HistoryEntry(val timestamp:Long,val message:String)
 private const val HISTORY_KEY="debug_notification_history"
 private const val HISTORY_LIMIT=20
 private val handler=Handler(Looper.getMainLooper())
 private var currentView:TextView?=null
 private var currentManager:WindowManager?=null
 private var dismissRunnable:Runnable?=null

 private fun record(context:Context,message:String){
  try{
   val prefs=context.getSharedPreferences("overlay_settings",Context.MODE_PRIVATE)
   val existing=JSONArray(prefs.getString(HISTORY_KEY,"[]")?:"[]")
   val updated=JSONArray()
   val first=(existing.length()-(HISTORY_LIMIT-1)).coerceAtLeast(0)
   for(i in first until existing.length())updated.put(existing.getJSONObject(i))
   updated.put(JSONObject().put("timestamp",System.currentTimeMillis()).put("message",message))
   prefs.edit().putString(HISTORY_KEY,updated.toString()).apply()
  }catch(_:Exception){}
 }

 /** Returns newest first. */
 fun getHistory(context:Context):List<HistoryEntry>{
  val result=mutableListOf<HistoryEntry>()
  try{
   val raw=context.getSharedPreferences("overlay_settings",Context.MODE_PRIVATE).getString(HISTORY_KEY,"[]")?:"[]"
   val array=JSONArray(raw)
   for(i in 0 until array.length()){
    val item=array.optJSONObject(i)?:continue
    val message=item.optString("message","")
    if(message.isNotBlank())result.add(HistoryEntry(item.optLong("timestamp"),message))
   }
  }catch(_:Exception){}
  return result.asReversed()
 }

 fun show(context:Context,message:CharSequence,duration:Int=Toast.LENGTH_LONG){
  handler.post{
   val appContext=context.applicationContext
   record(appContext,message.toString())
   if(!appContext.getSharedPreferences("overlay_settings",Context.MODE_PRIVATE).getBoolean("debug_notifications_enabled",true)){
    dismissCurrent();return@post
   }
   if(!Settings.canDrawOverlays(appContext)){
    Toast.makeText(appContext,message,duration).apply{setGravity(Gravity.CENTER,0,0)}.show();return@post
   }
   dismissCurrent()
   val density=appContext.resources.displayMetrics.density
   fun dp(v:Int)=(v*density+0.5f).toInt()
   val notice=TextView(appContext).apply{
    text=message;setTextColor(0xFFFFFFFF.toInt());textSize=16f;gravity=Gravity.CENTER;maxWidth=dp(330)
    setPadding(dp(22),dp(15),dp(22),dp(15))
    background=GradientDrawable().apply{setColor(0xE6202532.toInt());cornerRadius=dp(14).toFloat();setStroke(dp(1),0xFF49D66D.toInt())}
    elevation=dp(8).toFloat();scaleX=0.75f;scaleY=0.75f
    importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
   }
   val manager=appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
   val type=if(android.os.Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else{
    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
   }
   val params=WindowManager.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT,WindowManager.LayoutParams.WRAP_CONTENT,type,
    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
    PixelFormat.TRANSLUCENT).apply{gravity=Gravity.CENTER;x=0;y=0}
   var downX=0f;var downY=0f;var startX=0;var startY=0
   notice.setOnTouchListener{view,event->when(event.actionMasked){
    MotionEvent.ACTION_DOWN->{
     downX=event.rawX;downY=event.rawY
     startX=((appContext.resources.displayMetrics.widthPixels-view.width)/2).coerceAtLeast(0)
     startY=((appContext.resources.displayMetrics.heightPixels-view.height)/2).coerceAtLeast(0)
     params.gravity=Gravity.TOP or Gravity.START;params.x=startX;params.y=startY
     try{manager.updateViewLayout(notice,params)}catch(_:Exception){}
     true
    }
    MotionEvent.ACTION_MOVE->{
     val maxX=(appContext.resources.displayMetrics.widthPixels-view.width).coerceAtLeast(0)
     val maxY=(appContext.resources.displayMetrics.heightPixels-view.height).coerceAtLeast(0)
     params.x=(startX+(event.rawX-downX).toInt()).coerceIn(0,maxX)
     params.y=(startY+(event.rawY-downY).toInt()).coerceIn(0,maxY)
     try{manager.updateViewLayout(notice,params)}catch(_:Exception){};true
    }
    MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL->true
    else->true
   }}
   try{
    manager.addView(notice,params);currentView=notice;currentManager=manager
    val delay=if(duration==Toast.LENGTH_SHORT)2600L else 3500L
    val dismiss=Runnable{dismissCurrent()};dismissRunnable=dismiss;handler.postDelayed(dismiss,delay)
   }catch(_:Exception){Toast.makeText(appContext,message,duration).apply{setGravity(Gravity.CENTER,0,0)}.show()}
  }
 }

 fun setEnabled(enabled:Boolean){if(!enabled)handler.post{dismissCurrent()}}
 private fun dismissCurrent(){
  dismissRunnable?.let{handler.removeCallbacks(it)};dismissRunnable=null
  val view=currentView;val manager=currentManager
  if(view!=null&&manager!=null)try{manager.removeView(view)}catch(_:Exception){}
  currentView=null;currentManager=null
 }
}
