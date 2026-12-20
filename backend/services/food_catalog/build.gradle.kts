import org.openapitools.generator.gradle.plugin.tasks.GenerateTask
import org.openapitools.generator.gradle.plugin.tasks.ValidateTask
import org.gradle.api.tasks.testing.Test
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    id("com.cookie.spring-service")
    alias(libs.plugins.openapi.generator)
}

dependencies {
    implementation(project(":backend:services:food_catalog:domain"))
    implementation(project(":backend:services:food_catalog:application"))
    implementation(project(":backend:platform:starter-web"))
    implementation(project(":backend:platform:starter-postgres"))
    implementation(project(":backend:platform:starter-messaging"))

    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation(libs.nimbus.jose.jwt)
    testImplementation(project(":apps:mobile:shared"))
    testImplementation(libs.ktor.client.cio.jvm)
    testImplementation(libs.kotlinx.coroutines.core)
    implementation(libs.swagger.annotations.jakarta)
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation(project(":backend:platform:starter-testing"))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

val generatedPublic = layout.buildDirectory.dir("generated/openapi/public")
val generatedRuntime = layout.buildDirectory.dir("generated/openapi/runtime")

openApiGenerate {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/food_catalog.yaml").asFile.absolutePath)
    outputDir.set(generatedPublic.get().asFile.absolutePath)
    apiPackage.set("com.cookie.food_catalog.generated.api")
    modelPackage.set("com.cookie.food_catalog.generated.model")
    packageName.set("com.cookie.food_catalog.generated")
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
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/food_catalog.yaml").asFile.absolutePath)
}

val validateRuntimeOpenApi = tasks.register<ValidateTask>("validateRuntimeOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
}

tasks.register<GenerateTask>("generateRuntimeOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
    outputDir.set(generatedRuntime.get().asFile.absolutePath)
    apiPackage.set("com.cookie.food_catalog.generated.runtime.api")
    modelPackage.set("com.cookie.food_catalog.generated.runtime.model")
    packageName.set("com.cookie.food_catalog.generated.runtime")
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
    }
}

tasks.named("compileKotlin") {
    dependsOn(tasks.named("openApiGenerate"), tasks.named("generateRuntimeOpenApi"))
}

tasks.named("check") {
    dependsOn(
        tasks.named("openApiValidate"),
        validateRuntimeOpenApi,
        ":backend:services:food_catalog:domain:check",
        ":backend:services:food_catalog:application:check",
    )
}

kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.file("backend/tools/process-fixtures/src"))
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("integration", "process-e2e")
    }
}

// Match the standalone JVM. Child services set their own HTTP policy at startup.
tasks.withType<Test>().configureEach {
    systemProperty("jdk.httpclient.redirects.retrylimit", "1")
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Runs FoodCatalog HTTP and JDBC integration tests against required containers."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    inputs.files(fileTree("ops"))
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("processE2e") {
    group = "verification"
    description = "Runs catalog to diary confirmations with real Owner, Identity and Notification JVM processes."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("process-e2e") }
    shouldRunAfter(integrationTest)
    systemProperty("cookie.test.root", rootProject.layout.projectDirectory.asFile.absolutePath)
    for (service in listOf("food_catalog", "identity", "user", "health", "nutrition", "progress", "notification")) {
        dependsOn(":backend:services:$service:bootJar")
        val jar = rootProject.layout.projectDirectory.file("backend/services/$service/build/libs/$service.jar")
        systemProperty("cookie.test.$service-jar", jar.asFile.absolutePath)
        inputs.file(jar).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    inputs.files(fileTree("ops"), rootProject.fileTree("deploy/docker") { include("food-catalog.*", "nutrition.*") })
    inputs.files(rootProject.fileTree("backend/services/nutrition/ops"), rootProject.fileTree("backend/services/user/ops"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

springBoot {
    buildInfo()
}

tasks.named<BootJar>("bootJar") {
    archiveFileName.set("food_catalog.jar")
}
