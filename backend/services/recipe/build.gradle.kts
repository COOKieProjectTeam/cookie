import org.openapitools.generator.gradle.plugin.tasks.GenerateTask
import org.openapitools.generator.gradle.plugin.tasks.ValidateTask
import org.gradle.api.tasks.testing.Test
import org.springframework.boot.gradle.tasks.bundling.BootJar

plugins {
    id("com.cookie.spring-service")
    alias(libs.plugins.openapi.generator)
}

dependencies {
    implementation(project(":backend:clients:user"))
    implementation(project(":backend:clients:meal_planner"))
    implementation(project(":backend:services:recipe:domain"))
    implementation(project(":backend:services:recipe:application"))
    implementation(project(":backend:platform:starter-web"))
    implementation(project(":backend:contracts:planning-access"))
    implementation(project(":backend:platform:starter-postgres"))
    implementation(project(":backend:platform:starter-messaging"))

    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.security:spring-security-crypto")
    implementation(libs.bouncycastle.provider)
    implementation(libs.nimbus.jose.jwt)
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation(libs.swagger.annotations.jakarta)
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation(project(":backend:platform:starter-testing"))
    testImplementation(project(":apps:mobile:shared"))
    testImplementation(libs.ktor.client.cio.jvm)
    testImplementation(project(":backend:clients:recipe"))
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

val generatedPublic = layout.buildDirectory.dir("generated/openapi/public")
val generatedOperator = layout.buildDirectory.dir("generated/openapi/operator")
val generatedInternal = layout.buildDirectory.dir("generated/openapi/internal")
val generatedRuntime = layout.buildDirectory.dir("generated/openapi/runtime")

openApiGenerate {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml").asFile.absolutePath)
    outputDir.set(generatedPublic.get().asFile.absolutePath)
    apiPackage.set("com.cookie.recipe.generated.api")
    modelPackage.set("com.cookie.recipe.generated.model")
    packageName.set("com.cookie.recipe.generated")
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
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml").asFile.absolutePath)
}

val validateRuntimeOpenApi = tasks.register<ValidateTask>("validateRuntimeOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
}

tasks.register<GenerateTask>("generateRuntimeOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/runtime.yaml").asFile.absolutePath)
    outputDir.set(generatedRuntime.get().asFile.absolutePath)
    apiPackage.set("com.cookie.recipe.generated.runtime.api")
    modelPackage.set("com.cookie.recipe.generated.runtime.model")
    packageName.set("com.cookie.recipe.generated.runtime")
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
        kotlin.srcDir(generatedOperator.map { it.dir("src/main/kotlin") })
        kotlin.srcDir(generatedInternal.map { it.dir("src/main/kotlin") })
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
        ":backend:services:recipe:domain:check",
        ":backend:services:recipe:application:check",
    )
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("integration","process-e2e")
    }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    val plannerJar = project(":backend:services:meal_planner").layout.buildDirectory.file("libs/meal_planner.jar")
    dependsOn(":backend:services:meal_planner:bootJar")
    inputs.file(plannerJar)
    systemProperty("planner.jar",plannerJar.get().asFile.absolutePath)
    inputs.files("ops/jetstream.json","ops/nats-permissions.json").withPathSensitivity(PathSensitivity.RELATIVE)
    description = "Runs Recipe HTTP and JDBC integration tests against required containers."
    inputs.files(fileTree("examples"),fileTree("ops")).withPathSensitivity(PathSensitivity.RELATIVE)
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("integration")
    }
    shouldRunAfter(tasks.named("test"))
}

tasks.processResources {
    from("ops/runtime-grants.sql") { into("db/migration"); rename { "afterMigrate.sql" } }
}

springBoot {
    buildInfo()
}

tasks.named<BootJar>("bootJar") {
    archiveFileName.set("recipe.jar")
}

tasks.register<GenerateTask>("generateOperatorOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/operator/recipe.yaml").asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml"))
    // Flexible JSONB documents are assembled at the adapter boundary. The wire schemas still
    // define the fields CLI consumers can rely on, including per-item validation results.
    schemaMappings.set(listOf(
        "OperatorPage",
        "OperatorIngredient",
        "OperatorDraft",
        "OperatorImport",
        "OperatorResolution",
        "OperatorReview",
        "OperatorPreview",
        "OperatorPublications",
        "OperatorArchive",
        "OperatorRevocation",
        "OperatorVersion"
    ).associateWith { "com.cookie.recipe.Document" })
    outputDir.set(generatedOperator.get().asFile.absolutePath)
    packageName.set("com.cookie.recipe.generated.operatorapi")
    apiPackage.set("com.cookie.recipe.generated.operatorapi.api")
    modelPackage.set("com.cookie.recipe.generated.operatorapi.model")
    globalProperties.set(mapOf("apis" to "", "models" to "", "supportingFiles" to "ApiUtil.kt"))
    configOptions.set(mapOf(
        "interfaceOnly" to "true", "skipDefaultInterface" to "true", "useTags" to "true",
        "useSpringBoot4" to "true", "useJackson3" to "true", "useBeanValidation" to "false",
        "requestMappingMode" to "api_interface", "dateLibrary" to "java8", "enumPropertyNaming" to "UPPERCASE",
    ))
}

tasks.register<ValidateTask>("validateOperatorOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/operator/recipe.yaml").asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml"))
}
tasks.named("compileKotlin") { dependsOn("generateOperatorOpenApi") }
tasks.named("check") { dependsOn("validateOperatorOpenApi") }

val editorialSchema = rootProject.layout.projectDirectory.file("contracts/recipe/recipe-document-v1.schema.json")
tasks.processResources {
    from(editorialSchema)
    from(rootProject.layout.projectDirectory.file("contracts/recipe/recipe-document-v2.schema.json"))
}
tasks.register("validateEditorialSchema") { dependsOn(":validateOperatorAccessPolicies", ":validateRecipeSchema") }
tasks.named("check") { dependsOn("validateEditorialSchema") }

tasks.register<GenerateTask>("generateInternalOpenApi") {
    generatorName.set("kotlin-spring")
    cleanupOutput.set(true)
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/internal/recipe.yaml").asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml"))
    outputDir.set(generatedInternal.get().asFile.absolutePath)
    packageName.set("com.cookie.recipe.generated.internalapi")
    apiPackage.set("com.cookie.recipe.generated.internalapi.api")
    modelPackage.set("com.cookie.recipe.generated.internalapi.model")
    globalProperties.set(mapOf("apis" to "", "models" to "", "supportingFiles" to "ApiUtil.kt"))
    configOptions.set(mapOf(
        "interfaceOnly" to "true", "skipDefaultInterface" to "true", "useTags" to "true",
        "useSpringBoot4" to "true", "useJackson3" to "true", "useBeanValidation" to "false",
        "requestMappingMode" to "api_interface", "dateLibrary" to "java8", "enumPropertyNaming" to "UPPERCASE",
    ))
}

tasks.register<ValidateTask>("validateInternalOpenApi") {
    inputSpec.set(rootProject.layout.projectDirectory.file("contracts/openapi/internal/recipe.yaml").asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("contracts/openapi/public/recipe.yaml"))
}
tasks.named("compileKotlin") { dependsOn("generateInternalOpenApi") }
tasks.named("check") { dependsOn("validateInternalOpenApi") }

tasks.register<Test>("processE2e") {
    group = "verification"
    description = "Runs the Recipe editorial and account lifecycle with real Recipe, Identity and Notification JVM processes."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("process-e2e") }
    shouldRunAfter(integrationTest)
    systemProperty("cookie.test.root", rootProject.layout.projectDirectory.asFile.absolutePath)
    for (service in listOf("identity", "recipe", "notification")) {
        dependsOn(":backend:services:$service:bootJar")
        val jar = rootProject.layout.projectDirectory.file("backend/services/$service/build/libs/$service.jar")
        systemProperty("cookie.test.$service-jar", jar.asFile.absolutePath)
        inputs.file(jar).withPathSensitivity(PathSensitivity.RELATIVE)
    }
    inputs.files(fileTree("examples"),fileTree("ops"),fileTree("src/test") { include("*.py") }).withPathSensitivity(PathSensitivity.RELATIVE)
}
