plugins {
    id("com.cookie.kotlin-library")
}

dependencies {
    api(project(":backend:services:food_catalog:domain"))
    testImplementation(project(":backend:platform:starter-testing"))
}
