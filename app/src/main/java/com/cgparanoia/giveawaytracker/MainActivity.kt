package com.cgparanoia.giveawaytracker

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.*

class MainActivity : Activity() {
 override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState)
  val root=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(24,24,24,24) }
  root.addView(TextView(this).apply { text="Giveaway Tracker"; textSize=26f })
  root.addView(TextView(this).apply { text="Floating countdown overlay for giveaways you enter manually." })
  root.addView(Button(this).apply { text="Allow display over other apps"; setOnClickListener { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } })
  root.addView(Button(this).apply { text="Start floating overlay"; setOnClickListener { if(Settings.canDrawOverlays(this@MainActivity)) startForegroundService(Intent(this@MainActivity,OverlayService::class.java)) else Toast.makeText(this@MainActivity,"Allow overlay permission first",Toast.LENGTH_LONG).show() } })
  setContentView(root)
 }
}
