plugins {
    id("com.cookie.kotlin-library")
}

dependencies {
    api(project(":backend:services:recipe:domain"))
    testImplementation(project(":backend:platform:starter-testing"))
}
