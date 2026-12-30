package com.cookie.nutrition

import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path

@Tag("integration")
class DishConfirmationMigrationTest {
    @Test fun upgradePreservesMealsAndRepeatedGrantsRestrictRuntime() {
        PostgreSQLContainer("postgres:18.6").use { pg ->
            pg.start()
            fun config() = Flyway.configure().dataSource(pg.jdbcUrl,pg.username,pg.password)
            config().target("2").load().migrate()
            val owner = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl,pg.username,pg.password))
            owner.execute("CREATE ROLE nutrition_runtime LOGIN PASSWORD 'runtime-test'")
            owner.execute("""INSERT INTO meals(id,user_id,client_generated_id,request_hash,local_date,version,document)
                VALUES (gen_random_uuid(),gen_random_uuid(),gen_random_uuid(),repeat('a',64),current_date,2,'{"version":2}')""")
            config().target("3").load().migrate()
            owner.execute("""INSERT INTO saved_dishes(id,user_id,version,document)
                SELECT gen_random_uuid(),user_id,3,'{"version":3}' FROM meals""")
            config().load().migrate()
            repeat(2) { owner.execute(Files.readString(Path.of("ops/runtime-grants.sql"))) }
            val runtime = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl,"nutrition_runtime","runtime-test"))
            assertThat(runtime.queryForObject("SELECT document->>'version' FROM meals",String::class.java)).isEqualTo("2")
            assertThat(runtime.queryForObject("SELECT document->>'version' FROM saved_dishes",String::class.java)).isEqualTo("3")
            // V003 deletion workers only know about the tombstone, not the new receipt table.
            val legacyOwner = java.util.UUID.randomUUID()
            fun insertReceipt() = runtime.update("""INSERT INTO creation_receipts
                VALUES (?, 'createSavedDish', gen_random_uuid(), repeat('a',64), gen_random_uuid())""", legacyOwner)
            assertThat(insertReceipt()).isOne()
            assertThat(runtime.update("DELETE FROM creation_receipts")).isZero()
            assertThatThrownBy { runtime.update("UPDATE creation_receipts SET result_id=gen_random_uuid()") }
                .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
            runtime.update("INSERT INTO account_tombstones VALUES (?,gen_random_uuid(),now())",legacyOwner)
            assertThat(runtime.queryForObject("SELECT count(*) FROM creation_receipts",Int::class.java)).isZero()
            assertThatThrownBy { insertReceipt() }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)

            runtime.execute("""INSERT INTO meal_dish_confirmations(user_id,meal_id,client_generated_id,request_hash,dish_id)
                SELECT user_id,id,gen_random_uuid(),repeat('b',64),gen_random_uuid() FROM meals""")
            assertThat(runtime.update("DELETE FROM meal_dish_confirmations")).isZero()
            assertThatThrownBy { runtime.update("UPDATE meal_dish_confirmations SET request_hash=repeat('a',64)") }
                .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
            // Simulate the last V002 cleanup. The FK must prevent an orphaned confirmation.
            val tx = org.springframework.transaction.support.TransactionTemplate(
                org.springframework.jdbc.datasource.DataSourceTransactionManager(runtime.dataSource!!))
            val user = runtime.queryForObject("SELECT user_id FROM meals",java.util.UUID::class.java)!!
            val request = java.util.UUID.randomUUID()
            assertThatThrownBy {
                tx.executeWithoutResult {
                    runtime.update("INSERT INTO account_tombstones VALUES (?,?,now())",user,request)
                    runtime.update("DELETE FROM meals WHERE user_id=?",user)
                }
            }.isInstanceOf(org.springframework.dao.DataIntegrityViolationException::class.java)
            val mapper = tools.jackson.databind.json.JsonMapper.builder().findAndAddModules().build()
            val rollback = NutritionService(runtime,tx,mapper,confirmationsEnabled = false)
            assertThatThrownBy { rollback.execute(user,"addDishToMeal",mapOf("mealId" to java.util.UUID.randomUUID())) }
                .hasMessage("TEMPORARILY_UNAVAILABLE")
            val deletion = AccountDeletion(rollback,mapper)
            val body = """{"event_id":"${java.util.UUID.randomUUID()}","event_type":"account.deletion.requested",
                "event_version":1,"producer":"identity","aggregate_type":"account","aggregate_id":"$user",
                "occurred_at":"2026-12-01T10:00:00Z","payload":{"accountId":"$user","deletionRequestId":"$request",
                "requestedAt":"2026-12-01T10:00:00Z"}}""".toByteArray()
            repeat(2) { deletion.handle("cookie.events.account.deletion.requested.v1",body) }
            for (table in listOf("meal_dish_confirmations","meals"))
                assertThat(runtime.queryForObject("SELECT count(*) FROM $table",Int::class.java)).isZero()
            assertThat(runtime.queryForObject("SELECT deletion_request_id FROM account_tombstones WHERE user_id=?",java.util.UUID::class.java,user))
                .isEqualTo(request)
        }
    }
}
