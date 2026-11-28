package com.screentime.remote.webrtc

import org.json.JSONObject

/**
 * Compact JSON protocol sent over the WebRTC DataChannel (id = 1, pre-negotiated).
 */
sealed class RemoteCommand {
    data class Tap(val nx: Float, val ny: Float) : RemoteCommand()
    data class LongPress(val nx: Float, val ny: Float) : RemoteCommand()
    data class Swipe(
        val nx1: Float,
        val ny1: Float,
        val nx2: Float,
        val ny2: Float,
        val durationMs: Long = 300L
    ) : RemoteCommand()
    data class GlobalAction(val key: String) : RemoteCommand() // BACK, HOME, RECENTS, NOTIFICATIONS
    data class TextInput(val text: String) : RemoteCommand()
    data class QualityChange(val preset: String) : RemoteCommand() // eco, smooth, hd
    data class HostStatus(val accessibilityEnabled: Boolean) : RemoteCommand()

    fun toJson(): String {
        val obj = JSONObject()
        when (this) {
            is Tap -> {
                obj.put("t", "tap")
                obj.put("x", nx.toDouble())
                obj.put("y", ny.toDouble())
            }
            is LongPress -> {
                obj.put("t", "long_press")
                obj.put("x", nx.toDouble())
                obj.put("y", ny.toDouble())
            }
            is Swipe -> {
                obj.put("t", "swipe")
                obj.put("x1", nx1.toDouble())
                obj.put("y1", ny1.toDouble())
                obj.put("x2", nx2.toDouble())
                obj.put("y2", ny2.toDouble())
                obj.put("dur", durationMs)
            }
            is GlobalAction -> {
                obj.put("t", "global")
                obj.put("key", key)
            }
            is TextInput -> {
                obj.put("t", "text")
                obj.put("txt", text)
            }
            is QualityChange -> {
                obj.put("t", "quality")
                obj.put("q", preset)
            }
            is HostStatus -> {
                obj.put("t", "status")
                obj.put("acc", accessibilityEnabled)
            }
        }
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String): RemoteCommand? {
            return try {
                val obj = JSONObject(raw)
                when (obj.optString("t")) {
                    "tap" -> Tap(obj.getDouble("x").toFloat(), obj.getDouble("y").toFloat())
                    "long_press" -> LongPress(obj.getDouble("x").toFloat(), obj.getDouble("y").toFloat())
                    "swipe" -> Swipe(
                        nx1 = obj.getDouble("x1").toFloat(),
                        ny1 = obj.getDouble("y1").toFloat(),
                        nx2 = obj.getDouble("x2").toFloat(),
                        ny2 = obj.getDouble("y2").toFloat(),
                        durationMs = obj.optLong("dur", 300L).coerceIn(80L, 1200L)
                    )
                    "global" -> GlobalAction(obj.getString("key"))
                    "text" -> TextInput(obj.optString("txt", ""))
                    "quality" -> QualityChange(obj.optString("q", "smooth"))
                    "status" -> HostStatus(obj.optBoolean("acc", false))
                    else -> null
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}
