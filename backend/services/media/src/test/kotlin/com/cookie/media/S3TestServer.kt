package com.cookie.media

import org.testcontainers.containers.GenericContainer
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** An isolated MinIO instance. CI uses Testcontainers, developers can also supply a local MinIO binary. */
class S3TestServer : AutoCloseable {
    val endpoint: URI
    val access = UUID.randomUUID().toString().take(16)
    val secret = UUID.randomUUID().toString()
    val bucket = "test-${UUID.randomUUID()}"
    private var data: Path? = null
    private var native: Process? = null
    private var container: GenericContainer<*>? = null

    init {
        try {
            val variables = mapOf("MINIO_ROOT_USER" to access, "MINIO_ROOT_PASSWORD" to secret, "MINIO_BROWSER" to "off")
            val binary = System.getenv("COOKIE_TEST_MINIO_BINARY")
            endpoint = if (binary == null) {
                val server = GenericContainer("quay.io/minio/minio:RELEASE.2025-09-07T16-13-09Z")
                    .withExposedPorts(9000).withEnv(variables).withCommand("server", "/data")
                container = server
                server.start()
                URI("http://127.0.0.1:${server.getMappedPort(9000)}")
            } else {
                val port = ServerSocket(0).use { it.localPort }
                val dir = Files.createTempDirectory("cookie-test-minio-")
                data = dir
                native = ProcessBuilder(binary, "server", "--address", "127.0.0.1:$port", dir.toString())
                    .apply { environment().putAll(variables) }
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                URI("http://127.0.0.1:$port")
            }
            awaitReady()
            admin().use { admin -> admin.createBucket { it.bucket(bucket) } }
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun storage() = S3ObjectStorage(endpoint, "us-east-1", bucket, access, secret)

    fun admin(): S3Client = S3Client.builder()
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
        .region(Region.US_EAST_1).endpointOverride(endpoint).forcePathStyle(true)
        .httpClientBuilder(UrlConnectionHttpClient.builder())
        .build()

    private fun awaitReady() {
        val client = HttpClient.newHttpClient()
        val health = HttpRequest.newBuilder(endpoint.resolve("/minio/health/ready"))
            .timeout(Duration.ofSeconds(1)).build()
        val deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos()
        while (true) {
            val status = runCatching { client.send(health, HttpResponse.BodyHandlers.discarding()).statusCode() }
            if (status.getOrNull() == 200) break
            check(native?.isAlive != false && System.nanoTime() < deadline) { "MinIO did not start" }
            Thread.sleep(100)
        }
    }

    override fun close() {
        container?.close()
        native?.let { server ->
            server.destroy()
            if (!server.waitFor(5, TimeUnit.SECONDS)) server.destroyForcibly().waitFor()
        }
        data?.toFile()?.deleteRecursively()
    }
}
