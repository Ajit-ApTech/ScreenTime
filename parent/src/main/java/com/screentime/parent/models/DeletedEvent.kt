package com.screentime.parent.models

data class DeletedEvent(
    val id: String,
    val category: String, // "call" | "sms" | "whatsapp_notification"
    val title: String,
    val detail: String,
    val originalTimestamp: Long,
    val deletedAt: Long,
    val date: String
)
