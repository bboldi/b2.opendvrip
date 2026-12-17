package com.b2ss.b2.opendvrip

import org.junit.Test
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

class SettingsEditorUiTests {
    @Test
    fun `settings display, field limits and secret masking`() {
        fun rejected(value: com.google.gson.JsonElement) {
            check(runCatching { requireSafeSettingsTree(value) }.exceptionOrNull() is IllegalArgumentException)
        }
        check(displayAddress("GateWay", "0x0100007f") == "127.0.0.1")
        check(displayAddress("Submask", "0x00ffffff") == "255.255.255.0")
        check(displayAddress("HostIP", "0X0A0200C0") == "192.0.2.10")
        check(displayAddress("HostIP", "192.0.2.2") == null)
        check(displayAddress("Unknown", "0x0100007f") == null)
        check(recorderAddress("192.0.2.10", "0X0A0200c0") == "0X0A0200c0")
        check(recorderAddress("192.0.2.1", "0x0100007f") == "0x010200c0")
        for (bad in listOf("", "256.1.1.1", "1.2.3", "1.2.03.4", "-1.0.0.1", "1.2.3.x"))
            check(recorderAddress(bad, "0x0100007f") == null)
        check(settingGroup(SettingsKind.ALARM, "EventHandler", "MailEnable") == "Alarm actions")
        check(settingGroup(SettingsKind.ALARM, "EventHandler", "RecordMask") == "Advanced values")
        check(settingGroup(SettingsKind.NETWORK, "", "GateWay") == null)
        check(arrayLabel("EventHandler.TimeSection/2", 3) == "Period 4")
        check(arrayLabel("EventHandler.PtzLink", 31) == "PTZ link 32")
        val normal = JsonObject().apply {
            addProperty("Enabled", true)
            add("Schedule", JsonArray().apply { repeat(7) { add(JsonArray().apply { repeat(6) { add("00:00-23:59") } }) } })
        }
        val before = normal.toString()
        requireSafeSettingsTree(normal)
        check(before == normal.toString()) { "Checking UI limits must not change recorder values" }
        val maximum = JsonArray().apply { repeat(2999) { add(it) } }
        requireSafeSettingsTree(maximum)
        rejected(JsonArray().apply { repeat(3000) { add(it) } })
        fun nested(depth: Int): com.google.gson.JsonElement {
            var item: com.google.gson.JsonElement = JsonPrimitive(true)
            repeat(depth) { item = JsonArray().apply { add(item) } }
            return item
        }
        requireSafeSettingsTree(nested(16))
        rejected(nested(17))
        requireSafeSettingsTree(JsonPrimitive("x".repeat(4096)))
        rejected(JsonPrimitive("x".repeat(4097)))
        rejected(JsonObject().apply { addProperty("x".repeat(257), true) })
        check(isSecretSetting("MailServer.Password"))
        check(isSecretSetting("Keys"))
        check(isSecretSetting("Keys/1"))
        check(isSecretSetting("Network.Wifi.Keys"))
        check(isSecretSetting("ApiToken"))
        check(!isSecretSetting("KeyType"))
        check(!isSecretSetting("KeyframeInterval"))
    }
}
