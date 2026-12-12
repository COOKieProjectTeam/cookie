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
        check(db.ready())
    }

    private fun event(user: UUID) = """{
        "event_id":"${UUID.randomUUID()}","event_type":"account.deletion.requested","event_version":1,
        "occurred_at":"2026-12-12T10:00:00Z","producer":"identity","aggregate_type":"account",
        "aggregate_id":"$user","payload":{"accountId":"$user","deletionRequestId":"${UUID.randomUUID()}",
        "requestedAt":"2026-12-12T10:00:00Z"}
    }""".toByteArray()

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
    fun quarantineThenIndependentDeletion() {
        properties.natsUrl = "nats://${broker.host}:${broker.getMappedPort(4222)}"
        val connection = RecipeBroker(properties, MockEnvironment().apply { setActiveProfiles("test") })
        try {
            val user = UUID.randomUUID()
            val js = connection.connection().jetStream()
            val listener = RecipeConsumer(connection, properties, RecipeDeletion(db, mapper), db, SimpleMeterRegistry())
            js.publish(RecipeDeletion.SUBJECT, "{}".toByteArray())
            val bytes = event(user)
            repeat(2) { js.publish(RecipeDeletion.SUBJECT, bytes) }
            for (attempt in 1..6) {
                listener.poll()
                if (db.deleted(user)) break
            }
            check(db.deleted(user))
            check(db.jdbc.queryForObject("SELECT count(*) FROM message_quarantine", Int::class.java) == 1)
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
        val store = RecipeDatabase(JdbcTemplate(source), TransactionTemplate(DataSourceTransactionManager(source)))
        return Editors(request,auth,store,mapper)
    }

    @Test
    fun partialBatchAndReplay() {
        val editor = editors()
        val drafts = Drafts(editor,Dictionary(editor),EditorialSchema(mapper))
        val batch = mapper.readTree(Path.of("examples/batch-20.json").toFile())
        (batch.path("items").path(2).path("document") as ObjectNode).put("title",true)
        val command = mapper.treeToValue(batch,ImportBatch::class.java)
        val key = UUID.randomUUID()
        val result = mapper.node(drafts.importRecipeBatch(key,command).body!!)
        check(result.rows("items").count { it.text("status")=="SAVED" } == 19)
        check(result.rows("requirements").size == 8)
        check(mapper.node(drafts.importRecipeBatch(key,command).body!!).text("batchId") == result.text("batchId"))
        check(owner.queryForObject("SELECT count(*) FROM recipe_drafts d JOIN recipes r ON r.id=d.recipe_id WHERE r.editorial_key LIKE 'sample-%'",Int::class.java) == 19)
    }

    @Test
    fun atomicPublicationAndRestore() {
        val editor = editors()
        val dictionary = Dictionary(editor)
        val drafts = Drafts(editor,dictionary,EditorialSchema(mapper))
        val review = Review(editor,drafts)
        val publisher = Publications(editor,drafts,review)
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
            val resolution = mapper.convertValue(mapOf("newIngredient" to ingredient),Resolution::class.java)
            drafts.resolveRecipeImportRequirement(batchId,item.id("id"),UUID.randomUUID(),"\"1\"",resolution)
        }
        val checked = mapper.node(review.reviewRecipeDraft("published",UUID.randomUUID(),"\"4\"").body!!)
        val item = ReviewedDraft("published",5,checked.text("reviewDigest"))
        assertThrows<RecipeFailure> {
            publisher.publishRecipeDrafts(UUID.randomUUID(),PublishGroup(listOf(item,item.copy(editorialKey="zzz"))))
        }
        check(owner.queryForObject("SELECT count(*) FROM recipe_versions",Int::class.java)==0)
        publisher.publishRecipeDrafts(UUID.randomUUID(),PublishGroup(listOf(item)))
        val catalog = com.cookie.recipe.persistence.Catalog(db,mapper,Cursors(properties,clock),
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
            check(mapper.node(catalog.list(user,false,filters,null)).rows("items").size==1)
            assertThrows<RecipeFailure> { catalog.resolve(card,false,card.variants.first().original.selection,1) }
        }
        val first = publisher.getRecipeVersion("published",1).body!!
        check(owner.queryForObject("SELECT count(*) FROM recipe_variant_index",Int::class.java)==1)
        assertThrows<org.springframework.dao.DataAccessException> { editor.jdbc.execute("DELETE FROM recipe_versions") }
        val commands = com.cookie.recipe.persistence.Commands(db,mapper,catalog)
        val commandId = UUID.randomUUID()
        commands.preference(user,recipeId,commandId,"FAVORITE")
        commands.preference(user,recipeId,UUID.randomUUID(),"DO_NOT_RECOMMEND")
        check(commands.preference(user,recipeId,commandId,"FAVORITE").replay)
        check(catalog.preference(user,recipeId)=="DO_NOT_RECOMMEND")
        check(catalog.preference(UUID.randomUUID(),recipeId)=="NONE")
        assertThrows<RecipeFailure> { commands.preference(user,recipeId,commandId,"NONE") }
        val paid = com.cookie.recipe.persistence.Catalog(db,mapper,Cursors(properties,clock),
            com.cookie.recipe.application.EntitlementProvider { _,_ -> com.cookie.recipe.application.RecipeEntitlements(java.time.Instant.MAX) },clock)
        val cooking = com.cookie.recipe.persistence.Cooking(db,paid,commands,Cursors(properties,clock))
        val selected = db.forAccount(user) { catalog.current(recipeId).variants.first().original.selection }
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
        RecipeInternalHttp().checkServer(postgres.jdbcUrl,user,session)
        publisher.restoreRecipeDraft("published",1,UUID.randomUUID(),"\"7\"")
        val restored = review.reviewRecipeDraft("published",UUID.randomUUID(),"\"8\"").body!!
        publisher.publishRecipeDrafts(UUID.randomUUID(),PublishGroup(listOf(item.copy(editVersion=9,reviewDigest=restored["reviewDigest"] as String))))
        check(catalog.preference(user,recipeId)=="DO_NOT_RECOMMEND")
        check(db.forAccount(user) { cooking.repeat(user,recipeId,session,true)["selectionReset"]==true })
        RecipeDeletion(db,mapper).handle(RecipeDeletion.SUBJECT,event(user))
        assertThrows<RecipeFailure> { cooking.get(user,session) }
        check(catalog.preference(user,recipeId)=="NONE")
        assertThrows<RecipeFailure> { commands.preference(user,recipeId,commandId,"FAVORITE") }
        check(first == publisher.getRecipeVersion("published",1).body)
    }

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22")
            .withExposedPorts(4222).withCommand("-js")
    }
}
