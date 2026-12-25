package com.cookie.web_bff

import com.cookie.web_bff.session.StoreBinding
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.core.env.Environment
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
class WebBffApplication(environment: Environment) {
    init {
        require(!environment.containsProperty("api.base-path")) { "api.base-path must remain unset" }
    }
}

fun main(args: Array<String>) {
    if ("--web-bff.mode=migrate" in args) {
        require(args.size == 1) { "Migration runs separately from the browser API" }
        fun required(name: String) = requireNotNull(System.getenv(name)?.takeIf(String::isNotBlank)) {
            "$name is required to migrate Web BFF"
        }
        val owner = DriverManagerDataSource(
            required("SPRING_FLYWAY_URL"),
            required("SPRING_FLYWAY_USER"),
            required("SPRING_FLYWAY_PASSWORD"),
        )
        StoreBinding.provisioned(
            required("COOKIE_WEB_BFF_REALM"), required("COOKIE_WEB_BFF_BINDING"),
        ).migrate(owner)
    } else {
        require(args.none { it.startsWith("--web-bff.mode") }) { "Unsupported Web BFF mode" }
        runApplication<WebBffApplication>(*args)
    }
}
