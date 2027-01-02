package com.cookie.nutrition

import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class DiaryCalendarClientTest {
    @Test fun missingRouteIsNotAnAccountDeletion(@TempDir dir: Path) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/internal/v1/diary/calendar") { call ->
            call.use {
                val deleted = it.requestHeaders.getFirst("X-Cookie-User-Token") == "deleted"
                val body = if (deleted) """{"code":"ACCOUNT_DELETED","message":"ACCOUNT_DELETED"}""" else "not found"
                it.responseHeaders.add("Content-Type","application/json")
                it.sendResponseHeaders(404,body.length.toLong())
                it.responseBody.write(body.toByteArray())
            }
        }
        server.start()
        try {
            val env = MockEnvironment().apply { setActiveProfiles("test") }
            val config = DiarySettings(userOrigin="http://127.0.0.1:${server.address.port}",
                userTokenPath=Files.writeString(dir.resolve("credential"),"nutrition").toString())
            val mapper = ObjectMapper()
            val source = UserDiaryCalendar(config,env,DiaryProviders(mapper,config,env))
            fun access(token: String) = FoodAccess(source,UUID.randomUUID(),token,null,java.time.Instant.MAX).also { it.load() }
            val day = java.time.LocalDate.parse("2026-03-16")
            val missing = access("live")
            assertThat(missing.describe(Snapshots(mapper),day)).isNull()
            assertThatThrownBy { missing.checkDate(day) }.hasMessage("DIARY_CALENDAR_UNAVAILABLE")
            assertThatThrownBy { access("deleted").describe(Snapshots(mapper),day) }.hasMessage("ACCESS_DENIED")
        } finally { server.stop(0) }
    }
}
