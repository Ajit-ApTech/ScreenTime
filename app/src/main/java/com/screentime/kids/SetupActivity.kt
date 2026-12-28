package com.screentime.kids

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.snackbar.Snackbar
import com.screentime.kids.databinding.ActivitySetupBinding
import com.screentime.kids.helpers.FirebaseHelper
import com.screentime.kids.services.AppNotificationListener

class SetupActivity : AppCompatActivity() {

    private var _binding: ActivitySetupBinding? = null
    private val binding get() = _binding!!

    private val firebaseHelper by lazy { FirebaseHelper(this) }

    private val permissionCallLog = Manifest.permission.READ_CALL_LOG
    private val permissionContacts = Manifest.permission.READ_CONTACTS
    private val permissionSms = Manifest.permission.READ_SMS

    private var isAppUsageGranted = false
    private var isCallLogGranted = false
    private var isContactsGranted = false
    private var isSmsGranted = false
    private var isNotificationGranted = false
    private var isPostNotifGranted = false
    private var isBatteryIgnored = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        _binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupListeners()
        refreshAllStates()
    }

    private fun setupListeners() {
        binding.btnAppUsage.setOnClickListener {
            showRestrictedSettingsHintIfNeeded {
                safeStartActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            }
        }

        binding.btnCallLog.setOnClickListener {
            requestPermission(permissionCallLog, REQUEST_CALL_LOG)
        }

        binding.btnContacts.setOnClickListener {
            requestPermission(permissionContacts, REQUEST_CONTACTS)
        }

        binding.btnSms.setOnClickListener {
            requestPermission(permissionSms, REQUEST_SMS)
        }

        binding.btnPostNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermission(Manifest.permission.POST_NOTIFICATIONS, REQUEST_POST_NOTIF)
            } else {
                Toast.makeText(this, "Notifications already allowed on this Android version", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnBatteryOptimization.setOnClickListener {
            openBatteryOptimizationSettings()
        }

        binding.btnNotificationAccess.setOnClickListener {
            showRestrictedSettingsHintIfNeeded {
                safeStartActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }

        binding.btnUnlockRestricted.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Samsung / Android 13+ Unlock")
                .setMessage(
                    "If 'Usage Access' or 'Notification Access' is greyed out (Restricted setting):\n\n" +
                        "1. Tap 'Open App Info' below.\n" +
                        "2. Tap the 3 vertical dots (⋮) in the top-right corner.\n" +
                        "3. Tap 'Allow restricted settings' and verify PIN/fingerprint.\n" +
                        "4. Return here and enable the toggle."
                )
                .setPositiveButton("Open App Info") { _, _ ->
                    openAppInfoSettings()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.etName.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(s: android.text.Editable?) {}
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                checkAllConditions()
            }
        })

        binding.btnGetStarted.setOnClickListener {
            startHomeActivity()
        }
    }

    private fun showRestrictedSettingsHintIfNeeded(openSettings: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            AlertDialog.Builder(this)
                .setTitle("Permission Tip (Android 13+)")
                .setMessage(
                    "If the toggle is greyed out or says 'Restricted setting', tap 'Unlock in App Info' → " +
                        "3 dots (⋮) → 'Allow restricted settings', then come back."
                )
                .setPositiveButton("Continue to Settings") { _, _ -> openSettings() }
                .setNeutralButton("Unlock in App Info") { _, _ -> openAppInfoSettings() }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
            openSettings()
        }
    }

    private fun openAppInfoSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        safeStartActivity(intent)
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryOptimizationSettings() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            safeStartActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun safeStartActivity(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open settings screen on this device", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestPermission(permission: String, requestCode: Int) {
        if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
            if (ActivityCompat.shouldShowRequestPermissionRationale(this, permission)) {
                Snackbar.make(binding.root, "Please grant this permission", Snackbar.LENGTH_SHORT).show()
            }
            ActivityCompat.requestPermissions(this, arrayOf(permission), requestCode)
        } else {
            refreshAllStates()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshAllStates()
    }

    override fun onResume() {
        super.onResume()
        refreshAllStates()
    }

    private fun refreshAllStates() {
        isCallLogGranted = ContextCompat.checkSelfPermission(this, permissionCallLog) == PackageManager.PERMISSION_GRANTED
        isContactsGranted = ContextCompat.checkSelfPermission(this, permissionContacts) == PackageManager.PERMISSION_GRANTED
        isSmsGranted = ContextCompat.checkSelfPermission(this, permissionSms) == PackageManager.PERMISSION_GRANTED

        isPostNotifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true

        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        }
        isAppUsageGranted = mode == AppOpsManager.MODE_ALLOWED

        val cn = ComponentName(this, AppNotificationListener::class.java)
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        isNotificationGranted = flat != null && flat.contains(cn.flattenToString())

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isBatteryIgnored = pm.isIgnoringBatteryOptimizations(packageName)

        binding.btnAppUsage.text = if (isAppUsageGranted) "Allow App Usage Access ✅" else getString(R.string.permission_app_usage)
        binding.btnCallLog.text = if (isCallLogGranted) "Allow Call Log Access ✅" else getString(R.string.permission_call_log)
        binding.btnContacts.text = if (isContactsGranted) "Allow Contacts Access ✅" else getString(R.string.permission_contacts)
        binding.btnSms.text = if (isSmsGranted) "Allow SMS Access ✅" else getString(R.string.permission_sms)
        binding.btnPostNotifications.text = if (isPostNotifGranted) "App Notifications Allowed ✅" else "Allow App Notifications"
        binding.btnBatteryOptimization.text = if (isBatteryIgnored) "Battery Unrestricted ✅" else "Set Battery to Unrestricted"
        binding.btnNotificationAccess.text = if (isNotificationGranted) "Notification Access Granted ✅" else "Allow Notification Access"

        checkAllConditions()
    }

    private fun checkAllConditions() {
        val nameEntered = binding.etName.text?.isNotBlank() == true
        val allPermissions =
            isAppUsageGranted &&
            isCallLogGranted &&
            isContactsGranted &&
            isSmsGranted &&
            isPostNotifGranted &&
            isBatteryIgnored &&
            isNotificationGranted
        binding.btnGetStarted.isEnabled = nameEntered && allPermissions
    }

    private fun startHomeActivity() {
        val name = binding.etName.text?.toString()?.trim() ?: ""
        firebaseHelper.saveChildName(name)
        firebaseHelper.markSetupDone()

        val intent = Intent(this, LinkFamilyActivity::class.java)
        startActivity(intent)
        finish()
    }

    companion object {
        private const val REQUEST_CALL_LOG = 1002
        private const val REQUEST_CONTACTS = 1003
        private const val REQUEST_SMS = 1004
        private const val REQUEST_POST_NOTIF = 1005
    }
}
