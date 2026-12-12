package com.cookie.media

import org.flywaydb.core.Flyway
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
class MediaApplication

fun main(args: Array<String>) {
    val mode = args.singleOrNull { it.startsWith("--cookie.media.mode=") }?.substringAfter('=')
        ?: System.getenv("COOKIE_MEDIA_MODE") ?: "runtime"
    when (mode) {
        "runtime" -> runApplication<MediaApplication>(*args)
        "migrate" -> {
            fun setting(name: String) = requireNotNull(System.getenv(name)?.takeUnless(String::isBlank)) { "$name is required" }
            val source = DriverManagerDataSource(
                setting("SPRING_FLYWAY_URL"), setting("SPRING_FLYWAY_USER"), setting("SPRING_FLYWAY_PASSWORD"),
            )
            Flyway.configure().dataSource(source).load().migrate()
            JdbcTemplate(source).execute("SELECT media_apply_runtime_grants()")
        }
        else -> error("Unknown Media process mode")
    }
}
