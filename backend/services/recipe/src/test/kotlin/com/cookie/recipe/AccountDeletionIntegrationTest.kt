package com.cookie.recipe

import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.operator.*
import com.cookie.recipe.generated.operatorapi.model.*
import org.mockito.Mockito
import java.nio.file.Path
import tools.jackson.databind.node.ObjectNode
import com.cookie.recipe.messaging.*
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.security.Cursors
import com.cookie.recipe.security.IdentityTokens
import com.cookie.recipe.transport.RecipesController
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AccountDeletionIntegrationTest {
    private val mapper = JsonMapper.builder().findAndAddModules().build()
    private lateinit var owner: JdbcTemplate
    private lateinit var db: RecipeDatabase
    private val clock = Clock.systemUTC()
    private val properties = RecipeProperties().apply { cursorKey = UUID.randomUUID().toString() }

    @BeforeAll
    fun init() {
        val admin = DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password)
        owner = JdbcTemplate(admin)
        for (role in listOf("recipe_app", "recipe_operator", "recipe_provisioner"))
            owner.execute("CREATE ROLE $role LOGIN PASSWORD 'test-only-runtime'")
        Flyway.configure().dataSource(admin).load().migrate()
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "recipe_app", "test-only-runtime")
        db = RecipeDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        check(!db.ready())
        // Tests without a broker use a fresh, drained watermark.
        owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()")
        check(db.ready())
    }

    private fun event(user: UUID) = """{
        "event_id":"${UUID.randomUUID()}","event_type":"account.deletion.requested","event_version":1,
        "occurred_at":"2026-12-12T10:00:00Z","producer":"identity","aggregate_type":"account",
        "aggregate_id":"$user","payload":{"accountId":"$user","deletionRequestId":"${UUID.randomUUID()}",
        "requestedAt":"2026-12-12T10:00:00Z"}
    }""".toByteArray()

    @Test
    fun rejectsOutOfRangeDeletionTime() {
        val user = UUID.randomUUID()
        val invalid = event(user).decodeToString().replace("2026-", "+900000-").toByteArray()
        assertThrows<InvalidRecipeEvent> { RecipeDeletion(db, mapper).handle(RecipeDeletion.SUBJECT, invalid) }
        check(!db.deleted(user))
    }

    @Test
    fun dictionaryRejectsInvalidNestedValuesWithoutReceiptsAndProtectsPrimaryProfile() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        val example = mapper.readValue(Path.of("examples/rice.json").toFile(),IngredientDocument::class.java)
        val first = example.profiles.single()
        val ingredient = example.copy(
            editorialKey="dictionary-contract",name="Проверка справочника",aliases=listOf("Тестовый псевдоним"),
            profiles=listOf(first,first.copy(editorialKey="backup",label="Запасной")),
        )
        val key = ingredient.editorialKey
        val created = dictionary.putRecipeIngredient(key,UUID.randomUUID(),ingredient,null,"*").body!!
        val id = created.getValue("ingredientId") as UUID
        val rejected = UUID.randomUUID()
        val invalid = ingredient.copy(aliases=listOf("Тестовый псевдоним","Тестовый псевдоним\u0000"))
        assertThrows<IllegalArgumentException> {
            dictionary.putRecipeIngredient(key,rejected,invalid,"\"1\"",null)
        }
        check(dictionary.get(key)==created)
        check(editor.jdbc.queryForObject("SELECT count(*) FROM operator_commands WHERE idempotency_key=?",Int::class.java,rejected)==0)
        check(editor.jdbc.queryForObject("SELECT count(*) FROM editorial_audit WHERE entity_id=?",Int::class.java,id)==1)

        // The constraint runs at the end of the statement in autocommit, after seeing the final state.
        assertThrows<org.springframework.dao.DataAccessException> {
            editor.jdbc.update("UPDATE ingredient_profiles SET active=false WHERE ingredient_id=? AND editorial_key=?",id,first.editorialKey)
        }
        check(dictionary.get(key)==created)
        val next = ingredient.copy(primaryProfileKey="backup",profiles=ingredient.profiles.drop(1))
        val changed = dictionary.putRecipeIngredient(key,rejected,next,"\"1\"",null).body!!
        check(changed["version"]==2L && changed["ingredientId"]==id)
        check(changed["primaryProfileKey"]=="backup" && mapper.node(changed).rows("profiles").size==1)
        check(dictionary.get(key)==changed)
    }

    @Test
    fun dictionaryAndAuditPagesUseStableOrderAndApplyFiltersBeforeTheLimit() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        val entity = UUID.randomUUID()
        editor.db.transactions.executeWithoutResult { status ->
            status.setRollbackOnly()
            editor.jdbc.update("""INSERT INTO ingredients(id,editorial_key,name,normalized_name,state,base_unit,primary_profile_id)
                SELECT gen_random_uuid(),'page-'||n,'Page '||n,'page '||n,'DRY','G',gen_random_uuid()
                FROM generate_series(100,200) n""")
            editor.jdbc.update("""INSERT INTO ingredient_profiles(id,ingredient_id,editorial_key,label,version,active)
                SELECT primary_profile_id,id,'primary','Основной',1,true FROM ingredients WHERE editorial_key LIKE 'page-%'""")
            editor.jdbc.update("""INSERT INTO editorial_audit(id,action,entity_type,entity_id,request_id,change_digest)
                SELECT gen_random_uuid(),'PUT','ingredient',?,gen_random_uuid(),'test' FROM generate_series(100,200)""",entity)
            fun pages(fetch: (String?) -> Reply) = mapper.node(fetch(null).body!!).let { first ->
                val second = mapper.node(fetch(first.text("nextCursor")).body!!)
                check(first.rows("items").size==100 && second.rows("items").size==1 && !second.has("nextCursor"))
                first.rows("items")+second.rows("items")
            }
            val ingredients = pages {
                Mockito.clearInvocations(editor.jdbc)
                val page = dictionary.listRecipeIngredientsForOperator("Page","DRY",it)
                check(Mockito.mockingDetails(editor.jdbc).invocations.count { call ->
                    call.method.name=="queryForList" && (call.arguments.firstOrNull() as? String)?.contains("FROM ingredients")==true
                }==1)
                page
            }
            check(ingredients.map { it.text("editorialKey") }==(100..200).map { "page-$it" })
            val audit = pages { dictionary.getRecipeEditorialAudit(entity,null,it) }
            check(audit.map { it.id("id") }.distinct().size==101)
        }
    }

    @Test
    fun operatorMayImportButCannotRewriteItemsOrCreateObjectsInPublic() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),DraftStore(editor,EditorialSchema(mapper)))
        val document = mapper.readTree(Path.of("examples/standard.json").toFile()) as ObjectNode
        document.put("editorialKey","grants-check")
        val item = mapOf("expectedEditVersion" to 0,"document" to document)
        val batch = mapper.convertValue(mapOf("formatVersion" to 1,"items" to listOf(item)),ImportBatch::class.java)
        val id = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),batch).body!!).id("batchId")
        check(editor.jdbc.queryForObject("SELECT count(*) FROM public.import_items WHERE batch_id=? AND status='SAVED'",Int::class.java,id)==1)
        assertThrows<org.springframework.dao.DataAccessException> {
            editor.jdbc.update("UPDATE public.import_items SET status=status WHERE batch_id=?",id)
        }
        val provisioner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,"recipe_provisioner","test-only-runtime"))
        for (role in listOf(editor.jdbc,db.jdbc,provisioner)) {
            check(role.queryForObject("SELECT has_schema_privilege('public','CREATE')",Boolean::class.java)==false)
            check(role.queryForObject("SELECT has_function_privilege('public.project_version()','EXECUTE')",Boolean::class.java)==false)
            assertThrows<org.springframework.dao.DataAccessException> {
                role.execute("CREATE TABLE public.recipe_forbidden_test(id integer)")
            }
        }
        check(owner.queryForObject("""SELECT 'search_path=pg_catalog, public, pg_temp'=ANY(proconfig)
            FROM pg_proc WHERE oid='public.project_version()'::regprocedure""",Boolean::class.java)==true)
        owner.execute("GRANT UPDATE(status) ON import_items TO recipe_operator")
        try {
            check(!editor.db.ready(operator=true))
            assertThrows<org.springframework.dao.DataAccessException> {
                owner.execute(java.nio.file.Files.readString(Path.of("ops/runtime-grants.sql")))
            }
        } finally {
            owner.execute("REVOKE UPDATE(status) ON import_items FROM recipe_operator")
        }
        check(editor.db.ready(operator=true))
    }

    @Test
    fun rejectsColumnPrivilegeDrift() {
        val verification = java.nio.file.Files.readString(Path.of("ops/runtime-grants.sql"))
        owner.execute(verification)
        owner.execute("GRANT UPDATE(action) ON editorial_audit TO recipe_app")
        try {
            assertThrows<org.springframework.dao.DataAccessException> { owner.execute(verification) }
        } finally {
            owner.execute("REVOKE UPDATE(action) ON editorial_audit FROM recipe_app")
        }
    }

    @Test
    fun rollbackAndRedelivery() {
        val user = UUID.randomUUID()
        val bytes = event(user)
        val handler = RecipeDeletion(db, mapper)
        db.transactions.executeWithoutResult {
            handler.handle(RecipeDeletion.SUBJECT, bytes)
            check(db.deleted(user))
            it.setRollbackOnly()
        }
        check(!db.deleted(user))
        repeat(2) { handler.handle(RecipeDeletion.SUBJECT, bytes) }
        assertThrows<RecipeFailure> { db.forAccount(user) { error("resurrection") } }
        for (sql in listOf("DELETE FROM account_tombstones", "TRUNCATE inbox_events",
                "DELETE FROM flyway_schema_history", "UPDATE ingredients SET active=false"))
            assertThrows<org.springframework.dao.DataAccessException> { db.jdbc.execute(sql) }
    }

    @Test
    fun committedBeforeLostAckIsRedelivered() {
        val subject = RecipeDeletion.SUBJECT
        val cfg = RecipeProperties().apply { natsUrl = "nats://"+broker.host+":"+broker.getMappedPort(4222) }
        val env = MockEnvironment().apply { setActiveProfiles("test") }
        val user = UUID.randomUUID()
        val handle = RecipeDeletion(db, mapper)
        val durable = "recipe-recovery-test"
        val stream = RecipeBroker.STREAM
        val first = RecipeBroker(cfg,env)
        val bytes = event(user)
        try {
            val connected = first.connection()
            connected.jetStreamManagement().addOrUpdateConsumer(stream,
                io.nats.client.api.ConsumerConfiguration.builder().durable(durable)
                    .deliverPolicy(io.nats.client.api.DeliverPolicy.New)
                    .ackPolicy(io.nats.client.api.AckPolicy.Explicit)
                    .ackWait(java.time.Duration.ofSeconds(1)).filterSubjects(listOf(subject)).build())
            val subscription = connected.jetStream().subscribe(null,io.nats.client.PullSubscribeOptions.bind(stream,durable))
            connected.jetStream().publish(subject,bytes)
            val message = subscription.fetch(1,java.time.Duration.ofSeconds(4)).single()
            handle.handle(message.subject,message.data)
            check(db.deleted(user))
            // Close the connection without acknowledging the delivery.
        } finally { first.close() }
        val second = RecipeBroker(cfg,env)
        try {
            val subscription = second.connection().jetStream().subscribe(null,io.nats.client.PullSubscribeOptions.bind(stream,durable))
            val repeated = subscription.fetch(1,java.time.Duration.ofSeconds(5)).single()
            check(repeated.metaData().deliveredCount()>=2 && repeated.data.contentEquals(bytes))
            handle.handle(repeated.subject,repeated.data)
            repeated.ackSync(java.time.Duration.ofSeconds(3))
            val id = mapper.readTree(bytes).id("event_id")
            check(owner.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Int::class.java,id)==1)
        } finally { second.close() }
    }

    @Test
    fun deletionSerializesWithWriteAndReplay() {
        val user = UUID.randomUUID()
        val deletion = RecipeDeletion(db,mapper)
        val started = java.util.concurrent.CountDownLatch(1)
        val future = db.forAccount(user,true) {
            db.jdbc.update("INSERT INTO recipe_account_state(account_id) VALUES (?)",user)
            val f = java.util.concurrent.CompletableFuture.runAsync {
                started.countDown()
                deletion.handle(RecipeDeletion.SUBJECT,event(user))
            }
            check(started.await(5,java.util.concurrent.TimeUnit.SECONDS))
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until {
                owner.queryForObject("SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND NOT granted)",
                    Boolean::class.java) == true
            }
            check(!f.isDone)
            f
        }
        future.get(5,java.util.concurrent.TimeUnit.SECONDS)
        check(db.deleted(user))
        check(owner.queryForObject("SELECT count(*) FROM recipe_account_state WHERE account_id=?",Int::class.java,user)==0)
        assertThrows<RecipeFailure> { db.forAccount(user,true) { error("account recreated") } }
        assertThrows<org.springframework.dao.DataAccessException> {
            db.jdbc.update("INSERT INTO recipe_account_state(account_id) VALUES (?)",user)
        }
    }

    @Test
    fun quarantineThenIndependentDeletion() {
        properties.natsUrl = "nats://${broker.host}:${broker.getMappedPort(4222)}"
        val connection = RecipeBroker(properties, MockEnvironment().apply { setActiveProfiles("test") })
        try {
            val user = UUID.randomUUID()
            val js = connection.connection().jetStream()
            val meter = SimpleMeterRegistry()
            val listener = RecipeConsumer(connection, properties, RecipeDeletion(db, mapper), db, meter)
            owner.execute("REVOKE INSERT ON message_quarantine FROM recipe_app")
            try {
                js.publish(RecipeDeletion.SUBJECT, "{}".toByteArray())
                val bytes = event(user)
                repeat(2) { js.publish(RecipeDeletion.SUBJECT, bytes) }
                for (attempt in 1..6) {
                    listener.poll()
                    if (db.deleted(user)) break
                }
                check(db.deleted(user))
                check(meter.get("cookie.recipe.inbox.failures").counter().count()>0)
                check(db.jdbc.queryForObject("SELECT count(*) FROM message_quarantine WHERE stream_sequence>0", Int::class.java) == 0)
            } finally { owner.execute("GRANT INSERT ON message_quarantine TO recipe_app") }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(15)).until {
                listener.poll()
                db.jdbc.queryForObject("SELECT count(*) FROM message_quarantine WHERE stream_sequence>0", Int::class.java)==1
            }
        } finally { connection.close() }
    }

    private fun editors(): Editors {
        val operator = UUID.randomUUID()
        owner.update("""INSERT INTO operator_principals(id,login,certificate_spki_sha256,password_hash,enabled)
            VALUES(?,?,?,?,true)""",operator,operator.toString(),operator.toString(),"disabled")
        val request = MockHttpServletRequest("POST","/operator/v1/imports")
        val auth = Mockito.mock(Authentication::class.java)
        Mockito.`when`(auth.authenticate(request)).thenReturn(Principal(operator,"editor",1,"test"))
        val source = DriverManagerDataSource(postgres.jdbcUrl,"recipe_operator","test-only-runtime")
        val store = RecipeDatabase(Mockito.spy(JdbcTemplate(source)), TransactionTemplate(DataSourceTransactionManager(source)))
        return Editors(request,auth,store,mapper)
    }

    @Test
    fun operatorRetryAfterOnlyForTimedBlock() {
        val editor = editors()
        val row = owner.queryForMap("SELECT id,login FROM operator_principals ORDER BY updated_at DESC LIMIT 1")
        val key = java.security.KeyPairGenerator.getInstance("EC").generateKeyPair().public
        val certificate = Mockito.mock(java.security.cert.X509Certificate::class.java)
        Mockito.`when`(certificate.publicKey).thenReturn(key)
        owner.update("UPDATE operator_principals SET certificate_spki_sha256=? WHERE id=?",sha(key.encoded),row["id"])
        val request = MockHttpServletRequest("GET","/operator/v1/ingredients").apply {
            isSecure = true
            setAttribute("jakarta.servlet.request.X509Certificate",arrayOf(certificate))
            addHeader("Authorization","Basic "+java.util.Base64.getEncoder().encodeToString((row["login"].toString()+":test").toByteArray()))
        }
        val auth = Authentication(editor.db,MockEnvironment().withProperty("server.ssl.enabled","true")
            .withProperty("server.ssl.client-auth","need"))
        fun denied() : String? {
            val failure = assertThrows<RecipeFailure> { auth.authenticate(request) }
            check(failure.status==429 && failure.code=="TOO_MANY_ATTEMPTS")
            return com.cookie.recipe.transport.Errors().failure(failure,request).headers.getFirst("Retry-After")
        }
        val permits = org.springframework.test.util.ReflectionTestUtils.getField(auth,"permits") as java.util.concurrent.Semaphore
        permits.drainPermits()
        check(denied()==null)
        permits.release()
        editor.db.transact {
            editor.db.jdbc.update("""INSERT INTO operator_auth_attempts(operator_id,failures,blocked_until)
                VALUES(?,5,now()+interval '60.01 seconds')""",row["id"])
            org.junit.jupiter.api.Assertions.assertEquals("61",denied())
        }
    }

    @Test
    fun revocationWaitsForCurrentTransactionAndRejectsPriorProof() {
        val editor = editors()
        val operator = editor.db
        val row = owner.queryForMap("SELECT * FROM operator_principals WHERE enabled ORDER BY updated_at DESC LIMIT 1")
        val proof = Principal(row["id"] as UUID,row["login"] as String,1,row["certificate_spki_sha256"] as String)
        val auth = Authentication(operator,MockEnvironment().withProperty("server.ssl.enabled","true")
            .withProperty("server.ssl.client-auth","need"))
        val source = DriverManagerDataSource(postgres.jdbcUrl,"recipe_provisioner","test-only-runtime")
        val provisioner = TransactionTemplate(DataSourceTransactionManager(source))
        val revoked = operator.transactions.execute {
            auth.recheck(proof)
            val future = java.util.concurrent.CompletableFuture.runAsync {
                provisioner.executeWithoutResult { changeOperator(JdbcTemplate(source),proof.login,true,null,null) }
            }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until {
                owner.queryForObject("SELECT EXISTS(SELECT FROM pg_locks WHERE locktype='advisory' AND NOT granted)",
                    Boolean::class.java) == true
            }
            check(!future.isDone)
            editor.run(UUID.randomUUID()) { mapOf("version" to 1L) }
            operator.jdbc.update("INSERT INTO recipes(id,editorial_key) VALUES(?,?)",UUID.randomUUID(),"before-revoke")
            future
        }!!
        revoked.get(10,java.util.concurrent.TimeUnit.SECONDS)
        val denied = assertThrows<RecipeFailure> {
            operator.transactions.executeWithoutResult {
                auth.recheck(proof)
                error("revoked operator regained access")
            }
        }
        check(denied.message=="INVALID_OPERATOR")
        check(owner.queryForObject("SELECT credential_epoch FROM operator_principals WHERE id=?",Long::class.java,proof.id)==2L)
        check(owner.queryForObject("SELECT count(*) FROM editorial_audit WHERE action='REVOKE' AND entity_id=?",
            Int::class.java,proof.id)==1)
    }


    @Test
    fun quarantineSeparatesDigestsAcrossSequenceReuse() {
        val insert = """INSERT INTO message_quarantine(stream_sequence,subject,message_hash,reason)
            VALUES (0,?,?,'invalid_deletion_envelope') ON CONFLICT DO NOTHING"""
        check(db.jdbc.update(insert,RecipeDeletion.SUBJECT,"first")==1)
        check(db.jdbc.update(insert,RecipeDeletion.SUBJECT,"first")==0)
        check(db.jdbc.update(insert,RecipeDeletion.SUBJECT,"next")==1)
    }

    @Test
    fun changedErasurePolicyCannotAcknowledgeAFalseDeletion() {
        val user = UUID.randomUUID()
        val body = event(user)
        val handler = RecipeDeletion(db,mapper)
        db.jdbc.update("INSERT INTO recipe_account_state(account_id) VALUES (?)",user)
        owner.execute("ALTER POLICY state_erasure ON recipe_account_state USING(false)")
        try {
            check(!db.ready())
            assertThrows<IllegalStateException> { handler.handle(RecipeDeletion.SUBJECT,body) }
            check(!db.deleted(user))
        } finally {
            owner.execute("""ALTER POLICY state_erasure ON recipe_account_state USING(
                EXISTS(SELECT FROM account_tombstones t WHERE t.account_id=recipe_account_state.account_id))""")
        }
        check(db.ready())
        check(handler.handle(RecipeDeletion.SUBJECT,body))
        check(db.deleted(user))
    }

    @Test
    fun rejectsMissingAndExtraEffectiveGrants() {
        val verify = java.nio.file.Files.readString(Path.of("ops/runtime-grants.sql"))
        for ((drift,repair) in listOf(
            "REVOKE DELETE ON recipe_account_state FROM recipe_app" to "GRANT DELETE ON recipe_account_state TO recipe_app",
            "GRANT UPDATE(current_version,status) ON recipes TO recipe_app" to "REVOKE UPDATE(current_version,status) ON recipes FROM recipe_app",
            "ALTER TABLE recipe_account_state DISABLE ROW LEVEL SECURITY" to "ALTER TABLE recipe_account_state ENABLE ROW LEVEL SECURITY",
        )) {
            owner.execute(drift)
            try {
                assertThrows<org.springframework.dao.DataAccessException> { owner.execute(verify) }
                check(!db.ready())
            } finally { owner.execute(repair) }
        }
        check(db.ready())
    }

    @Test
    fun lostDeletionDuringRetentionOutageRequiresReconciliation(@org.junit.jupiter.api.io.TempDir dir: Path) {
        GenericContainer("nats:2.14.6-alpine3.22").withExposedPorts(4222).withCommand("-js").use { server ->
            server.start()
            val config = RecipeProperties().apply { natsUrl = "nats://${server.host}:${server.getMappedPort(4222)}" }
            val connection = RecipeBroker(config,MockEnvironment().apply { setActiveProfiles("test") })
            val user = UUID.randomUUID()
            val victim = event(user)
            val manager = connection.connection().jetStreamManagement()
            val stream = RecipeBroker.STREAM
            val listener = RecipeConsumer(connection,config,RecipeDeletion(db,mapper),db,SimpleMeterRegistry())
            try {
                manager.updateStream(io.nats.client.api.StreamConfiguration.builder(manager.getStreamInfo(stream).configuration)
                    .duplicateWindow(java.time.Duration.ofSeconds(1)).maxAge(java.time.Duration.ofSeconds(1)).build())
                val connected = connection.connection()
                fun metadata(subject: String) = mapper.readTree(connected.request(subject,"{}".toByteArray(),
                    java.time.Duration.ofSeconds(3))!!.data)
                val info = metadata("\$JS.API.STREAM.INFO.$stream")
                val durable = metadata("\$JS.API.CONSUMER.INFO.$stream.${RecipeDeletion.CONSUMER}")
                val python = if (System.getProperty("os.name").startsWith("Windows")) listOf("py","-3.13") else listOf("python3")
                val collector = ProcessBuilder(python+listOf("-c","""
                    import json, runpy, sys
                    fetch = iter(json.load(sys.stdin))
                    result = runpy.run_path('ops/observe-retention.py')['sample'](lambda *args: next(fetch))
                    print(json.dumps(result))
                """.trimIndent())).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                collector.outputStream.use { it.write(mapper.writeValueAsBytes(listOf(info,durable,info))) }
                val report = dir.resolve("observation.json")
                java.nio.file.Files.write(report,collector.inputStream.readAllBytes())
                check(collector.waitFor(10,java.util.concurrent.TimeUnit.SECONDS) && collector.exitValue()==0)
                val observed = RetentionReport.read(report.toString())
                check(observed.drained && observed.consistent && observed.last==0L)
                config.retentionReport=report.toString()
                config.provisionLocalBroker=false
                owner.update("UPDATE recipe_delivery_guard SET checked_at=NULL")
                listener.sampleBacklog()
                check(db.ready())
                config.provisionLocalBroker=true
                connected.jetStream().publish(RecipeDeletion.SUBJECT,victim)
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).until {
                    manager.getStreamInfo(stream).streamState.msgCount==0L
                }
                // The durable still exists. Expiry alone consumed an unverified stream sequence.
                check(manager.getConsumerInfo(stream,RecipeDeletion.CONSUMER).numPending==0L)
                listener.sampleBacklog()
                connection.close()
                val restarted = RecipeBroker(config,MockEnvironment().apply { setActiveProfiles("test") })
                try {
                    RecipeConsumer(restarted,config,RecipeDeletion(db,mapper),db,SimpleMeterRegistry()).sampleBacklog()
                    check(!db.deleted(user))
                    val ex = assertThrows<RecipeFailure> { db.forAccount(user,true) { error("writes enabled during gap") } }
                    check(ex.status==503 && !db.ready())
                    RecipeDeletion(db,mapper).handle(RecipeDeletion.SUBJECT,victim)
                    check(db.deleted(user))
                } finally { restarted.close() }
            } finally {
                connection.close()
                // Test owner simulates explicit reconciliation. No reset available to runtime.
                owner.update("UPDATE recipe_delivery_guard SET blocked=false,checked_at=clock_timestamp(),generation=NULL,verified_through=0")
            }
        }
    }

    @Test
    fun productionReportUsesBoundedMetadataWithoutRuntimeStreamAccess(@org.junit.jupiter.api.io.TempDir dir: Path) {
        val path = dir.resolve("observation.json")
        val created = java.time.Instant.now().toString()
        val data = mapOf("stream" to created,"durable" to created,"sampled" to created,"first" to 1,
            "last" to 40,"drained" to true,"consistent" to true)
        java.nio.file.Files.writeString(path,mapper.writeValueAsString(data))
        val report = RetentionReport.read(path.toString())
        check(report.first==1L && report.last==40L && report.consistent && report.drained)
        java.nio.file.Files.writeString(path," ".repeat(4096)+mapper.writeValueAsString(data))
        assertThrows<IllegalArgumentException> { RetentionReport.read(path.toString()) }
    }

    @Test
    fun rewoundStreamBlocksWritesButOutOfOrderReportsDoNot() {
        try {
            owner.update("UPDATE recipe_delivery_guard SET checked_at=NULL,generation=NULL,verified_through=0")
            fun observe(last: Long, secondsAgo: Int) = db.jdbc.queryForObject(
                """SELECT observe_recipe_delivery('same-generation',1,?,
                    clock_timestamp()-make_interval(secs=>?),true)""",Boolean::class.java,last,secondsAgo)
            check(observe(100L,20)==true)
            check(observe(80L,30)==true && db.ready())
            check(observe(80L,10)==false && !db.ready())
            check(observe(101L,0)==false)
        } finally {
            owner.update("UPDATE recipe_delivery_guard SET blocked=false,checked_at=clock_timestamp(),generation=NULL,verified_through=0")
        }
    }

    @Test
    fun roleRenumberingPreservesPolicySignature() {
        // Simulate logical restore in an isolated transaction. A newly allocated role owns a different OID.
        val tx = TransactionTemplate(DataSourceTransactionManager(requireNotNull(owner.dataSource)))
        tx.executeWithoutResult { status ->
            status.setRollbackOnly()
            owner.execute("ALTER ROLE recipe_app RENAME TO pre_restore_recipe_app")
            owner.execute("CREATE ROLE recipe_app")
            check(owner.queryForObject("SELECT 'recipe_app'::regrole <> 'pre_restore_recipe_app'::regrole",
                Boolean::class.java)==true)
            check(owner.queryForObject("SELECT recipe_rls_signature() <> recipe_rls_expected()",Boolean::class.java)==true)
            for (policy in listOf("state_live","state_visible","state_erasure","state_update"))
                owner.execute("ALTER POLICY $policy ON recipe_account_state TO recipe_app")
            check(owner.queryForObject("SELECT recipe_rls_signature()=recipe_rls_expected()",Boolean::class.java)==true)
        }
        check(db.ready())
    }

    @Test
    fun expiredObservationRequiresContinuityAndDrainedDurable() {
        try {
            owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()-interval '6 minutes'")
            check(!db.ready())
            check(db.forAccount(UUID.randomUUID()) { db.revision() }.isNotEmpty())
            db.jdbc.queryForObject("SELECT observe_recipe_delivery('same',1,5,now(),false)",Boolean::class.java)
            check(!db.deliverySafe())
            db.jdbc.queryForObject("SELECT observe_recipe_delivery('same',1,5,now(),true)",Boolean::class.java)
            check(db.deliverySafe())
            db.jdbc.queryForObject("SELECT observe_recipe_delivery('recreated',1,5,now(),true)",Boolean::class.java)
            check(!db.deliverySafe())
            assertThrows<org.springframework.dao.DataAccessException> {
                db.jdbc.update("UPDATE recipe_delivery_guard SET blocked=false")
            }
        } finally {
            owner.update("UPDATE recipe_delivery_guard SET blocked=false,checked_at=clock_timestamp(),generation=NULL,verified_through=0")
        }
    }

    @Test
    fun rejectsRecipeSnapshotPrivilegeDrift() {
        owner.execute("GRANT UPDATE(snapshot) ON cooking_sessions TO recipe_app")
        try {
            assertThrows<org.springframework.dao.DataAccessException> {
                owner.execute(java.nio.file.Files.readString(Path.of("ops/runtime-grants.sql")))
            }
        } finally {
            owner.execute("REVOKE UPDATE(snapshot) ON cooking_sessions FROM recipe_app")
        }
    }

    @Test
    fun isolatesBadDietsAndInvalidText() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),DraftStore(editor,EditorialSchema(mapper)))
        val batch = mapper.convertValue(mapOf("formatVersion" to 1, "items" to listOf(
            mapOf("editorialKey" to "diet-error","dietTags" to listOf("LOW_SALT")),
            mapOf("editorialKey" to "invalid-text","title" to "Food\u0000"),
            mapOf("editorialKey" to "valid-text","title" to "Рис"),
        ).map { mapOf("expectedEditVersion" to 0,"document" to it + ("formatVersion" to 1)) }),ImportBatch::class.java)
        val rows = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),batch).body!!).rows("items")
        check(rows.map { it.text("status") } == listOf("ERROR","ERROR","SAVED"))
    }

    @Test
    fun replacingOneOfTwoSharedDraftsInvalidatesOutstandingResolution() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),DraftStore(editor,EditorialSchema(mapper)))
        val docs = listOf("affected-first","affected-second").map { key ->
            val doc = mapper.readTree(Path.of("examples/standard.json").toFile()) as ObjectNode
            doc.put("editorialKey",key)
            doc.rows("variants").first().rows("lines").forEach {
                (it.path("ingredient") as ObjectNode).put("name","Test-"+it.path("ingredient").text("name"))
            }
            doc
        }
        val batch = mapper.convertValue(mapOf("formatVersion" to 1,"items" to docs.map {
            mapOf("expectedEditVersion" to 0,"document" to it)
        }),ImportBatch::class.java)
        val report = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),batch).body!!)
        val original = report.rows("requirements").first()
        docs.first().put("title","Another draft")
        drafts.putRecipeDraft("affected-first",UUID.randomUUID(),mapper.treeToValue(docs.first(),RecipeDocument::class.java),"\"1\"",null)
        val ingredient = mapper.readTree(Path.of("examples/rice.json").toFile()) as ObjectNode
        ingredient.put("editorialKey","shared-test")
        ingredient.put("name",original.path("requirement").text("name"))
        ingredient.put("state",original.path("requirement").text("state"))
        val choice = mapper.convertValue(mapOf("newIngredient" to ingredient),Resolution::class.java)
        val stale = assertThrows<RecipeFailure> {
            drafts.resolveRecipeImportRequirement(report.id("batchId"),original.id("id"),UUID.randomUUID(),"\"1\"",choice)
        }
        check(stale.status in setOf(409,412))
        check(owner.queryForObject("SELECT edit_version FROM recipes WHERE editorial_key='affected-second'",Long::class.java)==1L)
        check(owner.queryForObject("SELECT count(*) FROM ingredients WHERE editorial_key='shared-test'",Int::class.java)==0)
    }

    @Test
    fun explicitPutReplacesPreviouslyConfirmedBatchChoiceEvenWhenJsonIsIdentical() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        val store = DraftStore(editor,EditorialSchema(mapper))
        val drafts = Drafts(editor,dictionary,store)
        val review = Review(editor,store,SnapshotFactory(editor,store))
        val key = "switch-source"
        val rice = mapper.readTree(Path.of("examples/rice.json").toFile()) as ObjectNode
        rice.put("editorialKey",key).put("name","Direct rice")
        val profile = (rice.rows("profiles").single() as ObjectNode).deepCopy().put("editorialKey","light")
        (profile.path("nutritionPer100") as ObjectNode).put("calories","111")
        (rice.path("profiles") as tools.jackson.databind.node.ArrayNode).add(profile)
        editor.db.transact { dictionary.save(key,rice,0) }
        val doc = (mapper.readTree(Path.of("examples/standard.json").toFile()) as ObjectNode).put("editorialKey",key)
        val variant = doc.rows("variants").first() as ObjectNode
        val line = variant.rows("lines").first()
        (line.path("ingredient") as ObjectNode).put("name","Direct rice").put("ingredientKey",key).put("profileKey","standard")
        variant.putArray("lines").add(line)
        val step = variant.rows("steps").first()
        variant.putArray("steps").add(step)
        val batch = mapper.convertValue(mapOf("formatVersion" to 1,"items" to listOf(
            mapOf("expectedEditVersion" to 0,"document" to doc))),ImportBatch::class.java)
        val report = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),batch).body!!)
        val pick = mapper.convertValue(mapOf("ingredientKey" to key,"profileKey" to "light"),Resolution::class.java)
        drafts.resolveRecipeImportRequirement(report.id("batchId"),report.rows("requirements").single().id("id"),
            UUID.randomUUID(),"\"1\"",pick)
        fun energy(version: Long) = mapper.node(review.reviewRecipeDraft(key,UUID.randomUUID(),"\"$version\"").body!!)
            .rows("variants").single().path("original").path("nutritionTotal").text("calories")
        check(energy(2)=="333.000")
        val current = mapper.node(drafts.putRecipeDraft(key,UUID.randomUUID(),
            mapper.treeToValue(doc,RecipeDocument::class.java),"\"3\"",null).body!!)
        check(!current.has("reviewDigest") && !current.has("batchId"))
        check(current.rows("bindings").single().text("binding_mode")=="DIRECT")
        check(energy(4)=="1050.000")
    }

    @Test
    fun partialBatchAndReplay() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),DraftStore(editor,EditorialSchema(mapper)))
        val batch = mapper.readTree(Path.of("examples/batch-20.json").toFile())
        (batch.path("items").path(2).path("document") as ObjectNode).put("title",true)
        val command = mapper.treeToValue(batch,ImportBatch::class.java)
        val key = UUID.randomUUID()
        val result = mapper.node(drafts.importRecipeBatch(key,command).body!!)
        check(result.rows("items").count { it.text("status")=="SAVED" } == 19)
        check(result.rows("requirements").size == 8)
        check(mapper.node(drafts.importRecipeBatch(key,command).body!!).text("batchId") == result.text("batchId"))
        val repeated = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),command).body!!)
        check(repeated.rows("items").none { it.text("status")=="SAVED" })
        batch.rows("items").forEach { (it as ObjectNode).put("expectedEditVersion",1) }
        val again = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),mapper.treeToValue(batch,ImportBatch::class.java)).body!!)
        check(again.rows("items").count { it.text("status")=="UNCHANGED" && it.text("source_batch_id")==result.text("batchId") }==19)
        check(owner.queryForObject("SELECT count(*) FROM recipe_drafts d JOIN recipes r ON r.id=d.recipe_id WHERE r.editorial_key LIKE 'sample-%'",Int::class.java) == 19)
    }

    @Test
    fun draftReportsKeepTheOriginalMappingBatch() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),DraftStore(editor,EditorialSchema(mapper)))
        val doc = mapper.readTree(Path.of("examples/standard.json").toFile()) as ObjectNode
        doc.put("editorialKey","mapping-origin")
        fun save(expected: String?) = mapper.node(drafts.putRecipeDraft("mapping-origin",UUID.randomUUID(),
            mapper.treeToValue(doc,RecipeDocument::class.java),expected,if (expected==null) "*" else null).body!!)
        val original = save(null).id("batchId")
        val count = owner.queryForObject("SELECT count(*) FROM import_batches",Int::class.java)
        val same = save("\"1\"")
        val repeat = mapper.convertValue(mapOf("formatVersion" to 1,"items" to listOf(
            mapOf("expectedEditVersion" to 1,"document" to same.path("document")))), ImportBatch::class.java)
        val otherBatch = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),repeat).body!!).id("batchId")
        doc.put("title","New draft")
        val replacement = save("\"1\"").id("batchId")
        val historical = mapper.node(drafts.getRecipeImport(otherBatch).body!!).rows("items").single()
        Assertions.assertAll(
            { Assertions.assertEquals(original,same.id("batchId")) },
            { Assertions.assertNotEquals(original,replacement) },
            { Assertions.assertEquals("UNCHANGED",historical.text("status")) },
            { Assertions.assertEquals(original,historical.id("source_batch_id")) },
            { Assertions.assertEquals(count!!+2,owner.queryForObject("SELECT count(*) FROM import_batches",Int::class.java)) },
        )
    }

    @Test
    fun atomicPublicationAndRestore() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        val store = DraftStore(editor,EditorialSchema(mapper))
        val drafts = Drafts(editor,dictionary,store)
        val factory = SnapshotFactory(editor,store)
        val review = Review(editor,store,factory)
        val publisher = Publications(editor,store,factory)
        val doc = mapper.readTree(Path.of("examples/standard.json").toFile()) as ObjectNode
        doc.put("editorialKey","published")
        val batch = mapper.convertValue(mapOf("formatVersion" to 1,"items" to listOf(mapOf("expectedEditVersion" to 0,"document" to doc))),
            ImportBatch::class.java)
        val batchId = mapper.node(drafts.importRecipeBatch(UUID.randomUUID(),batch).body!!).id("batchId")
        val report = mapper.node(drafts.getRecipeImport(batchId).body!!)
        report.rows("requirements").forEachIndexed { index,item ->
            val ingredient = mapper.readTree(Path.of("examples/rice.json").toFile()) as ObjectNode
            ingredient.put("editorialKey","profile-$index")
            ingredient.put("name",item.path("requirement").text("name"))
            ingredient.put("state",item.path("requirement").text("state"))
            val calories = when (ingredient.text("name")) {
                "Рис" -> "300"
                "Помидоры" -> "250"
                else -> "200"
            }
            (ingredient.rows("profiles").first().path("nutritionPer100") as ObjectNode).put("calories",calories)
            val resolution = mapper.convertValue(mapOf("newIngredient" to ingredient),Resolution::class.java)
            drafts.resolveRecipeImportRequirement(batchId,item.id("id"),UUID.randomUUID(),"\"1\"",resolution)
        }
        val audit = owner.queryForList("""SELECT before_version,after_version FROM editorial_audit
            WHERE entity_type='batch' AND entity_id=? ORDER BY after_version""",batchId)
        Assertions.assertEquals(listOf(0L,1L,2L,3L),audit.map { it["before_version"] })
        Assertions.assertEquals(listOf(1L,2L,3L,4L),audit.map { it["after_version"] })
        check(owner.queryForObject("""SELECT count(*) FROM editorial_audit a JOIN import_requirements r ON r.id=a.entity_id
            WHERE entity_type='requirement' AND r.batch_id=? AND before_version=1 AND after_version=2""",
            Int::class.java,batchId)==3)
        Mockito.clearInvocations(editor.jdbc)
        val checked = mapper.node(review.reviewRecipeDraft("published",UUID.randomUUID(),"\"4\"").body!!)
        fun profileReads() = Mockito.mockingDetails(editor.jdbc).invocations.count {
            val sql = it.arguments.firstOrNull() as? String ?: ""
            it.method.name=="queryForList" && sql.contains("ingredient_profiles") && sql.contains("ingredient_allergens")
        }
        Assertions.assertEquals(1,profileReads())
        Mockito.clearInvocations(editor.jdbc)
        val item = ReviewedDraft("published",5,checked.text("reviewDigest"))
        assertThrows<RecipeFailure> {
            publisher.publishRecipeDrafts(UUID.randomUUID(),PublishGroup(listOf(item,item.copy(editorialKey="zzz"))))
        }
        check(owner.queryForObject("SELECT count(*) FROM recipe_versions",Int::class.java)==0)
        Mockito.clearInvocations(editor.jdbc)
        val publicationKey = UUID.randomUUID()
        repeat(2) { publisher.publishRecipeDrafts(publicationKey,PublishGroup(listOf(item))) }
        Assertions.assertEquals(1,profileReads())
        check(owner.queryForObject("""SELECT count(*) FROM editorial_audit WHERE entity_id=? AND entity_type='publication'
            AND before_version=0 AND after_version=1""",Int::class.java,checked.id("recipeId"))==1)
        val measured = RecipeDatabase(Mockito.spy(db.jdbc),db.transactions)
        val catalog = com.cookie.recipe.persistence.Catalog(measured,mapper,Cursors(properties,clock),
            com.cookie.recipe.application.EntitlementProvider { _,_ -> com.cookie.recipe.application.RecipeEntitlements() },clock)
        val user = UUID.fromString("019a0000-0000-7000-8000-000000000022")
        val recipeId = checked.id("recipeId")
        db.forAccount(user) {
            val card = catalog.current(recipeId)
            val free = catalog.details(user,card,false,null)
            check("composition" !in free && "variants" !in free)
            val full = catalog.details(user,card,true,null)
            check(full.containsKey("composition"))
            mapper.convertValue(full,com.cookie.recipe.generated.model.RecipeDetails::class.java)
            val filters = com.cookie.recipe.persistence.Filters("рис",emptyList(),null,emptyList(),null,null,null,null,null,null,"PROTEIN_DESC",1)
            check(mapper.node(catalog.list(user,filters,null)).rows("items").size==1)
            assertThrows<RecipeFailure> { catalog.resolve(card,false,card.variants.first().original.selection,1) }
        }
        val first = publisher.getRecipeVersion("published",1).body!!
        check(editor.jdbc.queryForObject("SELECT count(*) FROM public.recipe_variant_index WHERE recipe_id=?",Int::class.java,recipeId)==1)
        assertThrows<org.springframework.dao.DataAccessException> { editor.jdbc.execute("DELETE FROM recipe_versions") }
        val commands = com.cookie.recipe.persistence.Commands(db,mapper,catalog)
        val commandId = UUID.randomUUID()
        commands.preference(user,recipeId,commandId,"FAVORITE")
        commands.preference(user,recipeId,UUID.randomUUID(),"DO_NOT_RECOMMEND")
        check(commands.preference(user,recipeId,commandId,"FAVORITE").replay)
        check(catalog.preference(user,recipeId)=="DO_NOT_RECOMMEND")
        check(catalog.preference(UUID.randomUUID(),recipeId)=="NONE")
        assertThrows<RecipeFailure> { commands.preference(user,recipeId,commandId,"NONE") }
        verifyCatalogPages(catalog,commands,recipeId,user,measured.jdbc)
        val paid = com.cookie.recipe.persistence.Catalog(db,mapper,Cursors(properties,clock),
            com.cookie.recipe.application.EntitlementProvider { _,_ -> com.cookie.recipe.application.RecipeEntitlements(java.time.Instant.MAX) },clock)
        val cooking = com.cookie.recipe.persistence.Cooking(measured,paid,commands,Cursors(properties,clock))
        val selected = db.forAccount(user) { catalog.current(recipeId).variants.first().original.selection }
        // A separate account keeps this terminal race independent of the history and correction checks.
        val racer = UUID.randomUUID()
        val racedSession = mapper.node(cooking.start(racer,UUID.randomUUID(),recipeId,selected,1,null).result).id("sessionId")
        val ready = java.util.concurrent.CyclicBarrier(2)
        val transitions = listOf("complete","cancel").map { op ->
            java.util.concurrent.CompletableFuture.supplyAsync {
                val key = UUID.randomUUID()
                val output = if (op=="complete") com.cookie.recipe.domain.Output("1","SERVING") else null
                ready.await(10,java.util.concurrent.TimeUnit.SECONDS)
                runCatching { cooking.change(racer,key,racedSession,1,op,output) }.also {
                    if (it.isSuccess) check(cooking.change(racer,key,racedSession,1,op,output).replay)
                }
            }
        }.map { it.get(20,java.util.concurrent.TimeUnit.SECONDS) }
        val terminal = transitions.single { it.isSuccess }.getOrThrow().result
        check(transitions.single { it.isFailure }.exceptionOrNull()?.message in setOf("VERSION_CONFLICT","SESSION_STATE_CONFLICT"))
        check(terminal["status"] in setOf("COMPLETED","CANCELLED"))
        check(cooking.get(racer,racedSession)["status"]==terminal["status"])
        check(owner.queryForObject("SELECT version FROM cooking_sessions WHERE id=?",Long::class.java,racedSession)==2L)
        val cancelledKey = UUID.randomUUID()
        val cancelledId = mapper.node(cooking.start(user,cancelledKey,recipeId,selected,1,null).result).id("sessionId")
        cooking.change(user,UUID.randomUUID(),cancelledId,1,"cancel",null)
        val freeCooking = com.cookie.recipe.persistence.Cooking(db,catalog,commands,Cursors(properties,clock))
        val replay = freeCooking.start(user,cancelledKey,recipeId,selected,1,null)
        check(replay.replay && replay.result["status"]=="CANCELLED" && "composition" !in replay.result)
        val barrier = java.util.concurrent.CyclicBarrier(2)
        val attempts = List(2) {
            java.util.concurrent.CompletableFuture.supplyAsync {
                val key = UUID.randomUUID()
                barrier.await(10,java.util.concurrent.TimeUnit.SECONDS)
                key to runCatching { cooking.start(user,key,recipeId,selected,6,null) }
            }
        }.map { it.get(20,java.util.concurrent.TimeUnit.SECONDS) }
        val winner = attempts.single { it.second.isSuccess }
        check(attempts.single { it.second.isFailure }.second.exceptionOrNull()?.message=="ACTIVE_SESSION_EXISTS")
        val session = mapper.node(winner.second.getOrThrow().result).id("sessionId")
        check(cooking.start(user,winner.first,recipeId,selected,6,null).replay)
        assertThrows<RecipeFailure> { cooking.get(UUID.randomUUID(),session) }
        publisher.archiveRecipe("published",UUID.randomUUID(),"\"6\"")
        val complete = cooking.change(user,UUID.randomUUID(),session,1,"complete",com.cookie.recipe.domain.Output("6","SERVING"))
        val corrected = cooking.change(user,UUID.randomUUID(),session,2,"yield",com.cookie.recipe.domain.Output("5","SERVING"))
        check(complete.result["composition"]==corrected.result["composition"])
        check(complete.result["actualYield"]!=corrected.result["actualYield"])
        check(mapper.node(cooking.history(user,null,null,null,10)).rows("items").size==1)
        assertThrows<RecipeFailure> { cooking.change(user,UUID.randomUUID(),session,1,"cancel",null) }
        publisher.restoreRecipeDraft("published",1,UUID.randomUUID(),"\"7\"")
        val restored = review.reviewRecipeDraft("published",UUID.randomUUID(),"\"8\"").body!!
        publisher.publishRecipeDrafts(UUID.randomUUID(),PublishGroup(listOf(item.copy(editVersion=9,reviewDigest=restored["reviewDigest"] as String))))
        check(catalog.preference(user,recipeId)=="DO_NOT_RECOMMEND")
        check(db.forAccount(user) { cooking.repeat(user,recipeId,session,true)["selectionReset"]==true })
        val custom = selected.copy(recipeVersion=2,
            excludedLineIds=listOf(catalog.current(recipeId).variants.first().variant.lines.last().lineId))
        val customSession = mapper.node(cooking.start(user,UUID.randomUUID(),recipeId,custom,3,
            com.cookie.recipe.domain.Output("3","SERVING"),completed=true).result).id("sessionId")
        measured.transactions.executeWithoutResult { tx ->
            tx.setRollbackOnly()
            // Tie all cloned sessions at the same timestamp. The UUID tie-breaker must split the page.
            measured.jdbc.update("""INSERT INTO cooking_sessions(id,account_id,recipe_id,recipe_version,variant_id,
                selection,base_servings,requested_servings,snapshot,expected_yield,yield_unit,serving_size,status,completed_at)
                SELECT gen_random_uuid(),account_id,recipe_id,recipe_version,variant_id,selection,base_servings,
                requested_servings,snapshot,expected_yield,yield_unit,serving_size,'COMPLETED',now()
                FROM cooking_sessions CROSS JOIN generate_series(1,99) WHERE account_id=? AND id=?""",user,customSession)
            for (limit in listOf(1,100)) {
                Mockito.clearInvocations(measured.jdbc)
                val history = mapper.node(cooking.history(user,null,null,null,limit))
                check(history.rows("items").size==limit)
                check(Mockito.mockingDetails(measured.jdbc).invocations.count {
                    it.method.name=="queryForList" && (it.arguments.firstOrNull() as? String)?.contains("FROM cooking_sessions")==true
                }==1)
                val rest = mapper.node(cooking.history(user,null,null,history.text("nextCursor"),limit))
                val sessions = history.rows("items")+rest.rows("items")
                check(sessions.map { it.id("sessionId") }.distinct().size==minOf(limit*2,101))
            }
        }
        val repeated = db.forAccount(user) { mapper.node(cooking.repeat(user,recipeId,customSession,true)) }
        val single = catalog.resolve(catalog.current(recipeId),true,custom,1)
        Assertions.assertAll(
            { Assertions.assertEquals(mapper.node(custom),repeated.path("summary").path("selection")) },
            { Assertions.assertEquals(mapper.node(single.nutritionTotal),repeated.path("summary").path("nutritionPerServing")) },
            { Assertions.assertEquals(mapper.node(single.allergens),repeated.path("summary").path("allergens")) }
        )
        RecipeInternalHttp().checkServer(postgres.jdbcUrl,user,session,owner,::event)
        RecipeDeletion(db,mapper).handle(RecipeDeletion.SUBJECT,event(user))
        assertThrows<RecipeFailure> { cooking.get(user,session) }
        check(catalog.preference(user,recipeId)=="NONE")
        assertThrows<RecipeFailure> { commands.preference(user,recipeId,commandId,"FAVORITE") }
        check(first == publisher.getRecipeVersion("published",1).body)
        val rice = owner.queryForObject("SELECT editorial_key FROM ingredients WHERE editorial_key LIKE 'profile-%' AND state='DRY'",String::class.java)!!
        val bindingQueries = mutableListOf<Pair<Int,Int>>()
        for (count in listOf(1,100)) {
            val name = "long-$count"
            val long = doc.deepCopy().put("editorialKey",name).put("catalogVisible",false)
            val variant = long.rows("variants").first() as ObjectNode
            val line = variant.rows("lines").first() as ObjectNode
            (line.path("ingredient") as ObjectNode).put("ingredientKey",rice).put("profileKey","standard")
            val lines = variant.putArray("lines")
            for (n in 1..count) lines.add(line.deepCopy().put("key","rice-$n").put("position",n))
            variant.putArray("steps").addObject().put("key","mix").put("position",1).put("text","Mix").putArray("requiresAll")
            val last = lines.path(count-1).path("ingredient") as ObjectNode
            last.put("profileKey","absent")
            assertThrows<RecipeFailure> {
                drafts.putRecipeDraft(name,UUID.randomUUID(),mapper.treeToValue(long,RecipeDocument::class.java),null,"*")
            }
            check(owner.queryForObject("SELECT count(*) FROM recipes WHERE editorial_key=?",Int::class.java,name)==0)
            last.put("profileKey","standard")
            Mockito.clearInvocations(editor.jdbc)
            val saved = drafts.putRecipeDraft(name,UUID.randomUUID(),mapper.treeToValue(long,RecipeDocument::class.java),null,"*")
            check(mapper.node(saved.body!!).rows("bindings").map { it.text("line_key") }.distinct().size==count)
            // JdbcTemplate delegates to additional overloads. Count the SQL entry points only.
            val calls = Mockito.mockingDetails(editor.jdbc).invocations
            val reads = calls.count {
                it.method.name=="queryForList" && it.arguments.first().toString().contains("ingredient_profiles")
            }
            val inserts = calls.count {
                it.method.name=="update" && it.method.isVarArgs &&
                    it.arguments.first().toString().contains("INSERT INTO draft_ingredient_bindings")
            }
            bindingQueries += reads to inserts
            Mockito.clearInvocations(editor.jdbc)
            val reviewed = mapper.node(review.reviewRecipeDraft(name,UUID.randomUUID(),"\"1\"").body!!)
            Assertions.assertEquals(1,profileReads())
            val group = PublishGroup(listOf(ReviewedDraft(name,2,reviewed.text("reviewDigest"))))
            Mockito.clearInvocations(editor.jdbc)
            publisher.publishRecipeDrafts(UUID.randomUUID(),group)
            Assertions.assertEquals(1,profileReads())
            val frozen = mapper.node(publisher.getRecipeVersion(name,1).body!!).rows("variants").single()
            check(frozen==reviewed.rows("variants").single() && frozen.path("original").rows("lines").size==count)
        }
        Assertions.assertEquals(listOf(0 to 1,0 to 1),bindingQueries,"One set-based binding INSERT per direct PUT")
    }

    private fun verifyCatalogPages(
        catalog: com.cookie.recipe.persistence.Catalog,
        commands: com.cookie.recipe.persistence.Commands,
        template: UUID,
        user: UUID,
        measured: JdbcTemplate,
    ) {
        // Clone projection inputs in the isolated database. The application cannot seed projection rows.
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        owner.update("""INSERT INTO recipes(id,editorial_key)
            SELECT gen_random_uuid(),'bench-'||n FROM generate_series(1,300) AS n""")
        owner.update("""INSERT INTO recipe_versions(recipe_id,version_number,snapshot_schema_version,document,
            document_hash,default_variant_id,published_by)
            SELECT r.id,1,1,jsonb_set(jsonb_set(jsonb_set(jsonb_set(jsonb_set(jsonb_set(
                v.document,'{recipeId}',to_jsonb(r.id)),'{normalizedTitle}',to_jsonb(r.editorial_key)),
                '{metadata,type}','"BUILDER"'),
                '{variants,0,original,lines}',CASE WHEN n<=100 THEN jsonb_build_array(
                  (v.document#>'{variants,0,original,lines,0}')||jsonb_build_object('ingredientId',?::uuid),
                  (v.document#>'{variants,0,original,lines,1}')||jsonb_build_object('ingredientId',?::uuid))
                  WHEN n<=200 THEN jsonb_set(v.document#>'{variants,0,original,lines}','{0,ingredientId}',to_jsonb(?::uuid))
                  ELSE v.document#>'{variants,0,original,lines}' END),
                '{variants,0,availableIngredientIds}',jsonb_build_array(?::uuid)),
                '{variants,0,perServing,nutritionTotal,proteinG}',to_jsonb(n%7)),
                v.document_hash,v.default_variant_id,v.published_by
            FROM recipe_versions v CROSS JOIN
                (SELECT id,editorial_key,substring(editorial_key from 7)::integer n FROM recipes
                    WHERE editorial_key LIKE 'bench-%') r
            WHERE v.recipe_id=? AND v.version_number=1""",first,second,first,second,template)
        owner.update("UPDATE recipes SET status='PUBLISHED',current_version=1 WHERE editorial_key LIKE 'bench-%'")
        val filters = com.cookie.recipe.persistence.Filters("bench",listOf(first,second),null,emptyList(),null,
            "BUILDER",null,null,null,null,"PROTEIN_DESC",20)
        fun page(cursor: String?, favorite: Boolean?=null) =
            db.forAccount(user) { mapper.node(catalog.list(user,filters.copy(favorite=favorite),cursor)) }
        val seen = mutableSetOf<UUID>()
        var cursor: String? = null
        var protein = java.math.BigDecimal.TEN
        val started = System.nanoTime()
        repeat(15) {
            val part = page(cursor)
            check(part.rows("items").size==20)
            for (row in part.rows("items")) {
                check(seen.add(row.id("recipeId")))
                val value = row.path("nutritionPerServing").text("proteinG").toBigDecimal()
                check(value<=protein)
                protein=value
            }
            cursor = part.text("nextCursor").ifBlank { null }
        }
        check(cursor==null && seen.size==300)
        println("Recipe projection search, 300 cards in 15 pages, elapsed ms="+(System.nanoTime()-started)/1_000_000)
        var token: String? = null
        val ids = mutableSetOf<UUID>()
        repeat(15) { offset ->
            val part = mapper.node(catalog.list(user,filters.copy(sort="RELEVANCE"),token))
            for (row in part.rows("items")) {
                check(ids.add(row.id("recipeId")))
                check(row.rows("matchedIngredientIds").size==2-offset/5)
                check(row.rows("availableExtraIngredientIds").size==if (offset<5) 0 else 1)
            }
            token = part.text("nextCursor").ifBlank { null }
        }
        check(token==null && ids==seen)
        for (expected in seen.take(5)) {
            val part = mapper.node(catalog.list(user,filters.copy(limit=1),token))
            check(part.rows("items").single().id("recipeId")==expected)
            token = part.text("nextCursor")
        }
        owner.execute("ANALYZE recipes")
        owner.execute("ANALYZE recipe_variant_index")
        println("Recipe index bytes=" + owner.queryForObject("SELECT pg_indexes_size('recipe_variant_index')",Long::class.java))
        // Measure the cost of writing the projection without mutating any publication.
        owner.execute("CREATE TABLE write_sample (LIKE recipe_variant_index INCLUDING ALL)")
        val write = owner.queryForList("""EXPLAIN (ANALYZE, BUFFERS, WAL) INSERT INTO write_sample
            SELECT * FROM recipe_variant_index""",String::class.java)
        println("Projection write: "+write.joinToString("\n"))
        owner.execute("DROP TABLE write_sample")
        for (sample in listOf(filters,filters.copy(sort="RELEVANCE"),filters.copy(term="",ingredients=emptyList(),
                sort="TOTAL_TIME_ASC",meal="LUNCH",diets=listOf("VEGETARIAN"),minutes=35,min=java.math.BigDecimal.ONE))) {
            Mockito.clearInvocations(measured)
            catalog.list(user,sample,null)
            val call = Mockito.mockingDetails(measured).invocations.single {
                it.method.name=="queryForList" && (it.arguments.firstOrNull() as? String)?.contains("WITH wanted")==true
            }
            val sql = call.arguments[0] as String
            val args = call.rawArguments[2] as Array<*>
            val plan = db.jdbc.queryForList("EXPLAIN (ANALYZE, BUFFERS) $sql",String::class.java,*args)
            println("Recipe plan " + sample.sort + "\n" + plan.joinToString("\n"))
        }
        val samples = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val barrier = java.util.concurrent.CyclicBarrier(6)
        java.util.concurrent.Executors.newFixedThreadPool(6).use { pool ->
            List(6) {
                pool.submit {
                    barrier.await(10,java.util.concurrent.TimeUnit.SECONDS)
                    var token: String? = null
                    repeat(8) { offset ->
                        val start = System.nanoTime()
                        val result = page(token)
                        samples.add((System.nanoTime()-start)/1_000_000)
                        check(result.rows("items").map { it.id("recipeId") } == seen.drop(offset*20).take(20))
                        token = result.text("nextCursor")
                    }
                }
            }.forEach { it.get(60,java.util.concurrent.TimeUnit.SECONDS) }
        }
        val times = samples.sorted()
        check(times.size==48)
        println("Recipe 300 cards, 6 workers, 48 reads ms p50=${times[23]} p95=${times[45]} max=${times.last()}")
        val before = page(null,false).text("nextCursor")
        val past = page(null).text("nextCursor")
        check(assertThrows<RecipeFailure> { page(past+"x") }.message=="INVALID_CURSOR")
        commands.preference(user,seen.first(),UUID.randomUUID(),"FAVORITE")
        check(assertThrows<RecipeFailure> { page(before,false) }.message=="CURSOR_STALE")
        check(page(null,true).rows("items").single().id("recipeId")==seen.first())
        check(page(past).rows("items").size==20)
        owner.update("UPDATE catalog_state SET revision=revision+1")
        check(assertThrows<RecipeFailure> { page(past) }.message=="CURSOR_STALE")
        owner.update("UPDATE recipes SET status='ARCHIVED',archived_at=now() WHERE editorial_key LIKE 'bench-%'")
    }

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22")
            .withExposedPorts(4222).withCommand("-js")
    }
}
