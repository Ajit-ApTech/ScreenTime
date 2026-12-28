package com.screentime.kids

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences("screentime_prefs", Context.MODE_PRIVATE)
        val isSetupDone = prefs.getBoolean("is_setup_done", false)

        if (isSetupDone && intent.action != null) {
            when (intent.action) {
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_LOCKED_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_USER_PRESENT -> {
                    val serviceIntent = Intent(context, MonitorForegroundService::class.java)
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            context.startForegroundService(serviceIntent)
                        } else {
                            context.startService(serviceIntent)
                        }
                    } catch (e: Exception) {
                        // Prevents ForegroundServiceStartNotAllowedException crashes on Samsung Android 12–15
                        Log.w("BootReceiver", "Could not start service from ${intent.action}: ${e.message}")
                    }
                }
            }
        }
    }
}
