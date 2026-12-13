plugins {
    id("com.cookie.kotlin-library")
}

dependencies {
    api(project(":backend:services:meal_planner:domain"))
    testImplementation(project(":backend:platform:starter-testing"))
}
