package com.b2ss.b2.opendvrip

import java.util.concurrent.atomic.AtomicInteger

/** Cancellation and final publication have one winner; MediaStore work never holds a UI-thread lock. */
internal class ExportGate {
    private val state = AtomicInteger(0)
    fun cancel() = state.compareAndSet(0, 1)
    fun claimCommit() = state.compareAndSet(0, 2)
    val publicationClaimed get() = state.get() == 2
    fun cancelForShutdown() = cancel() || !publicationClaimed
}
