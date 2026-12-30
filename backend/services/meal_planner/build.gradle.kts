import org.openapitools.generator.gradle.plugin.tasks.GenerateTask
import org.openapitools.generator.gradle.plugin.tasks.ValidateTask
import org.gradle.api.tasks.testing.Test
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    id("com.cookie.spring-service")
    alias(libs.plugins.openapi.generator)
}

// The Nutrition owner publishes the generated day reader independently.
if (findProject(":backend:clients:nutrition")!=null) {
    sourceSets.main { kotlin.srcDir("src/nutrition/kotlin") }
    dependencies { implementation(project(":backend:clients:nutrition")) }
}

dependencies {
    implementation(project(":backend:services:meal_planner:domain"))
    implementation(project(":backend:services:meal_planner:application"))
    implementation(project(":backend:platform:starter-web"))
    implementation(project(":backend:platform:starter-postgres"))
    implementation(project(":backend:platform:starter-messaging"))

    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation(libs.swagger.annotations.jakarta)
    implementation(project(":backend:contracts:planning-access"))
    implementation(project(":backend:clients:recipe"))
    implementation(project(":backend:clients:user"))
    implementation(project(":backend:contracts:calendar-policy"))
    implementation("tools.jackson.module:jackson-module-kotlin")
    testImplementation(project(":apps:mobile:shared"))
    testImplementation(libs.ktor.client.cio.jvm)
    testImplementation(project(":backend:clients:meal_planner"))
    testImplementation(libs.nimbus.jose.jwt)
    testImplementation(project(":backend:tools:planning-fixture"))
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation(project(":backend:platform:starter-testing"))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

val generatedInternal = layout.buildDirectory.dir("generated/openapi/internal")
val generatedPublic = layout.buildDirectory.dir("generated/openapi/public")
val generatedRuntime = layout.buildDirectory.dir("generated/openapi/runtime")

tasks.named("openApiGenerate") {
    inputs.files(rootProject.fileTree("contracts/openapi/public") { include("*.yaml") })
}

openApiGenerate {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/meal_planner.yaml").asFile.absolutePath)
    outputDir.set(generatedPublic.get().asFile.absolutePath)
    apiPackage.set("com.cookie.meal_planner.generated.api")
    modelPackage.set("com.cookie.meal_planner.generated.model")
    packageName.set("com.cookie.meal_planner.generated")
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
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/meal_planner.yaml").asFile.absolutePath)
}

val validateRuntimeOpenApi = tasks.register<ValidateTask>("validateRuntimeOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
}

tasks.register<GenerateTask>("generateRuntimeOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
    outputDir.set(generatedRuntime.get().asFile.absolutePath)
    apiPackage.set("com.cookie.meal_planner.generated.runtime.api")
    modelPackage.set("com.cookie.meal_planner.generated.runtime.model")
    packageName.set("com.cookie.meal_planner.generated.runtime")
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
        kotlin.srcDir(generatedInternal.map { it.dir("src/main/kotlin") })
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
        ":backend:services:meal_planner:domain:check",
        ":backend:services:meal_planner:application:check",
    )
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("integration","process-e2e")
    }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    description = "Runs MealPlanner HTTP and JDBC integration tests against required containers."
    group = "verification"
    inputs.files("ops/jetstream.json", "ops/calendar-jetstream.json", "ops/nats-permissions.json")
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
    archiveFileName.set("meal_planner.jar")
}

tasks.register("solverBenchmark") {
    group = "verification"
    dependsOn(":backend:services:meal_planner:domain:solverBenchmark")
}

tasks.register<GenerateTask>("generateInternalOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/internal/meal_planner.yaml").asFile.absolutePath)
    inputs.files(rootProject.fileTree("contracts/openapi/public") { include("*.yaml") })
    outputDir.set(generatedInternal.get().asFile.absolutePath)
    packageName.set("com.cookie.meal_planner.generated.internalapi")
    apiPackage.set("com.cookie.meal_planner.generated.internalapi.api")
    modelPackage.set("com.cookie.meal_planner.generated.internalapi.model")
    globalProperties.set(mapOf("apis" to "", "models" to "", "supportingFiles" to "ApiUtil.kt"))
    configOptions.set(mapOf(
        "interfaceOnly" to "true", "skipDefaultInterface" to "true", "useTags" to "true",
        "useSpringBoot4" to "true", "useJackson3" to "true", "useBeanValidation" to "false",
        "requestMappingMode" to "api_interface", "dateLibrary" to "java8", "enumPropertyNaming" to "UPPERCASE",
    ))
}

tasks.register<ValidateTask>("validateInternalOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/internal/meal_planner.yaml").asFile.absolutePath)
    inputs.files(rootProject.fileTree("contracts/openapi/public") { include("*.yaml") })
}
tasks.named("compileKotlin") { dependsOn("generateInternalOpenApi") }
tasks.named("check") { dependsOn("validateInternalOpenApi") }

tasks.register<Test>("processE2e") {
    description = "Runs independent API, worker and publisher JVMs with PostgreSQL and JetStream."
    group = "verification"
    dependsOn(tasks.named("bootJar"))
    val jar = layout.buildDirectory.file("libs/meal_planner.jar")
    inputs.file(jar)
    systemProperty("planner.jar", jar.get().asFile.absolutePath)
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("process-e2e") }
    shouldRunAfter(integrationTest)
}
