package com.cookie.food_catalog

import com.cookie.food_catalog.bootstrap.FoodCatalogMigrationApplication
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan

@SpringBootApplication
@ConfigurationPropertiesScan
class FoodCatalogApplication

fun main(args: Array<String>) {
    // JDK 25 may silently resend GET on EOF. Only the budget may authorize a second exchange.
    System.setProperty("jdk.httpclient.redirects.retrylimit", "1")
    val mode=args.singleOrNull { it.startsWith("--cookie.catalog.mode=") }?.substringAfter('=')
        ?: System.getenv("COOKIE_CATALOG_MODE") ?: "runtime"
    when(mode) {
        "runtime" -> SpringApplication.run(FoodCatalogApplication::class.java,*args)
        "migrate" -> SpringApplication(FoodCatalogMigrationApplication::class.java).apply {
            setWebApplicationType(WebApplicationType.NONE)
            setDefaultProperties(mapOf("spring.config.name" to "catalog-migrate"))
        }.run(*args).close()
        else -> error("Unknown FoodCatalog process mode")
    }
}
