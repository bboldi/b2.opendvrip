package com.b2ss.b2.opendvrip

import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import java.util.Locale

/** Keep touch coordinates and playback controls stationary while scaling only the media. */
internal fun FrameLayout.enableMediaZoom(media: View, zoom: Button, onTap: (() -> Unit)? = null) {
    val touch = View(context)
    addView(touch, FrameLayout.LayoutParams(-1, -1))
    if (onTap != null) {
        touch.contentDescription = "Show or hide playback controls"
        touch.setOnClickListener { onTap() }
    }
    fun transform(scale: Float, x: Float, y: Float, dx: Float = 0f, dy: Float = 0f) {
        val next = scale.coerceIn(1f, 5f)
        val ratio = next / media.scaleX
        val image = (media as? ImageView)?.drawable
        val size = if (image != null && image.intrinsicWidth > 0 && image.intrinsicHeight > 0)
            fittedVideoSize(width, height, image.intrinsicWidth.toDouble() / image.intrinsicHeight)
        else media.width to media.height
        media.translationX = zoomOffset(media.translationX, x, dx, width, size.first, next, ratio)
        media.translationY = zoomOffset(media.translationY, y, dy, height, size.second, next, ratio)
        media.scaleX = next
        media.scaleY = next
        val label = String.format(Locale.ROOT, "%.1f×", next).replace(".0×", "×")
        if (zoom.text != label) zoom.text = label
        zoom.contentDescription = "Digital zoom $label. " + if (next >= 5f) "Reset zoom" else "Zoom in"
    }
    zoom.setOnClickListener {
        val scale = media.scaleX
        transform(if (scale >= 5f) 1f else scale + 1f, width / 2f, height / 2f)
    }
    media.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        transform(media.scaleX, width / 2f, height / 2f)
    }
    val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            transform(media.scaleX * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }
    val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapConfirmed(e: MotionEvent) = touch.isAttachedToWindow && touch.performClick()
        override fun onDoubleTap(e: MotionEvent): Boolean {
            transform(if (media.scaleX > 1f) 1f else 2f, e.x, e.y)
            return true
        }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (media.scaleX > 1f && e2.pointerCount == 1) transform(media.scaleX, e2.x, e2.y, -distanceX, -distanceY)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }
    touch.setOnTouchListener { _, event ->
        pinch.onTouchEvent(event)
        taps.onTouchEvent(event)
        true
    }
}
