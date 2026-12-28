package com.screentime.kids.helpers

import android.content.Context
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.screentime.kids.models.AppSession
import com.screentime.kids.models.CallRecord
import com.screentime.kids.models.CurrentAppInfo
import com.screentime.kids.models.DeletedEvent
import com.screentime.kids.models.MessageRecord
import com.screentime.kids.models.NotificationRecord

class FirebaseHelper(private val context: Context) {

    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()
    private val prefs = context.getSharedPreferences("screentime_prefs", Context.MODE_PRIVATE)

    private val collectionName = "children"
    private val deviceIdKey = "device_id"
    private val familyIdKey = "family_id"

    fun getDeviceId(): String? {
        val currentUser = auth.currentUser
        if (currentUser != null) {
            val uid = currentUser.uid
            prefs.edit().putString(deviceIdKey, uid).apply()
            return uid
        }

        Log.d("FirebaseHelper", "Anonymous auth not ready — triggering sign-in, will retry on next sync")
        auth.signInAnonymously()
            .addOnSuccessListener { result ->
                val uid = result.user?.uid
                if (uid != null) {
                    prefs.edit().putString(deviceIdKey, uid).apply()
                    Log.d("FirebaseHelper", "Anonymous sign-in successful, deviceId=$uid")
                }
            }
            .addOnFailureListener { e ->
                Log.e("FirebaseHelper", "Anonymous sign-in failed: ${e.message}")
            }

        return null
    }

    private fun childDocument(deviceId: String): DocumentReference {
        val familyId = getFamilyId()
        return if (!familyId.isNullOrEmpty()) {
            db.collection("families").document(familyId).collection("children").document(deviceId)
        } else {
            db.collection(collectionName).document(deviceId)
        }
    }

    fun saveChildName(name: String) {
        prefs.edit().putString("child_name", name).apply()
    }

    fun getChildName(): String? = prefs.getString("child_name", null)

    fun saveFamilyId(familyId: String) {
        prefs.edit().putString(familyIdKey, familyId).apply()
    }

    fun getFamilyId(): String? = prefs.getString(familyIdKey, null)

    fun isSetupDone(): Boolean = prefs.getBoolean("is_setup_done", false)

    fun markSetupDone() {
        prefs.edit().putBoolean("is_setup_done", true).apply()
    }

    fun syncData(
        childName: String,
        currentApp: CurrentAppInfo?,
        appSessions: List<AppSession>,
        callLogs: List<CallRecord>,
        messages: List<MessageRecord>,
        availableDates: List<String> = emptyList(),
        deletedCount: Int = 0
    ) {
        val deviceId = getDeviceId() ?: return
        val document = childDocument(deviceId)

        val baseData = mutableMapOf<String, Any>(
            "deviceId" to deviceId,
            "childName" to childName,
            "lastSeen" to System.currentTimeMillis(),
            "appSessions" to appSessionsToMaps(appSessions)
        )

        if (availableDates.isNotEmpty()) {
            baseData["availableDates"] = availableDates.take(60)
        }
        baseData["deletedCount"] = deletedCount

        if (currentApp != null) {
            baseData["currentApp"] = mapOf(
                "appName" to currentApp.appName,
                "packageName" to currentApp.packageName,
                "startTime" to currentApp.startTime,
                "durationSeconds" to currentApp.durationSeconds
            )
        }

        document.set(baseData, SetOptions.merge())
            .addOnFailureListener { e -> Log.e("FirebaseHelper", "Base sync failed: ${e.message}") }

        if (callLogs.isNotEmpty()) {
            document.update("callLogs", callLogsToMaps(callLogs))
                .addOnFailureListener { e -> Log.e("FirebaseHelper", "Call logs update failed: ${e.message}") }
        }

        if (messages.isNotEmpty()) {
            document.update("messages", messagesToMaps(messages))
                .addOnFailureListener { e -> Log.e("FirebaseHelper", "Messages update failed: ${e.message}") }
        }
    }

    fun saveNotification(notification: NotificationRecord) {
        val deviceId = getDeviceId() ?: return
        val document = childDocument(deviceId)

        val notificationMap = mapOf(
            "appName" to notification.appName,
            "title" to notification.title,
            "text" to notification.text,
            "timestamp" to notification.timestamp,
            "date" to notification.date,
            "isDeleted" to notification.isDeleted,
            "deletedAt" to notification.deletedAt,
            "note" to notification.note
        )

        document.update("notifications", FieldValue.arrayUnion(notificationMap))
            .addOnFailureListener {
                document.set(mapOf("notifications" to listOf(notificationMap)), SetOptions.merge())
            }
    }

    /**
     * Listens for on-demand history/deleted-items requests written by the Parent app.
     */
    fun listenForHistoryRequests(
        onRequest: (requestId: String, requestedDate: String) -> Unit
    ): ListenerRegistration? {
        val deviceId = getDeviceId() ?: return null
        return childDocument(deviceId).addSnapshotListener { snapshot, error ->
            if (error != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
            val req = snapshot.get("historyRequest") as? Map<*, *> ?: return@addSnapshotListener
            val requestId = req["requestId"] as? String ?: return@addSnapshotListener
            val date = req["date"] as? String ?: return@addSnapshotListener
            val lastHandled = prefs.getString(PREF_LAST_HISTORY_REQ_ID, null)
            if (requestId == lastHandled) return@addSnapshotListener
            prefs.edit().putString(PREF_LAST_HISTORY_REQ_ID, requestId).apply()
            onRequest(requestId, date)
        }
    }

    /**
     * Sends the requested day's local snapshot (or deleted events list) back to the Parent app.
     */
    fun respondToHistoryRequest(
        requestId: String,
        requestedDate: String,
        snapshot: ChildDaySnapshot?,
        deletedEvents: List<DeletedEvent>
    ) {
        val deviceId = getDeviceId() ?: return
        val document = childDocument(deviceId)

        val response = if (requestedDate == REQUEST_DELETED_EVENTS) {
            mapOf(
                "requestId" to requestId,
                "date" to requestedDate,
                "status" to "ready",
                "respondedAt" to System.currentTimeMillis(),
                "deletedEvents" to deletedEvents.take(200).map { e ->
                    mapOf(
                        "id" to e.id,
                        "category" to e.category,
                        "title" to e.title,
                        "detail" to e.detail,
                        "originalTimestamp" to e.originalTimestamp,
                        "deletedAt" to e.deletedAt,
                        "date" to e.date
                    )
                }
            )
        } else {
            mapOf(
                "requestId" to requestId,
                "date" to requestedDate,
                "status" to if (snapshot != null) "ready" else "empty",
                "respondedAt" to System.currentTimeMillis(),
                "appSessions" to appSessionsToMaps(snapshot?.appSessions.orEmpty()),
                "callLogs" to callLogsToMaps(snapshot?.callLogs.orEmpty()),
                "messages" to messagesToMaps(snapshot?.messages.orEmpty()),
                "notifications" to notificationsToMaps(snapshot?.notifications.orEmpty())
            )
        }

        document.set(mapOf("historyResponse" to response), SetOptions.merge())
            .addOnSuccessListener {
                Log.d("FirebaseHelper", "Responded to historyRequest=$requestId ($requestedDate)")
            }
            .addOnFailureListener { e ->
                Log.e("FirebaseHelper", "Failed to respond to historyRequest: ${e.message}")
            }
    }

    private fun appSessionsToMaps(list: List<AppSession>) = list.map { session ->
        mapOf(
            "appName" to session.appName,
            "packageName" to session.packageName,
            "totalTimeSeconds" to session.totalTimeSeconds,
            "lastUsedTimestamp" to session.lastUsedTimestamp,
            "date" to session.date,
            "sessions" to session.sessions.map { entry ->
                mapOf(
                    "startTime" to entry.startTime,
                    "endTime" to entry.endTime,
                    "durationSeconds" to entry.durationSeconds
                )
            }
        )
    }

    private fun callLogsToMaps(list: List<CallRecord>) = list.map { call ->
        mapOf(
            "contactName" to call.contactName,
            "phoneNumber" to call.phoneNumber,
            "type" to call.type,
            "durationSeconds" to call.durationSeconds,
            "timestamp" to call.timestamp,
            "date" to call.date,
            "isDeleted" to call.isDeleted,
            "deletedAt" to call.deletedAt
        )
    }

    private fun messagesToMaps(list: List<MessageRecord>) = list.map { message ->
        mapOf(
            "contactName" to message.contactName,
            "phoneNumber" to message.phoneNumber,
            "type" to message.type,
            "messageLength" to message.messageLength,
            "timestamp" to message.timestamp,
            "date" to message.date,
            "body" to message.body,
            "isDeleted" to message.isDeleted,
            "deletedAt" to message.deletedAt
        )
    }

    private fun notificationsToMaps(list: List<NotificationRecord>) = list.map { n ->
        mapOf(
            "appName" to n.appName,
            "title" to n.title,
            "text" to n.text,
            "timestamp" to n.timestamp,
            "date" to n.date,
            "isDeleted" to n.isDeleted,
            "deletedAt" to n.deletedAt,
            "note" to n.note
        )
    }

    companion object {
        const val REQUEST_DELETED_EVENTS = "deleted"
        private const val PREF_LAST_HISTORY_REQ_ID = "last_history_req_id"
    }
}
