package com.screentime.kids

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.screentime.kids.helpers.AppUsageHelper
import com.screentime.kids.helpers.FirebaseHelper
import com.screentime.kids.services.AppNotificationListener

class SplashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val firebaseHelper = FirebaseHelper(this)
        val appUsageHelper = AppUsageHelper(this)
        val handler = Handler(Looper.getMainLooper())

        handler.postDelayed({
            val hasPostNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true

            val cn = ComponentName(this, AppNotificationListener::class.java)
            val enabledListeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            val hasNotifAccess = enabledListeners != null && enabledListeners.contains(cn.flattenToString())

            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val hasBatteryIgnored = pm.isIgnoringBatteryOptimizations(packageName)

            val hasAllPermissions =
                appUsageHelper.hasUsageStatsPermission() &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED &&
                hasPostNotif &&
                hasNotifAccess &&
                hasBatteryIgnored

            val intent = if (!firebaseHelper.isSetupDone() || !hasAllPermissions) {
                Intent(this, SetupActivity::class.java)
            } else if (firebaseHelper.getFamilyId().isNullOrEmpty()) {
                Intent(this, LinkFamilyActivity::class.java)
            } else {
                Intent(this, HomeActivity::class.java)
            }
            startActivity(intent)
            finish()
        }, 1200)
    }
}
