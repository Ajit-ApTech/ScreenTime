package com.screentime.parent.models

data class CallRecord(
    val contactName: String,
    val phoneNumber: String,
    val type: String, // "incoming" | "outgoing" | "missed"
    val durationSeconds: Int,
    val timestamp: Long,
    val date: String,
    val isDeleted: Boolean = false,
    val deletedAt: Long = 0L
)
