plugins {
    id("com.cookie.kotlin-library")
    application
}

dependencies {
    implementation(libs.nimbus.jose.jwt)
    implementation(platform(libs.spring.boot.dependencies))
    implementation("tools.jackson.core:jackson-databind")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
application { mainClass.set("com.cookie.planning.fixture.MainKt") }
