package com.cookie.mobile

import com.cookie.mobile.generated.model.MediaUpload
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePut
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.io.readByteArray
import kotlin.time.Clock

/** Signed URLs are credentials. Do not retain request URLs, response bodies or underlying engine failures. */
class PhotoTransferException(val httpStatus: Int? = null) : Exception("Photo transfer failed")

/**
 * Supply the storage origin from trusted application configuration, never from a signed link.
 * Keep this client separate from the gateway client. Close it when leaving the session.
 */
class PhotoTransfers(storageOrigin: String, allowLoopbackHttp: Boolean = false) : AutoCloseable {
    private val origin = storageOrigin.removeSuffix("/").also {
        require(it.matches(Regex("https?://[a-zA-Z0-9.-]+(:[0-9]{1,5})?")))
        val url = Url(it)
        require(url.protocol == URLProtocol.HTTPS || (allowLoopbackHttp && url.host == "127.0.0.1"))
    }
    private val client = HttpClient {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = 15_000
            requestTimeoutMillis = 30_000
        }
    }

    suspend fun upload(permission: MediaUpload, bytes: ByteArray) = transfer {
        require(permission.uploadMethod == "PUT" && bytes.size in 1..10_485_760)
        require(permission.expiresAt > Clock.System.now())
        val headers = permission.uploadHeaders
        val type = headers[HttpHeaders.ContentType]
        require(type == "image/png" || type == "image/jpeg" || type == "image/webp")
        require(headers.size == 3 && headers[HttpHeaders.ContentLength] == bytes.size.toString())
        require(headers[HttpHeaders.IfNoneMatch] == "*")
        client.preparePut(checkedUrl(permission.uploadUrl)) {
            contentType(ContentType.parse(type))
            header(HttpHeaders.IfNoneMatch, "*")
            // Ktor computes the signed Content-Length from the byte array.
            setBody(bytes)
        }.execute { response ->
            if (response.status.value != 200) throw PhotoTransferException(response.status.value)
        }
    }

    suspend fun download(signedUrl: String): ByteArray = transfer {
        client.prepareGet(checkedUrl(signedUrl)).execute { response ->
            if (response.status.value != 200) throw PhotoTransferException(response.status.value)
            val limit = 2L * 1024 * 1024
            val length = requireNotNull(response.contentLength())
            require(length in 1..limit && response.headers[HttpHeaders.ContentEncoding] == null)
            require(response.contentType()?.withoutParameters() == ContentType.Image.JPEG)
            val bytes = response.bodyAsChannel().readBuffer(length + 1).readByteArray()
            require(bytes.size.toLong() == length)
            bytes
        }
    }

    private fun checkedUrl(value: String): Url {
        require(value.startsWith("$origin/") && value.none { it.isWhitespace() || it.isISOControl() || it == '\\' || it == '#' })
        return Url(value)
    }

    private suspend fun <T> transfer(block: suspend () -> T): T = try {
        currentCoroutineContext().ensureActive()
        block()
    } catch (_: CancellationException) {
        throw CancellationException("Photo transfer cancelled")
    } catch (failure: PhotoTransferException) {
        throw failure
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw PhotoTransferException()
    }

    override fun close() = client.close()
}
