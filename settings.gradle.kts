pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "cookie"

includeBuild("build-logic")

include(
    "apps:mobile:shared",
    "backend:platform:starter-web",
    "backend:platform:starter-postgres",
    "backend:platform:starter-messaging",
    "backend:platform:starter-testing",
    "backend:services:web_bff",
    "backend:services:food_catalog",
    "backend:services:food_catalog:domain",
    "backend:services:food_catalog:application",
    "backend:services:nutrition",
    "backend:services:identity",
    "backend:services:identity:domain",
    "backend:services:identity:application",
    "backend:services:notification",
    "backend:services:notification:domain",
    "backend:services:notification:application",
    "backend:tools:notification-sink",
    "backend:services:user",
    "backend:services:user:domain",
    "backend:services:user:application",
    "backend:contracts:calendar-policy",
    "backend:contracts:planning-access",
    "backend:clients:user",
    "backend:clients:meal_planner",
    "backend:tools:planning-fixture",
    "backend:contracts:health-assessment",
    "backend:services:health",
    "backend:services:health:domain",
    "backend:services:health:application",
    "backend:services:progress",
    "backend:services:progress:domain",
    "backend:services:progress:application",
    "backend:clients:progress",
    "backend:clients:identity",
    "backend:services:media",
    "backend:clients:nutrition",
    "backend:clients:media",
    "backend:clients:recipe",
    "backend:services:meal_planner",
    "backend:services:meal_planner:domain",
    "backend:services:meal_planner:application",
    "backend:services:recipe",
    "backend:services:recipe:domain",
    "backend:services:recipe:application",
)
