package com.screentime.parent.models

data class NotificationRecord(
    val appName: String,
    val title: String,
    val text: String,
    val timestamp: Long,
    val date: String,
    val isDeleted: Boolean = false,
    val deletedAt: Long = 0L,
    val note: String = ""
)
