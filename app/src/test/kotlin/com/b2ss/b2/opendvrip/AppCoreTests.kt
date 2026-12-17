package com.b2ss.b2.opendvrip

import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import java.time.LocalDateTime
import java.io.File
import com.b2ss.b2.opendvrip.protocol.MediaFrame
import com.b2ss.b2.opendvrip.protocol.MediaKind
import com.google.gson.JsonParser

class AppCoreTests {
    @Test
    fun `playback, clip timing, video parsing and profile encryption`() {
        val query = RecordingQuery("recorder", 34567, "viewer", 0,
            LocalDateTime.of(2026, 10, 23, 0, 0), LocalDateTime.of(2026, 10, 24, 0, 0), false)
        val search = RecordingSearch()
        val a = search.begin(query)
        val sample = Recording("a", 0, query.from, query.to, 100)
        check(search.complete(a, listOf(sample)))
        search.select(query.copy(channel = 1))
        check(search.results == null && !search.loading)
        val b = search.begin(query.copy(channel = 1))
        check(!search.complete(a, listOf(sample)) && search.loading)
        check(search.fail(b, "Timeout") && !search.loading)
        val retry = search.begin(query.copy(channel = 1))
        check(search.complete(retry, emptyList()) && search.results!!.isEmpty())
        val abandoned = search.begin(query)
        search.cancel()
        check(!search.fail(abandoned, "Late error") && !search.complete(abandoned, listOf(sample)))
        check(fittedVideoSize(1000, 1000, 4.0 / 3) == 1000 to 750)
        check(fittedVideoSize(1000, 1000, 16.0 / 9) == 1000 to 562)
        check(fittedVideoSize(2000, 600, 4.0 / 3) == 800 to 600)
        check(fittedVideoSize(0, 600, 4.0 / 3) == 0 to 0)
        check(runCatching { fittedVideoSize(10, 10, Double.NaN) }.isFailure)
        check(zoomOffset(0f, 750f, 0f, 1000, 1000, 2f, 2f) == -250f)
        check(zoomOffset(-250f, 750f, -800f, 1000, 1000, 2f, 1f) == -500f)
        check(zoomOffset(100f, 250f, 300f, 1000, 400, 2f, 1f) == 0f)
        check(zoomOffset(500f, 0f, 0f, 1000, 1000, 1f, 0.5f) == 0f)
        fun spsWithSar(extended: Boolean, sarWidth: Int = 12): ByteArray {
            val bits = StringBuilder()
            fun bit(value: Int, count: Int) { bits.append(value.toString(2).padStart(count, '0')) }
            fun ue(value: Int) { val b = (value + 1).toString(2); bits.append("0".repeat(b.length - 1)).append(b) }
            bit(66, 8); bit(0, 8); bit(30, 8); ue(0); ue(0); ue(0); ue(0); ue(1); bit(0, 1)
            ue(44); ue(35); bit(1, 1); bit(1, 1); bit(1, 1)
            ue(0); ue(8); ue(0); ue(0) // 720x576 cropped to 704x576
            bit(1, 1); bit(1, 1); bit(if (extended) 255 else 2, 8)
            if (extended) { bit(sarWidth, 16); bit(11, 16) }
            bit(0, 4); bit(1, 1)
            while (bits.length % 8 != 0) bits.append('0')
            val bytes = arrayListOf<Byte>(0x67)
            var zeros = 0
            bits.chunked(8).forEach {
                val v = it.toInt(2)
                if (zeros >= 2 && v <= 3) { bytes.add(3); zeros = 0 }
                bytes.add(v.toByte()); zeros = if (v == 0) zeros + 1 else 0
            }
            return bytes.toByteArray()
        }
        for (extended in listOf(false, true)) {
            val p = H264.parameters(spsWithSar(extended))
            check(p.width == 704 && p.height == 576 && p.sarWidth == 12 && p.sarHeight == 11)
            check(kotlin.math.abs(p.displayAspect - 4.0 / 3) < 0.0001)
        }
        check(runCatching { H264.parameters(spsWithSar(true, 0)) }.isFailure)
        val downloadHeader = ByteArray(1028).apply { "264DV".toByteArray().copyInto(this) }
        check(runCatching { com.b2ss.b2.opendvrip.protocol.XmMediaParser().feed(downloadHeader) }.isFailure)
        check(runCatching {
            val parser = com.b2ss.b2.opendvrip.protocol.XmMediaParser(true)
            parser.feed(downloadHeader.copyOf(1027)); parser.finish()
        }.isFailure)
        check(runCatching { com.b2ss.b2.opendvrip.protocol.XmMediaParser(true).feed(downloadHeader.copyOf().apply { this[1027] = 1 }) }.isFailure)
        val cancelledExport = ExportGate()
        check(cancelledExport.cancel() && !cancelledExport.claimCommit())
        val publishedExport = ExportGate()
        check(publishedExport.claimCommit() && !publishedExport.cancel())
        check(!publishedExport.claimCommit())
        check(G711.decode(byteArrayOf(0xd5.toByte(), 0x55, 0xaa.toByte(), 0x2a))
            .contentEquals(shortArrayOf(8, -8, 32256, -32256)))
        val packed = ((2026 - 2000) shl 26) or (10 shl 22) or (23 shl 17) or (15 shl 12) or (42 shl 6) or 31
        check(RecorderTime.decode(packed) == LocalDateTime.of(2026, 10, 23, 15, 42, 31))
        check(runCatching { RecorderTime.decode(0) }.isFailure)
        val clock = VideoClock(25.0)
        val firstTime = clock.next(packed)
        check(clock.next(null) - firstTime == 40_000L)
        check(clock.next(packed) > firstTime + 40_000L)
        check(runCatching { clock.next(packed - 10) }.isFailure)
        check(runCatching { VideoClock(0.0) }.isFailure)
        val claim = StreamCommands.live(0x12345678, 7, false, "Claim")
        check(claim == JsonParser.parseString("""{"Name":"OPMonitor","SessionID":"0x12345678","OPMonitor":{"Action":"Claim","Parameter":{"Channel":7,"CombinMode":"NONE","StreamType":"Extra1","TransMode":"TCP"}}}"""))
        check(StreamCommands.keepAlive(-1)["session_id"].asString == "0x0000ffffffff")
        check(StreamCommands.keepAlive(1)["session_id"].asString == "0x00000001")
        val clipFile = File.createTempFile("recorder-test-", ".frames")
        try {
            val start = RecorderTime.micros(RecorderTime.decode(packed))
            val clip = ClipSpool(clipFile, start + 300_000, start + 600_000)
            clip.use {
                it.beginFile(10.0)
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(1), true, packed, 0)))
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(2))))
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(3))))
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(4))))
                check(it.accept(MediaFrame(MediaKind.AUDIO, byteArrayOf(0xd5.toByte()))))
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(5))))
                check(it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(6))))
                check(!it.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(7))))
                check(it.reachedEnd && it.firstTimeUs == start && it.lastTimeUs == start + 500_000)
            }
            val entries = ArrayList<ClipEntry>()
            readClip(clipFile) { entries.add(it) }
            check(entries.filter { it.video }.map { it.data.single() } == (1..6).map { it.toByte() })
            check(entries.single { !it.video }.timeUs == start + 300_000)
            check(entries.first().key) { "Export must begin at a decodable keyframe" }
            clipFile.appendBytes(byteArrayOf(1))
            check(runCatching { readClip(clipFile) {} }.isFailure) { "Truncated local spool must never be accepted" }
            ClipSpool(clipFile, start, start + 5_000_000).use { overlap ->
                overlap.beginFile(10.0)
                overlap.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(1), true, packed, 0))
                overlap.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(2), true, packed + 1, 0))
                overlap.beginFile(10.0)
                overlap.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(3), true, packed + 1, 0))
                overlap.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(4)))
                overlap.accept(MediaFrame(MediaKind.VIDEO, byteArrayOf(5), true, packed + 2, 0))
                check(overlap.hasGaps) { "Skipped overlap must be disclosed in export completeness" }
            }
            val times = ArrayList<Long>()
            readClip(clipFile) { if (it.video) times.add(it.timeUs) }
            check(times.zipWithNext().all { (a, b) -> b > a }) { "Overlapping files must not produce duplicate video timestamps" }
        } finally { clipFile.delete() }
        fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // Generated with libx264: black 640x360/25 baseline and 1920x1080/30 high.
        val baseline = hex("6742c01ed900a02ff97011000003000100000300320f162e48")
        val high = hex("67640028acd940780227e5c044000003000400000300f03c60c658")
        // libx264 force-cfr=1; FFmpeg trace_headers independently confirms the fixed-rate flag.
        val fixed = hex("6742c01ed900a02ff97011000003000100000300328f162e48")
        val small = H264.parameters(baseline)
        check(small.width == 640 && small.height == 360 && small.framesPerSecond == null)
        val large = H264.parameters(high)
        check(large.width == 1920 && large.height == 1080 && large.framesPerSecond == null)
        check(H264.parameters(fixed).framesPerSecond == 25.0)
        val mixed = byteArrayOf(0, 0, 0, 1) + baseline + byteArrayOf(0, 0, 1) + hex("68cb83cb20")
        val units = H264.nalUnits(mixed)
        check(units.size == 2 && units[0].contentEquals(baseline) && units[1][0] == 0x68.toByte())
        check(H264.sample(listOf(baseline, byteArrayOf(0x68, 0), byteArrayOf(0x65, 0xb0.toByte())))
            .contentEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0xb0.toByte())))
        check(runCatching { H264.sample(listOf(byteArrayOf(0x41, 0xa0.toByte()))) }.isFailure)
        for (bad in listOf(byteArrayOf(), byteArrayOf(0x67), baseline.copyOf(8), ByteArray(256) { 0 })) {
            check(runCatching { H264.parameters(bad) }.isFailure)
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val plaintext = "recorder-password-fixture".toByteArray()
        val first = ProfileCrypto.encrypt(key, plaintext)
        val second = ProfileCrypto.encrypt(key, plaintext)
        check(!first.contentEquals(second)) { "Each save must use a fresh nonce" }
        check(ProfileCrypto.decrypt(key, first).contentEquals(plaintext))
        check(!String(first, Charsets.ISO_8859_1).contains(String(plaintext)))
        val tampered = first.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        try {
            ProfileCrypto.decrypt(key, tampered)
            error("Modified saved credentials must be rejected")
        } catch (_: AEADBadTagException) { }
        val anotherKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        try {
            ProfileCrypto.decrypt(anotherKey, first)
            error("A different key must not unlock credentials")
        } catch (_: AEADBadTagException) { }
        for (invalid in listOf(byteArrayOf(), byteArrayOf(1), ByteArray(30))) {
            check(runCatching { ProfileCrypto.decrypt(key, invalid) }.isFailure)
        }
    }
}
