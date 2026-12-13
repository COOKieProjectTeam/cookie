plugins { id("com.cookie.kotlin-library") }

dependencies {
    implementation(libs.nimbus.jose.jwt)
    testImplementation(platform(libs.spring.boot.dependencies))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
