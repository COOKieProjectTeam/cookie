package com.cookie.media

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.sync.RequestBody
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID

class S3ObjectStorageTest {
    private val id = UUID.randomUUID()
    private val input = "incoming/$id"
    private val full = "ready/$id/${UUID.randomUUID()}/full"
    private val access = UUID.randomUUID().toString().take(16)
    private val secret = UUID.randomUUID().toString()
    private val bucket = "test-$id"
    private val lifetime = Duration.ofSeconds(60)
    private val content = byteArrayOf(1, 2, 3, 4)
    private val imageType = "image/png"

    private fun storage(uri: URI) = S3ObjectStorage(uri, "us-east-1", bucket, access, secret)

    @Test
    fun signedPermissionsAreBoundToOneKeyMethodAndSize() {
        storage(URI("https://storage.yandexcloud.net")).use { s3 ->
            val put = s3.signPut(input, imageType, 100, lifetime)
            assertEquals(
                mapOf("Content-Type" to imageType, "Content-Length" to "100", "If-None-Match" to "*"),
                put.headers,
            )
            val uri = URI(put.url)
            assertEquals("/$bucket/$input", uri.path)
            assertTrue(uri.query.contains("X-Amz-SignedHeaders=content-length;content-type;host;if-none-match"))
            assertTrue(uri.query.contains("X-Amz-Expires=60"))
            assertFalse(put.toString().contains(access))
            val get = s3.signGet(full, lifetime)
            assertEquals("/$bucket/$full", URI(get.url).path)
            assertFalse(get.toString().contains(access))
            assertThrows(IllegalArgumentException::class.java) { s3.signPut(full, imageType, 100, lifetime) }
            assertThrows(IllegalArgumentException::class.java) { s3.signGet(input, lifetime) }
            assertThrows(IllegalArgumentException::class.java) { s3.signPut(input, imageType, 10_485_761, lifetime) }
        }
        assertThrows(IllegalArgumentException::class.java) { storage(URI("http://storage.example.org")) }
    }

    @Test
    @Tag("integration")
    fun minioPaginatesReadyKeysAndFiltersByLastModifiedAndNamespace() {
        S3TestServer().use { server ->
            val keys = List(101) { "ready/$id/${UUID.randomUUID()}/thumbnail" }.sorted()
            server.admin().use { admin ->
                for (key in keys + listOf(input, "ready/unrelated", "$full.extra")) {
                    admin.putObject({ it.bucket(server.bucket).key(key) }, RequestBody.fromBytes(content))
                }
            }
            server.storage().use { s3 ->
                assertThrows(InvalidListCursor::class.java) { s3.listReady("!bad", Instant.MAX) }
                val recent = s3.listReady(null, Instant.EPOCH)
                assertTrue(recent.keys.isEmpty())
                assertTrue(!recent.nextToken.isNullOrBlank())

                val first = s3.listReady(null, Instant.MAX)
                assertTrue(first.keys.size in 99..100)
                val second = s3.listReady(requireNotNull(first.nextToken), Instant.MAX)
                assertEquals(null, second.nextToken)
                assertEquals(keys, first.keys + second.keys)
            }
        }
    }

    @Test
    @Tag("integration")
    fun stalledStorageHeadFailsWithinTheSdkBudget() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        server.createContext("/") { requests.incrementAndGet() }
        server.start()
        try {
            storage(URI("http://127.0.0.1:${server.address.port}")).use { s3 ->
                val start = System.nanoTime()
                assertThrows(software.amazon.awssdk.core.exception.SdkException::class.java) {
                    s3.verify(input, imageType, 4)
                }
                assertTrue(requests.get() > 0)
                assertTrue(Duration.ofNanos(System.nanoTime() - start) < Duration.ofSeconds(16))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    @Tag("integration")
    fun minioEnforcesSignedLengthAndWriteOnceThenServesOnlyProcessedObject() {
        S3TestServer().use { server ->
            server.storage().use { s3 ->
                val put = s3.signPut(input, imageType, content.size.toLong(), lifetime)
                val http = HttpClient.newHttpClient()
                fun upload(bytes: ByteArray, headers: Map<String, String> = put.headers): Int {
                    val request = HttpRequest.newBuilder(URI(put.url)).timeout(Duration.ofSeconds(10))
                        .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    headers.filterKeys { it != "Content-Length" }.forEach { (k, v) -> request.header(k, v) }
                    return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
                }
                assertTrue(upload(content + 5.toByte()) in 400..499)
                assertTrue(upload(content, put.headers - "If-None-Match") in 400..499)
                assertTrue(upload(content, put.headers + ("Content-Type" to "image/jpeg")) in 400..499)
                assertFalse(s3.verify(input, imageType, 4))
                assertEquals(200, upload(content))
                assertEquals(412, upload(content.reversedArray()))
                assertTrue(s3.verify(input, imageType, 4))
                assertFalse(s3.verify(input, imageType, 3))
                assertFalse(s3.verify(input, "image/jpeg", 4))
                assertArrayEquals(content, s3.read(input, 4))
                s3.write(full, content, imageType)
                val get = HttpRequest.newBuilder(URI(s3.signGet(full, lifetime).url)).timeout(Duration.ofSeconds(10)).build()
                val response = http.send(get, HttpResponse.BodyHandlers.ofByteArray())
                assertEquals(200, response.statusCode())
                assertArrayEquals(content, response.body())
                s3.delete(input)
                s3.delete(input)
                assertFalse(s3.verify(input, imageType, 4))
                s3.delete(full)
                assertEquals(404, http.send(get, HttpResponse.BodyHandlers.discarding()).statusCode())
            }
        }
    }
}
