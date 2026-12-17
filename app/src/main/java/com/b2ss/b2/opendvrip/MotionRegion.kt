package com.b2ss.b2.opendvrip

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonPrimitive

internal data class MotionLayout(val columns: Int, val rows: Int, val flipX: Boolean = false, val flipY: Boolean = false) {
    init { require(columns in 1..32 && rows in 1..32) }

    fun row(y: Int): Int {
        require(y in 0 until rows)
        return if (flipY) rows - 1 - y else y
    }

    fun bit(x: Int): Long {
        require(x in 0 until columns)
        return 1L shl (if (flipX) columns - 1 - x else x)
    }
}

internal fun motionLayout(value: JsonElement?, channel: Int): MotionLayout? {
    val entry = when {
        value == null -> return null
        value.isJsonArray -> value.asJsonArray.elementAtOrNull(channel)
        else -> value
    } ?: return null
    if (!entry.isJsonObject) return null
    fun size(key: String) = entry.asJsonObject.get(key)?.takeIf { it.isJsonPrimitive }
        ?.asString?.toIntOrNull()?.takeIf { it in 1..32 }
    return MotionLayout(size("GridColumn") ?: return null, size("GridRow") ?: return null)
}

/** Edit a copy. Padding bits, unused rows and the spelling of unchanged masks must survive a round trip. */
internal class MotionRegion private constructor(private val source: JsonArray, private val masks: LongArray) {
    private val initial = masks.copyOf()

    fun enabled(layout: MotionLayout, x: Int, y: Int) = masks[layout.row(y)] and layout.bit(x) != 0L

    fun set(layout: MotionLayout, x: Int, y: Int, enabled: Boolean) {
        val row = layout.row(y)
        val bit = layout.bit(x)
        masks[row] = if (enabled) masks[row] or bit else masks[row] and bit.inv()
    }

    fun hasChanges() = !masks.contentEquals(initial)

    fun encode(): JsonArray = source.deepCopy().apply {
        for (row in masks.indices) {
            if (masks[row] == initial[row]) continue
            val old = source[row].asString
            val digits = masks[row].toString(16).padStart(old.length - 2, '0')
            val formatted = if (old.any { it in 'a'..'f' }) digits else digits.uppercase()
            set(row, JsonPrimitive(old.take(2) + formatted))
        }
    }

    companion object {
        private val hex = Regex("0[xX][0-9a-fA-F]{1,8}")
        fun parse(value: JsonElement): MotionRegion? {
            if (!value.isJsonArray || value.asJsonArray.size() != 32) return null
            val masks = LongArray(32)
            value.asJsonArray.forEachIndexed { row, field ->
                if (!field.isJsonPrimitive || !field.asJsonPrimitive.isString || !hex.matches(field.asString)) return null
                masks[row] = field.asString.drop(2).toLong(16)
            }
            return MotionRegion(value.asJsonArray, masks)
        }
    }
}
