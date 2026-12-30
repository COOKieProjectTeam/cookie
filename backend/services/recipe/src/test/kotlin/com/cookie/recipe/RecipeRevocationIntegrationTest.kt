package com.cookie.recipe

import com.cookie.recipe.config.RecipeProperties
import com.cookie.recipe.messaging.CookingOutbox
import com.cookie.recipe.messaging.RecipeBroker
import com.cookie.recipe.messaging.RecipeDeletion
import com.cookie.recipe.operator.*
import com.cookie.recipe.generated.operatorapi.model.*
import org.mockito.Mockito
import java.nio.file.Path
import tools.jackson.databind.node.ObjectNode
import com.cookie.recipe.persistence.RecipeDatabase
import com.cookie.recipe.security.Cursors
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.util.UUID

@Tag("integration")
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecipeRevocationIntegrationTest {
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
        Flyway.configure().dataSource(admin).target("10").load().migrate()
        val legacy=UUID.randomUUID()
        val failed=UUID.randomUUID()
        owner.update("INSERT INTO recipe_account_state(account_id) VALUES(?)",legacy)
        owner.update("""INSERT INTO planned_start_attempts(account_id,attempt_id,idempotency_key,request_hash,planned_cook_id)
            VALUES(?,?,?,?,?)""",legacy,UUID.randomUUID(),failed,"hash",UUID.randomUUID())
        val upgrade=Flyway.configure().dataSource(admin).load()
        assertThrows<org.flywaydb.core.api.FlywayException> { upgrade.migrate() }
        owner.update("""UPDATE planned_start_attempts SET state='ABORTED',reason=
            '{"code":"PLANNER_UNAVAILABLE","status":503,"details":{}}'::jsonb,
            confirmed_at=now(),next_attempt_at=NULL WHERE account_id=?""",legacy)
        upgrade.migrate()
        check(owner.queryForObject("""SELECT result#>>'{plannedRejection,code}' FROM recipe_commands
            WHERE account_id=? AND idempotency_key=? AND request_hash='hash'""",String::class.java,legacy,failed)=="PLANNER_UNAVAILABLE")
        val runtime = DriverManagerDataSource(postgres.jdbcUrl, "recipe_app", "test-only-runtime")
        db = RecipeDatabase(JdbcTemplate(runtime), TransactionTemplate(DataSourceTransactionManager(runtime)))
        check(!db.ready())
        // Tests without a broker use a fresh, drained watermark.
        owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()")
        check(db.ready())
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
    fun planningReviewAndWithdrawalArePrivilegedAndImmutable() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        properties.photoHosts = setOf("photos.example.test")
        val store = DraftStore(editor,EditorialSchema(mapper, properties))
        val drafts = Drafts(editor,dictionary,store)
        val factory = SnapshotFactory(editor,store)
        val review = Review(editor,store,factory)
        val publisher = Publications(editor,store,factory)
        val doc = mapper.readTree(Path.of("examples/planning-standard.json").toFile()) as ObjectNode
        doc.put("editorialKey","published")
        doc.put("photoUrl","https://photos.example.test/recipe/rice.webp")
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
        val key = UUID.randomUUID()
        fun reviewOnce() = mapper.node(review.reviewRecipeDraft("published", key, "\"4\"").body!!)
        Assertions.assertEquals("EDITOR_DENIED", assertThrows<RecipeFailure> { reviewOnce() }.code)
        owner.update("UPDATE operator_principals SET confirm_planning=true")
        val verified = reviewOnce()
        owner.update("UPDATE operator_principals SET confirm_planning=false")
        Assertions.assertEquals("EDITOR_DENIED", assertThrows<RecipeFailure> { reviewOnce() }.code)
        val item = ReviewedDraft("published", 5, verified.text("reviewDigest"))
        publisher.publishRecipeDrafts(UUID.randomUUID(), PublishGroup(listOf(item)))
        val recipe = verified.id("recipeId")
        val selection = db.jdbc.queryForObject("""SELECT canonical_selection::text FROM recipe_planning_candidates
            WHERE recipe_id=? AND version_number=1""", String::class.java, recipe)!!
        val pinned = mapper.readValue(selection, com.cookie.recipe.domain.Selection::class.java)
        val paid = com.cookie.recipe.persistence.Catalog(db, mapper, Cursors(properties, clock),
            com.cookie.recipe.application.EntitlementProvider { _,_ ->
                com.cookie.recipe.application.RecipeEntitlements(java.time.Instant.MAX) }, clock)
        val commands = com.cookie.recipe.persistence.Commands(db, mapper, paid)
        val cooking = com.cookie.recipe.persistence.Cooking(db, paid, commands, Cursors(properties, clock))
        val user = UUID.fromString("019a0000-0000-7000-8000-000000000022")
        RecipeInternalHttp().planning(postgres.jdbcUrl, user, recipe, owner)
        checkPublication(user)
        owner.update("UPDATE recipe_delivery_guard SET checked_at=clock_timestamp()")
        val start = UUID.randomUUID()
        fun startOnce() = mapper.node(cooking.start(user, start, recipe, pinned, 1, null).result)
        val session = startOnce()
        check(session.path("composition").rows("steps").isNotEmpty())
        val policy = doc.rows("variants").single().path("portionPolicy")
        check(session.path("composition").path("portionPolicy") == policy)
        val revocations = com.cookie.recipe.operator.RecipeRevocations(editor, store)
        val revokeKey = UUID.randomUUID()
        fun revoke() = revocations.revokeRecipeVersion("published", 1, revokeKey, "\"6\"")
        Assertions.assertEquals("EDITOR_DENIED", assertThrows<RecipeFailure> { revoke() }.code)
        owner.update("UPDATE operator_principals SET revoke_versions=true")
        repeat(2) { revoke() }
        check(db.jdbc.queryForObject("SELECT count(*) FROM recipe_version_revocations", Int::class.java) == 1)
        val replay = startOnce()
        check(replay.id("sessionId") == session.id("sessionId") && replay.path("recipeRevoked").asBoolean())
        check(replay.path("composition").rows("steps").isEmpty())
        check(replay.path("composition").path("portionPolicy") == policy)
        check(db.forAccount(user) { cooking.get(user, session.id("sessionId"))["recipeRevoked"] == true })
        Assertions.assertEquals("RECIPE_REVOKED", assertThrows<RecipeFailure> {
            db.forAccount(user) { paid.current(recipe) }
        }.code)
        assertThrows<org.springframework.dao.DataAccessException> {
            editor.jdbc.update("DELETE FROM recipe_version_revocations WHERE recipe_id=?", recipe)
        }
        val deletion=RecipeDeletion(db,mapper)
        val now=java.time.Instant.now().toString()
        val envelope=com.cookie.platform.messaging.EventEnvelope(UUID.randomUUID(),"account.deletion.requested",1,
            java.time.Instant.now(),"identity","account",user.toString(),mapper.node(mapOf(
                "accountId" to user,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to now)))
        owner.update("UPDATE outbox_events SET published_at=NULL WHERE account_id=?",user)
        val queue=CookingOutbox(db,Mockito.mock(RecipeBroker::class.java),properties)
        val claims=queue.claim()
        check(claims.size==5)
        check(deletion.handle(RecipeDeletion.SUBJECT,mapper.writeValueAsBytes(envelope)))
        check(claims.all { queue.payload(it)==null && !queue.complete(it) })
        check(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE account_id=?",Int::class.java,user)==0)
        check(assertThrows<RecipeFailure> { startOnce() }.code=="NOT_FOUND")
    }

    private fun checkPublication(user: UUID) {
        val settings = RecipeProperties().apply { natsUrl="nats://${nats.host}:${nats.getMappedPort(4222)}" }
        val env = org.springframework.mock.env.MockEnvironment().apply { setActiveProfiles("test") }
        val broker = RecipeBroker(settings,env)
        try {
            val outbox = CookingOutbox(db,broker,settings)
            val connection = broker.connection()
            val management = connection.jetStreamManagement()
            val expected = owner.queryForList("SELECT envelope::text FROM outbox_events WHERE account_id=?",
                String::class.java,user).map { mapper.readTree(it) }
            // Lose a broker ACK before saving it locally. Republishing must use the same message ID.
            // Deliver a correction before its completion and start, then lose the acknowledgement.
            val lost = expected.single { it.path("aggregate_version").asLong()==4L }
            connection.jetStream().publish(CookingOutbox.SUBJECT,
                io.nats.client.impl.Headers().add("Nats-Msg-Id",lost.text("event_id")),mapper.writeValueAsBytes(lost))
            outbox.publishAvailable()
            val stream = RecipeBroker.STREAM
            check(management.getStreamInfo(stream).streamState.lastSequence==5L)
            val received = (1L..5L).map { seq ->
                val message = management.getMessage(stream,seq)
                check(message.subject==CookingOutbox.SUBJECT)
                mapper.readTree(message.data)
            }
            check(received.first()==lost && received.toSet()==expected.toSet())
            check(owner.queryForObject("SELECT count(*) FROM outbox_events WHERE published_at IS NULL",Int::class.java)==0)
        } finally { broker.close() }
    }

    companion object {
        @Container @JvmStatic val nats = org.testcontainers.containers.GenericContainer("nats:2.14.6-alpine3.22")
            .withExposedPorts(4222).withCommand("-js")
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
    }
}
