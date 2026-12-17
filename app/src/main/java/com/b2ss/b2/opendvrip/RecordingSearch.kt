package com.b2ss.b2.opendvrip

import java.time.LocalDateTime

internal data class RecordingQuery(val host: String, val port: Int, val username: String,
    val channel: Int, val from: LocalDateTime, val to: LocalDateTime, val pictures: Boolean)

/** Results belong to one query; a cancelled or superseded request can never publish them. */
internal class RecordingSearch {
    var query: RecordingQuery? = null; private set
    var results: List<Recording>? = null; private set
    var loading = false; private set
    var error: String? = null; private set
    private var revision = 0

    fun select(value: RecordingQuery) {
        if (value == query) return
        cancel(); query = value; results = null; error = null
    }
    fun begin(value: RecordingQuery): Int {
        select(value); results = null; error = null; loading = true
        return ++revision
    }
    fun complete(token: Int, value: List<Recording>): Boolean {
        if (token != revision || !loading) return false
        results = value; loading = false; return true
    }
    fun fail(token: Int, message: String): Boolean {
        if (token != revision || !loading) return false
        error = message; loading = false; return true
    }
    fun cancel() { revision++; loading = false }
}

internal fun fittedVideoSize(width: Int, height: Int, aspect: Double): Pair<Int, Int> {
    require(aspect.isFinite() && aspect > 0)
    if (width <= 0 || height <= 0) return 0 to 0
    return if (width.toDouble() / height > aspect) (height * aspect).toInt().coerceAtLeast(1) to height
        else width to (width / aspect).toInt().coerceAtLeast(1)
}

// Keep the point under the fingers fixed and never pan beyond the fitted picture.
internal fun zoomOffset(offset: Float, focus: Float, drag: Float, viewport: Int, media: Int, scale: Float, ratio: Float): Float {
    val limit = ((media * scale - viewport) / 2f).coerceAtLeast(0f)
    return (offset * ratio + (focus - viewport / 2f) * (1f - ratio) + drag).coerceIn(-limit, limit)
}
