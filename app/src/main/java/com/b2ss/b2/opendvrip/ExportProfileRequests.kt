package com.b2ss.b2.opendvrip

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Credentials stay in this process; an Intent carries only a one-use opaque token. */
internal class ExportProfileRequests {
    private val profiles = ConcurrentHashMap<String, RecorderProfile>()

    fun issue(profile: RecorderProfile): String = UUID.randomUUID().toString().also { profiles[it] = profile }
    fun consume(token: String?): RecorderProfile? = token?.let(profiles::remove)
    fun discard(token: String) { profiles.remove(token) }
}
