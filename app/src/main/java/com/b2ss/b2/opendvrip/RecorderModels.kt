package com.b2ss.b2.opendvrip

import com.google.gson.JsonElement
import com.b2ss.b2.opendvrip.protocol.Credentials
import com.b2ss.b2.opendvrip.protocol.DvrConnection
import java.time.LocalDateTime

data class RecorderProfile(val host: String, val port: Int, val username: String, val password: String) {
    fun connection() = DvrConnection(host, port)
    fun credentials() = Credentials(username, password)
    override fun toString() = "RecorderProfile(credentials=redacted)"
}

enum class SettingsKind(val title: String, val channelScoped: Boolean, val writable: Boolean) {
    VIDEO("Video", true, true),
    NETWORK("Network", false, true),
    WIFI("Wi-Fi", false, true),
    EMAIL("Email", false, true),
    RECORDING("Recording schedule", true, true),
    MOTION("Motion detection", true, true),
    ALARM("Alarm inputs", true, true),
    CLOCK_LOCATION("Clock display and locale", false, true),
    GENERAL("General", false, true),
    SYSTEM_INFO("System information", false, false),
    STORAGE_INFO("Storage", false, false),
}

data class SettingsSnapshot(val kind: SettingsKind, val channel: Int, val name: String, val value: JsonElement)

enum class PtzCommand(val title: String, internal val wireName: String) {
    UP("Up", "DirectionUp"), DOWN("Down", "DirectionDown"),
    LEFT("Left", "DirectionLeft"), RIGHT("Right", "DirectionRight"),
    UP_LEFT("Up left", "DirectionLeftUp"), DOWN_LEFT("Down left", "DirectionLeftDown"),
    UP_RIGHT("Up right", "DirectionRightUp"), DOWN_RIGHT("Down right", "DirectionRightDown"),
    ZOOM_IN("Zoom in", "ZoomTile"), ZOOM_OUT("Zoom out", "ZoomWide"),
    FOCUS_NEAR("Focus near", "FocusNear"), FOCUS_FAR("Focus far", "FocusFar"),
    IRIS_OPEN("Open iris", "IRISLarge"), IRIS_CLOSE("Close iris", "IRISSmall"),
}

data class Recording(
    val fileName: String,
    val channel: Int,
    val start: LocalDateTime,
    val end: LocalDateTime,
    val fileSize: Long,
    val isPicture: Boolean = false,
)
