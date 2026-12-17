package com.b2ss.b2.opendvrip

import org.junit.Test
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** Synthetic examples of supported settings, independent of recorder defaults. */
internal fun settingsFixture(kind: SettingsKind): JsonObject {
    fun obj(text: String) = JsonParser.parseString(text).asJsonObject
    fun schedule() = JsonArray().apply {
        repeat(7) { add(JsonArray().apply { repeat(6) { add("captured-string") } }) }
    }
    fun event() = obj("""{
        "AlarmInfo":"", "AlarmOutMask":"", "MatrixMask":"", "RecordMask":"",
        "ShowInfoMask":"", "SnapShotMask":"", "TourMask":"",
        "AlarmOutLatch":0,"EventLatch":0,"RecordLatch":0,
        "AlarmOutEnable":false,"BeepEnable":false,"FTPEnable":false,"LogEnable":false,
        "MailEnable":false,"MatrixEnable":false,"MessageEnable":false,"MsgtoNetEnable":false,
        "MultimediaMsgEnable":false,"PtzEnable":false,"RecordEnable":false,"ShortMsgEnable":false,
        "ShowInfo":false,"SnapEnable":false,"TipEnable":false,"TourEnable":false,"VoiceEnable":false
    }""").apply {
        add("TimeSection", schedule())
        add("PtzLink", JsonArray().apply { repeat(32) { add(obj("""{"p":["captured-string",0]}""").get("p")) } })
    }
    return when (kind) {
        SettingsKind.VIDEO -> JsonObject().apply {
            for (name in listOf("MainFormat", "ExtraFormat")) add(name, obj("""{
                "AudioEnable":false,"VideoEnable":true,
                "Audio":{"BitRate":0,"MaxVolume":0,"SampleRate":8000},
                "Video":{"BitRate":1000,"BitRateControl":"captured-string","Compression":"captured-string",
                    "FPS":25,"GOP":50,"Quality":1,"Resolution":"captured-string"}
            }"""))
        }
        SettingsKind.GENERAL -> obj("""{"AutoLogOut":0,"LocalNo":0,"SnapInterval":0,
            "MachineName":"test","OverWrite":"captured-string","VideoOutPut":"captured-string"}""")
        SettingsKind.NETWORK -> obj("""{
            "GateWay":"0x0100007f","HostIP":"0x0100007f","HostName":"recorder","MAC":"",
            "MonMode":"captured-string","Submask":"0x00ffffff","TransferPlan":"captured-string",
            "HttpPort":80,"MaxBps":0,"SSLPort":443,"TCPMaxConn":4,"TCPPort":34567,
            "UDPPort":34568,"UseHSDownLoad":false
        }""")
        SettingsKind.WIFI -> obj("""{
            "Auth":"captured-string","EncrypType":"captured-string","GateWay":"","HostIP":"",
            "Keys":"secret-fixture","NetType":"captured-string","SSID":"test","Submask":"",
            "Channel":0,"KeyType":0,"Enable":false
        }""")
        SettingsKind.EMAIL -> obj("""{
            "Enable":false,"UseSSL":false,"SendAddr":"","Title":"",
            "MailServer":{"Address":"","Name":"","Password":"secret-fixture","UserName":"","Port":25,"Anonymity":false},
            "Recievers":["","","","",""],"Schedule":["captured-string","captured-string"]
        }""")
        SettingsKind.RECORDING -> obj("""{"PreRecord":0,"PacketLength":60,"RecordMode":"captured-string","Redundancy":false}""").apply {
            add("TimeSection", schedule()); add("Mask", schedule())
        }
        SettingsKind.MOTION -> obj("""{"Enable":false,"Level":0}""").apply {
            add("EventHandler", event())
            add("Region", JsonArray().apply { repeat(32) { add("captured-string") } })
        }
        SettingsKind.ALARM -> obj("""{"Enable":false,"SensorType":"captured-string"}""").apply { add("EventHandler", event()) }
        SettingsKind.CLOCK_LOCATION -> obj("""{
            "DSTRule":"captured-string","DateFormat":"captured-string","DateSeparator":"-",
            "Language":"captured-string","TimeFormat":"captured-string","VideoFormat":"captured-string","WorkDay":0,
            "DSTStart":{"Day":0,"Hour":0,"Minute":0,"Month":0,"Week":0,"Year":0},
            "DSTEnd":{"Day":0,"Hour":0,"Minute":0,"Month":0,"Week":0,"Year":0}
        }""")
        else -> error("No fixture for this validator")
    }
}

class SettingsValidationTests {
    @Test
    fun `validation preserves supported settings and rejects invalid fields`() {
        val kinds = listOf(SettingsKind.VIDEO, SettingsKind.GENERAL, SettingsKind.NETWORK, SettingsKind.WIFI, SettingsKind.EMAIL, SettingsKind.RECORDING,
            SettingsKind.MOTION, SettingsKind.ALARM, SettingsKind.CLOCK_LOCATION)
        var cases = 0
        fun rejected(kind: SettingsKind, value: JsonElement) {
            val error = runCatching { validateSettings(kind, value) }.exceptionOrNull()
            check(error is IllegalArgumentException) { "Malformed $kind must be rejected; received $error" }
            check("secret-fixture" !in error.message.orEmpty()) { "Validation must not echo credentials" }
            cases++
        }
        for (kind in kinds) {
            val value = settingsFixture(kind).apply {
                add("VendorExtension", JsonParser.parseString("""{"Keep":[null,true,"text",1.25]}"""))
            }
            val before = value.deepCopy()
            validateSettings(kind, value)
            check(value == before) { "Validation must preserve returned unknown fields" }
            cases++
            rejected(kind, JsonNull.INSTANCE)
            rejected(kind, JsonArray())
        }
        for ((kind, field) in listOf(SettingsKind.NETWORK to "TCPPort", SettingsKind.WIFI to "Keys",
            SettingsKind.EMAIL to "MailServer", SettingsKind.RECORDING to "Mask", SettingsKind.MOTION to "EventHandler",
            SettingsKind.ALARM to "SensorType", SettingsKind.CLOCK_LOCATION to "DSTStart")) {
            rejected(kind, settingsFixture(kind).apply { remove(field) })
        }
        for (invalid in listOf(JsonPrimitive(1.5), JsonPrimitive(2147483648L), JsonPrimitive(-2147483649L),
            JsonPrimitive("1"), JsonPrimitive(true), JsonNull.INSTANCE, JsonPrimitive(Double.NaN))) {
            rejected(SettingsKind.NETWORK, settingsFixture(SettingsKind.NETWORK).apply { add("TCPPort", invalid) })
        }
        // The schema proves signed integer representation, not vendor-specific semantic ranges.
        validateSettings(SettingsKind.NETWORK, settingsFixture(SettingsKind.NETWORK).apply { addProperty("MaxBps", Int.MIN_VALUE) })
        validateSettings(SettingsKind.NETWORK, settingsFixture(SettingsKind.NETWORK).apply { addProperty("MaxBps", Int.MAX_VALUE) })
        rejected(SettingsKind.WIFI, settingsFixture(SettingsKind.WIFI).apply { addProperty("Enable", "true") })
        rejected(SettingsKind.WIFI, settingsFixture(SettingsKind.WIFI).apply { addProperty("Keys", "secret-fixture\u0000suffix") })
        rejected(SettingsKind.EMAIL, settingsFixture(SettingsKind.EMAIL).apply {
            getAsJsonObject("MailServer").addProperty("Anonymity", 0)
        })
        rejected(SettingsKind.EMAIL, settingsFixture(SettingsKind.EMAIL).apply { getAsJsonArray("Recievers").remove(4) })
        rejected(SettingsKind.EMAIL, settingsFixture(SettingsKind.EMAIL).apply { getAsJsonArray("Schedule").set(0, JsonPrimitive(1)) })
        rejected(SettingsKind.RECORDING, settingsFixture(SettingsKind.RECORDING).apply { getAsJsonArray("TimeSection").remove(6) })
        rejected(SettingsKind.RECORDING, settingsFixture(SettingsKind.RECORDING).apply { getAsJsonArray("Mask")[0].asJsonArray.add(1) })
        rejected(SettingsKind.RECORDING, settingsFixture(SettingsKind.RECORDING).apply { getAsJsonArray("TimeSection")[0].asJsonArray.set(0, JsonNull.INSTANCE) })
        rejected(SettingsKind.MOTION, settingsFixture(SettingsKind.MOTION).apply { getAsJsonArray("Region").remove(31) })
        rejected(SettingsKind.MOTION, settingsFixture(SettingsKind.MOTION).apply { getAsJsonArray("Region").set(0, JsonPrimitive(1)) })
        rejected(SettingsKind.ALARM, settingsFixture(SettingsKind.ALARM).apply {
            getAsJsonObject("EventHandler").getAsJsonArray("PtzLink")[0].asJsonArray.set(1, JsonPrimitive("1"))
        })
        rejected(SettingsKind.ALARM, settingsFixture(SettingsKind.ALARM).apply { getAsJsonObject("EventHandler").remove("MailEnable") })
        rejected(SettingsKind.CLOCK_LOCATION, settingsFixture(SettingsKind.CLOCK_LOCATION).apply {
            getAsJsonObject("DSTEnd").addProperty("Year", 0.1)
        })
        rejected(SettingsKind.SYSTEM_INFO, JsonObject())
        rejected(SettingsKind.VIDEO, settingsFixture(SettingsKind.VIDEO).apply {
            getAsJsonObject("MainFormat").getAsJsonObject("Video").addProperty("FPS", 25.1)
        })
        rejected(SettingsKind.GENERAL, settingsFixture(SettingsKind.GENERAL).apply { addProperty("MachineName", "test\u0000suffix") })
        validateSettings(SettingsKind.VIDEO, settingsFixture(SettingsKind.VIDEO).apply {
            getAsJsonObject("MainFormat").getAsJsonObject("Audio").addProperty("MaxVolume", -1)
        })
        for ((kind, path) in listOf(SettingsKind.VIDEO to "MainFormat.Video.FPS", SettingsKind.GENERAL to "MachineName",
            SettingsKind.NETWORK to "TCPPort", SettingsKind.WIFI to "Keys", SettingsKind.EMAIL to "MailServer.Password",
            SettingsKind.EMAIL to "Recievers/5", SettingsKind.RECORDING to "TimeSection/7/6",
            SettingsKind.MOTION to "Region/32", SettingsKind.ALARM to "EventHandler.PtzLink/32/2",
            SettingsKind.MOTION to "EventHandler.TimeSection/1/1", SettingsKind.CLOCK_LOCATION to "DSTEnd.Year")) {
            check(isEditableSetting(kind, path)) { "Verified field is read-only: $kind $path" }
            check(!isEditableSetting(kind, "$path.Unknown"))
            cases += 2
        }
        for ((kind, path) in listOf(SettingsKind.VIDEO to "MainFormat.Video.Unknown", SettingsKind.EMAIL to "MailServer",
            SettingsKind.EMAIL to "Recievers/6", SettingsKind.RECORDING to "TimeSection/0/1",
            SettingsKind.MOTION to "Region/33", SettingsKind.ALARM to "EventHandler.PtzLink/1/3",
            SettingsKind.MOTION to "EventHandler.TimeSection/01/1", SettingsKind.CLOCK_LOCATION to "DSTEnd.Unknown",
            SettingsKind.SYSTEM_INFO to "SerialNo", SettingsKind.GENERAL to "MachineName\n")) {
            check(!isEditableSetting(kind, path)) { "Unmapped field is editable: $kind $path" }
            cases++
        }
    }
}
