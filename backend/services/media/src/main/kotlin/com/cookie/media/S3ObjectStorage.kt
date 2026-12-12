package com.cookie.media

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.core.sync.ResponseTransformer
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectResponse
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI
import java.time.Duration
import java.time.temporal.ChronoUnit

@Configuration(proxyBeanMethods = false)
class S3StorageConfiguration {
    @Bean(destroyMethod = "close")
    fun objectStorage(
        @Value("\${media.s3.endpoint:https://storage.yandexcloud.net}") endpoint: URI,
        @Value("\${media.s3.region:ru-central1}") region: String,
        @Value("\${media.s3.bucket}") bucket: String,
        @Value("\${media.s3.access-key}") accessKey: String,
        @Value("\${media.s3.secret-key}") secretKey: String,
    ) = S3ObjectStorage(endpoint, region, bucket, accessKey, secretKey)
}

class S3ObjectStorage(
    endpoint: URI,
    region: String,
    private val bucket: String,
    accessKey: String,
    secretKey: String,
) : ObjectStorage, AutoCloseable {
    init {
        require(endpoint.host != null && endpoint.rawUserInfo == null && endpoint.rawQuery == null &&
            endpoint.rawFragment == null && endpoint.path in listOf("", "/"))
        require(endpoint.scheme == "https" || (endpoint.scheme == "http" && endpoint.host == "127.0.0.1"))
        require(bucket.matches(Regex("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")) && ".." !in bucket)
        require(region.isNotBlank() && accessKey.isNotBlank() && secretKey.isNotBlank())
    }

    private val credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))
    private val configuration = S3Configuration.builder().pathStyleAccessEnabled(true).build()
    private val presigner = S3Presigner.builder()
        .endpointOverride(endpoint)
        .credentialsProvider(credentials)
        .region(Region.of(region))
        .serviceConfiguration(configuration)
        .build()
    private val client = S3Client.builder()
        .endpointOverride(endpoint)
        .credentialsProvider(credentials)
        .region(Region.of(region))
        .serviceConfiguration(configuration)
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .httpClientBuilder(
            UrlConnectionHttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(2))
                .socketTimeout(Duration.ofSeconds(5)),
        )
        .overrideConfiguration {
            it.apiCallTimeout(Duration.ofSeconds(10)).apiCallAttemptTimeout(Duration.ofSeconds(7))
        }
        .build()

    override fun signPut(key: String, type: String, size: Long, ttl: Duration): SignedPut {
        require(incoming.matches(key) && size in 1..MAX_SIZE)
        require(type in setOf("image/jpeg", "image/png", "image/webp"))
        val request = PutObjectRequest.builder()
            .bucket(bucket).key(key)
            .contentType(type).contentLength(size).ifNoneMatch("*")
            .build()
        val signed = presigner.presignPutObject { it.putObjectRequest(request).signatureDuration(ttl) }

        // Do not hand out an unconstrained URL if the SDK omits any of these headers.
        val expected = mapOf("Content-Type" to type, "Content-Length" to size.toString(), "If-None-Match" to "*")
        val headers = signed.signedHeaders().mapKeys { it.key.lowercase() } - "host"
        check(headers == expected.mapKeys { it.key.lowercase() }.mapValues { listOf(it.value) })
        // SigV4 serializes the signing time to whole seconds.
        return SignedPut(signed.url().toExternalForm(), expected, signed.expiration().truncatedTo(ChronoUnit.SECONDS))
    }

    override fun signGet(key: String, ttl: Duration): SignedGet {
        require(ready.matches(key))
        val signed = presigner.presignGetObject {
            it.getObjectRequest { request -> request.bucket(bucket).key(key) }.signatureDuration(ttl)
        }
        check(signed.isBrowserExecutable)
        return SignedGet(signed.url().toExternalForm(), signed.expiration().truncatedTo(ChronoUnit.SECONDS))
    }

    override fun verify(key: String, type: String, size: Long): Boolean {
        require(incoming.matches(key))
        return try {
            val head = client.headObject { it.bucket(bucket).key(key) }
            head.contentLength() == size && head.contentType() == type && head.contentEncoding().isNullOrEmpty()
        } catch (failure: S3Exception) {
            if (failure.statusCode() != 404) throw failure
            false
        }
    }

    override fun read(key: String, size: Long): ByteArray {
        require(incoming.matches(key) && size in 1..MAX_SIZE)
        val request = GetObjectRequest.builder().bucket(bucket).key(key).build()
        return client.getObject(request, ResponseTransformer<GetObjectResponse, ByteArray> { response, stream ->
            if (response.contentLength() != size) {
                stream.abort()
                error("Unexpected S3 object size")
            }
            val content = stream.readNBytes(size.toInt() + 1)
            if (content.size.toLong() != size) {
                stream.abort()
                error("Unexpected S3 body size")
            }
            content
        })
    }

    override fun write(key: String, content: ByteArray, type: String) {
        require(ready.matches(key))
        val request = PutObjectRequest.builder()
            .bucket(bucket).key(key).contentType(type)
            .cacheControl("private, no-store")
            .build()
        client.putObject(request, RequestBody.fromBytes(content))
    }

    override fun delete(key: String) {
        require(incoming.matches(key) || ready.matches(key))
        client.deleteObject { it.bucket(bucket).key(key) }
    }

    override fun listReady(token: String?, before: java.time.Instant): ReadyPage {
        val page = try {
            client.listObjectsV2 {
                it.bucket(bucket).prefix("ready/").maxKeys(100).continuationToken(token)
            }
        } catch (failure: S3Exception) {
            if (token != null && failure.statusCode() == 400 &&
                failure.awsErrorDetails()?.errorCode() in setOf("InvalidArgument", "InvalidContinuationToken")
            ) throw InvalidListCursor()
            throw failure
        }
        val candidates = page.contents().mapNotNull { item ->
            item.key()?.takeIf { key -> ready.matches(key) && item.lastModified()?.isBefore(before) == true }
        }
        // An entire page may be too recent. Its cursor is still needed to reach older generations.
        return ReadyPage(candidates, page.nextContinuationToken())
    }

    override fun close() {
        try {
            client.close()
        } finally {
            presigner.close()
        }
    }

    private companion object {
        const val MAX_SIZE = 10L * 1024 * 1024
        const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        val incoming = Regex("incoming/$ID")
        val ready = Regex("ready/$ID/$ID/(full|thumbnail)")
    }
}
