package com.b2ss.b2.opendvrip

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Validate recorder settings without changing vendor-specific fields.
 * Enum meanings and device-supported numeric ranges remain capability/hardware questions.
 */
internal fun validateSettings(kind: SettingsKind, value: JsonElement) {
    val fields = SettingFields(requireSettingsObject(value, kind.title), kind.title)
    when (kind) {
        SettingsKind.VIDEO -> {
            for (name in listOf("MainFormat", "ExtraFormat")) {
                fields.objectField(name).apply {
                    booleans("AudioEnable", "VideoEnable")
                    objectField("Audio").integers("BitRate", "MaxVolume", "SampleRate")
                    objectField("Video").apply {
                        integers("BitRate", "FPS", "GOP", "Quality")
                        strings("BitRateControl", "Compression", "Resolution")
                    }
                }
            }
        }
        SettingsKind.GENERAL -> {
            fields.integers("AutoLogOut", "LocalNo", "SnapInterval")
            fields.strings("MachineName", "OverWrite", "VideoOutPut")
        }
        SettingsKind.NETWORK -> {
            fields.strings("GateWay", "HostIP", "HostName", "MAC", "MonMode", "Submask", "TransferPlan")
            fields.integers("HttpPort", "MaxBps", "SSLPort", "TCPMaxConn", "TCPPort", "UDPPort")
            fields.booleans("UseHSDownLoad")
        }
        SettingsKind.WIFI -> {
            fields.strings("Auth", "EncrypType", "GateWay", "HostIP", "Keys", "NetType", "SSID", "Submask")
            fields.integers("Channel", "KeyType")
            fields.booleans("Enable")
        }
        SettingsKind.EMAIL -> {
            fields.booleans("Enable", "UseSSL")
            fields.strings("SendAddr", "Title")
            fields.objectField("MailServer").apply {
                strings("Address", "Name", "Password", "UserName")
                integers("Port")
                booleans("Anonymity")
            }
            fields.stringArray("Recievers", 5) // Spelling required by the recorder.
            fields.stringArray("Schedule", 2)
        }
        SettingsKind.RECORDING -> {
            fields.schedule("TimeSection")
            fields.schedule("Mask")
            fields.integers("PreRecord", "PacketLength")
            fields.strings("RecordMode")
            fields.booleans("Redundancy")
        }
        SettingsKind.MOTION -> {
            fields.booleans("Enable")
            fields.integers("Level")
            fields.stringArray("Region", 32)
            fields.objectField("EventHandler").eventHandler()
        }
        SettingsKind.ALARM -> {
            fields.booleans("Enable")
            fields.strings("SensorType")
            fields.objectField("EventHandler").eventHandler()
        }
        SettingsKind.CLOCK_LOCATION -> {
            fields.strings("DSTRule", "DateFormat", "DateSeparator", "Language", "TimeFormat", "VideoFormat")
            fields.integers("WorkDay")
            for (name in listOf("DSTStart", "DSTEnd")) {
                fields.objectField(name).integers("Day", "Hour", "Minute", "Month", "Week", "Year")
            }
        }
        else -> throw IllegalArgumentException("${kind.title} is not supported by this settings validator")
    }
}

/** Primitive-leaf path: dotted objects and one-based array indexes separated by '/'. */
internal fun isEditableSetting(kind: SettingsKind, path: String): Boolean =
    editableSettingsPaths[kind]?.any { it.matches(path) } == true

private val eventPaths = listOf(
    "EventHandler\\.(AlarmInfo|AlarmOutMask|MatrixMask|RecordMask|ShowInfoMask|SnapShotMask|TourMask|" +
        "AlarmOutLatch|EventLatch|RecordLatch|AlarmOutEnable|BeepEnable|FTPEnable|LogEnable|MailEnable|" +
        "MatrixEnable|MessageEnable|MsgtoNetEnable|MultimediaMsgEnable|PtzEnable|RecordEnable|ShortMsgEnable|" +
        "ShowInfo|SnapEnable|TipEnable|TourEnable|VoiceEnable)",
    "EventHandler\\.TimeSection/[1-7]/[1-6]",
    "EventHandler\\.PtzLink/([1-9]|[12][0-9]|3[0-2])/[12]",
)

private val editableSettingsPaths = mapOf(
    SettingsKind.VIDEO to listOf("(MainFormat|ExtraFormat)\\.(AudioEnable|VideoEnable|" +
        "Audio\\.(BitRate|MaxVolume|SampleRate)|Video\\.(BitRate|BitRateControl|Compression|FPS|GOP|Quality|Resolution))"),
    SettingsKind.GENERAL to listOf("AutoLogOut|LocalNo|SnapInterval|MachineName|OverWrite|VideoOutPut"),
    SettingsKind.NETWORK to listOf("GateWay|HostIP|HostName|MAC|MonMode|Submask|TransferPlan|HttpPort|MaxBps|" +
        "SSLPort|TCPMaxConn|TCPPort|UDPPort|UseHSDownLoad"),
    SettingsKind.WIFI to listOf("Auth|EncrypType|GateWay|HostIP|Keys|NetType|SSID|Submask|Channel|KeyType|Enable"),
    SettingsKind.EMAIL to listOf("Enable|UseSSL|SendAddr|Title", "MailServer\\.(Address|Name|Password|UserName|Port|Anonymity)",
        "Recievers/[1-5]", "Schedule/[12]"),
    SettingsKind.RECORDING to listOf("PreRecord|PacketLength|RecordMode|Redundancy", "(TimeSection|Mask)/[1-7]/[1-6]"),
    SettingsKind.MOTION to (listOf("Enable|Level", "Region/([1-9]|[12][0-9]|3[0-2])") + eventPaths),
    SettingsKind.ALARM to (listOf("Enable|SensorType") + eventPaths),
    SettingsKind.CLOCK_LOCATION to listOf("DSTRule|DateFormat|DateSeparator|Language|TimeFormat|VideoFormat|WorkDay",
        "(DSTStart|DSTEnd)\\.(Day|Hour|Minute|Month|Week|Year)"),
).mapValues { (_, patterns) -> patterns.map(::Regex) }

private class SettingFields(private val body: JsonObject, private val path: String) {
    fun strings(vararg names: String) = names.forEach { requireSettingsString(body.get(it), "$path.$it") }
    fun integers(vararg names: String) = names.forEach { requireSettingsInteger(body.get(it), "$path.$it") }
    fun booleans(vararg names: String) = names.forEach { name ->
        val field = body.get(name)
        require(field != null && field.isJsonPrimitive && field.asJsonPrimitive.isBoolean) {
            "$path.$name must remain a boolean"
        }
    }

    fun objectField(name: String) = SettingFields(requireSettingsObject(body.get(name), "$path.$name"), "$path.$name")

    fun stringArray(name: String, size: Int) {
        val array = requireSettingsArray(body.get(name), size, "$path.$name")
        array.forEachIndexed { index, item -> requireSettingsString(item, "$path.$name[$index]") }
    }

    fun schedule(name: String) {
        val days = requireSettingsArray(body.get(name), 7, "$path.$name")
        days.forEachIndexed { day, item ->
            val sections = requireSettingsArray(item, 6, "$path.$name[$day]")
            sections.forEachIndexed { section, text -> requireSettingsString(text, "$path.$name[$day][$section]") }
        }
    }

    fun eventHandler() {
        strings("AlarmInfo", "AlarmOutMask", "MatrixMask", "RecordMask", "ShowInfoMask", "SnapShotMask", "TourMask")
        integers("AlarmOutLatch", "EventLatch", "RecordLatch")
        booleans("AlarmOutEnable", "BeepEnable", "FTPEnable", "LogEnable", "MailEnable", "MatrixEnable",
            "MessageEnable", "MsgtoNetEnable", "MultimediaMsgEnable", "PtzEnable", "RecordEnable",
            "ShortMsgEnable", "ShowInfo", "SnapEnable", "TipEnable", "TourEnable", "VoiceEnable")
        schedule("TimeSection")
        val links = requireSettingsArray(body.get("PtzLink"), 32, "$path.PtzLink")
        links.forEachIndexed { index, item ->
            val pair = requireSettingsArray(item, 2, "$path.PtzLink[$index]")
            requireSettingsString(pair[0], "$path.PtzLink[$index][0]")
            requireSettingsInteger(pair[1], "$path.PtzLink[$index][1]")
        }
    }
}

private fun requireSettingsObject(value: JsonElement?, path: String): JsonObject {
    require(value != null && value.isJsonObject) { "$path must remain an object" }
    return value.asJsonObject
}

private fun requireSettingsArray(value: JsonElement?, size: Int, path: String): JsonArray {
    require(value != null && value.isJsonArray && value.asJsonArray.size() == size) {
        "$path must retain its observed $size entries"
    }
    return value.asJsonArray
}

private fun requireSettingsString(value: JsonElement?, path: String) {
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) { "$path must remain a string" }
    // A recorder may truncate strings at the first NUL.
    require('\u0000' !in value.asString) { "$path cannot contain a NUL character" }
}

private fun requireSettingsInteger(value: JsonElement?, path: String) {
    require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "$path must remain a 32-bit integer" }
    try { value.asBigDecimal.intValueExact() }
    catch (_: ArithmeticException) { throw IllegalArgumentException("$path must remain a 32-bit integer") }
    catch (_: NumberFormatException) { throw IllegalArgumentException("$path must remain a 32-bit integer") }
}
