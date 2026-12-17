package com.b2ss.b2.opendvrip

import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class ExportRequestTests {
    @Test
    fun `export profile ownership and cancellation races`() {
        val requests = ExportProfileRequests()
        val first = RecorderProfile("192.0.2.10", 34567, "original-user", "original-secret")
        val changed = first.copy(host = "192.0.2.11", password = "changed-secret")
        val token = requests.issue(first)
        val other = requests.issue(changed)
        check(token != other && "original-secret" !in token && "original-user" !in token)
        check(requests.consume(token) == first) { "Changing the active profile must not retarget an existing export request" }
        check(requests.consume(token) == null) { "Profile tokens must be one-use" }
        check(requests.consume(other) == changed)
        check(requests.consume(null) == null && requests.consume("expired-or-foreign-token") == null)
        val revoked = requests.issue(first)
        requests.discard(revoked)
        check(requests.consume(revoked) == null)
        check(ExportProfileRequests().consume(requests.issue(first)) == null) { "A restarted process cannot recover an in-memory credential token" }

        val contested = requests.issue(first)
        val start = CountDownLatch(1)
        val winners = AtomicInteger()
        val consumers = List(8) { thread {
            check(start.await(2, TimeUnit.SECONDS))
            if (requests.consume(contested) != null) winners.incrementAndGet()
        } }
        start.countDown(); consumers.forEach { it.join(2_000); check(!it.isAlive) }
        check(winners.get() == 1)

        repeat(64) {
            val gate = ExportGate()
            val go = CountDownLatch(1)
            var committed = false
            var stopWorker = false
            val publisher = thread { check(go.await(2, TimeUnit.SECONDS)); committed = gate.claimCommit() }
            val destroyer = thread { check(go.await(2, TimeUnit.SECONDS)); stopWorker = gate.cancelForShutdown() }
            go.countDown(); publisher.join(2_000); destroyer.join(2_000)
            check(!publisher.isAlive && !destroyer.isAlive)
            check(committed != stopWorker) { "Shutdown must not interrupt a winning publication or allow a cancelled commit" }
            check(!gate.claimCommit())
        }
        val cancelled = ExportGate()
        check(cancelled.cancel() && cancelled.cancelForShutdown())
        val published = ExportGate()
        check(published.claimCommit() && !published.cancelForShutdown())
    }
}
