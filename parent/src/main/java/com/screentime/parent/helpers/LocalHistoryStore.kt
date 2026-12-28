package com.screentime.parent.helpers

import android.content.Context
import com.screentime.parent.models.AppSession
import com.screentime.parent.models.AppSessionEntry
import com.screentime.parent.models.CallRecord
import com.screentime.parent.models.MessageRecord
import com.screentime.parent.models.NotificationRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DailySnapshot(
    val date: String,
    val appSessions: List<AppSession>,
    val callLogs: List<CallRecord>,
    val messages: List<MessageRecord>,
    val notifications: List<NotificationRecord>,
    val savedAt: Long
)

data class LocalStorageStats(
    val daysCount: Int,
    val totalBytes: Long
)

/**
 * Persists per-child, per-day activity snapshots locally in app-private storage:
 * filesDir/history/{childId}/{yyyy-MM-dd}.json
 */
class LocalHistoryStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("parent_backup_prefs", Context.MODE_PRIVATE)
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    var isAutoSaveEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SAVE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SAVE, value).apply()

    private fun childDir(childId: String): File {
        val dir = File(context.filesDir, "history/$childId")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun dayFile(childId: String, dateKey: String): File {
        return File(childDir(childId), "$dateKey.json")
    }

    fun hasDay(childId: String, dateKey: String): Boolean {
        return dayFile(childId, dateKey).exists()
    }

    fun saveDay(
        childId: String,
        dateKey: String,
        appSessions: List<AppSession>,
        callLogs: List<CallRecord>,
        messages: List<MessageRecord>,
        notifications: List<NotificationRecord>
    ) {
        if (childId.isBlank() || dateKey.isBlank()) return
        if (appSessions.isEmpty() && callLogs.isEmpty() && messages.isEmpty() && notifications.isEmpty()) {
            return
        }

        val existing = loadDay(childId, dateKey)

        val mergedAppsMap = LinkedHashMap<String, AppSession>()
        existing?.appSessions?.forEach { mergedAppsMap[it.packageName] = it }
        for (incoming in appSessions) {
            val prev = mergedAppsMap[incoming.packageName]
            if (prev == null || incoming.totalTimeSeconds >= prev.totalTimeSeconds || incoming.lastUsedTimestamp > prev.lastUsedTimestamp) {
                val mergedEntries = (prev?.sessions.orEmpty() + incoming.sessions)
                    .distinctBy { "${it.startTime}_${it.endTime}" }
                    .sortedBy { it.startTime }
                mergedAppsMap[incoming.packageName] = incoming.copy(
                    sessions = if (mergedEntries.isNotEmpty()) mergedEntries else incoming.sessions
                )
            }
        }

        val mergedCallsMap = LinkedHashMap<String, CallRecord>()
        existing?.callLogs?.forEach { mergedCallsMap["${it.timestamp}_${it.phoneNumber}_${it.type}"] = it }
        for (c in callLogs) {
            val key = "${c.timestamp}_${c.phoneNumber}_${c.type}"
            val prev = mergedCallsMap[key]
            mergedCallsMap[key] = c.copy(
                isDeleted = c.isDeleted || (prev?.isDeleted == true),
                deletedAt = if (c.deletedAt > 0) c.deletedAt else (prev?.deletedAt ?: 0L)
            )
        }

        val mergedMsgsMap = LinkedHashMap<String, MessageRecord>()
        existing?.messages?.forEach { mergedMsgsMap["${it.timestamp}_${it.phoneNumber}_${it.type}"] = it }
        for (m in messages) {
            val key = "${m.timestamp}_${m.phoneNumber}_${m.type}"
            val prev = mergedMsgsMap[key]
            mergedMsgsMap[key] = m.copy(
                body = m.body.ifBlank { prev?.body ?: "" },
                isDeleted = m.isDeleted || (prev?.isDeleted == true),
                deletedAt = if (m.deletedAt > 0) m.deletedAt else (prev?.deletedAt ?: 0L)
            )
        }

        val mergedNotifsMap = LinkedHashMap<String, NotificationRecord>()
        existing?.notifications?.forEach { mergedNotifsMap["${it.timestamp}_${it.appName}_${it.title}"] = it }
        for (n in notifications) {
            val key = "${n.timestamp}_${n.appName}_${n.title}"
            val prev = mergedNotifsMap[key]
            mergedNotifsMap[key] = n.copy(
                isDeleted = n.isDeleted || (prev?.isDeleted == true),
                deletedAt = if (n.deletedAt > 0) n.deletedAt else (prev?.deletedAt ?: 0L),
                note = n.note.ifBlank { prev?.note ?: "" }
            )
        }

        val snapshot = DailySnapshot(
            date = dateKey,
            appSessions = mergedAppsMap.values.toList(),
            callLogs = mergedCallsMap.values.sortedByDescending { it.timestamp },
            messages = mergedMsgsMap.values.sortedByDescending { it.timestamp },
            notifications = mergedNotifsMap.values.sortedByDescending { it.timestamp },
            savedAt = System.currentTimeMillis()
        )
        writeSnapshot(childId, dateKey, snapshot)
    }

    fun saveAllAvailableDays(
        childId: String,
        allAppSessions: List<AppSession>,
        allCalls: List<CallRecord>,
        allMessages: List<MessageRecord>,
        allNotifications: List<NotificationRecord>
    ): Int {
        val dates = linkedSetOf<String>()
        allAppSessions.forEach { dates.add(resolveDate(it.date, it.lastUsedTimestamp)) }
        allCalls.forEach { dates.add(resolveDate(it.date, it.timestamp)) }
        allMessages.forEach { dates.add(resolveDate(it.date, it.timestamp)) }
        allNotifications.forEach { dates.add(resolveDate(it.date, it.timestamp)) }

        var count = 0
        for (dateKey in dates) {
            if (dateKey.isBlank()) continue
            val apps = allAppSessions.filter {
                it.date == dateKey || (it.lastUsedTimestamp > 0 && dateKeyFmt.format(Date(it.lastUsedTimestamp)) == dateKey)
            }
            val calls = allCalls.filter {
                it.date == dateKey || (it.timestamp > 0 && dateKeyFmt.format(Date(it.timestamp)) == dateKey)
            }
            val msgs = allMessages.filter {
                it.date == dateKey || (it.timestamp > 0 && dateKeyFmt.format(Date(it.timestamp)) == dateKey)
            }
            val notifs = allNotifications.filter {
                it.date == dateKey || (it.timestamp > 0 && dateKeyFmt.format(Date(it.timestamp)) == dateKey)
            }
            saveDay(childId, dateKey, apps, calls, msgs, notifs)
            count++
        }
        return count
    }

    fun loadDay(childId: String, dateKey: String): DailySnapshot? {
        val file = dayFile(childId, dateKey)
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

            DailySnapshot(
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

    fun getStats(childId: String): LocalStorageStats {
        val dir = childDir(childId)
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        val bytes = files.sumOf { it.length() }
        return LocalStorageStats(daysCount = files.size, totalBytes = bytes)
    }

    fun clearChildHistory(childId: String) {
        val dir = childDir(childId)
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun resolveDate(dateStr: String, timestamp: Long): String {
        if (dateStr.isNotBlank()) return dateStr
        return if (timestamp > 0L) dateKeyFmt.format(Date(timestamp)) else ""
    }

    private fun writeSnapshot(childId: String, dateKey: String, snapshot: DailySnapshot) {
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

        dayFile(childId, dateKey).writeText(root.toString())
    }

    companion object {
        private const val KEY_AUTO_SAVE = "auto_save_daily_history"
    }
}
