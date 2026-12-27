plugins {
    id("com.cookie.kotlin-library")
}

dependencies {
    testImplementation(project(":backend:platform:starter-testing"))
}

tasks.named<Test>("test") { useJUnitPlatform { excludeTags("benchmark") } }
tasks.register<Test>("solverBenchmark") {
    description = "Measure deterministic weekly search on synthetic catalogs"
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("benchmark") }
    maxHeapSize = "128m"
    testLogging.showStandardStreams = true
    outputs.upToDateWhen { false }
}
