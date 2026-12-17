package com.b2ss.b2.opendvrip

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo

internal class MotionGridView(context: Context, private val region: MotionRegion, val grid: MotionLayout) : View(context) {
    private val paint = Paint().apply { strokeWidth = resources.displayMetrics.density }
    private var column = 0
    private var row = 0
    private var brush = false
    private var dragging = false

    init {
        isFocusable = true
        isClickable = true
        describeCell()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat() / grid.columns
        val h = height.toFloat() / grid.rows
        paint.style = Paint.Style.FILL
        for (y in 0 until grid.rows) for (x in 0 until grid.columns) {
            val left = x * w
            val top = y * h
            val enabled = region.enabled(grid, x, y)
            paint.color = if (enabled) 0x6600D68F else 0x73141B24
            canvas.drawRect(left, top, left + w, top + h, paint)
            if (enabled) {
                paint.color = Color.WHITE
                canvas.drawCircle(left + w / 2, top + h / 2, minOf(w, h) * .085f, paint)
            }
        }
        paint.color = 0x88FFFFFF.toInt()
        for (x in 0..grid.columns) canvas.drawLine(x * w, 0f, x * w, height.toFloat(), paint)
        for (y in 0..grid.rows) canvas.drawLine(0f, y * h, width.toFloat(), y * h, paint)
        if (isFocused || isAccessibilityFocused) {
            paint.style = Paint.Style.STROKE
            paint.color = Color.YELLOW
            canvas.drawRect(column * w, row * h, (column + 1) * w, (row + 1) * h, paint)
        }
    }

    private fun describeCell() {
        contentDescription = "Row ${row + 1}, column ${column + 1}, " +
            if (region.enabled(grid, column, row)) "monitored" else "ignored"
        invalidate()
    }

    override fun performClick(): Boolean {
        region.set(grid, column, row, !region.enabled(grid, column, row))
        describeCell()
        super.performClick()
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (width == 0 || height == 0) return false
        val x = (event.x * grid.columns / width).toInt().coerceIn(0, grid.columns - 1)
        val y = (event.y * grid.rows / height).toInt().coerceIn(0, grid.rows - 1)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                column = x; row = y; dragging = false
                brush = !region.enabled(grid, x, y)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (x != column || y != row) {
                    dragging = true
                    val steps = maxOf(kotlin.math.abs(x - column), kotlin.math.abs(y - row))
                    for (step in 0..steps) {
                        region.set(grid, column + (x - column) * step / steps, row + (y - row) * step / steps, brush)
                    }
                    column = x; row = y
                    describeCell()
                }
                if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    private fun move(x: Int, y: Int): Boolean {
        if (x !in 0 until grid.columns || y !in 0 until grid.rows) return false
        column = x; row = y
        describeCell()
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> move(column, row - 1)
        KeyEvent.KEYCODE_DPAD_DOWN -> move(column, row + 1)
        KeyEvent.KEYCODE_DPAD_LEFT -> move(column - 1, row)
        KeyEvent.KEYCODE_DPAD_RIGHT -> move(column + 1, row)
        else -> super.onKeyDown(keyCode, event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val delta = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        val next = row * grid.columns + column + delta
        return next >= 0 && move(next % grid.columns, next / grid.columns)
    }
}
