import org.openapitools.generator.gradle.plugin.tasks.GenerateTask
import org.openapitools.generator.gradle.plugin.tasks.ValidateTask
import org.gradle.api.tasks.testing.Test
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    id("com.cookie.spring-service")
    alias(libs.plugins.openapi.generator)
}

dependencies {
    implementation(project(":backend:platform:starter-web"))
    implementation(project(":backend:platform:starter-postgres"))
    implementation(project(":backend:platform:starter-messaging"))

    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation(libs.swagger.annotations.jakarta)
    implementation(libs.nimbus.jose.jwt)
    implementation("software.amazon.awssdk:s3:2.60.4")
    implementation("software.amazon.awssdk:url-connection-client:2.60.4")
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.15.3")
    implementation("com.drewnoakes:metadata-extractor:2.22.0")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation(project(":backend:platform:starter-testing"))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation(project(":backend:clients:media"))
    testImplementation(project(":apps:mobile:shared"))
    testImplementation(libs.ktor.client.cio.jvm)
}

val generatedPublic = layout.buildDirectory.dir("generated/openapi/public")
val generatedRuntime = layout.buildDirectory.dir("generated/openapi/runtime")
val generatedInternal = layout.buildDirectory.dir("generated/openapi/internal")

openApiGenerate {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/media.yaml").asFile.absolutePath)
    outputDir.set(generatedPublic.get().asFile.absolutePath)
    apiPackage.set("com.cookie.media.generated.api")
    modelPackage.set("com.cookie.media.generated.model")
    packageName.set("com.cookie.media.generated")
    globalProperties.set(
        mapOf(
            "apis" to "",
            "models" to "",
            "supportingFiles" to "ApiUtil.kt",
        ),
    )
    configOptions.set(
        mapOf(
            "interfaceOnly" to "true",
            "skipDefaultInterface" to "true",
            "useTags" to "true",
            "useSpringBoot4" to "true",
            "useJackson3" to "true",
            "useBeanValidation" to "false",
            "requestMappingMode" to "api_interface",
            "dateLibrary" to "java8",
            "enumPropertyNaming" to "UPPERCASE",
        ),
    )
}

openApiValidate {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/media.yaml").asFile.absolutePath)
}

val validateRuntimeOpenApi = tasks.register<ValidateTask>("validateRuntimeOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
}

tasks.register<GenerateTask>("generateRuntimeOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
    outputDir.set(generatedRuntime.get().asFile.absolutePath)
    apiPackage.set("com.cookie.media.generated.runtime.api")
    modelPackage.set("com.cookie.media.generated.runtime.model")
    packageName.set("com.cookie.media.generated.runtime")
    globalProperties.set(mapOf("apis" to "System", "models" to "ProbeStatus", "supportingFiles" to "ApiUtil.kt"))
    configOptions.set(
        mapOf(
            "interfaceOnly" to "true",
            "skipDefaultInterface" to "true",
            "useTags" to "true",
            "useSpringBoot4" to "true",
            "useJackson3" to "true",
            "useBeanValidation" to "false",
            "requestMappingMode" to "api_interface",
        ),
    )
}

sourceSets {
    main {
        kotlin.srcDir(generatedPublic.map { it.dir("src/main/kotlin") })
        kotlin.srcDir(generatedRuntime.map { it.dir("src/main/kotlin") })
        kotlin.srcDir(generatedInternal.map { it.dir("src/main/kotlin") })
    }
}

tasks.named("compileKotlin") {
    dependsOn(tasks.named("openApiGenerate"), tasks.named("generateRuntimeOpenApi"), "generateInternalOpenApi")
}

tasks.register<GenerateTask>("generateInternalOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/internal/media.yaml").asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("contracts/openapi/public/media.yaml"))
    outputDir.set(generatedInternal.get().asFile.absolutePath)
    packageName.set("com.cookie.media.generated.internalapi")
    apiPackage.set("com.cookie.media.generated.internalapi.api")
    modelPackage.set("com.cookie.media.generated.internalapi.model")
    globalProperties.set(mapOf("apis" to "", "models" to "", "supportingFiles" to "ApiUtil.kt"))
    configOptions.set(mapOf(
        "interfaceOnly" to "true", "skipDefaultInterface" to "true", "useTags" to "true",
        "useSpringBoot4" to "true", "useJackson3" to "true", "useBeanValidation" to "false",
        "requestMappingMode" to "api_interface", "dateLibrary" to "java8", "enumPropertyNaming" to "UPPERCASE",
    ))
}

tasks.named("check") {
    dependsOn(
        tasks.named("openApiValidate"),
        validateRuntimeOpenApi,
    )
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("integration", "process-e2e")
    }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Runs Media HTTP and JDBC integration tests against required containers."
    dependsOn(":backend:services:nutrition:bootJar")
    val nutrition = rootProject.layout.projectDirectory.dir("backend/services/nutrition")
    val jar = nutrition.file("build/libs/nutrition.jar")
    val grants = nutrition.file("ops/runtime-grants.sql")
    val migrations = nutrition.dir("src/main/resources/db/migration")
    inputs.file(jar)
    inputs.file(grants)
    inputs.dir(migrations)
    systemProperty("cookie.test.nutrition-jar", jar.asFile.absolutePath)
    systemProperty("cookie.test.nutrition-grants", grants.asFile.absolutePath)
    systemProperty("cookie.test.nutrition-migrations", migrations.asFile.absolutePath)
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    shouldRunAfter(tasks.named("test"))
}

springBoot {
    buildInfo()
}

tasks.named<BootJar>("bootJar") {
    archiveFileName.set("media.jar")
}
