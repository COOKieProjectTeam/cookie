package com.cookie.recipe

import com.cookie.recipe.bootstrap.RecipeMigrationApplication
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan

@SpringBootApplication
@ConfigurationPropertiesScan
class RecipeApplication

fun main(args: Array<String>) {
    val mode=args.singleOrNull { it.startsWith("--cookie.recipe.mode=") }?.substringAfter('=')
        ?: System.getenv("COOKIE_RECIPE_MODE") ?: "api"
    when(mode) {
        "provision-operator" -> com.cookie.recipe.operator.provision(args)
        "operator", "api" -> SpringApplication.run(RecipeApplication::class.java,*args)
        "migrate" -> SpringApplication(RecipeMigrationApplication::class.java).apply {
            setWebApplicationType(WebApplicationType.NONE)
            setDefaultProperties(mapOf("spring.config.name" to "recipe-migrate"))
        }.run(*args).close()
        else -> error("Unknown Recipe process mode")
    }
}
