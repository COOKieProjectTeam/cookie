package com.cookie.meal_planner

import com.cookie.meal_planner.bootstrap.MealPlannerMigrationApplication
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan

@SpringBootApplication
@ConfigurationPropertiesScan
class MealPlannerApplication

fun main(args: Array<String>) {
    val mode=args.singleOrNull { it.startsWith("--cookie.meal-planner.mode=") }?.substringAfter('=')
        ?: System.getenv("COOKIE_MEAL_PLANNER_MODE") ?: "api"
    when(mode) {
        "api", "worker", "publisher" -> SpringApplication.run(MealPlannerApplication::class.java,*args)
        "migrate" -> SpringApplication(MealPlannerMigrationApplication::class.java).apply {
            setWebApplicationType(WebApplicationType.NONE)
            setDefaultProperties(mapOf("spring.config.name" to "meal-planner-migrate"))
        }.run(*args).close()
        else -> error("Unknown MealPlanner process mode")
    }
}
