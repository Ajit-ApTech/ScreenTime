package com.screentime.kids.helpers

import android.content.Context
import com.screentime.kids.models.AppSession
import com.screentime.kids.models.AppSessionEntry
import com.screentime.kids.models.CallRecord
import com.screentime.kids.models.DeletedEvent
import com.screentime.kids.models.MessageRecord
import com.screentime.kids.models.NotificationRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class ChildDaySnapshot(
    val date: String,
    val appSessions: List<AppSession>,
    val callLogs: List<CallRecord>,
    val messages: List<MessageRecord>,
    val notifications: List<NotificationRecord>,
    val savedAt: Long
)

/**
 * Child-side local multi-day store matching the Parent app's per-day JSON schema:
 *   filesDir/history/{yyyy-MM-dd}.json
 *   filesDir/history/deleted_events.json
 *
 * Also detects deletions for Calls and SMS via snapshot diffing, and preserves
 * original notification text when messaging apps (e.g. WhatsApp) replace a message
 * with "This message was deleted".
 */
class ChildLocalStore(private val context: Context) {

    private val lock = Any()
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    private fun historyDir(): File {
        val dir = File(context.filesDir, "history")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun dayFile(dateKey: String): File = File(historyDir(), "$dateKey.json")

    private fun deletedEventsFile(): File = File(historyDir(), "deleted_events.json")

    fun getAvailableDates(): List<String> = synchronized(lock) {
        val files = historyDir().listFiles { f ->
            f.isFile && f.name.endsWith(".json") && f.name != "deleted_events.json"
        } ?: return emptyList()
        files.map { it.name.removeSuffix(".json") }.sortedDescending()
    }

    /**
     * Merges app sessions for a single date without losing earlier data.
     */
    fun saveAppSessions(dateKey: String, incoming: List<AppSession>) = synchronized(lock) {
        if (dateKey.isBlank() || incoming.isEmpty()) return
        val existing = loadDayLocked(dateKey)
        val mergedMap = LinkedHashMap<String, AppSession>()
        existing?.appSessions?.forEach { mergedMap[it.packageName] = it }

        for (item in incoming) {
            val prev = mergedMap[item.packageName]
            if (prev == null || item.totalTimeSeconds >= prev.totalTimeSeconds || item.lastUsedTimestamp > prev.lastUsedTimestamp) {
                val mergedEntries = (prev?.sessions.orEmpty() + item.sessions)
                    .distinctBy { "${it.startTime}_${it.endTime}" }
                    .sortedBy { it.startTime }
                mergedMap[item.packageName] = item.copy(
                    date = dateKey,
                    sessions = if (mergedEntries.isNotEmpty()) mergedEntries else item.sessions
                )
            }
        }

        val snapshot = ChildDaySnapshot(
            date = dateKey,
            appSessions = mergedMap.values.sortedByDescending { it.lastUsedTimestamp },
            callLogs = existing?.callLogs.orEmpty(),
            messages = existing?.messages.orEmpty(),
            notifications = existing?.notifications.orEmpty(),
            savedAt = System.currentTimeMillis()
        )
        writeDayLocked(dateKey, snapshot)
    }

    /**
     * Saves current call logs for [dateKey] and detects any previously saved calls
     * that disappeared from the Android CallLog provider (i.e., were deleted).
     *
     * Pass [allowDeletionDiff] = false when permission is missing or query failed.
     */
    fun saveCallsWithDeletionCheck(
        dateKey: String,
        currentCalls: List<CallRecord>,
        allowDeletionDiff: Boolean = true
    ): List<CallRecord> = synchronized(lock) {
        val existing = loadDayLocked(dateKey)
        val now = System.currentTimeMillis()
        val currentKeys = currentCalls.map { callKey(it) }.toSet()
        val mergedMap = LinkedHashMap<String, CallRecord>()
        val newDeletedEvents = mutableListOf<DeletedEvent>()

        // Existing calls: detect deletions (ignore WhatsApp calls which never live in system CallLog)
        for (prev in existing?.callLogs.orEmpty()) {
            val key = callKey(prev)
            val isWhatsApp = prev.type.startsWith("whatsapp_")
            if (isWhatsApp) {
                mergedMap[key] = prev
            } else if (allowDeletionDiff && !prev.isDeleted && key !in currentKeys) {
                val deletedCopy = prev.copy(isDeleted = true, deletedAt = now)
                mergedMap[key] = deletedCopy
                newDeletedEvents.add(
                    DeletedEvent(
                        id = "call_${prev.timestamp}_${prev.phoneNumber}",
                        category = "call",
                        title = prev.contactName.ifBlank { prev.phoneNumber },
                        detail = "${prev.type.replaceFirstChar { it.uppercase() }} call • ${prev.durationSeconds}s • ${prev.phoneNumber}",
                        originalTimestamp = prev.timestamp,
                        deletedAt = now,
                        date = dateKey
                    )
                )
            } else {
                mergedMap[key] = prev
            }
        }

        // Add/refresh live calls from system
        for (call in currentCalls) {
            mergedMap[callKey(call)] = call.copy(date = dateKey)
        }

        val finalCalls = mergedMap.values.sortedByDescending { it.timestamp }
        if (finalCalls.isNotEmpty() || existing != null) {
            writeDayLocked(
                dateKey,
                ChildDaySnapshot(
                    date = dateKey,
                    appSessions = existing?.appSessions.orEmpty(),
                    callLogs = finalCalls,
                    messages = existing?.messages.orEmpty(),
                    notifications = existing?.notifications.orEmpty(),
                    savedAt = now
                )
            )
        }
        if (newDeletedEvents.isNotEmpty()) appendDeletedEventsLocked(newDeletedEvents)
        finalCalls
    }

    /**
     * Saves current SMS messages for [dateKey] (including body) and detects any
     * previously saved messages that were deleted from the SMS provider.
     */
    fun saveMessagesWithDeletionCheck(
        dateKey: String,
        currentMessages: List<MessageRecord>,
        allowDeletionDiff: Boolean = true
    ): List<MessageRecord> = synchronized(lock) {
        val existing = loadDayLocked(dateKey)
        val now = System.currentTimeMillis()
        val currentKeys = currentMessages.map { messageKey(it) }.toSet()
        val mergedMap = LinkedHashMap<String, MessageRecord>()
        val newDeletedEvents = mutableListOf<DeletedEvent>()

        for (prev in existing?.messages.orEmpty()) {
            val key = messageKey(prev)
            if (allowDeletionDiff && !prev.isDeleted && key !in currentKeys) {
                val deletedCopy = prev.copy(isDeleted = true, deletedAt = now)
                mergedMap[key] = deletedCopy
                val bodyPreview = if (prev.body.isNotBlank()) prev.body else "${prev.messageLength} chars"
                newDeletedEvents.add(
                    DeletedEvent(
                        id = "sms_${prev.timestamp}_${prev.phoneNumber}",
                        category = "sms",
                        title = prev.contactName.ifBlank { prev.phoneNumber },
                        detail = "${prev.type.replaceFirstChar { it.uppercase() }} SMS: $bodyPreview",
                        originalTimestamp = prev.timestamp,
                        deletedAt = now,
                        date = dateKey
                    )
                )
            } else {
                mergedMap[key] = prev
            }
        }

        for (msg in currentMessages) {
            val prev = mergedMap[messageKey(msg)]
            mergedMap[messageKey(msg)] = msg.copy(
                date = dateKey,
                body = msg.body.ifBlank { prev?.body ?: "" }
            )
        }

        val finalMessages = mergedMap.values.sortedByDescending { it.timestamp }
        if (finalMessages.isNotEmpty() || existing != null) {
            writeDayLocked(
                dateKey,
                ChildDaySnapshot(
                    date = dateKey,
                    appSessions = existing?.appSessions.orEmpty(),
                    callLogs = existing?.callLogs.orEmpty(),
                    messages = finalMessages,
                    notifications = existing?.notifications.orEmpty(),
                    savedAt = now
                )
            )
        }
        if (newDeletedEvents.isNotEmpty()) appendDeletedEventsLocked(newDeletedEvents)
        finalMessages
    }

    /**
     * Saves a single WhatsApp voice/video/missed call record captured via NotificationListener.
     */
    fun saveSingleCallRecord(record: CallRecord) = synchronized(lock) {
        val dateKey = record.date.ifBlank { dateKeyFmt.format(Date(record.timestamp)) }
        val existing = loadDayLocked(dateKey)
        val merged = (existing?.callLogs.orEmpty() + record.copy(date = dateKey))
            .distinctBy { callKey(it) }
            .sortedByDescending { it.timestamp }

        writeDayLocked(
            dateKey,
            ChildDaySnapshot(
                date = dateKey,
                appSessions = existing?.appSessions.orEmpty(),
                callLogs = merged,
                messages = existing?.messages.orEmpty(),
                notifications = existing?.notifications.orEmpty(),
                savedAt = System.currentTimeMillis()
            )
        )
    }

    fun saveNotification(record: NotificationRecord) = synchronized(lock) {
        val dateKey = record.date.ifBlank { dateKeyFmt.format(Date(record.timestamp)) }
        val existing = loadDayLocked(dateKey)
        val merged = (existing?.notifications.orEmpty() + record.copy(date = dateKey))
            .distinctBy { "${it.timestamp}_${it.appName}_${it.title}_${it.text}" }
            .sortedByDescending { it.timestamp }

        writeDayLocked(
            dateKey,
            ChildDaySnapshot(
                date = dateKey,
                appSessions = existing?.appSessions.orEmpty(),
                callLogs = existing?.callLogs.orEmpty(),
                messages = existing?.messages.orEmpty(),
                notifications = merged,
                savedAt = System.currentTimeMillis()
            )
        )
    }

    /**
     * Records a deleted WhatsApp/messaging notification while preserving its original captured text.
     */
    fun recordDeletedNotification(
        original: NotificationRecord,
        reasonNote: String
    ) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val dateKey = original.date.ifBlank { dateKeyFmt.format(Date(original.timestamp)) }
        val existing = loadDayLocked(dateKey)

        val updatedNotifs = existing?.notifications.orEmpty().map { n ->
            if (n.timestamp == original.timestamp && n.appName == original.appName && n.title == original.title && n.text == original.text) {
                n.copy(isDeleted = true, deletedAt = now, note = reasonNote)
            } else n
        }

        writeDayLocked(
            dateKey,
            ChildDaySnapshot(
                date = dateKey,
                appSessions = existing?.appSessions.orEmpty(),
                callLogs = existing?.callLogs.orEmpty(),
                messages = existing?.messages.orEmpty(),
                notifications = updatedNotifs,
                savedAt = now
            )
        )

        appendDeletedEventsLocked(
            listOf(
                DeletedEvent(
                    id = "notif_${original.timestamp}_${original.appName}_${original.title.hashCode()}",
                    category = "whatsapp_notification",
                    title = "${original.appName} • ${original.title}",
                    detail = "${original.text} ($reasonNote)",
                    originalTimestamp = original.timestamp,
                    deletedAt = now,
                    date = dateKey
                )
            )
        )
    }

    fun loadDay(dateKey: String): ChildDaySnapshot? = synchronized(lock) {
        loadDayLocked(dateKey)
    }

    fun loadDeletedEvents(): List<DeletedEvent> = synchronized(lock) {
        loadDeletedEventsLocked()
    }

    fun getDeletedEventsCount(): Int = synchronized(lock) {
        loadDeletedEventsLocked().size
    }

    fun pruneOldDays(maxDays: Int = 30) = synchronized(lock) {
        val cutoffCal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -maxDays)
        }
        val cutoffKey = dateKeyFmt.format(cutoffCal.time)
        historyDir().listFiles()?.forEach { file ->
            if (file.name.endsWith(".json") && file.name != "deleted_events.json") {
                val key = file.name.removeSuffix(".json")
                if (key < cutoffKey) {
                    file.delete()
                }
            }
        }
    }

    private fun callKey(c: CallRecord) = "${c.timestamp}_${c.phoneNumber}_${c.type}"
    private fun messageKey(m: MessageRecord) = "${m.timestamp}_${m.phoneNumber}_${m.type}"

    private fun loadDayLocked(dateKey: String): ChildDaySnapshot? {
        val file = dayFile(dateKey)
        if (!file.exists()) return null
        return try {
            val root = JSONObject(file.readText())
            val appsArr = root.optJSONArray("appSessions") ?: JSONArray()
            val callsArr = root.optJSONArray("callLogs") ?: JSONArray()
            val msgsArr = root.optJSONArray("messages") ?: JSONArray()
            val notifsArr = root.optJSONArray("notifications") ?: JSONArray()

            val apps = (0 until appsArr.length()).map { i ->
                val o = appsArr.getJSONObject(i)
                val entriesArr = o.optJSONArray("sessions") ?: JSONArray()
                val entries = (0 until entriesArr.length()).map { j ->
                    val e = entriesArr.getJSONObject(j)
                    AppSessionEntry(
                        startTime = e.optLong("startTime"),
                        endTime = e.optLong("endTime"),
                        durationSeconds = e.optLong("durationSeconds")
                    )
                }
                AppSession(
                    appName = o.optString("appName"),
                    packageName = o.optString("packageName"),
                    totalTimeSeconds = o.optLong("totalTimeSeconds"),
                    date = o.optString("date", dateKey),
                    lastUsedTimestamp = o.optLong("lastUsedTimestamp"),
                    sessions = entries
                )
            }

            val calls = (0 until callsArr.length()).map { i ->
                val o = callsArr.getJSONObject(i)
                CallRecord(
                    contactName = o.optString("contactName", "Unknown"),
                    phoneNumber = o.optString("phoneNumber"),
                    type = o.optString("type"),
                    durationSeconds = o.optInt("durationSeconds"),
                    timestamp = o.optLong("timestamp"),
                    date = o.optString("date", dateKey),
                    isDeleted = o.optBoolean("isDeleted", false),
                    deletedAt = o.optLong("deletedAt", 0L)
                )
            }

            val msgs = (0 until msgsArr.length()).map { i ->
                val o = msgsArr.getJSONObject(i)
                MessageRecord(
                    contactName = o.optString("contactName", "Unknown"),
                    phoneNumber = o.optString("phoneNumber"),
                    type = o.optString("type"),
                    messageLength = o.optInt("messageLength"),
                    timestamp = o.optLong("timestamp"),
                    date = o.optString("date", dateKey),
                    body = o.optString("body", ""),
                    isDeleted = o.optBoolean("isDeleted", false),
                    deletedAt = o.optLong("deletedAt", 0L)
                )
            }

            val notifs = (0 until notifsArr.length()).map { i ->
                val o = notifsArr.getJSONObject(i)
                NotificationRecord(
                    appName = o.optString("appName", "Unknown"),
                    title = o.optString("title"),
                    text = o.optString("text"),
                    timestamp = o.optLong("timestamp"),
                    date = o.optString("date", dateKey),
                    isDeleted = o.optBoolean("isDeleted", false),
                    deletedAt = o.optLong("deletedAt", 0L),
                    note = o.optString("note", "")
                )
            }

            ChildDaySnapshot(
                date = root.optString("date", dateKey),
                appSessions = apps,
                callLogs = calls,
                messages = msgs,
                notifications = notifs,
                savedAt = root.optLong("savedAt", 0L)
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun writeDayLocked(dateKey: String, snapshot: ChildDaySnapshot) {
        val root = JSONObject().apply {
            put("date", snapshot.date)
            put("savedAt", snapshot.savedAt)

            put("appSessions", JSONArray().apply {
                for (s in snapshot.appSessions) {
                    put(JSONObject().apply {
                        put("appName", s.appName)
                        put("packageName", s.packageName)
                        put("totalTimeSeconds", s.totalTimeSeconds)
                        put("date", s.date)
                        put("lastUsedTimestamp", s.lastUsedTimestamp)
                        put("sessions", JSONArray().apply {
                            for (e in s.sessions) {
                                put(JSONObject().apply {
                                    put("startTime", e.startTime)
                                    put("endTime", e.endTime)
                                    put("durationSeconds", e.durationSeconds)
                                })
                            }
                        })
                    })
                }
            })

            put("callLogs", JSONArray().apply {
                for (c in snapshot.callLogs) {
                    put(JSONObject().apply {
                        put("contactName", c.contactName)
                        put("phoneNumber", c.phoneNumber)
                        put("type", c.type)
                        put("durationSeconds", c.durationSeconds)
                        put("timestamp", c.timestamp)
                        put("date", c.date)
                        put("isDeleted", c.isDeleted)
                        put("deletedAt", c.deletedAt)
                    })
                }
            })

            put("messages", JSONArray().apply {
                for (m in snapshot.messages) {
                    put(JSONObject().apply {
                        put("contactName", m.contactName)
                        put("phoneNumber", m.phoneNumber)
                        put("type", m.type)
                        put("messageLength", m.messageLength)
                        put("timestamp", m.timestamp)
                        put("date", m.date)
                        put("body", m.body)
                        put("isDeleted", m.isDeleted)
                        put("deletedAt", m.deletedAt)
                    })
                }
            })

            put("notifications", JSONArray().apply {
                for (n in snapshot.notifications) {
                    put(JSONObject().apply {
                        put("appName", n.appName)
                        put("title", n.title)
                        put("text", n.text)
                        put("timestamp", n.timestamp)
                        put("date", n.date)
                        put("isDeleted", n.isDeleted)
                        put("deletedAt", n.deletedAt)
                        put("note", n.note)
                    })
                }
            })
        }

        dayFile(dateKey).writeText(root.toString())
    }

    private fun loadDeletedEventsLocked(): List<DeletedEvent> {
        val file = deletedEventsFile()
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DeletedEvent(
                    id = o.optString("id"),
                    category = o.optString("category"),
                    title = o.optString("title"),
                    detail = o.optString("detail"),
                    originalTimestamp = o.optLong("originalTimestamp"),
                    deletedAt = o.optLong("deletedAt"),
                    date = o.optString("date")
                )
            }.sortedByDescending { it.deletedAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun appendDeletedEventsLocked(events: List<DeletedEvent>) {
        val existing = loadDeletedEventsLocked()
        val merged = (events + existing).distinctBy { it.id }.sortedByDescending { it.deletedAt }.take(500)
        val arr = JSONArray().apply {
            for (e in merged) {
                put(JSONObject().apply {
                    put("id", e.id)
                    put("category", e.category)
                    put("title", e.title)
                    put("detail", e.detail)
                    put("originalTimestamp", e.originalTimestamp)
                    put("deletedAt", e.deletedAt)
                    put("date", e.date)
                })
            }
        }
        deletedEventsFile().writeText(arr.toString())
    }
}
