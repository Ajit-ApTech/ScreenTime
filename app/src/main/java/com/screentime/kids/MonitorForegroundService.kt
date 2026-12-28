package com.screentime.kids

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.CallLog
import android.provider.Telephony
import android.util.Log
import androidx.core.app.NotificationCompat
import com.google.firebase.firestore.ListenerRegistration
import com.screentime.kids.helpers.AppUsageHelper
import com.screentime.kids.helpers.CallLogHelper
import com.screentime.kids.helpers.ChildLocalStore
import com.screentime.kids.helpers.FirebaseHelper
import com.screentime.kids.helpers.MessageHelper
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MonitorForegroundService : android.app.Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val syncIntervalMs = 30_000L
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    private lateinit var notificationManager: NotificationManager
    private lateinit var localStore: ChildLocalStore
    private lateinit var firebaseHelper: FirebaseHelper
    private var historyRequestListener: ListenerRegistration? = null
    private var callLogObserver: ContentObserver? = null
    private var smsObserver: ContentObserver? = null

    private val syncRunnable = object : Runnable {
        override fun run() {
            syncData()
            handler.postDelayed(this, syncIntervalMs)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        localStore = ChildLocalStore(this)
        firebaseHelper = FirebaseHelper(this)

        createNotificationChannel()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.e("MonitorService", "startForeground failed: ${e.message}")
            stopSelf()
            return
        }

        // Backfill last 7 days locally on a background thread so multi-day history is preserved
        Thread {
            backfillRecentDays()
            localStore.pruneOldDays(30)
        }.start()

        registerContentObservers()
        attachHistoryRequestListener()
        handler.post(syncRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (historyRequestListener == null) {
            attachHistoryRequestListener()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(syncRunnable)
        historyRequestListener?.remove()
        historyRequestListener = null
        callLogObserver?.let { contentResolver.unregisterContentObserver(it) }
        smsObserver?.let { contentResolver.unregisterContentObserver(it) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun attachHistoryRequestListener() {
        historyRequestListener?.remove()
        historyRequestListener = firebaseHelper.listenForHistoryRequests { requestId, requestedDate ->
            Thread {
                if (requestedDate == FirebaseHelper.REQUEST_DELETED_EVENTS) {
                    val deleted = localStore.loadDeletedEvents()
                    firebaseHelper.respondToHistoryRequest(requestId, requestedDate, null, deleted)
                } else {
                    val snap = localStore.loadDay(requestedDate)
                    firebaseHelper.respondToHistoryRequest(requestId, requestedDate, snap, emptyList())
                }
            }.start()
        }
    }

    private fun registerContentObservers() {
        try {
            callLogObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    Thread { snapshotTodayCallsAndMessages() }.start()
                }
            }
            contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, callLogObserver!!)
        } catch (e: Exception) {
            android.util.Log.w("MonitorService", "CallLog observer failed: ${e.message}")
        }

        try {
            smsObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    Thread { snapshotTodayCallsAndMessages() }.start()
                }
            }
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, smsObserver!!)
        } catch (e: Exception) {
            android.util.Log.w("MonitorService", "SMS observer failed: ${e.message}")
        }
    }

    private fun backfillRecentDays() {
        val callLogHelper = CallLogHelper(this)
        val messageHelper = MessageHelper(this)
        val now = System.currentTimeMillis()
        val weekAgo = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -7)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        callLogHelper.getCallLogsForDateRange(weekAgo, now)?.let { allCalls ->
            allCalls.groupBy { it.date }.forEach { (dateKey, calls) ->
                localStore.saveCallsWithDeletionCheck(dateKey, calls, allowDeletionDiff = false)
            }
        }

        messageHelper.getMessagesForDateRange(weekAgo, now)?.let { allMsgs ->
            allMsgs.groupBy { it.date }.forEach { (dateKey, msgs) ->
                localStore.saveMessagesWithDeletionCheck(dateKey, msgs, allowDeletionDiff = false)
            }
        }
    }

    private fun snapshotTodayCallsAndMessages() {
        val now = System.currentTimeMillis() + 60_000L
        val weekAgo = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -7)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val callLogHelper = CallLogHelper(this)
        val messageHelper = MessageHelper(this)

        // Check deletions across the last 7 days (not just today!)
        val liveCalls = callLogHelper.getCallLogsForDateRange(weekAgo, now)
        if (liveCalls != null) {
            val groupedCalls = liveCalls.groupBy { it.date }
            val savedDates = localStore.getAvailableDates()
            val cutoffKey = dateKeyFmt.format(Date(weekAgo))
            val datesToCheck = (groupedCalls.keys + savedDates.filter { it >= cutoffKey }).toSet()
            for (dateKey in datesToCheck) {
                localStore.saveCallsWithDeletionCheck(dateKey, groupedCalls[dateKey].orEmpty(), allowDeletionDiff = true)
            }
        }

        val liveMsgs = messageHelper.getMessagesForDateRange(weekAgo, now)
        if (liveMsgs != null) {
            val groupedMsgs = liveMsgs.groupBy { it.date }
            val savedDates = localStore.getAvailableDates()
            val cutoffKey = dateKeyFmt.format(Date(weekAgo))
            val datesToCheck = (groupedMsgs.keys + savedDates.filter { it >= cutoffKey }).toSet()
            for (dateKey in datesToCheck) {
                localStore.saveMessagesWithDeletionCheck(dateKey, groupedMsgs[dateKey].orEmpty(), allowDeletionDiff = true)
            }
        }
    }

    private fun syncData() {
        Thread {
            if (historyRequestListener == null) {
                handler.post { attachHistoryRequestListener() }
            }

            val appUsageHelper = AppUsageHelper(this)
            val callLogHelper = CallLogHelper(this)
            val messageHelper = MessageHelper(this)

            val childName = firebaseHelper.getChildName() ?: ""
            val todayKey = dateKeyFmt.format(Date())
            val todayStart = startOfTodayMillis()
            val now = System.currentTimeMillis() + 60_000L

            // 1. Capture & save today's app sessions locally
            val todayAppSessions = appUsageHelper.getTodayAppSessions()
            val currentApp = appUsageHelper.getCurrentForegroundApp()
            localStore.saveAppSessions(todayKey, todayAppSessions)

            // 2. Capture, diff deletions across last 7 days, and save calls & SMS (with body) locally
            snapshotTodayCallsAndMessages()
            val mergedCalls = localStore.loadDay(todayKey)?.callLogs.orEmpty()
            val mergedMsgs = localStore.loadDay(todayKey)?.messages.orEmpty()

            // 3. Push lightweight live summary + availableDates + deletedCount to Firebase
            val availableDates = localStore.getAvailableDates()
            val deletedCount = localStore.getDeletedEventsCount()
            firebaseHelper.syncData(
                childName = childName,
                currentApp = currentApp,
                appSessions = todayAppSessions,
                callLogs = mergedCalls,
                messages = mergedMsgs,
                availableDates = availableDates,
                deletedCount = deletedCount
            )
        }.start()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                "Screentime",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Screen time tracking"
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.tracking_notification_title))
            .setContentText(getString(R.string.tracking_notification_body))
            .setSmallIcon(R.drawable.ic_notification)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun startOfTodayMillis(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_CHANNEL_ID = "screentime_foreground"
    }
}
