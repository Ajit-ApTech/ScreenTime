package com.screentime.kids.helpers

import android.content.Context
import android.provider.Telephony
import com.screentime.kids.models.MessageRecord
import java.text.SimpleDateFormat
import java.util.*

class MessageHelper(private val context: Context) {

    private val contactResolver = ContactResolver(context)
    private val dateKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    fun getNewMessages(lastSyncTimestamp: Long): List<MessageRecord> {
        return getTodayMessages()
    }

    /**
     * Fetches ALL SMS messages from today (since midnight local time).
     */
    fun getTodayMessages(): List<MessageRecord> {
        return getMessagesForDateRange(startOfTodayMillis(), System.currentTimeMillis() + 60_000L)
            ?: emptyList()
    }

    /**
     * Fetches SMS messages in [startMillis, endMillis] including message body.
     * Returns null if permission is missing or query failed (so deletion diffing can safely skip).
     */
    fun getMessagesForDateRange(startMillis: Long, endMillis: Long): List<MessageRecord>? {
        val messageRecords = mutableListOf<MessageRecord>()

        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.PERSON,
            Telephony.Sms.TYPE,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE
        )

        return try {
            val cursor = context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
                arrayOf(startMillis.toString(), endMillis.toString()),
                "${Telephony.Sms.DATE} DESC"
            ) ?: return null

            cursor.use {
                val addressIdx = it.getColumnIndex(Telephony.Sms.ADDRESS)
                val personIdx  = it.getColumnIndex(Telephony.Sms.PERSON)
                val typeIdx    = it.getColumnIndex(Telephony.Sms.TYPE)
                val bodyIdx    = it.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx    = it.getColumnIndex(Telephony.Sms.DATE)

                while (it.moveToNext()) {
                    val phoneNumber = it.getString(addressIdx) ?: ""
                    val person      = it.getString(personIdx)
                    val contactName = if (person.isNullOrEmpty()) {
                        contactResolver.resolveContactName(phoneNumber)
                    } else {
                        person
                    }
                    val typeInt   = it.getInt(typeIdx)
                    val rawBody   = it.getString(bodyIdx) ?: ""
                    val timestamp = it.getLong(dateIdx)
                    val dateKey   = dateKeyFmt.format(Date(timestamp))

                    val type = when (typeInt) {
                        Telephony.Sms.MESSAGE_TYPE_INBOX -> "received"
                        Telephony.Sms.MESSAGE_TYPE_SENT  -> "sent"
                        else                             -> "unknown"
                    }

                    messageRecords.add(
                        MessageRecord(
                            contactName   = contactName,
                            phoneNumber   = phoneNumber,
                            type          = type,
                            messageLength = rawBody.length,
                            timestamp     = timestamp,
                            date          = dateKey,
                            body          = rawBody.take(500)
                        )
                    )
                }
            }
            messageRecords
        } catch (e: Exception) {
            android.util.Log.e("MessageHelper", "Failed to query SMS: ${e.message}")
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
