package com.cookie.media

import java.time.Duration
import java.time.Instant

interface ObjectStorage {
    fun signPut(key: String, type: String, size: Long, ttl: Duration): SignedPut
    fun signGet(key: String, ttl: Duration): SignedGet
    fun verify(key: String, type: String, size: Long): Boolean
    fun read(key: String, size: Long): ByteArray
    fun write(key: String, content: ByteArray, type: String)
    fun delete(key: String)
    fun listReady(token: String?, before: java.time.Instant): ReadyPage
}

data class ReadyPage(val keys: List<String>, val nextToken: String?)

class InvalidListCursor : RuntimeException()

data class SignedGet(val url: String, val expiresAt: Instant) {
    override fun toString() = "SignedGet(redacted)"
}

data class SignedPut(val url: String, val headers: Map<String, String>, val expiresAt: Instant) {
    override fun toString() = "SignedPut(redacted)"
}
