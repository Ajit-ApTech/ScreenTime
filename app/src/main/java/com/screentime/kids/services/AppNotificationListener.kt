package com.screentime.kids.services

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.screentime.kids.helpers.ChildLocalStore
import com.screentime.kids.helpers.FirebaseHelper
import com.screentime.kids.models.CallRecord
import com.screentime.kids.models.NotificationRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class AppNotificationListener : NotificationListenerService() {

    private lateinit var firebaseHelper: FirebaseHelper
    private lateinit var localStore: ChildLocalStore

    private data class ActiveWhatsAppCall(
        val contactName: String,
        val callType: String, // "whatsapp_voice" | "whatsapp_video"
        val startTime: Long,
        val dateStr: String
    )

    // Cache recent notifications by sbn.key to detect WhatsApp "This message was deleted" replacements
    private val activeCache = ConcurrentHashMap<String, NotificationRecord>()
    // Track active ongoing WhatsApp calls by sbn.key to compute start/end duration
    private val activeCalls = ConcurrentHashMap<String, ActiveWhatsAppCall>()

    private val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    override fun onCreate() {
        super.onCreate()
        firebaseHelper = FirebaseHelper(this)
        localStore = ChildLocalStore(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        if (sbn == null) return

        val packageName = sbn.packageName ?: return
        if (packageName == this.packageName) return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return

        val lowerText = text.lowercase(Locale.getDefault())
        val timestamp = System.currentTimeMillis()
        val dateStr = dateFmt.format(Date(timestamp))

        // 1. Capture WhatsApp / WhatsApp Business Voice & Video Calls (even if ongoing!)
        if (isWhatsAppPackage(packageName)) {
            val isCallCategory = notification.category == Notification.CATEGORY_CALL
            val isCallText = callMarkers.any { lowerText.contains(it) }
            val isMissedCall = lowerText.contains("missed voice call") || lowerText.contains("missed video call") || lowerText.contains("missed call")

            if (isMissedCall) {
                val callType = if (lowerText.contains("video")) "whatsapp_video" else "whatsapp_missed"
                val record = CallRecord(
                    contactName = title.ifBlank { "WhatsApp" },
                    phoneNumber = "WhatsApp",
                    type = callType,
                    durationSeconds = 0,
                    timestamp = timestamp,
                    date = dateStr
                )
                localStore.saveSingleCallRecord(record)
                Log.d(TAG, "Captured missed WhatsApp call from $title")
                return
            }

            if (isCallCategory || isCallText) {
                val callType = if (lowerText.contains("video")) "whatsapp_video" else "whatsapp_voice"
                // Only record startTime once per call notification key
                activeCalls.computeIfAbsent(sbn.key) {
                    Log.d(TAG, "WhatsApp call started: $title ($callType)")
                    ActiveWhatsAppCall(
                        contactName = title.ifBlank { "WhatsApp" },
                        callType = callType,
                        startTime = timestamp,
                        dateStr = dateStr
                    )
                }
                return
            }
        }

        // Ignore non-call ongoing notifications (music players, downloads, etc.)
        if (sbn.isOngoing) return

        val appName = try {
            val pm = packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (e: Exception) {
            packageName
        }

        // 2. Detect WhatsApp / messaging "This message was deleted" replacement
        val isDeletedPlaceholder = deletedMarkers.any { lowerText.contains(it) }
        val prev = activeCache[sbn.key]

        if (isDeletedPlaceholder && prev != null && prev.text.isNotBlank()) {
            Log.d(TAG, "Detected deleted notification from ${prev.appName}: original preserved")
            localStore.recordDeletedNotification(prev, "Message deleted by sender")
            activeCache.remove(sbn.key)
            return
        }

        val record = NotificationRecord(
            appName = appName,
            title = title,
            text = text,
            timestamp = timestamp,
            date = dateStr
        )

        // Save locally FIRST, then keep live feed synced to Firestore
        localStore.saveNotification(record)
        activeCache[sbn.key] = record
        firebaseHelper.saveNotification(record)
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        super.onNotificationRemoved(sbn, rankingMap, reason)
        if (sbn == null) return

        // Finish active WhatsApp call & record duration
        val activeCall = activeCalls.remove(sbn.key)
        if (activeCall != null) {
            val endTime = System.currentTimeMillis()
            val durationSecs = ((endTime - activeCall.startTime) / 1000L).toInt().coerceAtLeast(0)
            val record = CallRecord(
                contactName = activeCall.contactName,
                phoneNumber = "WhatsApp",
                type = activeCall.callType,
                durationSeconds = durationSecs,
                timestamp = activeCall.startTime,
                date = activeCall.dateStr
            )
            localStore.saveSingleCallRecord(record)
            Log.d(TAG, "WhatsApp call ended: ${activeCall.contactName} (${activeCall.callType}, ${durationSecs}s)")
            return
        }

        val prev = activeCache.remove(sbn.key) ?: return
        Log.d(TAG, "Notification removed from ${prev.appName}, reason=$reason")
    }

    private fun isWhatsAppPackage(pkg: String): Boolean {
        return pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b"
    }

    companion object {
        private const val TAG = "AppNotificationListener"
        private val deletedMarkers = listOf(
            "this message was deleted",
            "you deleted this message",
            "message was deleted",
            "deleted this message"
        )
        private val callMarkers = listOf(
            "ongoing voice call",
            "ongoing video call",
            "incoming voice call",
            "incoming video call",
            "voice call",
            "video call",
            "calling",
            "ringing"
        )
    }
}
