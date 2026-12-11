package com.cgparanoia.giveawaytracker

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.UUID

/**
 * Private Monitor giveaway-target storage for this app installation.
 * The random ID is held in noBackupFilesDir, so Android Auto Backup and
 * device-transfer restore cannot make another installation reuse this target.
 */
internal object DeviceTargetingStore {
    private const val INSTALL_ID_FILE = "givvy_targeting_install_id"
    private val lock = Any()

    fun preferences(context: Context): SharedPreferences {
        val appContext = context.applicationContext
        val installId = synchronized(lock) {
            val marker = File(appContext.noBackupFilesDir, INSTALL_ID_FILE)
            val existing = if (marker.isFile) marker.readText().trim() else ""
            if (existing.isNotBlank()) existing else {
                val created = UUID.randomUUID().toString()
                marker.parentFile?.mkdirs()
                marker.writeText(created)
                created
            }
        }
        return appContext.getSharedPreferences("monitor_giveaway_target_$installId", Context.MODE_PRIVATE)
    }
}
