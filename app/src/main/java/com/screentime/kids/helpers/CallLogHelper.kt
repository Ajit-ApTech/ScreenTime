package com.screentime.kids.helpers

import android.content.Context
import android.provider.CallLog
import com.screentime.kids.models.CallRecord
import java.text.SimpleDateFormat
import java.util.*

class CallLogHelper(private val context: Context) {

    private val contactResolver = ContactResolver(context)
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    fun getNewCallLogs(lastSyncTimestamp: Long): List<CallRecord> {
        return getTodayCallLogs()
    }

    /**
     * Fetches ALL calls from today (since midnight local time).
     */
    fun getTodayCallLogs(): List<CallRecord> {
        return getCallLogsForDateRange(startOfTodayMillis(), System.currentTimeMillis() + 60_000L)
            ?: emptyList()
    }

    /**
     * Fetches calls in [startMillis, endMillis].
     * Returns null if permission is missing or query failed (so deletion diffing can safely skip).
     */
    fun getCallLogsForDateRange(startMillis: Long, endMillis: Long): List<CallRecord>? {
        val callRecords = mutableListOf<CallRecord>()

        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
            CallLog.Calls.DATE
        )

        return try {
            val cursor = context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} <= ?",
                arrayOf(startMillis.toString(), endMillis.toString()),
                "${CallLog.Calls.DATE} DESC"
            ) ?: return null

            cursor.use {
                val numberIdx   = it.getColumnIndex(CallLog.Calls.NUMBER)
                val typeIdx     = it.getColumnIndex(CallLog.Calls.TYPE)
                val durationIdx = it.getColumnIndex(CallLog.Calls.DURATION)
                val dateIdx     = it.getColumnIndex(CallLog.Calls.DATE)

                while (it.moveToNext()) {
                    val phoneNumber = it.getString(numberIdx) ?: ""
                    val contactName = contactResolver.resolveContactName(phoneNumber)
                    val typeInt     = it.getInt(typeIdx)
                    val duration    = it.getInt(durationIdx)
                    val timestamp   = it.getLong(dateIdx)
                    val dateKey     = dateKeyFmt.format(Date(timestamp))

                    val type = when (typeInt) {
                        CallLog.Calls.INCOMING_TYPE  -> "incoming"
                        CallLog.Calls.OUTGOING_TYPE  -> "outgoing"
                        CallLog.Calls.MISSED_TYPE    -> "missed"
                        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
                        else                         -> "unknown"
                    }

                    callRecords.add(
                        CallRecord(
                            contactName     = contactName,
                            phoneNumber     = phoneNumber,
                            type            = type,
                            durationSeconds = duration,
                            timestamp       = timestamp,
                            date            = dateKey
                        )
                    )
                }
            }
            callRecords
        } catch (e: Exception) {
            android.util.Log.e("CallLogHelper", "Failed to query call log: ${e.message}")
            null
        }
    }

    private fun startOfTodayMillis(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }
}
