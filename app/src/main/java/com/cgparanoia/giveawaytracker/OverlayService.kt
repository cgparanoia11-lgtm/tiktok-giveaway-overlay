package com.cgparanoia.giveawaytracker

import android.app.*
import android.content.Intent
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
 private var expanded=false
 private val active=mutableListOf<Entry>()
 private val expired=mutableListOf<Entry>()
 private var ticker:CountDownTimer?=null
 data class Entry(val name:String,var millis:Long,var expiredAt:Long=0L)
 override fun onCreate(){ super.onCreate(); wm=getSystemService(WINDOW_SERVICE) as WindowManager
  if(Build.VERSION.SDK_INT>=26){ val nm=getSystemService(NOTIFICATION_SERVICE) as NotificationManager; nm.createNotificationChannel(NotificationChannel("giveaway","Giveaway overlay",NotificationManager.IMPORTANCE_LOW)); startForeground(1,Notification.Builder(this,"giveaway").setContentTitle("Giveaway Tracker running").setSmallIcon(android.R.drawable.ic_menu_recent_history).build()) }
  val b=TextView(this).apply { text="🎁"; textSize=24f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setBackgroundColor(0xFF4055AA.toInt()); setPadding(18,12,18,12) }
  bubble=b; wm.addView(b,lp(ViewGroup.LayoutParams.WRAP_CONTENT,ViewGroup.LayoutParams.WRAP_CONTENT)); b.setOnClickListener { if(expanded)collapse() else expand() }; startTicker()
 }
 private fun lp(w:Int,h:Int)=WindowManager.LayoutParams(w,h,if(Build.VERSION.SDK_INT>=26)WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE,WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.END; x=18; y=180 }
 private fun expand(){ if(expanded)return; expanded=true
  val box=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(12,12,12,12); setBackgroundColor(0xFF202432.toInt()) }
  box.addView(TextView(this).apply { text="GIVEAWAY TIMERS"; textSize=16f; setTextColor(Color.WHITE) })
  val channel=EditText(this).apply { hint="Streamer / channel"; setSingleLine() }; val secs=EditText(this).apply { hint="Seconds remaining"; inputType=2; setSingleLine() }
  box.addView(channel); box.addView(secs)
  box.addView(Button(this).apply { text="Add giveaway"; setOnClickListener { val n=channel.text.toString().trim(); val s=secs.text.toString().toLongOrNull(); if(n.isNotEmpty()&&s!=null&&s>0){active.add(Entry(n,s*1000));channel.text.clear();secs.text.clear();refresh()}else Toast.makeText(this@OverlayService,"Enter channel and seconds",Toast.LENGTH_SHORT).show() } })
  box.addView(LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; tag="rows" })
  box.addView(Button(this).apply { text="Close tracker"; setOnClickListener { stopSelf() } })
  panel=box; wm.addView(box,lp(290,ViewGroup.LayoutParams.WRAP_CONTENT)); refresh()
 }
 private fun collapse(){ panel?.let{try{wm.removeView(it)}catch(_:Exception){}};panel=null;expanded=false }
 private fun refresh(){ val rows=panel?.findViewWithTag<LinearLayout>("rows")?:return; rows.removeAllViews()
  active.forEach { entry -> rows.addView(TextView(this).apply { text=entry.name+"  •  "+fmt(entry.millis); textSize=15f; setTextColor(Color.WHITE); setPadding(3,7,3,7) }) }
  if(expired.isNotEmpty()){rows.addView(TextView(this).apply{text="EXPIRED (30 sec)";setTextColor(0xFFFFCC66.toInt())});expired.forEach{entry->rows.addView(TextView(this).apply{text=entry.name+"  •  00:00";setTextColor(Color.LTGRAY)})}}
 }
 private fun fmt(ms:Long):String{val s=ms.coerceAtLeast(0)/1000;return "%02d:%02d".format(s/60,s%60)}
 private fun startTicker(){ticker=object:CountDownTimer(Long.MAX_VALUE,1000){override fun onTick(m:Long){active.forEach{it.millis-=1000};val done=active.filter{it.millis<=0};active.removeAll(done.toSet());val now=System.currentTimeMillis();done.forEach{it.millis=0;it.expiredAt=now;expired.add(it)};expired.removeAll{now-it.expiredAt>=30000};refresh()};override fun onFinish(){}}.start()}
 override fun onDestroy(){ticker?.cancel();collapse();bubble?.let{try{wm.removeView(it)}catch(_:Exception){}};bubble=null;super.onDestroy()}
 override fun onBind(intent:Intent?):IBinder?=null
}
