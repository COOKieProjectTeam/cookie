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
            config().load().migrate()
            repeat(2) { owner.execute(Files.readString(Path.of("ops/runtime-grants.sql"))) }
            val runtime = JdbcTemplate(DriverManagerDataSource(pg.jdbcUrl,"nutrition_runtime","runtime-test"))
            assertThat(runtime.queryForObject("SELECT document->>'version' FROM meals",String::class.java)).isEqualTo("2")
            runtime.execute("""INSERT INTO meal_dish_confirmations(user_id,meal_id,client_generated_id,request_hash,dish_id)
                SELECT user_id,id,gen_random_uuid(),repeat('b',64),gen_random_uuid() FROM meals""")
            assertThat(runtime.update("DELETE FROM meal_dish_confirmations")).isZero()
            assertThatThrownBy { runtime.update("UPDATE meal_dish_confirmations SET request_hash=repeat('a',64)") }
                .isInstanceOf(org.springframework.dao.DataAccessException::class.java)
            runtime.execute("INSERT INTO account_tombstones SELECT user_id,gen_random_uuid(),now() FROM meals")
            assertThat(runtime.update("DELETE FROM meal_dish_confirmations")).isOne()
        }
    }
}
