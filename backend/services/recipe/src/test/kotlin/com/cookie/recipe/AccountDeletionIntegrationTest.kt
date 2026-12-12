package com.cookie.recipe

import com.cookie.recipe.config.RecipeProperties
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

    companion object {
        @Container @JvmStatic val postgres = PostgreSQLContainer("postgres:18.6-alpine3.24")
        @Container @JvmStatic val broker = GenericContainer("nats:2.14.6-alpine3.22")
            .withExposedPorts(4222).withCommand("-js")
    }
}
