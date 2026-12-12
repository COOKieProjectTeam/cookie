package com.cookie.food_catalog.infrastructure.off

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.ThreadLocalRandom

/** One exclusive VM. The pre-provisioned journal and lock must already exist. */
internal class FileBudget(directory: String) {
    private val dir = Path.of(directory).toRealPath()
    fun ready(): Boolean = listOf("search", "product").all { update(it, "", "probe", 0, 12) == 1L }

    private fun acquire(channel: FileChannel): java.nio.channels.FileLock {
        val deadline = System.nanoTime() + 500_000_000L
        do {
            try {
                channel.tryLock()?.let { return it }
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                // Another instance in this JVM may be checking the journal.
            }
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        throw IllegalArgumentException("Budget lock unavailable")
    }

    @Synchronized
    fun update(source: String, owner: String, action: String, delay: Long, limit: Int): Long {
        val path = dir.resolve(source)
        FileChannel.open(dir.resolve("budget.lock"), StandardOpenOption.WRITE).use { lock ->
            acquire(lock).use {
                val rows = Files.readAllLines(path)
                val header = rows.first().split(" ")
                require(header.size == 5 && header[0] == "v1")
                val now = System.currentTimeMillis()
                require(now >= header[1].toLong())
                var until = header[2].toLong()
                var failures = header[3].toInt()
                var limited = header[4].toBooleanStrict()
                val window = rows.drop(1).map { it.split(" ").also { row -> require(row.size == 3) } }
                    .filter { it[0].toLong() > now - 60_000 || it[2].toLong() > 0L }.toMutableList()
                if (action == "probe") return if (window.any { it[2].toLong() in 1..now }) -2L else 1L
                val windowWait = if (window.size >= limit) window.first()[0].toLong() + 60000 - now else 0L
                if (action == "reserve") {
                    // A missing outcome may contain Retry-After beyond the sliding window.
                    val active = window.firstOrNull { it[2].toLong() > 0 }
                    if (active != null) return if (active[2].toLong() <= now) -2 else -1
                    val wait = maxOf(until - now, windowWait)
                    if (wait > 0) {
                        val seconds = (wait + 999) / 1000
                        return if (now < until && !limited) -2L - seconds else seconds
                    }
                    window.add(listOf(now.toString(), owner, (now + 9000).toString()))
                } else {
                    require(window.any { it[1] == owner && it[2].toLong() > 0L })
                    window.replaceAll { if (it[1] == owner) listOf(now.toString(), owner, "0") else it }
                    if (action == "success") {
                        if (now >= until) failures = 0
                    } else {
                        val jitter = ThreadLocalRandom.current().nextLong(2000,4001) shl failures.coerceAtMost(5)
                        failures++
                        val proposed = Math.addExact(now, maxOf(Math.multiplyExact(delay,1000L),minOf(jitter,60000)))
                        if (proposed > until) { until = proposed; limited = action == "limited" }
                    }
                }
                val data = "v1 $now $until $failures $limited\n" + window.joinToString("\n") { it.joinToString(" ") }
                val tmp = dir.resolve("$source.next")
                FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE).use {
                    val bytes = ByteBuffer.wrap(data.toByteArray())
                    while (bytes.hasRemaining()) it.write(bytes)
                    it.force(true)
                }
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return if (action == "reserve") 0 else maxOf(until - now, windowWait)
            }
        }
    }
}
