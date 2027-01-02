import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask
import org.openapitools.generator.gradle.plugin.tasks.ValidateTask
import org.openapitools.codegen.utils.ImplementationVersion
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.nio.file.Files

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("org.yaml:snakeyaml:2.7")
    }
}

plugins {
    alias(libs.plugins.openapi.generator)
}

group = "com.cookie"
version = "0.1.0-SNAPSHOT"

allprojects {
    group = rootProject.group
    version = rootProject.version
}

@CacheableTask
abstract class BundlePublicOpenApiTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val sourceSpecs: ConfigurableFileCollection = project.objects.fileCollection()

    @get:OutputFile
    abstract val outputSpec: RegularFileProperty

    @get:Input
    abstract val bundleVersion: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val architectureModel: RegularFileProperty

    private fun commonSecurity(defaults: List<Any?>): Any? {
        val distinct = defaults.distinct()
        require(distinct.size <= 1) {
            "Public service contracts declare conflicting top-level security defaults. Use operation-level security."
        }
        return distinct.singleOrNull()
    }

    @TaskAction
    fun bundle() {
        val sources = sourceSpecs.files.sortedBy { it.name }
        require(sources.isNotEmpty()) { "At least one active public service OpenAPI contract is required" }

        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val architecture = stringMap(
            yaml.load<Any>(architectureModel.get().asFile.readText()),
            architectureModel.get().asFile.path,
        )
        val tagsByService = listValue(architecture["services"], "architecture services").associate { serviceValue ->
            val service = stringMap(serviceValue, "architecture service")
            val serviceId = service["id"]?.toString() ?: error("Architecture service id is required")
            val ownedTags = listValue(service["openapi_tags"], "architecture service $serviceId openapi_tags")
                .map { it.toString() }
                .toSet()
            serviceId to ownedTags
        }
        val documents = sources.map { source ->
            source to stringMap(yaml.load<Any>(source.readText()), source.path)
        }
        // A bundled contract no longer has the source documents' relative path. Resolve only
        // exact, named component schemas owned by another active file in this directory.
        val owners = documents.associate { (source, document) ->
            val components = document["components"] as? Map<*, *>
            source.name to ((components?.get("schemas") as? Map<*, *>)?.keys.orEmpty())
        }
        fun normalizeRefs(value: Any?): Any? = when (value) {
            is List<*> -> value.map(::normalizeRefs)
            is Map<*, *> -> value.mapValues { (key, child) ->
                if (key == "\$ref" && child is String && !child.startsWith("#/")) {
                    val match = requireNotNull(Regex("""(?:[.]/)?([a-z0-9_]+[.]yaml)#/components/schemas/([a-zA-Z0-9_]+)""").matchEntire(child)) {
                        "Unsupported public contract reference $child"
                    }
                    val (owner, schema) = match.destructured
                    require(schema in owners[owner].orEmpty()) { "Unknown public schema owner for $child" }
                    "#/components/schemas/$schema"
                } else normalizeRefs(child)
            }
            else -> value
        }
        val openApiVersions = documents.map { (_, document) -> document["openapi"] }.distinct()
        require(openApiVersions.size == 1) { "Public service contracts must use one OpenAPI version: $openApiVersions" }

        documents.forEach { (source, document) ->
            require(stringMap(document["info"], "${source.path} info")["version"] != null) {
                "${source.path} info.version is required"
            }
        }

        val paths = linkedMapOf<String, Any?>()
        val tags = linkedMapOf<String, Any?>()
        val servers = linkedMapOf<String, Any?>()
        val components = linkedMapOf<String, LinkedHashMap<String, Any?>>()
        val securityDefaults = mutableListOf<Any?>()
        val operationOwners = linkedMapOf<String, String>()

        documents.forEach { (source, document) ->
            val serviceId = source.nameWithoutExtension
            val ownedTags = tagsByService[serviceId]
                ?: error("Active public contract ${source.name} has no service in architecture model")
            val declaredTags = listValue(document["tags"], "${source.path} tags").map { tagValue ->
                val tag = stringMap(tagValue, "${source.path} tag")
                tag["name"]?.toString() ?: error("${source.path} tag.name is required")
            }.toSet()
            require(declaredTags.isNotEmpty() && declaredTags.all(ownedTags::contains)) {
                "${source.name} declares tags $declaredTags but service $serviceId owns $ownedTags"
            }
            stringMap(document["paths"], "${source.path} paths").forEach { (route, pathItem) ->
                require(!isReservedRuntimePath(route)) {
                    "${source.path} declares reserved runtime route $route; " +
                        "component probes must not enter the public API bundle"
                }
                require(paths.putIfAbsent(route, normalizeRefs(pathItem)) == null) {
                    "Public route $route is owned by more than one service contract"
                }
                stringMap(pathItem, "${source.path} path $route")
                    .filterKeys(HTTP_METHODS::contains)
                    .forEach { (method, operationValue) ->
                        val operation = stringMap(operationValue, "${source.path} $method $route")
                        val operationId = operation["operationId"]?.toString()
                            ?: error("${source.path} $method $route requires operationId")
                        val operationTags = listValue(
                            operation["tags"],
                            "${source.path} $method $route tags",
                        ).map { it.toString() }.toSet()
                        require(operationTags.isNotEmpty() && operationTags.all(ownedTags::contains)) {
                            "$method $route uses tags $operationTags but service $serviceId owns $ownedTags"
                        }
                        val previousOwner = operationOwners.putIfAbsent(operationId, "$method $route")
                        require(previousOwner == null) {
                            "Duplicate operationId $operationId at $previousOwner and $method $route"
                        }
                    }
            }
            listValue(document["tags"], "${source.path} tags").forEach { tagValue ->
                val tag = stringMap(tagValue, "${source.path} tag")
                val name = tag["name"]?.toString() ?: error("${source.path} tag.name is required")
                mergeNamed(tags, name, tag, "tag")
            }
            listValue(document["servers"], "${source.path} servers").forEach { serverValue ->
                val server = stringMap(serverValue, "${source.path} server")
                val url = server["url"]?.toString() ?: error("${source.path} server.url is required")
                mergeNamed(servers, url, server, "server")
            }
            document["components"]?.let { componentsValue ->
                stringMap(componentsValue, "${source.path} components").forEach { (category, entriesValue) ->
                    val target = components.getOrPut(category) { linkedMapOf() }
                    stringMap(entriesValue, "${source.path} components.$category").forEach { (name, value) ->
                        mergeNamed(target, name, normalizeRefs(value), "component $category")
                    }
                }
            }
            document["security"]?.let(securityDefaults::add)
        }

        val sharedSecurity = commonSecurity(securityDefaults)

        val bundled = linkedMapOf<String, Any?>(
            "openapi" to openApiVersions.single(),
            "info" to linkedMapOf(
                "title" to "COOKie Public API",
                "version" to bundleVersion.get(),
                "description" to "Generated from active per-service public OpenAPI contracts.",
            ),
            "x-service-contracts" to sources.map { "contracts/openapi/public/${it.name}" },
        )
        if (servers.isNotEmpty()) bundled["servers"] = servers.values.toList()
        if (tags.isNotEmpty()) bundled["tags"] = tags.values.toList()
        bundled["paths"] = paths
        sharedSecurity?.let { bundled["security"] = it }
        if (components.isNotEmpty()) bundled["components"] = components

        val options = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isPrettyFlow = true
            indent = 2
            indicatorIndent = 0
            width = 160
            splitLines = false
        }
        val output = outputSpec.get().asFile.toPath()
        Files.createDirectories(output.parent)
        Files.writeString(output, Yaml(options).dump(bundled))
    }

    private fun stringMap(value: Any?, context: String): LinkedHashMap<String, Any?> {
        val source = value as? Map<*, *> ?: error("$context must be a mapping")
        return source.entries.associateTo(linkedMapOf()) { (key, nestedValue) ->
            (key as? String ?: error("$context contains a non-string key")) to nestedValue
        }
    }

    private fun listValue(value: Any?, context: String): List<Any?> = when (value) {
        null -> emptyList()
        is List<*> -> value
        else -> error("$context must be a list")
    }

    private fun mergeNamed(target: MutableMap<String, Any?>, name: String, value: Any?, kind: String) {
        val existing = target.putIfAbsent(name, value)
        require(existing == null || existing == value) { "Conflicting public $kind named $name" }
    }

    private fun isReservedRuntimePath(route: String): Boolean =
        route.startsWith("/operator/") || route.startsWith("/internal/") || RESERVED_RUNTIME_PATHS.any { reserved -> route == reserved || route.endsWith(reserved) }

    companion object {
        private val HTTP_METHODS = setOf("get", "put", "post", "delete", "options", "head", "patch", "trace")
        private val RESERVED_RUNTIME_PATHS = setOf("/healthz", "/readyz")
    }
}

abstract class ValidateServiceDescriptorsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val descriptors: ConfigurableFileCollection = project.objects.fileCollection()

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val publicContracts: ConfigurableFileCollection = project.objects.fileCollection()

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val browserContracts: ConfigurableFileCollection = project.objects.fileCollection()

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val serviceModel: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val eventModel: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val runtimeContract: RegularFileProperty

    @TaskAction
    fun validateDescriptors() {
        val descriptorFiles = descriptors.files.sortedBy { it.path }
        require(descriptorFiles.isNotEmpty()) { "At least one service descriptor is required" }

        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        val runtimeContractFile = runtimeContract.get().asFile
        require(runtimeContractFile.isFile) { "Runtime OpenAPI contract is missing" }
        val runtimeDocument = stringMap(
            yaml.load<Any>(runtimeContractFile.readText()),
            runtimeContractFile.path,
        )
        val runtimePaths = stringMap(runtimeDocument["paths"], "${runtimeContractFile.path} paths")
        val missingRuntimePaths = RESERVED_RUNTIME_PATHS - runtimePaths.keys
        require(missingRuntimePaths.isEmpty()) {
            "${runtimeContractFile.path} must define reserved probes $RESERVED_RUNTIME_PATHS; " +
                "missing $missingRuntimePaths"
        }
        RESERVED_RUNTIME_PATHS.forEach { route ->
            val pathItem = stringMap(runtimePaths.getValue(route), "${runtimeContractFile.path} path $route")
            val operation = stringMap(pathItem["get"], "${runtimeContractFile.path} GET $route")
            require(operation["security"] == emptyList<Any?>()) {
                "${runtimeContractFile.path} GET $route must explicitly remain unauthenticated for orchestrator probes"
            }
        }

        val architecture = stringMap(
            yaml.load<Any>(serviceModel.get().asFile.readText()),
            serviceModel.get().asFile.path,
        )
        val defaults = stringMap(architecture["defaults"], "architecture defaults")
        val services = linkedMapOf<String, LinkedHashMap<String, Any?>>()
        listValue(architecture["services"], "architecture services").forEach { serviceValue ->
            val service = stringMap(serviceValue, "architecture service")
            val id = requiredString(service["id"], "architecture service id")
            require(services.putIfAbsent(id, service) == null) { "Duplicate architecture service id $id" }
        }

        val eventsDocument = stringMap(
            yaml.load<Any>(eventModel.get().asFile.readText()),
            eventModel.get().asFile.path,
        )
        val events = linkedMapOf<Pair<String, Int>, LinkedHashMap<String, Any?>>()
        listValue(eventsDocument["events"], "architecture events").forEach { eventValue ->
            val event = stringMap(eventValue, "architecture event")
            val type = requiredString(event["type"], "architecture event type")
            val version = positiveInt(event["version"], "architecture event $type version")
            require(events.putIfAbsent(type to version, event) == null) {
                "Duplicate architecture event $type v$version"
            }
        }

        val contracts = (publicContracts.files + browserContracts.files).associateBy { it.nameWithoutExtension }
        require(contracts.size == publicContracts.files.size + browserContracts.files.size) {
            "Browser and public contracts must have distinct owners"
        }
        val descriptorIdsWithContracts = linkedSetOf<String>()
        val descriptorIds = linkedSetOf<String>()

        descriptorFiles.forEach { descriptorFile ->
            val context = descriptorFile.path
            val descriptor = stringMap(yaml.load<Any>(descriptorFile.readText()), context)
            require(descriptor.keys.all(ALLOWED_DESCRIPTOR_FIELDS::contains)) {
                "$context contains unsupported fields ${descriptor.keys - ALLOWED_DESCRIPTOR_FIELDS}"
            }
            require(positiveInt(descriptor["schema_version"], "$context schema_version") == 1) {
                "$context uses an unsupported schema_version"
            }

            val id = requiredString(descriptor["id"], "$context id")
            require(descriptorIds.add(id)) { "Duplicate service descriptor id $id" }
            require(descriptorFile.parentFile.name == id) {
                "$context must live under backend/services/$id"
            }
            val service = services[id] ?: error("$context references unknown architecture service $id")

            val expectedRuntime = service["runtime"]?.toString()
                ?: requiredString(defaults["backend_runtime"], "architecture default backend_runtime")
            require(descriptor["runtime"]?.toString() == expectedRuntime) {
                "$context runtime ${descriptor["runtime"]} does not match architecture runtime $expectedRuntime"
            }
            require(descriptor["stateful"] == service["stateful"]) {
                "$context stateful=${descriptor["stateful"]} does not match architecture stateful=${service["stateful"]}"
            }
            if (descriptor["stateful"] == true) {
                requiredString(descriptor["database"], "$context database")
            }

            for (scope in listOf("public", "browser")) {
                val field = "${scope}_openapi"
                val spec = descriptor[field]?.let { stringMap(it, "$context $field") } ?: continue
                val expectedSource = "contracts/openapi/$scope/$id.yaml"
                require(spec == mapOf("source" to expectedSource)) {
                    "$context $field must contain only source=$expectedSource"
                }
                val contractFile = contracts[id] ?: error("$context has no active $scope OpenAPI contract")
                require(contractFile.parentFile.name == scope && descriptorIdsWithContracts.add(id)) {
                    "$context $field does not match the contract scope"
                }
                validateContractOwnership(
                    yaml = yaml,
                    contractFile = contractFile,
                    serviceId = id,
                    ownedTags = stringSet(service["openapi_tags"], "architecture service $id openapi_tags"),
                )
            }

            require(descriptor["runtime_openapi"] == "contracts/openapi/runtime.yaml") {
                "$context runtime_openapi must be contracts/openapi/runtime.yaml"
            }

            val messaging = stringMap(descriptor["messaging"], "$context messaging")
            require(messaging.keys == setOf("publishes", "consumes")) {
                "$context messaging supports only publishes and consumes"
            }
            val published = descriptorEvents(messaging["publishes"], "$context messaging.publishes")
            val consumed = descriptorEvents(messaging["consumes"], "$context messaging.consumes")
            require(published.mapTo(linkedSetOf()) { it.first } == stringSet(service["publishes"], "service $id publishes")) {
                "$context publishes do not match docs/architecture/model/services.yaml"
            }
            require(consumed.mapTo(linkedSetOf()) { it.first } == stringSet(service["consumes"], "service $id consumes")) {
                "$context consumes do not match docs/architecture/model/services.yaml"
            }
            published.forEach { eventKey ->
                val event = events[eventKey] ?: error("$context publishes unknown event ${eventKey.first} v${eventKey.second}")
                require(event["producer"] == id) {
                    "$context publishes ${eventKey.first} but its architecture producer is ${event["producer"]}"
                }
            }
            consumed.forEach { eventKey ->
                val event = events[eventKey] ?: error("$context consumes unknown event ${eventKey.first} v${eventKey.second}")
                require(id in stringSet(event["consumers"], "event ${eventKey.first} consumers")) {
                    "$context consumes ${eventKey.first} but is not an architecture consumer"
                }
            }

            require(
                stringSet(descriptor["synchronous_dependencies"], "$context synchronous_dependencies") ==
                    stringSet(service["synchronous_dependencies"], "service $id synchronous_dependencies"),
            ) {
                "$context synchronous_dependencies do not match docs/architecture/model/services.yaml"
            }

            val probes = stringMap(descriptor["probes"], "$context probes")
            require(probes == linkedMapOf("liveness" to "/healthz", "readiness" to "/readyz")) {
                "$context probes must implement the shared runtime contract"
            }
        }

        require(contracts.keys == descriptorIdsWithContracts) {
            "Active public/browser contracts ${contracts.keys} and descriptors $descriptorIdsWithContracts differ"
        }
    }

    private fun validateContractOwnership(
        yaml: Yaml,
        contractFile: java.io.File,
        serviceId: String,
        ownedTags: Set<String>,
    ) {
        val document = stringMap(yaml.load<Any>(contractFile.readText()), contractFile.path)
        val declaredTags = listValue(document["tags"], "${contractFile.path} tags").mapTo(linkedSetOf()) { tagValue ->
            requiredString(stringMap(tagValue, "${contractFile.path} tag")["name"], "${contractFile.path} tag.name")
        }
        require(declaredTags == ownedTags) {
            "${contractFile.path} declares tags $declaredTags but service $serviceId owns $ownedTags"
        }
        stringMap(document["paths"], "${contractFile.path} paths").forEach { (route, pathItemValue) ->
            require(!isReservedRuntimePath(route)) {
                "${contractFile.path} declares reserved runtime route $route; " +
                    "component probes must not be service-owned public operations"
            }
            stringMap(pathItemValue, "${contractFile.path} path $route")
                .filterKeys(HTTP_METHODS::contains)
                .forEach { (method, operationValue) ->
                    val operation = stringMap(operationValue, "${contractFile.path} $method $route")
                    val operationTags = stringSet(
                        operation["tags"],
                        "${contractFile.path} $method $route tags",
                    )
                    require(operationTags.isNotEmpty() && operationTags.all(ownedTags::contains)) {
                        "$method $route uses tags $operationTags but service $serviceId owns $ownedTags"
                    }
                }
        }
    }

    private fun descriptorEvents(value: Any?, context: String): Set<Pair<String, Int>> {
        val result = linkedSetOf<Pair<String, Int>>()
        listValue(value, context).forEach { eventValue ->
            val event = stringMap(eventValue, context)
            require(event.keys == setOf("type", "version")) { "$context entries require only type and version" }
            val type = requiredString(event["type"], "$context type")
            val version = positiveInt(event["version"], "$context $type version")
            require(result.add(type to version)) { "$context contains duplicate $type v$version" }
        }
        return result
    }

    private fun stringMap(value: Any?, context: String): LinkedHashMap<String, Any?> {
        val source = value as? Map<*, *> ?: error("$context must be a mapping")
        return source.entries.associateTo(linkedMapOf()) { (key, nestedValue) ->
            (key as? String ?: error("$context contains a non-string key")) to nestedValue
        }
    }

    private fun listValue(value: Any?, context: String): List<Any?> = when (value) {
        null -> emptyList()
        is List<*> -> value
        else -> error("$context must be a list")
    }

    private fun stringSet(value: Any?, context: String): Set<String> =
        listValue(value, context).mapTo(linkedSetOf()) { requiredString(it, context) }

    private fun requiredString(value: Any?, context: String): String =
        (value as? String)?.takeIf(String::isNotBlank) ?: error("$context must be a non-blank string")

    private fun positiveInt(value: Any?, context: String): Int {
        val number = value as? Number ?: error("$context must be a positive integer")
        val integer = number.toInt()
        require(integer > 0 && number.toDouble() == integer.toDouble()) { "$context must be a positive integer" }
        return integer
    }

    private fun isReservedRuntimePath(route: String): Boolean =
        route.startsWith("/operator/") || route.startsWith("/internal/") || RESERVED_RUNTIME_PATHS.any { reserved -> route == reserved || route.endsWith(reserved) }

    companion object {
        private val ALLOWED_DESCRIPTOR_FIELDS = setOf(
            "schema_version",
            "id",
            "runtime",
            "stateful",
            "database",
            "public_openapi",
            "browser_openapi",
            "runtime_openapi",
            "operator_openapi",
            "internal_openapi",
            "messaging",
            "synchronous_dependencies",
            "infrastructure_dependencies",
            "probes",
            "access",
            "ci",
        )
        private val HTTP_METHODS = setOf("get", "put", "post", "delete", "options", "head", "patch", "trace")
        private val RESERVED_RUNTIME_PATHS = setOf("/healthz", "/readyz")
    }
}

abstract class ValidateOpenApiGenerationConfigTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val generationConfig: RegularFileProperty

    @get:Input
    abstract val generatorVersion: Property<String>

    @get:Input
    abstract val implementedGeneration: MapProperty<String, Any>

    @TaskAction
    fun validateConfiguration() {
        val implemented = implementedGeneration.get()
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        val config = mapping(yaml.load<Any>(generationConfig.get().asFile.readText()), "generation config")
        require(config.keys == setOf("schema_version", "status", "source_contracts", "generator", "rules", "targets", "ci")) {
            "Unsupported or missing OpenAPI generation config fields"
        }
        expect(config["schema_version"], 1, "schema_version")
        expect(config["status"], "accepted", "status")
        val loadedVersion = ImplementationVersion.read()
        expect(generatorVersion.get(), loadedVersion, "Gradle OpenAPI generator version")
        expect(config["generator"], mapOf(
            "product" to "openapi-generator", "version" to loadedVersion,
            "templates_version" to "upstream-$loadedVersion",
        ), "generator")

        val sources = mapping(config["source_contracts"], "source_contracts")
        expect(sources, mapOf(
            "public_services" to "contracts/openapi/public/{service-id}.yaml",
            "public_bundle" to "build/generated/openapi/bundled/public.yaml",
            "public_roadmap" to "contracts/openapi/planned.yaml",
            "browser" to "contracts/openapi/browser/web_bff.yaml",
            "runtime" to "contracts/openapi/runtime.yaml",
            "operator_service_contracts" to "contracts/openapi/operator/{service-id}.yaml",
            "internal_service_contracts" to "contracts/openapi/internal/{service-id}.yaml",
        ), "source_contracts")
        expect(config["rules"], mapOf(
            "contract_first" to true, "public_service_source_of_truth" to true,
            "public_bundle_generated" to true, "public_roadmap_generation" to "forbidden",
            "generated_sources_committed" to false,
            "generated_output_pattern" to "{module}/build/generated/openapi",
            "manual_edits_to_generated_sources" to "forbidden",
            "server_business_logic_generation" to "forbidden",
            "stable_unique_operation_ids" to "required",
            "public_tag_owner_source" to "docs/architecture/model/services.yaml",
            "internal_contract_owner" to "callee_service", "internal_client_granularity" to "per_callee",
            "aggregate_internal_client" to "forbidden",
        ), "rules")
        expect(config["ci"], mapOf(
            "validate_active_service_openapi" to "required", "validate_generated_public_bundle" to "required",
            "validate_local_refs" to "required", "validate_unique_operation_ids" to "required",
            "validate_tag_ownership" to "required",
            "validate_internal_permissions" to "required_after_first_internal_contract",
            "validate_internal_callers" to "required_after_first_internal_contract",
            "validate_client_dependencies_against_sync_calls" to "required_after_gradle_bootstrap",
            "compile_generated_sources" to "required", "regeneration_diff_check" to "required",
        ), "ci")

        val targets = (config["targets"] as? List<*>)?.map { mapping(it, "target") }
            ?: error("targets must be a list")
        val allTargets = targets.associateBy { it["id"] }
        require(allTargets.size == targets.size) { "Duplicate OpenAPI generation target id" }
        val webClient = allTargets.getValue("typescript_public_client")
        expect(webClient, mapOf(
            "id" to "typescript_public_client", "status" to "configured", "source" to "public_bundle",
            "language" to "typescript", "runtime" to "browser", "generator_name" to "typescript-fetch",
            "output" to "build/generated/openapi/typescript",
        ), "typescript_public_client")

        val browserClient = allTargets.getValue("typescript_browser_client")
        expect(browserClient, webClient + mapOf(
            "id" to "typescript_browser_client", "source" to "browser", "output" to "build/generated/openapi/browser",
        ), "typescript_browser_client")
        val targetsById = allTargets - setOf("typescript_public_client", "typescript_browser_client")
        expect(targetsById.keys, setOf(
            "kotlin_browser_transport",
            "kotlin_operator_transport", "kotlin_server_transport", "kotlin_runtime_probes", "kmp_public_client", "kotlin_internal_clients",
        ), "target ids")
        val server = targetsById.getValue("kotlin_server_transport")
        val browserServer = targetsById.getValue("kotlin_browser_transport")
        expect(browserServer, server + mapOf("id" to "kotlin_browser_transport", "source" to "browser"), "browser transport")
        val operator = targetsById.getValue("kotlin_operator_transport")
        expect(operator, server + mapOf("id" to "kotlin_operator_transport", "source" to "operator_service_contracts"), "operator transport")
        val runtime = targetsById.getValue("kotlin_runtime_probes")
        val client = targetsById.getValue("kmp_public_client")
        expect(server - setOf("id", "generator_name", "options"), mapOf(
            "status" to "active", "source" to "public_services", "language" to "kotlin", "runtime" to "jvm",
            "output" to "server_interfaces_routing_and_transport_models", "partition" to "service_contract",
        ), "kotlin_server_transport")
        expect(runtime - setOf("id", "generator_name", "options"), mapOf(
            "status" to "active", "source" to "runtime", "language" to "kotlin", "runtime" to "jvm",
            "output" to "shared_server_interfaces_and_transport_models",
        ), "kotlin_runtime_probes")
        expect(client - setOf("id", "generator_name", "library", "output", "options"), mapOf(
            "status" to "configured", "source" to "public_bundle", "language" to "kotlin",
            "runtime" to "kotlin_multiplatform",
        ), "kmp_public_client")
        val internalClient = targetsById.getValue("kotlin_internal_clients")
        expect(internalClient - setOf("options"), mapOf(
            "id" to "kotlin_internal_clients", "status" to "active", "source" to "internal_service_contracts",
            "language" to "kotlin", "runtime" to "jvm",
            "output" to "backend/clients/{service-id}/build/generated/openapi",
            "module_granularity" to "one_per_callee",
            "allowed_dependencies" to "docs/architecture/model/sync-calls.yaml",
            "access_policy" to "backend/services/{service-id}/service.yaml",
            "generator_name" to "kotlin",
            "library" to "jvm-spring-restclient",
        ), "kotlin_internal_clients")
        val serverOptions = mapping(server["options"], "kotlin_server_transport.options")
        require(serverOptions.keys.containsAll(setOf(
            "interfaceOnly", "skipDefaultInterface", "useTags", "useSpringBoot4", "useJackson3", "useBeanValidation",
        ))) { "kotlin_server_transport.options is missing declared transport generation options" }
        expect(serverOptions["interfaceOnly"], true, "server_business_logic_generation forbids implementations")
        expect(serverOptions["skipDefaultInterface"], true, "server_business_logic_generation forbids default handlers")

        fun source(name: String) = sources.getValue(name).toString()
        expect(implemented["bundleOutput"], source("public_bundle"), "bundle output")
        expect(implemented["tagOwnerSource"],
            mapping(config["rules"], "rules").getValue("public_tag_owner_source"),
            "bundle tag ownership source")
        val contracts = implemented.getValue("publicContracts") as List<*>
        require(contracts.isNotEmpty()) { "No implemented public service contracts" }
        val configuredTasks = mapping(implemented["tasks"], "configured generation tasks")
        val serviceOutputs = mapping(implemented["serviceOutputs"], "service outputs")
        val expectedTasks = linkedSetOf<String>()

        fun validateTask(path: String, target: Map<String, Any?>, input: String, output: String) {
            expectedTasks += path
            val task = mapping(configuredTasks[path], "Generator task $path")
            expect(task["enabled"], true, "$path must execute generation")
            expect(task["input"], input, "$path inputSpec")
            expect(task["output"], output, "$path outputDir")
            expect(task["generator"], target["generator_name"], "$path generatorName")
            expect(task["library"], target["library"] ?: "", "$path library")
            require(task["customTemplates"] == false) {
                "$path overrides the declared upstream templates"
            }
            require(task["externalConfiguration"] == false) {
                "$path has generator configuration outside the validated task options"
            }
            require(task["sourceOverride"] == false) {
                "$path overrides its declared source contract"
            }
            val options = target["options"]?.let { mapping(it, "${target["id"]}.options") }.orEmpty()
            val actualOptions = mapping(task["options"], "$path options")
            if (target["generator_name"] == "kotlin-spring") {
                expect(actualOptions["interfaceOnly"], "true", "$path must generate server interfaces")
                expect(actualOptions["skipDefaultInterface"], "true", "$path must not generate business handlers")
            }
            options.forEach { (key, value) ->
                require(value is Boolean || value is String || value is Number) { "Invalid option $key" }
                expect(actualOptions[key], value.toString(), "$path option $key")
            }
        }

        contracts.forEach { contractValue ->
            val contract = contractValue as? String ?: error("Public contract path must be a string")
            val serviceId = java.io.File(contract).nameWithoutExtension
            expect(contract, source("public_services").replace("{service-id}", serviceId), "public contract $serviceId")
            val output = serviceOutputs[serviceId]?.toString()
                ?: error("Public contract $serviceId has no Gradle service module")
            expect(output, "backend/services/$serviceId/build/generated/openapi", "service generated_output_pattern")
            validateTask(":backend:services:$serviceId:openApiGenerate", server, contract, "$output/public")
            validateTask(":backend:services:$serviceId:generateRuntimeOpenApi", runtime, source("runtime"), "$output/runtime")
        }
        val browserOutput = "backend/services/web_bff/build/generated/openapi"
        expect(serviceOutputs["web_bff"], browserOutput, "browser generated_output_pattern")
        validateTask(":backend:services:web_bff:openApiGenerate", browserServer, source("browser"), "$browserOutput/browser")
        validateTask(":backend:services:web_bff:generateRuntimeOpenApi", runtime, source("runtime"), "$browserOutput/runtime")
        validateTask(":generateTypeScriptBrowserClient", browserClient, source("browser"), browserClient.getValue("output").toString())
        validateTask(":generateTypeScriptPublicClient", webClient,
            source("public_bundle"), webClient.getValue("output").toString())
        validateTask(":generateKmpPublicClient", client,
            source("public_bundle"), client["output"]?.toString() ?: error("KMP output is required"))
        (implemented.getValue("operatorContracts") as List<*>).forEach {
            val contract = it.toString()
            val id = java.io.File(contract).nameWithoutExtension
            expect(contract, source("operator_service_contracts").replace("{service-id}", id), "operator contract $id")
            validateTask(":backend:services:$id:generateOperatorOpenApi", operator, contract, "${serviceOutputs.getValue(id)}/operator")
        }
        (implemented.getValue("internalContracts") as List<*>).forEach { contractValue ->
            val contract = requireNotNull(contractValue as? String)
            val serviceId = java.io.File(contract).nameWithoutExtension
            expect(contract, source("internal_service_contracts").replace("{service-id}", serviceId), "internal contract $serviceId")
            val output = requireNotNull(serviceOutputs[serviceId]) { "No callee module for $serviceId" }
            validateTask(":backend:services:$serviceId:generateInternalOpenApi", server, contract, "$output/internal")
            validateTask(":backend:clients:$serviceId:openApiGenerate", internalClient, contract,
                internalClient.getValue("output").toString().replace("{service-id}", serviceId))
        }
        expect(configuredTasks.keys, expectedTasks, "configured generation tasks; roadmap generation is forbidden")
        expect(implemented["roadmapValidation"], source("public_roadmap"), "roadmap validation source")
        expect(implemented["bundleValidation"], source("public_bundle"), "bundle validation source")
    }

    private fun mapping(value: Any?, context: String): Map<String, Any?> {
        val source = value as? Map<*, *> ?: error("$context must be a mapping")
        return source.entries.associate { (key, nested) ->
            (key as? String ?: error("$context keys must be strings")) to nested
        }
    }

    private fun expect(actual: Any?, expected: Any?, context: String) {
        require(actual == expected) { "$context does not match implemented generation: expected $expected, got $actual" }
    }
}

val validateOpenApiGenerationConfig = tasks.register<ValidateOpenApiGenerationConfigTask>("validateOpenApiGenerationConfig") {
    group = "verification"
    description = "Validate the OpenAPI generation contract against configured Gradle generators."
    generationConfig.set(layout.projectDirectory.file("contracts/openapi/generation.yaml"))
    generatorVersion.set(libs.versions.openapi.generator)
}

val bundledPublicSpec = layout.buildDirectory.file("generated/openapi/bundled/public.yaml")
val validatePlannedOpenApi = tasks.register<ValidateTask>("validatePlannedOpenApi") {
    group = "verification"
    description = "Validate the non-active public API roadmap without using it for generation."
    inputSpec.set(layout.projectDirectory.file("contracts/openapi/planned.yaml").asFile.absolutePath)
    inputs.file(layout.projectDirectory.file("contracts/openapi/public/recipe.yaml")).withPathSensitivity(PathSensitivity.RELATIVE)
    val nutritionSpec = layout.projectDirectory.file("contracts/openapi/public/nutrition.yaml")
    inputs.file(nutritionSpec).withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val document = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any?>>(inputSpec.get().asFile.readText())
        val visited = mutableSetOf<String>()
        fun visit(value: Any?) {
            when (value) {
                is Map<*, *> -> {
                    val ref = value["\$ref"] as? String
                    if (ref != null && ref.startsWith("#/") && visited.add(ref)) {
                        var target: Any? = document
                        for (part in ref.removePrefix("#/").split('/')) {
                            target = (target as? Map<*, *>)?.get(part.replace("~1", "/").replace("~0", "~"))
                        }
                        require(target != null) { "Unresolved planned OpenAPI reference: $ref" }
                        visit(target)
                    }
                    value.values.forEach(::visit)
                }
                is List<*> -> value.forEach(::visit)
            }
        }
        visit(document["paths"])
        val components = document["components"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val schemas = components["schemas"] as? Map<*, *> ?: emptyMap<Any, Any>()
        // A shopping ingredient or a diary food amount is not a cooked yield.
        fun properties(name: String) = (schemas[name] as Map<*, *>)["properties"] as Map<*, *>
        fun units(name: String) = ((properties(name)["unit"] as Map<*, *>)["enum"] as List<*>).toSet()
        require(units("Amount") == setOf("G", "ML", "PIECE")) { "Invalid ingredient Amount units" }
        fun checkAmount(owner: String, field: String, reference: String) {
            require((properties(owner)[field] as Map<*, *>)["\$ref"] == reference) {
                "$owner.$field must use $reference"
            }
        }
        checkAmount("FoodEntryInput", "amount", "#/components/schemas/Amount")
        for (field in listOf("requiredAmount", "haveDeduction", "extraAmount", "buyAmount")) {
            checkAmount("ShoppingListItem", field, "#/components/schemas/Amount")
        }
        checkAmount("Dish", "recipeFact", "./public/nutrition.yaml#/components/schemas/RecipeDiaryFact")
        val nutrition = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any?>>(nutritionSpec.asFile.readText())
        val active = (nutrition["components"] as Map<*, *>)["schemas"] as Map<*, *>
        val fact = (active["RecipeDiaryFact"] as Map<*, *>)["properties"] as Map<*, *>
        require((fact["basisYield"] as Map<*, *>)["\$ref"] == "./recipe.yaml#/components/schemas/RecipeOutputAmount")
        require((fact["consumedAmount"] as Map<*, *>)["\$ref"] == "#/components/schemas/DiaryPortion")
        val unused = schemas.keys.filter { "#/components/schemas/$it" !in visited }
        require(unused.isEmpty()) { "Unused planned OpenAPI schemas: $unused; remove them or reference them from planned operations" }
    }
}

val validateServiceDescriptors = tasks.register<ValidateServiceDescriptorsTask>("validateServiceDescriptors") {
    group = "verification"
    description = "Validate service descriptors against architecture events, services and active OpenAPI contracts."
    dependsOn(validateOpenApiGenerationConfig)
    descriptors.from(fileTree("backend/services") { include("*/service.yaml") })
    publicContracts.from(fileTree("contracts/openapi/public") { include("*.yaml") })
    browserContracts.from(fileTree("contracts/openapi/browser") { include("*.yaml") })
    serviceModel.set(layout.projectDirectory.file("docs/architecture/model/services.yaml"))
    eventModel.set(layout.projectDirectory.file("docs/architecture/model/events.yaml"))
    runtimeContract.set(layout.projectDirectory.file("contracts/openapi/runtime.yaml"))
}

abstract class ValidateInternalAccessPolicies : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val contracts: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val externalContracts: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val operatorContracts: ConfigurableFileCollection

    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val descriptors: ConfigurableFileCollection

    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val graph: RegularFileProperty

    @get:Input
    abstract val clientDependencies: MapProperty<String, List<String>>

    @TaskAction
    fun validate() {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        fun read(file: java.io.File) = yaml.load<Map<String, Any?>>(file.readText())
        fun map(value: Any?): Map<*, *> = value as? Map<*, *> ?: error("Expected an OpenAPI or policy object")
        fun list(value: Any?): List<*> = value as? List<*> ?: error("Expected an OpenAPI or policy list")
        fun operations(document: Map<String, Any?>): List<Pair<String, Map<*, *>>> =
            map(document["paths"]).flatMap { (route, item) ->
                map(item).filterKeys { it in setOf("get", "post", "put", "patch", "delete", "head", "options", "trace") }
                    .values.map { route.toString() to map(it) }
            }

        val calls = list(read(graph.get().asFile)["calls"]).map(::map)
        val edges = calls.associateBy { (it["caller"] as String) to (it["callee"] as String) }
        require(edges.size == calls.size) { "Duplicate caller/callee in sync-calls.yaml" }
        val services = descriptors.files.associate { file -> read(file).let { it["id"] to it } }
        val ids = mutableSetOf<String>()
        for (file in externalContracts.files) {
            for ((_, operation) in operations(read(file))) {
                val id = operation["operationId"] as String
                require(ids.add(id)) { "Duplicate external operationId $id" }
            }
        }
        require(operatorContracts.files.map { it.nameWithoutExtension }.toSet() ==
            services.filterValues { it.containsKey("operator_openapi") }.keys)
        for (file in operatorContracts.files) {
            val service = file.nameWithoutExtension
            val descriptor = services.getValue(service)
            require(map(descriptor["operator_openapi"])["source"] == "contracts/openapi/operator/$service.yaml")
            val policies = list(map(descriptor["access"])["http"]).map(::map).filter { it["contract"] == "operator" }
            val declared = policies.flatMap { policy -> list(policy["operations"]).map { it to policy } }
            val doc = read(file)
            require(map(map(map(doc["components"])["securitySchemes"])["operatorPassword"])["scheme"] == "basic")
            require(list(doc["servers"]).single() == mapOf("url" to "/operator/v1"))
            val methods = operations(doc)
            require(methods.isNotEmpty() && declared.size == methods.size)
            for ((_, op) in methods) {
                val id = op["operationId"] as String
                require(ids.add(id))
                val policy = declared.single { it.first == id }.second
                require(policy["exposure"] == "operator" && policy["permission"] == op["x-cookie-permission"] &&
                    policy["permission"].toString().startsWith("$service.operator."))
                require(map(policy["authentication"]) == mapOf("client_certificate" to "required", "password" to "required"))
                require(op["security"] == listOf(mapOf("operatorPassword" to emptyList<Any>())) &&
                    op["x-cookie-client-certificate"] == "required")
            }
        }
        val callees = contracts.files.map { it.nameWithoutExtension }.toSet()
        require(callees == services.filterValues { it.containsKey("internal_openapi") }.keys) {
            "Every internal API must have a single callee descriptor"
        }
        val grants = mutableMapOf<Pair<String, String>, MutableSet<String>>()
        for (file in contracts.files) {
            val callee = file.nameWithoutExtension
            val descriptor = services.getValue(callee)
            require(map(descriptor["internal_openapi"])["source"] == "contracts/openapi/internal/$callee.yaml")
            val policies = list(map(descriptor["access"])["http"]).map(::map).filter { it["contract"] == "internal" }
            val declared = policies.flatMap { policy -> list(policy["operations"]).map { it to policy } }
            require(declared.map { it.first }.toSet().size == declared.size) { "$callee has duplicate operation policies" }
            val byOperation = declared.toMap()
            val doc = read(file)
            val security = map(map(doc["components"])["securitySchemes"])
            require(map(security["workloadIdentity"])["scheme"] == "bearer")
            val internal = operations(doc)
            require(internal.isNotEmpty() && internal.map { it.second["operationId"] }.toSet() == byOperation.keys)
            for ((route, operation) in internal) {
                val id = operation["operationId"] as? String ?: error("Missing internal operationId")
                require(route.startsWith("/internal/v1/") && ids.add(id)) { "Duplicate or exposed internal route $id" }
                require(operation["security"] == listOf(mapOf("workloadIdentity" to emptyList<Any>()))) { "Missing workload identity on $id" }
                val policy = byOperation.getValue(id)
                val permission = operation["x-cookie-permission"] as? String ?: error("Missing permission for $id")
                require(policy["permission"] == permission && policy["exposure"] == "internal" && permission.startsWith("$callee."))
                val authentication = map(policy["authentication"])
                val userContext = operation["x-cookie-user-context"]
                require(authentication["workload_identity"] == "required" && userContext in setOf("required", "optional", "forbidden") &&
                    authentication["user_context"] == userContext) { "Inconsistent user context for $id" }
                val grant = operation["x-cookie-planning-grant"] ?: "forbidden"
                require(grant in setOf("forbidden", "required") &&
                    (authentication["planning_grant"] ?: "forbidden") == grant &&
                    (grant != "required" || userContext == "forbidden")) { "Invalid planning context for $id" }
                val callers = list(policy["callers"]).map { map(it)["service"] as? String ?: error("Invalid caller for $id") }
                if (grant == "required") require(callers == listOf("meal_planner") && callee in setOf("recipe", "user"))
                require(callers.isNotEmpty() && callers.distinct() == callers) { "Invalid callers for $id" }
                for (caller in callers) {
                    val edge = edges[caller to callee]
                    // provider_ready authorizes only the named provider contract.
                    // It never authorizes a client dependency in the future caller.
                    val allowed = when (edge?.get("implementation")) {
                        "implemented" -> true
                        "provider_ready" -> (userContext == "required" || grant == "required" ||
                            (callee == "identity" && caller == "web_bff" && userContext == "forbidden" &&
                                permission == "identity.owners.authenticate" &&
                                id in setOf("startOwnerActivation", "confirmOwnerActivation", "loginOwner",
                                    "checkOwnerSession", "logoutOwner")) ||
                            (callee == "meal_planner" && caller == "nutrition" && userContext == "forbidden" &&
                                id in setOf("settleDiaryAssignment", "updateDiaryFactLink"))) &&
                            (edge["provider_operations"] as? List<*>)?.contains(id) == true
                        else -> false
                    }
                    require(allowed) {
                        "Internal callers for $id require an explicit implemented or provider_ready grant: $caller -> $callee"
                    }
                    grants.getOrPut(caller to callee) { mutableSetOf() } += id
                }
            }
        }
        for ((pair, edge) in edges) {
            if (edge["implementation"] != "provider_ready") continue
            val operations = list(edge["provider_operations"])
            require(operations.isNotEmpty() && operations.distinct() == operations && operations.toSet() == grants[pair]) {
                "provider_ready operations must match the callee grants for $pair"
            }
        }
        for ((path, dependencies) in clientDependencies.get()) {
            val caller = path.removePrefix(":backend:services:").substringBefore(':')
            for (dependency in dependencies) {
                val callee = dependency.substringAfterLast(':')
                val selfTest = path == ":backend:services:$callee" && dependency.startsWith("testImplementation:")
                val live = path.startsWith(":backend:services:") && (caller to callee) in grants &&
                    edges[caller to callee]?.get("implementation") == "implemented"
                require(callee in callees && (selfTest || live)) { "Internal client $path -> $dependency violates access policy" }
            }
        }
    }
}

val validateInternalAccessPolicies = tasks.register<ValidateInternalAccessPolicies>("validateInternalAccessPolicies") {
    group = "verification"
    description = "Validate internal API workload permissions and callers against the service graph."
    operatorContracts.from(fileTree("contracts/openapi/operator") { include("*.yaml") })
    contracts.from(fileTree("contracts/openapi/internal") { include("*.yaml") })
    externalContracts.from(fileTree("contracts/openapi") { include("public/*.yaml", "browser/*.yaml") })
    descriptors.from(fileTree("backend/services") { include("*/service.yaml") })
    graph.set(layout.projectDirectory.file("docs/architecture/model/sync-calls.yaml"))
}
validateServiceDescriptors.configure { dependsOn(validateInternalAccessPolicies) }

val bundlePublicOpenApi = tasks.register<BundlePublicOpenApiTask>("bundlePublicOpenApi") {
    group = "openapi tools"
    description = "Bundle active per-service public OpenAPI contracts."
    sourceSpecs.from(fileTree("contracts/openapi/public") { include("*.yaml") })
    outputSpec.set(bundledPublicSpec)
    bundleVersion.set(version.toString())
    architectureModel.set(layout.projectDirectory.file("docs/architecture/model/services.yaml"))
}

val validateBundledPublicOpenApi = tasks.register<ValidateTask>("validateBundledPublicOpenApi") {
    group = "verification"
    description = "Validate the generated public OpenAPI bundle."
    dependsOn(bundlePublicOpenApi)
    inputSpec.set(bundledPublicSpec)
}

tasks.register<GenerateTask>("generateKmpPublicClient") {
    group = "openapi tools"
    description = "Generate the KMP client from implemented public service contracts."
    dependsOn(validateBundledPublicOpenApi)
    generatorName.set("kotlin")
    library.set("multiplatform")
    cleanupOutput.set(true)
    inputSpec.set(bundledPublicSpec)
    outputDir.set(layout.projectDirectory.dir("apps/mobile/shared/build/generated/openapi").asFile.absolutePath)
    apiPackage.set("com.cookie.mobile.generated.api")
    modelPackage.set("com.cookie.mobile.generated.model")
    packageName.set("com.cookie.mobile.generated")
    configOptions.set(
        mapOf(
            "dateLibrary" to "kotlinx-datetime",
            "enumPropertyNaming" to "UPPERCASE",
            "sourceFolder" to "src/commonMain/kotlin",
        ),
    )
    typeMappings.set(
        mapOf(
            "object" to "JsonElement",
            "AnyType" to "JsonElement",
        ),
    )
    importMappings.set(mapOf("JsonElement" to "kotlinx.serialization.json.JsonElement"))
}

tasks.register<GenerateTask>("generateTypeScriptPublicClient") {
    group = "openapi tools"
    description = "Generate the browser transport for the public contract compilation check."
    dependsOn(validateOpenApiGenerationConfig, validateBundledPublicOpenApi)
    generatorName.set("typescript-fetch")
    cleanupOutput.set(true)
    inputSpec.set(bundledPublicSpec)
    outputDir.set(layout.buildDirectory.dir("generated/openapi/typescript"))
}

tasks.register<GenerateTask>("generateTypeScriptBrowserClient") {
    group = "openapi tools"
    description = "Generate the same-origin browser client from the isolated Web BFF contract."
    dependsOn(validateOpenApiGenerationConfig, ":backend:services:web_bff:openApiValidate")
    generatorName.set("typescript-fetch")
    cleanupOutput.set(true)
    inputSpec.set(layout.projectDirectory.file("contracts/openapi/browser/web_bff.yaml"))
    outputDir.set(layout.buildDirectory.dir("generated/openapi/browser"))
}

tasks.register("compileKmpPublicClient") {
    group = "verification"
    description = "Generate the active public KMP client and compile its JVM target."
    dependsOn(validateServiceDescriptors, ":apps:mobile:shared:compileKotlinJvm")
}

gradle.projectsEvaluated {
    // Contract paths are portable identifiers, independent of host path separators.
    fun contractPath(file: java.io.File) = relativePath(file).replace(java.io.File.separatorChar, '/')
    val bundle = bundlePublicOpenApi.get()
    val generators = allprojects.flatMap { it.tasks.withType(GenerateTask::class.java).toList() }
        .filter {
            it.inputSpec.isPresent || !it.remoteInputSpec.orNull.isNullOrBlank() ||
                it.inputSpecRootDirectory.isPresent || it.inputSpecFiles.files.isNotEmpty()
        }
    validateInternalAccessPolicies.configure {
        clientDependencies.set(allprojects.associate { module ->
            val dependencies = module.configurations.flatMap { config ->
                config.dependencies.withType(org.gradle.api.artifacts.ProjectDependency::class.java)
                    .filter { it.path.startsWith(":backend:clients:") }
                    .map { config.name + it.path }
            }.distinct()
            module.path to dependencies
        })
    }
    validateOpenApiGenerationConfig.configure {
        implementedGeneration.set(mapOf(
            "bundleOutput" to contractPath(bundle.outputSpec.get().asFile),
            "tagOwnerSource" to contractPath(bundle.architectureModel.get().asFile),
            "publicContracts" to bundle.sourceSpecs.files.map { contractPath(it) }.sorted(),
            "operatorContracts" to fileTree("contracts/openapi/operator") { include("*.yaml") }.files.map { contractPath(it) }.sorted(),
            "internalContracts" to fileTree("contracts/openapi/internal") { include("*.yaml") }.files.map { contractPath(it) }.sorted(),
            "roadmapValidation" to contractPath(validatePlannedOpenApi.get().inputSpec.get().asFile),
            "bundleValidation" to contractPath(validateBundledPublicOpenApi.get().inputSpec.get().asFile),
            "serviceOutputs" to allprojects.filter { it.path.matches(Regex(":backend:services:[^:]+")) }
                .associate { it.name to contractPath(it.layout.buildDirectory.dir("generated/openapi").get().asFile) },
            "tasks" to generators.associate { generator -> generator.path to mapOf(
                "enabled" to (generator.enabled && !generator.dryRun.getOrElse(false)),
                "input" to (generator.inputSpec.orNull?.asFile?.let { contractPath(it) } ?: ""),
                "output" to (generator.outputDir.orNull?.asFile?.let { contractPath(it) } ?: ""),
                "generator" to generator.generatorName.getOrElse(""),
                "library" to generator.library.getOrElse(""),
                "customTemplates" to (generator.templateDir.isPresent || !generator.templateResourcePath.orNull.isNullOrBlank()),
                "externalConfiguration" to (generator.configFile.isPresent || generator.additionalProperties.getOrElse(emptyMap()).isNotEmpty()),
                "sourceOverride" to (!generator.remoteInputSpec.orNull.isNullOrBlank() || generator.inputSpecRootDirectory.isPresent ||
                    generator.inputSpecFiles.files.any { it.canonicalFile != generator.inputSpec.orNull?.asFile?.canonicalFile }),
                "options" to generator.configOptions.getOrElse(emptyMap()),
            ) },
        ))
    }
}

tasks.register("validateOperatorAccessPolicies") { dependsOn(validateInternalAccessPolicies) }

abstract class ValidateRecipeSchema : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val publicSource: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val source: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val schema: RegularFileProperty

    @TaskAction fun validate() {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        fun schemas(input: RegularFileProperty): Map<*, *> {
            val spec = yaml.load<Map<String, Any>>(input.get().asFile.readText())
            return (spec.getValue("components") as Map<*, *>)["schemas"] as Map<*, *>
        }
        // Compare the entire reachable type graph, including nested choices and controls.
        fun reachable(components: Map<*, *>, root: String): Map<String, Any> {
            val result = mutableMapOf<String, Any>()
            fun visit(value: Any?) {
                when (value) {
                    is List<*> -> value.forEach(::visit)
                    is Map<*, *> -> {
                        val ref = value["\$ref"] as? String
                        if (ref != null) {
                            require(ref.startsWith("#/components/schemas/")) { "Expected a local schema reference: $ref" }
                            val name = ref.removePrefix("#/components/schemas/")
                            if (name !in result) {
                                val target = requireNotNull(components[name]) { "Missing schema $name" }
                                result[name] = target
                                visit(target)
                            }
                        }
                        value.values.forEach(::visit)
                    }
                }
            }
            visit(mapOf("\$ref" to "#/components/schemas/$root"))
            return result
        }
        val operator = schemas(source)
        val selection = reachable(schemas(publicSource), "RecipeSelection")
        for ((name, value) in selection) {
            require(operator[name] == value) { "Public and operator schema drift in $name" }
        }

        val document = reachable(operator, "RecipeDocument")
        val export = yaml.load<Map<String, Any>>(schema.get().asFile.readText().replace("#/\$defs/", "#/components/schemas/"))
        val definitions = export["\$defs"] as Map<*, *>
        require(export - setOf("\$schema", "\$defs") == document["RecipeDocument"]) { "Drift in RecipeDocument" }
        require(definitions.keys == document.keys - "RecipeDocument") { "RecipeDocument definitions do not match OpenAPI" }
        definitions.forEach { (name, value) -> require(value == document[name]) { "Drift in $name" } }
    }
}

tasks.register<ValidateRecipeSchema>("validateRecipeSchema") {
    publicSource.set(layout.projectDirectory.file("contracts/openapi/public/recipe.yaml"))
    source.set(layout.projectDirectory.file("contracts/openapi/operator/recipe.yaml"))
    schema.set(layout.projectDirectory.file("contracts/recipe/recipe-document-v2.schema.json"))
}
