package com.b2ss.b2.opendvrip

import com.google.gson.JsonElement
import java.util.ArrayDeque

/** Bound untrusted recorder data before recursive copies or Android view creation. */
internal fun requireSafeSettingsTree(value: JsonElement) {
    val pending = ArrayDeque<Pair<JsonElement, Int>>()
    pending.add(value to 0)
    var count = 0
    while (pending.isNotEmpty()) {
        val (item, depth) = pending.removeLast()
        require(++count <= 3000 && depth <= 16) { "This settings response is too large or deeply nested to display safely." }
        when {
            item.isJsonObject -> item.asJsonObject.entrySet().forEach { (name, child) ->
                require(name.length <= 256) { "The recorder returned an unusually long setting name." }
                require(pending.size + count < 3000) { "This settings response has too many fields to display safely." }
                pending.add(child to depth + 1)
            }
            item.isJsonArray -> item.asJsonArray.forEach { child ->
                require(pending.size + count < 3000) { "This settings response has too many fields to display safely." }
                pending.add(child to depth + 1)
            }
            item.isJsonPrimitive -> require(item.asString.length <= 4096) {
                "The recorder returned a setting value that is too long to edit safely."
            }
        }
    }
}

internal fun isSecretSetting(path: String): Boolean =
    path.contains(Regex("password|passwd|pwd|secret|token", RegexOption.IGNORE_CASE)) ||
        path.split('.', '/').any { it.equals("Keys", ignoreCase = true) }

private val hexAddress = Regex("0[xX][0-9a-fA-F]{8}")

internal fun displayAddress(path: String, value: String): String? {
    if (path !in listOf("GateWay", "HostIP", "Submask") || !hexAddress.matches(value)) return null
    return value.drop(2).chunked(2).reversed().joinToString(".") { it.toInt(16).toString() }
}

internal fun recorderAddress(input: String, original: String): String? {
    val parts = input.split('.')
    if (parts.size != 4 || parts.any { it.toIntOrNull() !in 0..255 || it.toInt().toString() != it }) return null
    val hex = parts.reversed().joinToString("") { it.toInt().toString(16).padStart(2, '0') }
    if (hex.equals(original.drop(2), ignoreCase = true)) return original
    return original.take(2) + if (original.any { it in 'A'..'F' }) hex.uppercase() else hex
}

internal fun settingGroup(kind: SettingsKind, path: String, key: String): String? = when {
    path == "EventHandler" -> when {
        key in listOf("TimeSection", "PtzLink") -> null
        key.endsWith("Enable") || key == "ShowInfo" -> "Alarm actions"
        key.endsWith("Latch") -> "Timing"
        else -> "Advanced values"
    }
    path.isNotEmpty() -> null
    kind == SettingsKind.NETWORK && key !in listOf("HostIP", "GateWay", "Submask", "HostName") ->
        if (key.endsWith("Port")) "Network ports" else "Advanced network settings"
    kind == SettingsKind.WIFI && key !in listOf("Enable", "SSID", "Keys") -> "Advanced Wi-Fi settings"
    else -> null
}

internal fun arrayLabel(path: String, index: Int): String {
    val field = path.substringAfterLast('.')
    val number = index + 1
    return when (field.substringBefore('/')) {
        "TimeSection", "Mask" -> if ('/' in field) "Period $number" else "Day $number"
        "PtzLink" -> if ('/' !in field) "PTZ link $number" else if (index == 0) "Action" else "Value $index"
        "Recievers" -> "Recipient $number"
        "Schedule" -> "Period $number"
        else -> "Entry $number"
    }
}
