package com.screentime.remote

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.screentime.remote.databinding.ActivityMainBinding
import com.screentime.remote.service.HostSessionState
import com.screentime.remote.service.RemoteControlAccessibilityService
import com.screentime.remote.service.ScreenShareService
import kotlinx.coroutines.launch
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences("remote_prefs", Context.MODE_PRIVATE) }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        launchScreenCapturePrompt()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val code = getOrCreatePermanentCode()
            val intent = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenShareService.EXTRA_DATA, result.data)
                putExtra(ScreenShareService.EXTRA_SESSION_CODE, code)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            Toast.makeText(this, "Screen capture permission is required to share", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Pre-fill last connected child code for 1-tap reconnect
        val lastViewerCode = prefs.getString(KEY_LAST_VIEWER_CODE, "") ?: ""
        if (lastViewerCode.length == 6) {
            binding.etRemoteCode.setText(lastViewerCode)
        }

        // Show permanent code immediately
        binding.tvSessionCode.text = formatCode(getOrCreatePermanentCode())

        setupListeners()
        observeHostState()
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
    }

    private fun setupListeners() {
        binding.cardAccessibility.setOnClickListener {
            if (!RemoteControlAccessibilityService.isEnabled()) {
                showAccessibilityGuide()
            } else {
                Toast.makeText(this, "Remote Touch Control is already active!", Toast.LENGTH_SHORT).show()
            }
        }

        binding.tvSessionCode.setOnClickListener {
            val code = getOrCreatePermanentCode()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Remote Code", code))
            Toast.makeText(this, "Permanent code $code copied!", Toast.LENGTH_SHORT).show()
        }

        binding.btnShareScreen.setOnClickListener {
            if (ScreenShareService.sessionState.value !is HostSessionState.Idle) {
                val stopIntent = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                startShareFlow()
            }
        }

        binding.btnConnect.setOnClickListener {
            val code = binding.etRemoteCode.text?.toString()?.trim() ?: ""
            if (code.length != 6) {
                Toast.makeText(this, "Please enter a valid 6-digit code", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString(KEY_LAST_VIEWER_CODE, code).apply()
            val intent = Intent(this, ViewerActivity::class.java).apply {
                putExtra(ViewerActivity.EXTRA_SESSION_CODE, code)
            }
            startActivity(intent)
        }
    }

    private fun startShareFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchScreenCapturePrompt()
        }
    }

    private fun launchScreenCapturePrompt() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun observeHostState() {
        lifecycleScope.launch {
            ScreenShareService.sessionState.collect { state ->
                when (state) {
                    is HostSessionState.Idle -> {
                        binding.layoutActiveSession.visibility = View.VISIBLE
                        binding.tvSessionCode.text = formatCode(getOrCreatePermanentCode())
                        binding.tvHostStatus.text = "Your Permanent Device ID (Tap to copy)"
                        binding.tvHostStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.text_secondary)
                        )
                        binding.btnShareScreen.text = "Start Screen Share"
                        binding.btnShareScreen.backgroundTintList =
                            ContextCompat.getColorStateList(this@MainActivity, R.color.accent_blue)
                    }
                    is HostSessionState.Waiting -> {
                        binding.layoutActiveSession.visibility = View.VISIBLE
                        binding.tvSessionCode.text = formatCode(state.code)
                        binding.tvHostStatus.text = "Standby • Ready for parent to connect anytime"
                        binding.tvHostStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.status_orange)
                        )
                        binding.btnShareScreen.text = "Stop Sharing"
                        binding.btnShareScreen.backgroundTintList =
                            ContextCompat.getColorStateList(this@MainActivity, R.color.status_red)
                    }
                    is HostSessionState.Connected -> {
                        binding.layoutActiveSession.visibility = View.VISIBLE
                        binding.tvSessionCode.text = formatCode(state.code)
                        binding.tvHostStatus.text = "🟢 Connected • Parent is viewing"
                        binding.tvHostStatus.setTextColor(
                            ContextCompat.getColor(this@MainActivity, R.color.status_green)
                        )
                        binding.btnShareScreen.text = "Stop Sharing"
                        binding.btnShareScreen.backgroundTintList =
                            ContextCompat.getColorStateList(this@MainActivity, R.color.status_red)
                    }
                    is HostSessionState.Error -> {
                        binding.btnShareScreen.text = "Start Screen Share"
                        Toast.makeText(this@MainActivity, state.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun updateAccessibilityStatus() {
        val enabled = RemoteControlAccessibilityService.isEnabled()
        if (enabled) {
            binding.tvAccessibilityBadge.text = "Enabled ✅"
            binding.tvAccessibilityBadge.setTextColor(ContextCompat.getColor(this, R.color.status_green))
        } else {
            binding.tvAccessibilityBadge.text = "Enable"
            binding.tvAccessibilityBadge.setTextColor(ContextCompat.getColor(this, R.color.status_orange))
        }
    }

    private fun showAccessibilityGuide() {
        AlertDialog.Builder(this)
            .setTitle("Enable Remote Touch Control")
            .setMessage(
                "To let the parent tap and swipe on this phone:\n\n" +
                    "1. Tap 'Open Settings' below.\n" +
                    "2. Find 'Downloaded apps' → 'Remote Support Touch Control' and turn it ON.\n\n" +
                    "Note (Android 13/14): If the toggle is greyed out as a 'Restricted setting', " +
                    "open Phone Settings → Apps → Remote Support → tap 3 dots (⋮) → 'Allow restricted settings', then come back."
            )
            .setPositiveButton("Open Settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getOrCreatePermanentCode(): String {
        val saved = prefs.getString(KEY_PERMANENT_CODE, null)
        if (!saved.isNullOrBlank() && saved.length == 6) return saved
        val generated = Random.nextInt(100000, 999999).toString()
        prefs.edit().putString(KEY_PERMANENT_CODE, generated).apply()
        return generated
    }

    private fun formatCode(code: String): String =
        if (code.length == 6) "${code.substring(0, 3)} ${code.substring(3)}" else code

    companion object {
        private const val KEY_PERMANENT_CODE = "permanent_host_code"
        private const val KEY_LAST_VIEWER_CODE = "last_viewer_code"
    }
}
