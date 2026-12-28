package com.screentime.parent.models

data class MessageRecord(
    val contactName: String,
    val phoneNumber: String,
    val type: String, // "received" | "sent"
    val messageLength: Int,
    val timestamp: Long,
    val date: String,
    val body: String = "",
    val isDeleted: Boolean = false,
    val deletedAt: Long = 0L
)
