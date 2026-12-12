package com.cookie.nutrition

import com.cookie.media.client.generated.model.ResolveMediaRequest.Purpose
import com.cookie.media.client.generated.model.ResolvedMedia
import com.cookie.platform.postgres.CommitMarkerReader
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.assertj.core.api.Assertions.*
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

@Tag("integration")
@Testcontainers
@ActiveProfiles("test")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties=[
    "cookie.nutrition.outbox-delay=3600000","cookie.nutrition.consumer-delay=3600000",
])
class NutritionIntegrationTest {
    @Autowired lateinit var service: NutritionService
    @Autowired lateinit var mapper: ObjectMapper
    @Autowired lateinit var outbox: NutritionOutbox
    @Autowired lateinit var natsConnection: NatsJetStreamConnection
    @Autowired lateinit var deletion: AccountDeletion
    @Autowired lateinit var consumer: DeletionConsumer
    @LocalServerPort var port: Int=0
    @org.junit.jupiter.api.BeforeEach fun isolateOutbox() { service.jdbc.update("DELETE FROM outbox_events") }
    private fun user()=UUID.fromString("01900000-0000-7000-8000-${UUID.randomUUID().toString().takeLast(12)}")
    private fun json(s: String)=mapper.readTree(s)
    private fun meal(client: UUID=UUID.randomUUID())=json("""{"clientGeneratedId":"$client","localDate":"2026-10-21","eatenAt":"2026-10-21T12:00:00Z","timezone":"Europe/Moscow","dishes":[{"name":"Lunch","items":[{"source":{"type":"MANUAL"},"name":"Food","baseUnit":"G","amount":{"value":150,"unit":"G"},"nutritionPer100":{"calories":100,"proteinG":10}}]}]}""")
    private fun water(client: UUID=UUID.randomUUID())=json("""{"clientGeneratedId":"$client","amountMl":250,"consumedAt":"2026-10-21T12:00:00Z","localDate":"2026-10-21","timezone":"Europe/Moscow"}""")
    private fun call(u: UUID,op: String,body: JsonNode?=null,vararg args: Pair<String,Any?>)=service.execute(u,op,mapOf(*args),body)
    private fun count(u: UUID,table: String)=service.jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?",Long::class.java,u)!!
    private fun events(u: UUID): List<JsonNode> = service.jdbc.query("SELECT envelope::text FROM outbox_events WHERE user_id=?",{rs,_ -> mapper.readTree(rs.getString(1))},u)
    private fun failure(status: Int,body: ()->Unit) { assertThatThrownBy(body).isInstanceOfSatisfying(NutritionFailure::class.java) { assertThat(it.status).isEqualTo(status) } }

    @Test fun `media checks are outside transaction and only a committed attachment confirms retention`() {
        val u = user()
        val id = UUID.randomUUID()
        val input = meal()
        (input.path("dishes")[0] as ObjectNode).putArray("mediaIds").add(id.toString())
        val resolver = MediaResolver { batch ->
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse()
            assertThat(batch.mediaIds).containsExactly(id)
            batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
        }
        assertThat(http(u, "POST", "/v1/diary/meals", input).statusCode()).isEqualTo(503)
        failure(400) { service.execute(u, "createMeal", emptyMap(), input, resolver = MediaResolver { emptyList() }) }
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        val created = service.execute(u, "createMeal", emptyMap(), input, resolver = resolver)
        val dish = created.body!!.path("meal").path("dishes")[0]
        assertThat(dish.path("photos")[0].path("thumbnailUrl").stringValue()).isEqualTo("https://photo.test/thumb")
        val stored = service.jdbc.queryForObject("SELECT document::text FROM meals WHERE user_id=?", String::class.java, u)
        assertThat(stored).contains(id.toString()).doesNotContain("photo.test")
        fun confirmations() = events(u).filter { it.path("event_type").asString() == "nutrition.media.attached" }
        val attached = confirmations().single()
        assertThat(attached.path("aggregate_type").asString()).isEqualTo("media_attachment")
        assertThat(attached.path("aggregate_version").longValue()).isEqualTo(1L)
        assertThat(attached.path("event_version").intValue()).isEqualTo(1)
        UUID.fromString(attached.path("aggregate_id").asString())
        assertThat(attached.path("payload")).isEqualTo(
            json("""{"userId":"$u","purpose":"DISH_PHOTO","mediaIds":["$id"]}"""))
        assertThat(events(u).toString()).doesNotContain("photo.test")
        assertThat(events(u).filterNot { it == attached }.toString()).doesNotContain(id.toString())
        assertThat(count(u, "progress_source_facts")).isEqualTo(1L)
        outbox.publishAvailable()
        val published = natsConnection.connected().jetStreamManagement()
            .getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.media.attached.v1")
        assertThat(mapper.readTree(published.data)).isEqualTo(attached)
        val replay = http(u, "POST", "/v1/diary/meals", input)
        assertThat(replay.statusCode()).isEqualTo(200)
        assertThat(json(replay.body()).path("meal").path("dishes")[0].path("photos").isEmpty).isTrue()
        val args = mapOf("dishId" to dish.path("id").stringValue())
        val detached = service.execute(u, "updateDish", args, json("""{"version":1,"mediaIds":[]}"""))
        assertThat(detached.body!!.path("mediaIds").isEmpty).isTrue()
        failure(409) {
            service.execute(u, "updateDish", args, json("""{"version":2,"mediaIds":["$id"]}"""),
                resolver = MediaResolver { batch ->
                    service.execute(u, "updateDish", args, json("""{"version":2,"name":"Concurrent"}"""))
                    resolver.resolve(batch)
                })
        }
        assertThat(confirmations()).containsExactly(attached) // no replay, detach or stale-version event
        val saved = input.path("dishes")[0].deepCopy() as ObjectNode
        saved.remove("mediaIds")
        saved.put("mediaId", id.toString())
        val template = service.execute(u, "createSavedDish", emptyMap(), saved, resolver = MediaResolver {
            assertThat(it.purpose).isEqualTo(Purpose.SAVED_DISH_PHOTO)
            assertThat(it.attach).isTrue()
            resolver.resolve(it)
        }).body!!
        assertThat(template.path("media").path("id").stringValue()).isEqualTo(id.toString())
        val updated = service.execute(u, "updateSavedDish", mapOf("savedDishId" to template.path("id").stringValue()),
            json("""{"version":1,"mediaId":null}""")).body!!
        assertThat(updated.hasNonNull("mediaId")).isFalse()
        val savedEvent = confirmations().single { it.path("payload").path("purpose").asString() == "SAVED_DISH_PHOTO" }
        assertThat(savedEvent.path("aggregate_id")).isNotEqualTo(attached.path("aggregate_id"))
        assertThat(confirmations()).hasSize(2)
    }

    @Test fun `a failed second media batch or rolled back commit cannot retain any attachment`() {
        val u = user()
        val input = meal() as ObjectNode
        val ids = List(249) { UUID.randomUUID() }
        val template = input.path("dishes")[0] as ObjectNode
        val dishes = (ids + ids.first()).chunked(5).map { batch ->
            template.deepCopy().also { it.set("mediaIds", mapper.valueToTree(batch)) }
        }
        input.set("dishes", mapper.valueToTree(dishes))
        val sizes = mutableListOf<Int>()
        var failSecondBatch = true
        val resolver = MediaResolver { batch ->
            sizes += batch.mediaIds.size
            if (failSecondBatch && sizes.size == 2) error("Second batch unavailable")
            batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
        }
        failure(503) { service.execute(u, "createMeal", emptyMap(), input, resolver = resolver) }
        assertThat(sizes).containsExactly(100, 100)
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        failSecondBatch = false
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        owner.execute("CREATE FUNCTION fail_media_commit() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''reject media confirmation''; END'")
        owner.execute("""CREATE CONSTRAINT TRIGGER reject_media_attachment AFTER INSERT ON outbox_events
            DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.subject='cookie.events.nutrition.media.attached.v1')
            EXECUTE FUNCTION fail_media_commit()""")
        try {
            assertThatThrownBy { service.execute(u, "createMeal", emptyMap(), input, resolver = resolver) }
                .hasStackTraceContaining("reject media confirmation")
        } finally {
            owner.execute("DROP TRIGGER reject_media_attachment ON outbox_events")
            owner.execute("DROP FUNCTION fail_media_commit()")
        }
        assertThat(count(u, "meals")).isZero()
        assertThat(events(u)).isEmpty()
        sizes.clear()
        service.execute(u, "createMeal", emptyMap(), input, resolver = resolver)
        assertThat(sizes).containsExactly(100, 100, 49)
        val event = events(u).single { it.path("event_type").asString() == "nutrition.media.attached" }
        assertThat(event.path("payload").path("mediaIds").toList().map { it.asString() })
            .containsExactlyElementsOf(ids.map(UUID::toString))
    }

    @Test fun `HTTP validates Identity signature isolates owners and uses generated transport`() {
        val u=user();val input=meal()
        val created=http(u,"POST","/v1/diary/meals",input)
        assertThat(created.statusCode()).isEqualTo(201)
        val m=json(created.body()).path("meal");val id=m.path("id").stringValue()
        assertThat(m.path("nutrition").path("calories").stringValue().toBigDecimal()).isEqualByComparingTo("150")
        assertThat(http(user(),"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":"2026-10-21T14:00:00Z"}""")).statusCode()).isEqualTo(404)
        assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21").statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21",token="bad").statusCode()).isEqualTo(401)
        assertThat(http(u,"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":null}""")).statusCode()).isEqualTo(400)
        assertThat(http(u,"DELETE","/v1/diary/meals/$id",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST","/v1/diary/meals",input).statusCode()).isEqualTo(409)
    }
    @Test fun `concurrent exact creates and optimistic child updates are serialized`() {
        val u=user();val input=meal();val barrier=CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val results=(1..2).map { pool.submit<NutritionService.Result> { barrier.await();call(u,"createMeal",input) } }.map { it.get(10,TimeUnit.SECONDS) }
            assertThat(results.map { it.status }).containsExactlyInAnyOrder(200,201)
        }
        assertThat(count(u,"meals")).isEqualTo(1);assertThat(count(u,"outbox_events")).isEqualTo(2)
        val m=call(u,"createMeal",input).body!!.path("meal")
        val item=m.path("dishes")[0].path("items")[0];val itemId=item.path("id").stringValue()
        val patch=json("""{"version":1,"amount":{"value":200,"unit":"G"}}""")
        assertThat(call(u,"updateFoodEntry",patch,"itemId" to itemId).body!!.path("nutrition").path("calories").decimalValue()).isEqualByComparingTo("200")
        failure(409) { call(u,"updateFoodEntry",patch,"itemId" to itemId) }
        val after=call(u,"getDiaryDay",null,"date" to "2026-10-21").body!!
        assertThat(after.path("meals")[0].path("version").longValue()).isEqualTo(2)
        failure(404) { call(user(),"deleteFoodEntry",null,"itemId" to itemId,"ifMatchVersion" to 2) }
        val changed=input.deepCopy() as ObjectNode;changed.put("eatenAt","2026-10-21T13:00:00Z")
        failure(409) { call(u,"createMeal",changed) }
    }
    @Test fun `real producer publishes versioned Notification snapshots through PostgreSQL and JetStream`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal");val id=m.path("id").stringValue()
        call(u,"updateMeal",json("""{"version":1,"eatenAt":"2026-10-22T12:00:00Z","localDate":"2026-10-22"}"""),"mealId" to id)
        call(u,"deleteMeal",null,"mealId" to id,"ifMatchVersion" to 2)
        val w=call(u,"addWaterEntry",water()).body!!;val wid=w.path("id").stringValue()
        call(u,"updateWaterEntry",json("""{"version":1,"consumedAt":"2026-10-22T12:00:00Z","localDate":"2026-10-22"}"""),"waterEntryId" to wid)
        call(u,"deleteWaterEntry",null,"waterEntryId" to wid,"ifMatchVersion" to 2)
        val expected=events(u)
        repeat(10) { outbox.publishAvailable() }
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NULL",Long::class.java,u)).isZero()
        val management=natsConnection.connected().jetStreamManagement()
        val messages=(1..management.getStreamInfo("COOKIE_EVENTS").streamState.lastSequence).mapNotNull { seq ->
            runCatching { mapper.readTree(management.getMessage("COOKIE_EVENTS",seq).data) }.getOrNull()
        }.filter { it.path("payload").path("userId").asString()==u.toString() }
        assertThat(messages.map { it.path("event_id").stringValue() }.toSet()).isEqualTo(expected.map { it.path("event_id").stringValue() }.toSet())
        messages.forEach { assertNotificationContract(it) }
        val meals=messages.filter { it.path("event_type").stringValue().startsWith("nutrition.meal.") }.sortedBy { it.path("aggregate_version").longValue() }
        assertThat(meals.map { it.path("aggregate_version").longValue() }).containsExactly(1,2,3)
        assertThat(meals.last().path("event_type").stringValue()).isEqualTo("nutrition.meal.deleted")
        val water=messages.filter { it.path("event_type").stringValue()=="nutrition.water.changed" }
        assertThat(water.size).isEqualTo(4)
        assertThat(water.filter { it.path("payload").path("totalMl").longValue()==0L }).hasSize(2)
        water.filter { it.path("payload").path("totalMl").longValue()==0L }.forEach { assertThat(it.path("payload").has("lastConsumedAt")).isTrue();assertThat(it.path("payload").path("lastConsumedAt").isNull).isTrue() }
        // Consumer-style out-of-order folding is contract evidence only, NOT Notification E2E.
        val projection=mutableMapOf<String,JsonNode>()
        (meals.reversed()+meals).forEach { e -> val key=e.path("aggregate_id").stringValue();if((projection[key]?.path("aggregate_version")?.longValue()?:0)<e.path("aggregate_version").longValue()) projection[key]=e }
        assertThat(projection.values.single().path("event_type").stringValue()).isEqualTo("nutrition.meal.deleted")
    }
    @Test fun `cut proves PostgreSQL commit time across midnight and survives WAL redelivery`() {
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        val lost = user()
        call(lost, "createMeal", meal())
        owner.execute("CREATE ROLE nutrition_progress_capture LOGIN PASSWORD 'capture-test'")
        owner.execute("CREATE ROLE nutrition_progress_replication LOGIN REPLICATION PASSWORD 'replication-test'")
        owner.execute(Path.of("ops/progress-capture.sql").toFile().readLines().filterNot { it.startsWith("\\") }.joinToString("\n"))
        val capture = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, "nutrition_progress_capture", "capture-test"))
        val u = user()
        val empty = user()
        call(u, "createMeal", meal())
        assertThatThrownBy {
            service.tx.executeWithoutResult {
                call(u, "createMeal", meal())
                error("rollback")
            }
        }.isInstanceOf(IllegalStateException::class.java)
        val boundary = requireNotNull(service.tx.execute {
            val next = service.jdbc.queryForObject(
                "SELECT date_trunc('second', clock_timestamp()) + interval '2 seconds'", OffsetDateTime::class.java,
            )!!
            call(u, "createMeal", meal())
            service.jdbc.query("SELECT pg_sleep_until(?::timestamptz + interval '20 milliseconds')", { _, _ -> Unit }, next)
            next.toInstant()
        })
        for (account in listOf(u, empty, lost)) {
            val request = json("""{
                "event_id":"${UUID.randomUUID()}","event_type":"progress.nutrition_cut.requested",
                "event_version":1,"occurred_at":"${Instant.now()}","producer":"progress",
                "aggregate_type":"progress_source","aggregate_id":"$account","payload":{"userId":"$account","boundary":"$boundary"}
            }""")
            service.handleProgressRequest("cookie.events.progress.nutrition_cut.requested.v1", mapper.writeValueAsBytes(request))
        }
        CommitMarkerReader(postgres.jdbcUrl, "nutrition_progress_replication", "replication-test", "nutrition_progress", "progress_commit_markers").use { reader ->
            val journal = NutritionService(capture, org.springframework.transaction.support.TransactionTemplate(
                org.springframework.jdbc.datasource.DataSourceTransactionManager(checkNotNull(capture.dataSource)),
            ), mapper).progress
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var simulatedFailure = false
            while (System.nanoTime() < deadline &&
                (count(u, "progress_source_cuts") + count(empty, "progress_source_cuts") < 2 ||
                    owner.queryForObject("SELECT count(*) FROM progress_source_faults WHERE user_id=?", Long::class.java, lost) == 0L)
            ) {
                try {
                    reader.poll {
                        journal.record(it)
                        if (!simulatedFailure) {
                            simulatedFailure = true
                            throw IllegalStateException("test failure between persistence and WAL feedback")
                        }
                    }
                } catch (e: IllegalStateException) {
                    if (e.message != "test failure between persistence and WAL feedback") throw e
                }
                Thread.sleep(30)
            }
        }
        assertThat(count(u, "progress_source_facts")).isEqualTo(2)
        assertThat(count(u, "progress_source_commits")).isEqualTo(2)
        val proof = events(u).single { it.path("event_type").asString() == "nutrition.progress_cut.confirmed" }.path("payload")
        assertThat(proof.path("beforeSeq").longValue()).isEqualTo(1)
        assertThat(proof.path("throughSeq").longValue()).isEqualTo(1)
        val emptyProof = events(empty).single { it.path("event_type").asString() == "nutrition.progress_cut.confirmed" }.path("payload")
        assertThat(emptyProof.path("throughSeq").longValue()).isZero()
        assertThat(count(lost, "progress_source_cuts")).isZero()
        assertThat(owner.queryForObject("SELECT count(*) FROM progress_source_faults WHERE user_id=?", Long::class.java, lost)).isEqualTo(1)
        assertThat(service.jdbc.update("DELETE FROM progress_source_accounts WHERE user_id=?", u)).isZero()
        assertThatThrownBy {
            service.jdbc.update("INSERT INTO progress_source_accounts(user_id,evidence_fault) VALUES (?,false)", user())
        }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        outbox.publishAvailable()
        val stream = natsConnection.connected().jetStreamManagement()
        val last = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.progress_cut.confirmed.v1")
        assertThat(mapper.readTree(last.data).path("payload").path("boundary").asString()).isEqualTo(boundary.toString())
        val original = events(u).single { it.path("payload").path("sourceSeq").asLong(0) == 2L }
        val brokerFact = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.day.changed.v3")
        assertThat(mapper.readTree(brokerFact.data)).isEqualTo(original)
        stream.deleteMessage("COOKIE_EVENTS", brokerFact.seq)
        val replay = json("""{
            "event_id":"${UUID.randomUUID()}","event_type":"progress.nutrition_replay.requested",
            "event_version":1,"occurred_at":"${Instant.now()}","producer":"progress",
            "aggregate_type":"progress_source","aggregate_id":"$u","payload":{"userId":"$u","firstSeq":2,"lastSeq":2}
        }""")
        service.handleProgressRequest("cookie.events.progress.nutrition_replay.requested.v1", mapper.writeValueAsBytes(replay))
        outbox.publishAvailable()
        val replayed = stream.getLastMessage("COOKIE_EVENTS", "cookie.events.nutrition.progress_fact.replayed.v1")
        assertThat(mapper.readTree(replayed.data).path("payload").path("event")).isEqualTo(original)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["deleteDish", "deleteFoodEntry"])
    fun `day snapshot distinguishes zero calorie food from an empty meal`(operation: String) {
        val u = user()
        val input = meal() as ObjectNode
        val nutrition = input.path("dishes")[0].path("items")[0].path("nutritionPer100") as ObjectNode
        nutrition.put("calories", 0)
        val dish = call(u, "createMeal", input).body!!.path("meal").path("dishes")[0]
        fun latest() = events(u).filter { it.path("event_type").asString() == "nutrition.day.changed" }
            .maxBy { it.path("aggregate_version").longValue() }.path("payload")

        assertThat(latest().path("hasFoodEntries")).isEqualTo(json("true"))
        assertThat(latest().path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo("0")
        val target = if (operation == "deleteDish") "dishId" to dish.path("id").asString()
            else "itemId" to dish.path("items")[0].path("id").asString()
        assertThat(call(u, operation, null, target, "ifMatchVersion" to 1).status).isEqualTo(204)
        val empty = latest()
        assertThat(empty.path("mealCount").longValue()).isEqualTo(1)
        assertThat(empty.path("hasFoodEntries")).isEqualTo(json("false"))
        assertThat(empty.path("zoneProvenance").path("state").asString()).isEqualTo("EMPTY")

        val next = meal() as ObjectNode
        next.put("timezone", "UTC")
        call(u, "createMeal", next)
        val logged = latest()
        assertThat(logged.path("mealCount").longValue()).isEqualTo(2)
        assertThat(logged.path("zoneProvenance").path("timezone").asString()).isEqualTo("UTC")
    }

    private fun assertNotificationContract(e: JsonNode) {
        UUID.fromString(e.path("event_id").stringValue());Instant.parse(e.path("occurred_at").stringValue())
        assertThat(e.path("producer").stringValue()).isEqualTo("nutrition")
        val expectedWireVersion = if (e.path("event_type").asString()=="nutrition.day.changed") 3 else 1
        assertThat(e.path("event_version").intValue()).isEqualTo(expectedWireVersion)
        assertThat(e.path("aggregate_version").longValue()).isPositive()
        val p=e.path("payload");UUID.fromString(p.path("userId").stringValue())
        when(e.path("event_type").stringValue()) {
            "nutrition.meal.created","nutrition.meal.updated" -> { UUID.fromString(p.path("mealId").stringValue());Instant.parse(p.path("eatenAt").stringValue());assertThat(p.has("dishes")).isFalse() }
            "nutrition.meal.deleted" -> UUID.fromString(p.path("mealId").stringValue())
            "nutrition.water.changed" -> { java.time.LocalDate.parse(p.path("localDate").stringValue());assertThat(p.path("totalMl").longValue()).isNotNegative();assertThat(p.has("lastConsumedAt")).isTrue();if(!p.path("lastConsumedAt").isNull) Instant.parse(p.path("lastConsumedAt").stringValue()) }
            "nutrition.day.changed" -> {
                assertThat(p.path("nutritionTotals").isObject).isTrue()
                assertThat(p.path("mealCount").isIntegralNumber).isTrue()
                assertThat(p.path("sourceSeq").longValue()).isPositive()
            }
            else -> fail("Unexpected producer event")
        }
    }
    @Test fun `transaction rollback leaves neither diary nor event and expired claims fence old workers`() {
        val u=user()
        assertThatThrownBy { service.tx.executeWithoutResult { call(u,"createMeal",meal());error("crash before commit") } }.isInstanceOf(IllegalStateException::class.java)
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
        call(u,"createMeal",meal());val first=outbox.claim().filter { mapper.readTree(it.body).path("payload").path("userId").asString()==u.toString() }
        assertThat(first).hasSize(2)
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=?",u)
        val second=outbox.claim().filter { it.id in first.map { c -> c.id } }
        assertThat(second).hasSize(2)
        first.forEach { assertThat(outbox.complete(it)).isFalse() }
        second.forEach(outbox::release)
        service.jdbc.update("UPDATE outbox_events SET available_at=clock_timestamp() WHERE user_id=?",u)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NULL",Long::class.java,u)).isZero()
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans=[true,false])
    fun `interrupted batch recovers submitted and untouched claims without duplicate broker messages`(interruptSubmit:Boolean) {
        val u=user();repeat(3) { call(u,"addWaterEntry",water()) }
        val claims=outbox.claim();assertThat(claims).hasSize(3)
        val actual=natsConnection.jetStream()
        val accepted=mutableMapOf<UUID,Long>()
        var submitted=0
        val stream=org.mockito.Mockito.mock(io.nats.client.JetStream::class.java) { invocation ->
            if(invocation.method.name!="publishAsync") org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
            else {
                val index=submitted++
                if(interruptSubmit && index==1) throw InterruptedException("interrupt second submission")
                val ack=actual.publishAsync(invocation.getArgument<String>(0),invocation.getArgument<io.nats.client.impl.Headers>(1),invocation.getArgument<ByteArray>(2)).get(5,TimeUnit.SECONDS)
                accepted[claims[index].id]=ack.seqno
                if(!interruptSubmit && index==1) object : java.util.concurrent.CompletableFuture<io.nats.client.api.PublishAck>() {
                    override fun get(timeout:Long,unit:TimeUnit):io.nats.client.api.PublishAck = throw InterruptedException("interrupt second ACK wait")
                } else java.util.concurrent.CompletableFuture.completedFuture(ack)
            }
        }
        val connection=org.mockito.Mockito.mock(NatsJetStreamConnection::class.java)
        org.mockito.Mockito.`when`(connection.jetStream()).thenReturn(stream)
        val publisher=org.mockito.Mockito.spy(NutritionOutbox(service.jdbc,connection,SimpleMeterRegistry()))
        org.mockito.Mockito.doReturn(claims).`when`(publisher).claim()
        try {
            publisher.publishAvailable()
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally { Thread.interrupted() }
        assertThat(submitted).isEqualTo(if(interruptSubmit) 2 else 3)
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,u)).isEqualTo(if(interruptSubmit) 0L else 1L)
        // Advance durable lease/retry eligibility without sleeping or changing production timeouts.
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=? AND claim_id IS NOT NULL",u)
        service.jdbc.update("UPDATE outbox_events SET available_at=clock_timestamp() WHERE user_id=? AND published_at IS NULL",u)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,u)).isEqualTo(3)
        for(c in claims) {
            assertThat(outbox.complete(c)).isFalse()
            val duplicate=actual.publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
            assertThat(duplicate.isDuplicate).isTrue()
            accepted[c.id]?.let { assertThat(duplicate.seqno).isEqualTo(it) }
        }
    }

    @Test fun `saved dish consumption copies snapshots and retries do not duplicate`() {
        val u=user();val original=meal().path("dishes")[0]
        val saved=call(u,"createSavedDish",original).body!!;val sid=saved.path("id").stringValue()
        val input=meal().deepCopy() as ObjectNode;input.remove("dishes")
        val consumed=call(u,"consumeSavedDish",input,"savedDishId" to sid).body!!
        assertThat(call(u,"consumeSavedDish",input,"savedDishId" to sid).status).isEqualTo(200)
        val changed = original.deepCopy() as ObjectNode
        changed.put("name", "Different").put("version", 1)
        (changed.path("items")[0] as ObjectNode).put("name", "New contents")
        call(u,"updateSavedDish",changed,"savedDishId" to sid)
        val persisted = call(u, "getDiaryDay", null, "date" to "2026-10-21").body!!.path("meals")[0]
        assertThat(persisted.path("dishes")[0].path("name").asString()).isEqualTo("Lunch")
        assertThat(persisted.path("dishes")[0].path("items")[0].path("name").asString()).isEqualTo("Food")
        call(u, "deleteSavedDish", null, "savedDishId" to sid, "ifMatchVersion" to 2)
        val replay = call(u, "consumeSavedDish", input, "savedDishId" to sid)
        assertThat(replay.status).isEqualTo(200)
        assertThat(replay.body).isEqualTo(persisted)
        assertThat(count(u, "outbox_events")).isEqualTo(2)
        assertThat(consumed.path("dishes")[0].path("items")[0].path("id")).isNotEqualTo(saved.path("items")[0].path("id"))
        assertThat(count(u,"meals")).isEqualTo(1)
    }
    @Test fun `deletion consumes Identity-shaped envelope via JetStream and rejects stale JWT writes`() {
        val u=user();call(u,"createMeal",meal());call(u,"addWaterEntry",water())
        val event=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 1,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event))
        repeat(10) { consumer.poll() }
        deletion.handle(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event))
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"water_entries")).isZero();assertThat(count(u,"outbox_events")).isZero()
        assertThat(count(u,"account_tombstones")).isEqualTo(1)
        failure(403) { call(u,"createMeal",meal()) }
        assertThat(http(u,"GET","/v1/diary/days/2026-10-21").statusCode()).isEqualTo(403)
        assertThatThrownBy { service.jdbc.update("DELETE FROM account_tombstones WHERE user_id=?",u) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { service.jdbc.update("UPDATE account_tombstones SET deleted_at=clock_timestamp() WHERE user_id=?",u) }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
        assertThatThrownBy { service.jdbc.queryForList("SELECT * FROM flyway_schema_history") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }
    @Test fun `invalid numeric units and dates do not mutate persisted state`() {
        val u=user()
        for(input in listOf(meal().toString().replace("\"value\":150","\"value\":-1"),meal().toString().replace("\"unit\":\"G\"","\"unit\":\"ML\""),meal().toString().replace("2026-10-21T12:00:00Z","2026-10-22T12:00:00Z"))) failure(400) { call(u,"createMeal",json(input)) }
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
    }
    @Test fun `recent foods chooses the later fractional instant`() {
        val u=user()
        call(u,"createMeal",meal())
        val later=meal().toString().replace("12:00:00Z","12:00:00.500Z").replace("\"value\":150","\"value\":200")
        call(u,"createMeal",json(later))
        val recent=call(u,"getRecentFoods",null,"limit" to 20).body!!.path("items")[0]
        assertThat(recent.path("previousAmount").path("value").intValue()).isEqualTo(200)
    }
    @Test fun `overflow event version cannot delete data`() {
        val u=user();call(u,"createMeal",meal())
        val event=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 4294967297L,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        failure(400) { deletion.handle(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(event)) }
        assertThat(count(u,"meals")).isEqualTo(1)
        assertThat(count(u,"account_tombstones")).isZero()
    }
    @Test fun `generated HTTP endpoints support dish item saved and water lifecycle`() {
        val u=user();val created=json(http(u,"POST","/v1/diary/meals",meal()).body()).path("meal")
        val mid=created.path("id").stringValue()
        val dishInput=meal().path("dishes")[0]
        val added=http(u,"POST","/v1/diary/meals/$mid/dishes",dishInput)
        assertThat(added.statusCode()).isEqualTo(201)
        val did=json(added.body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/diary/dishes/$did",json("{\"version\":1,\"name\":\"Changed\"}")).statusCode()).isEqualTo(200)
        val item=http(u,"POST","/v1/diary/dishes/$did/items",dishInput.path("items")[0])
        assertThat(item.statusCode()).isEqualTo(201)
        val iid=json(item.body()).path("id").stringValue()
        assertThat(http(u,"DELETE","/v1/diary/items/$iid",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"DELETE","/v1/diary/dishes/$did",version=4).statusCode()).isEqualTo(204)
        val saved=http(u,"POST","/v1/saved-dishes",dishInput);assertThat(saved.statusCode()).isEqualTo(201)
        val sid=json(saved.body()).path("id").stringValue()
        assertThat(http(u,"GET","/v1/saved-dishes/$sid").statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/saved-dishes?limit=1").statusCode()).isEqualTo(200)
        val consume=meal().deepCopy() as ObjectNode;consume.remove("dishes")
        assertThat(http(u,"POST","/v1/saved-dishes/$sid/consume",consume).statusCode()).isEqualTo(201)
        assertThat(http(u,"DELETE","/v1/saved-dishes/$sid",version=1).statusCode()).isEqualTo(204)
        val input=water();val w=http(u,"POST","/v1/water",input);assertThat(w.statusCode()).isEqualTo(201)
        assertThat(http(u,"POST","/v1/water",input).statusCode()).isEqualTo(200)
        val wid=json(w.body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/water/$wid",json("{\"version\":1,\"amountMl\":300}")).statusCode()).isEqualTo(200)
        assertThat(http(u,"GET","/v1/water?date=2026-10-21").statusCode()).isEqualTo(200)
        assertThat(http(u,"DELETE","/v1/water/$wid",version=2).statusCode()).isEqualTo(204)
        assertThat(http(u,"POST","/v1/water",input).statusCode()).isEqualTo(409)
    }
    @Test fun `failed independent publish does not block healthy records and ACK ambiguity reuses event ID`() {
        val u=user();call(u,"createMeal",meal())
        val claims=outbox.claim().filter { mapper.readTree(it.body).path("payload").path("userId").asString()==u.toString() }
        assertThat(claims).hasSize(2)
        val c=claims.first()
        // Broker accepts, process fails before marking the row. A new lease retries the same ID.
        val first=natsConnection.jetStream().publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
        service.jdbc.update("UPDATE outbox_events SET claimed_until=clock_timestamp()-interval '1 second' WHERE user_id=?",u)
        outbox.publishAvailable()
        val duplicate=natsConnection.jetStream().publish(c.subject,io.nats.client.impl.Headers().add("Nats-Msg-Id",c.id.toString()),c.body.toByteArray())
        assertThat(duplicate.seqno).isEqualTo(first.seqno)
        assertThat(outbox.complete(c)).isFalse()
        val another=user();call(another,"createMeal",meal())
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        owner.update("UPDATE outbox_events SET subject='unmatched.subject' WHERE event_id=(SELECT event_id FROM outbox_events WHERE user_id=? LIMIT 1)",another)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND published_at IS NOT NULL",Long::class.java,another)).isEqualTo(1)
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM outbox_events WHERE user_id=? AND claim_id IS NULL AND available_at>clock_timestamp() AND published_at IS NULL",Long::class.java,another)).isEqualTo(1)
        service.jdbc.update("DELETE FROM outbox_events WHERE user_id=?",another)
    }
    @Test fun `poison deletion is durably rejected and following healthy account proceeds`() {
        val bad=user();val good=user();call(bad,"createMeal",meal());call(good,"createMeal",meal())
        fun envelope(u: UUID,version: Long)=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to version,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to u,
            "payload" to mapOf("accountId" to u,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        val poison=natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(envelope(bad,4294967297L)))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(envelope(good,1L)))
        repeat(10) { consumer.poll() }
        assertThat(service.jdbc.queryForObject("SELECT count(*) FROM rejected_events WHERE stream_sequence=?",Long::class.java,poison.seqno)).isEqualTo(1)
        assertThat(count(bad,"meals")).isEqualTo(1);assertThat(count(good,"meals")).isZero()
        assertThat(natsConnection.connected().jetStreamManagement().getConsumerInfo("COOKIE_EVENTS","nutrition-account-deletion-v1").numAckPending).isZero()
    }
    @Test fun `competing publisher claims do not share event leases`() {
        val u=user();repeat(15) { call(u,"createMeal",meal()) }
        val barrier=CyclicBarrier(2)
        val batches=Executors.newFixedThreadPool(2).use { pool -> (1..2).map { pool.submit<List<NutritionOutbox.Claim>> { barrier.await();outbox.claim() } }.map { it.get(10,TimeUnit.SECONDS) } }
        assertThat(batches.flatten().map { it.id }).hasSize(30).doesNotHaveDuplicates()
    }

    @Test fun `raw decimal HTTP inputs preserve micro amounts bounds and canonical retries`() {
        val u=user();val input=meal().toString().replace("\"value\":150","\"value\":0.000001")
        assertThat(http(u,"POST","/v1/diary/meals",raw=input).statusCode()).isEqualTo(201)
        for (equivalent in listOf("1e-6","0.000001000")) {
            assertThat(http(u,"POST","/v1/diary/meals",raw=input.replace("0.000001",equivalent)).statusCode()).isEqualTo(200)
        }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
        for (value in listOf("1000000.00000000001","1e400","0.0000001")) {
            val bad=meal().toString().replace("\"value\":150","\"value\":$value")
            assertThat(http(u,"POST","/v1/diary/meals",raw=bad).statusCode()).describedAs(value).isEqualTo(400)
        }
        assertThat(count(u,"meals")).isEqualTo(1);assertThat(count(u,"outbox_events")).isEqualTo(2)
        assertThat(http(u,"POST","/v1/diary/meals",raw=meal().toString().replace("\"value\":150","\"value\":1000000")).statusCode()).isEqualTo(201)
    }
    @Test fun equivalentEuUsLabelsAndUnknownFiber() {
        fun create(label: String): JsonNode {
            val account = user()
            val input = meal().toString().replace(""" "proteinG":10 """.trim(), label)
                .replace(""" "value":150 """.trim(), """ "value":100 """.trim())
            val result = http(account,"POST","/v1/diary/meals",raw=input)
            assertThat(result.statusCode()).withFailMessage(result.body()).isEqualTo(201)
            val day = events(account).single { it.path("event_type").asString()=="nutrition.day.changed" }
            assertThat(day.path("event_version").asInt()).isEqualTo(3)
            return json(result.body()).path("dayTotals")
        }
        val european = create(""" "proteinG":10,"carbsG":12,"fiberG":5 """.trim())
        val american = create(""" "proteinG":10,"totalCarbohydrateG":17,"fiberG":5 """.trim())
        assertThat(european.path("carbsG").asString()).isEqualTo("12.000")
        assertThat(american.path("carbsG")).isEqualTo(european.path("carbsG"))
        assertThat(american.path("fiberG")).isEqualTo(european.path("fiberG"))
        assertThat(create(""" "proteinG":10,"totalCarbohydrateG":17 """.trim()).path("carbsG").isNull).isTrue()
    }

    @Test fun `large exact totals agree in SQL event bytes and HTTP decimal strings`() {
        val u=user()
        val item="""{"source":{"type":"MANUAL"},"name":"x","baseUnit":"G","amount":{"value":1000000,"unit":"G"},"nutritionPer100":{"calories":1000000}}"""
        val dish="""{"items":[${List(100){item}.joinToString(",")}]}"""
        val small="""{"items":[${item.replace("\"value\":1000000","\"value\":0.1").replace("\"calories\":1000000","\"calories\":1")}]}"""
        val base=meal().deepCopy() as ObjectNode
        base.set("dishes",json("[${(List(9){dish}+small).joinToString(",")}]"))
        val response=http(u,"POST","/v1/diary/meals",raw=base.toString())
        assertThat(base.toString().toByteArray().size).isLessThan(262144)
        assertThat(response.statusCode()).isEqualTo(201)
        val exact="9000000000000.001"
        assertThat(service.jdbc.queryForObject("SELECT document->'nutrition'->>'calories' FROM meals WHERE user_id=?",String::class.java,u)).isEqualTo(exact)
        val dayEvent=events(u).single { it.path("event_type").stringValue()=="nutrition.day.changed" }
        assertThat(dayEvent.path("payload").path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo(exact)
        val body=json(response.body())
        assertThat(body.path("meal").path("nutrition").path("calories").stringValue()).isEqualTo(exact)
        assertThat(body.path("dayTotals").path("calories").stringValue()).isEqualTo(exact)
        val clientJson=kotlinx.serialization.json.Json
        val generated=clientJson.decodeFromString(com.cookie.mobile.generated.model.MealCreatedResponse.serializer(),response.body())
        assertThat(generated.meal.nutrition.calories as Any).isEqualTo(exact)
        val roundTrip=clientJson.encodeToString(com.cookie.mobile.generated.model.MealCreatedResponse.serializer(),generated)
        assertThat(json(roundTrip).path("dayTotals").path("calories").stringValue()).isEqualTo(exact)
        outbox.publishAvailable()
        val published=natsConnection.connected().jetStreamManagement().getLastMessage("COOKIE_EVENTS","cookie.events.nutrition.day.changed.v3")
        assertThat(json(String(requireNotNull(published.data))).path("payload").path("nutritionTotals").path("calories").decimalValue()).isEqualByComparingTo(exact)
        assertThat(json(http(u,"GET","/v1/diary/days/2026-10-21").body()).path("total").path("calories").stringValue()).isEqualTo(exact)
    }
    @Test fun `missing HTTP arguments and nonpositive child versions use public invalid input contract`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal")
        val paths=listOf("/v1/diary/meals/${m.path("id").stringValue()}","/v1/diary/dishes/${m.path("dishes")[0].path("id").stringValue()}","/v1/diary/items/${m.path("dishes")[0].path("items")[0].path("id").stringValue()}")
        val responses=paths.map { http(u,"DELETE",it) }+http(u,"GET","/v1/water")+paths.flatMap { p -> listOf(0,-1).map { http(u,"DELETE",p,version=it) } }
        responses.forEach {
            assertThat(it.statusCode()).isEqualTo(400)
            assertThat(json(it.body()).path("code").stringValue()).isEqualTo("INVALID_INPUT")
            assertThat(json(it.body()).path("message").isString).isTrue()
        }
        paths.forEach { assertThat(http(u,"DELETE",it,version=2).statusCode()).isEqualTo(409) }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
    }
    @Test fun `request correlation is durable and exact retry does not replace it`() {
        val u=user();val input=meal();val requestId=UUID.randomUUID().toString()
        val created=http(u,"POST","/v1/diary/meals",input,requestId=requestId)
        assertThat(created.statusCode()).isEqualTo(201)
        assertThat(created.headers().firstValue("X-Request-Id").orElseThrow()).isEqualTo(requestId)
        assertThat(events(u).map { it.path("correlation_id").stringValue() }).containsOnly(requestId)
        assertThat(http(u,"POST","/v1/diary/meals",input,requestId=UUID.randomUUID().toString()).statusCode()).isEqualTo(200)
        assertThat(events(u)).hasSize(2)
        assertThat(events(u).map { it.path("correlation_id").stringValue() }).containsOnly(requestId)
    }
    @Test fun `water snapshots recompute first and last times per UTC hour after corrections and deletion`() {
        val u = user()
        fun add(time: String, zone: String = "Europe/Moscow"): String {
            val entry = (water() as ObjectNode).put("consumedAt", time).put("timezone", zone)
            return call(u, "addWaterEntry", entry).body!!.path("id").stringValue()
        }
        fun assertSnapshot(amounts: List<Int>, vararg expected: String) {
            val payload = events(u).maxBy { it.path("aggregate_version").longValue() }.path("payload")
            assertThat(payload.path("hourlyConsumptionTimes").isArray).isTrue()
            assertThat(payload.path("hourlyConsumptionTimes").asSequence().map { it.stringValue() }.toList()).containsExactly(*expected)
            assertThat(payload.path("lastConsumedAt").stringValue()).isEqualTo(expected.lastOrNull())
            assertThat(payload.path("hourlyConsumptionMl").isArray).isTrue()
            assertThat(payload.path("hourlyConsumptionMl").asSequence().map { it.intValue() }.toList()).isEqualTo(amounts)
            assertThat(payload.path("totalMl").intValue()).isEqualTo(amounts.sum())
        }
        val future = add("2026-10-21T13:00:00Z", "UTC")
        val last = add("2026-10-21T11:55:00Z")
        val first = add("2026-10-21T14:05:00+03:00")
        val middle = add("2026-10-21T11:30:00Z")
        assertSnapshot(listOf(750, 250), "2026-10-21T11:05:00Z", "2026-10-21T11:55:00Z", "2026-10-21T13:00:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to first, "ifMatchVersion" to 1)
        assertSnapshot(listOf(500, 250), "2026-10-21T11:30:00Z", "2026-10-21T11:55:00Z", "2026-10-21T13:00:00Z")
        call(u, "updateWaterEntry", json("""{"version":1,"amountMl":350,"consumedAt":"2026-10-21T11:30:00Z"}"""), "waterEntryId" to last)
        assertSnapshot(listOf(600, 250), "2026-10-21T11:30:00Z", "2026-10-21T13:00:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to future, "ifMatchVersion" to 1)
        call(u, "deleteWaterEntry", null, "waterEntryId" to last, "ifMatchVersion" to 2)
        assertSnapshot(listOf(250), "2026-10-21T11:30:00Z")
        call(u, "deleteWaterEntry", null, "waterEntryId" to middle, "ifMatchVersion" to 1)
        assertSnapshot(emptyList())
    }

    @Test fun `daily water bound rejects overflow before commit including updates and moves`() {
        val u=user();seedWater(u)
        val last=water().deepCopy() as ObjectNode;last.put("amountMl",83647)
        val response=http(u,"POST","/v1/water",last)
        assertThat(response.statusCode()).isEqualTo(201)
        val id=json(response.body()).path("id").stringValue()
        val payload = events(u).single().path("payload")
        assertThat(payload.path("totalMl").longValue()).isEqualTo(2147483647L)
        assertThat(payload.path("hourlyConsumptionMl").asSequence().map { it.longValue() }.toList()).containsExactly(2147483647L)
        val one=water().deepCopy() as ObjectNode;one.put("amountMl",1)
        assertThat(http(u,"POST","/v1/water",one).statusCode()).isEqualTo(400)
        assertThat(http(u,"PATCH","/v1/water/$id",json("""{"version":1,"amountMl":83648}""")).statusCode()).isEqualTo(400)
        assertThat(count(u,"water_entries")).isEqualTo(21475);assertThat(count(u,"outbox_events")).isEqualTo(1)
        val other=one.deepCopy();other.put("localDate","2026-10-22");other.put("consumedAt","2026-10-22T12:00:00Z")
        val otherId=json(http(u,"POST","/v1/water",other).body()).path("id").stringValue()
        assertThat(http(u,"PATCH","/v1/water/$otherId",json("""{"version":1,"localDate":"2026-10-21","consumedAt":"2026-10-21T12:00:00Z"}""")).statusCode()).isEqualTo(400)
        assertThat(count(u,"outbox_events")).isEqualTo(2)
    }
    private fun seedWater(u:UUID) {
        service.jdbc.update("""INSERT INTO water_entries(id,user_id,client_generated_id,request_hash,local_date,version,document)
            SELECT gen_random_uuid(),?,gen_random_uuid(),'fixture','2026-10-21',1,
            '{"amountMl":100000,"consumedAt":"2026-10-21T12:00:00Z","localDate":"2026-10-21","timezone":"Europe/Moscow","version":1}'::jsonb
            FROM generate_series(1,21474)""",u)
    }
    @Test fun `provisioning rejects unsafe preexisting effective privileges`() {
        for (pollute in listOf("ALTER TABLE account_tombstones OWNER TO nutrition_runtime",
            "ALTER SCHEMA public OWNER TO nutrition_runtime",
            "ALTER DATABASE nutrition OWNER TO nutrition_runtime",
            "GRANT UPDATE(user_id) ON account_tombstones TO PUBLIC",
            "GRANT CREATE ON SCHEMA public TO nutrition_runtime",
            "GRANT DELETE ON account_tombstones TO PUBLIC",
            "CREATE ROLE inherited_writer; GRANT inherited_writer TO nutrition_runtime",
            "ALTER DEFAULT PRIVILEGES GRANT DELETE ON TABLES TO PUBLIC")) {
            rejectGrants(pollute)
        }
    }

    private fun rejectGrants(pollute: String) {
        val grants = Path.of("ops/runtime-grants.sql").toFile().readText()
        java.sql.DriverManager.getConnection(postgres.jdbcUrl,postgres.username,postgres.password).use { connection ->
            connection.autoCommit=false
            try {
                connection.createStatement().use { statement ->
                    statement.execute(pollute)
                    assertThatThrownBy { statement.execute(grants) }.describedAs(pollute).isInstanceOf(java.sql.SQLException::class.java)
                }
            } finally { connection.rollback() }
        }
    }


    @Test fun `release SQL failure does not prevent healthy independent publish`() {
        val u=user();call(u,"createMeal",meal())
        val ids=service.jdbc.queryForList("SELECT event_id FROM outbox_events WHERE user_id=? ORDER BY event_id",UUID::class.java,u)
        val bad=ids[0];val good=ids[1]
        val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
        val original = owner.queryForObject("SELECT subject FROM outbox_events WHERE event_id=?", String::class.java, bad)
        owner.update("UPDATE outbox_events SET subject='' WHERE event_id=?",bad)
        owner.execute("""CREATE FUNCTION test_release_fault() RETURNS trigger LANGUAGE plpgsql AS ${'$'}${'$'}
            BEGIN IF OLD.event_id='$bad'::uuid AND NEW.claim_id IS NULL AND NEW.published_at IS NULL THEN
            RAISE EXCEPTION 'synthetic release failure'; END IF; RETURN NEW; END ${'$'}${'$'}""")
        owner.execute("CREATE TRIGGER test_release_fault BEFORE UPDATE ON outbox_events FOR EACH ROW EXECUTE FUNCTION test_release_fault()")
        try {
            val claims=outbox.claim().sortedBy { if(it.id==bad) 0 else 1 }
            val ordered=org.mockito.Mockito.spy(outbox)
            org.mockito.Mockito.doReturn(claims).`when`(ordered).claim()
            ordered.publishAvailable()
            assertThat(service.jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,good)).isTrue()
            assertThat(service.jdbc.queryForObject("SELECT published_at IS NULL AND claimed_until IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,bad)).isTrue()
        } finally {
            owner.execute("DROP TRIGGER test_release_fault ON outbox_events")
            owner.execute("DROP FUNCTION test_release_fault()")
        }
        owner.update("UPDATE outbox_events SET subject=?,claimed_until=clock_timestamp()-interval '1 second' WHERE event_id=?",original,bad)
        outbox.publishAvailable()
        assertThat(service.jdbc.queryForObject("SELECT published_at IS NOT NULL FROM outbox_events WHERE event_id=?",Boolean::class.java,bad)).isTrue()
    }
    @Test fun `quarantine SQL failure leaves poison unacked and still deletes healthy tail`() {
        repeat(3){consumer.poll()}
        val good=user();call(good,"createMeal",meal())
        fun deletionEvent(version:Int)=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to version,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to good,
            "payload" to mapOf("accountId" to good,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
        val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
        owner.execute("CREATE FUNCTION test_quarantine_fault() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''synthetic rejection failure''; END'")
        owner.execute("CREATE TRIGGER test_quarantine_fault BEFORE INSERT ON rejected_events FOR EACH ROW EXECUTE FUNCTION test_quarantine_fault()")
        val bad=natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(deletionEvent(2)))
        natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,mapper.writeValueAsBytes(deletionEvent(1)))
        try {
            consumer.poll()
            assertThat(count(good,"meals")).isZero()
            assertThat(service.jdbc.queryForObject("SELECT count(*) FROM rejected_events WHERE stream_sequence=?",Long::class.java,bad.seqno)).isZero()
            assertThat(natsConnection.connected().jetStreamManagement().getConsumerInfo("COOKIE_EVENTS","nutrition-account-deletion-v1").numAckPending).isEqualTo(1)
        } finally {
            owner.execute("DROP TRIGGER test_quarantine_fault ON rejected_events")
            owner.execute("DROP FUNCTION test_quarantine_fault()")
            // The recovery may be pending; test-only pull redelivery cleanup avoids order-dependent tests.
            val cleanup=natsConnection.connected().jetStream().subscribe(null,
                io.nats.client.PullSubscribeOptions.bind("COOKIE_EVENTS","nutrition-account-deletion-v1"))
            natsConnection.connected().jetStreamManagement().deleteConsumer("COOKIE_EVENTS","nutrition-account-deletion-v1")
            org.springframework.test.util.ReflectionTestUtils.setField(consumer,"subscription",null)
            cleanup.unsubscribe()
            // Previously processed deletion envelopes remain inbox-idempotent on durable recreation.
            repeat(3){consumer.poll()}
        }
    }


    @Test fun `generated client accepts saved dish creation and exact replay`() = kotlinx.coroutines.runBlocking<Unit> {
        val u=user();val saved=call(u,"createSavedDish",meal().path("dishes")[0]).body!!
        val input=meal().deepCopy() as ObjectNode;input.remove("dishes")
        val body=kotlinx.serialization.json.Json.decodeFromString(com.cookie.mobile.generated.model.ConsumeSavedDishInput.serializer(),input.toString())
        val engine=io.ktor.client.engine.cio.CIO.create()
        try {
            val client=com.cookie.mobile.generated.api.DiaryApi(baseUrl="http://127.0.0.1:$port/v1",httpClientEngine=engine)
            client.setBearerToken(token(u))
            val first=client.consumeSavedDish(saved.path("id").stringValue(),body)
            val second=client.consumeSavedDish(saved.path("id").stringValue(),body)
            assertThat(first.status).isEqualTo(201);assertThat(second.status).isEqualTo(200)
            assertThat(first.body().id).isEqualTo(second.body().id)
            assertThat(count(u,"outbox_events")).isEqualTo(2)
        } finally { engine.close() }
    }


    @Test fun `actual Notification process consumes Nutrition HTTP outbox events and water boundary`() {
        NotificationProcess(postgres.jdbcUrl,postgres.username,postgres.password,"nats://${nats.host}:${nats.getMappedPort(4222)}").use { notification ->
            val u=user();val response=http(u,"POST","/v1/diary/meals",meal())
            assertThat(response.statusCode()).isEqualTo(201)
            val id=json(response.body()).path("meal").path("id").stringValue()
            val created=events(u).single { it.path("event_type").stringValue()=="nutrition.meal.created" }
            outbox.publishAvailable()
            notification.awaitProjection(u,"MEAL",1)
            assertThat(http(u,"PATCH","/v1/diary/meals/$id",json("""{"version":1,"eatenAt":"2026-10-21T14:00:00Z"}""")).statusCode()).isEqualTo(200)
            outbox.publishAvailable();notification.awaitProjection(u,"MEAL",2)
            // Duplicate the actual producer event before advancing to deletion.
            natsConnection.jetStream().publish("cookie.events.nutrition.meal.created.v1",mapper.writeValueAsBytes(created))
            assertThat(http(u,"DELETE","/v1/diary/meals/$id",version=2).statusCode()).isEqualTo(204)
            outbox.publishAvailable();notification.awaitProjection(u,"MEAL",3)
            // A fresh event ID bypasses inbox dedup: the retained old snapshot must still be rejected by version.
            val stale=created.deepCopy() as ObjectNode;val staleId=UUID.randomUUID();stale.put("event_id",staleId.toString())
            natsConnection.jetStream().publish("cookie.events.nutrition.meal.created.v1",mapper.writeValueAsBytes(stale))
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,staleId)).isEqualTo(1)
            }
            notification.awaitProjection(u,"MEAL",3)
            assertThat(notification.jdbc.queryForObject("SELECT deleted FROM event_projections WHERE user_id=? AND kind='MEAL'",Boolean::class.java,u)).isTrue()
            seedWater(u)
            val boundary=water().deepCopy() as ObjectNode;boundary.put("amountMl",83647).put("consumedAt","2026-10-21T13:00:00Z")
            assertThat(http(u,"POST","/v1/water",boundary).statusCode()).isEqualTo(201)
            outbox.publishAvailable();notification.awaitProjection(u,"WATER",1)
            assertThat(notification.jdbc.queryForObject("SELECT (payload->>'totalMl')::bigint FROM event_projections WHERE user_id=? AND kind='WATER'",Long::class.java,u)).isEqualTo(2147483647L)
            val times = notification.jdbc.queryForObject(
                "SELECT (payload->'hourlyConsumptionTimes')::text FROM event_projections WHERE user_id=? AND kind='WATER'", String::class.java, u,
            )
            assertThat(times).isNotNull()
            assertThat(json(requireNotNull(times)).asSequence().map { it.stringValue() }.toList())
                .containsExactly("2026-10-21T12:00:00Z", "2026-10-21T13:00:00Z")
            val countBefore=count(u,"outbox_events")
            val overflow=water().deepCopy() as ObjectNode;overflow.put("amountMl",1)
            assertThat(http(u,"POST","/v1/water",overflow).statusCode()).isEqualTo(400)
            assertThat(count(u,"outbox_events")).isEqualTo(countBefore)
            val emptyUser=user();val w=http(emptyUser,"POST","/v1/water",water())
            assertThat(w.statusCode()).isEqualTo(201)
            outbox.publishAvailable();notification.awaitProjection(emptyUser,"WATER",1)
            assertThat(http(emptyUser,"DELETE","/v1/water/${json(w.body()).path("id").stringValue()}",version=1).statusCode()).isEqualTo(204)
            outbox.publishAvailable();notification.awaitProjection(emptyUser,"WATER",2)
            val empty=json(notification.jdbc.queryForObject("SELECT payload::text FROM event_projections WHERE user_id=? AND kind='WATER'",String::class.java,emptyUser)!!)
            assertThat(empty.path("totalMl").longValue()).isZero();assertThat(empty.path("lastConsumedAt").isNull).isTrue()
            // Deterministic claim -> account deletion -> late publish interleaving.
            // Identity's deletion envelope is synthetic; Nutrition publishes its real retained claims.
            val deletedUser=user();assertThat(http(deletedUser,"POST","/v1/diary/meals",meal()).statusCode()).isEqualTo(201)
            val retained=outbox.claim();assertThat(retained).hasSize(2)
            val deletionEnvelope=service.snapshots.obj("event_id" to UUID.randomUUID(),"event_type" to "account.deletion.requested","event_version" to 1,"producer" to "identity","occurred_at" to Instant.now(),"aggregate_type" to "account","aggregate_id" to deletedUser,
                "payload" to mapOf("accountId" to deletedUser,"deletionRequestId" to UUID.randomUUID(),"requestedAt" to Instant.now()))
            val deletionBytes=mapper.writeValueAsBytes(deletionEnvelope)
            deletion.handle(DeletionConsumer.SUBJECT,deletionBytes)
            natsConnection.jetStream().publish(DeletionConsumer.SUBJECT,deletionBytes)
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM account_tombstones WHERE user_id=?",Long::class.java,deletedUser)).isEqualTo(1)
            }
            val latePublisher=org.mockito.Mockito.spy(outbox)
            org.mockito.Mockito.doReturn(retained).`when`(latePublisher).claim()
            latePublisher.publishAvailable()
            val lateMeal=retained.single { it.subject=="cookie.events.nutrition.meal.created.v1" }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,lateMeal.id)).isEqualTo(1)
            }
            assertThat(count(deletedUser,"outbox_events")).isZero();assertThat(count(deletedUser,"meals")).isZero()
            assertThat(outbox.complete(lateMeal)).isFalse()
            for(table in listOf("event_projections","settings","reminder_deadlines")) {
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM $table WHERE user_id=?",Long::class.java,deletedUser)).isZero()
            }
            assertThat(http(deletedUser,"POST","/v1/diary/meals",meal()).statusCode()).isEqualTo(403)
            for(event in events(u)+events(emptyUser)) {
                if(event.path("event_type").stringValue()=="nutrition.day.changed") continue
                val eventId=UUID.fromString(event.path("event_id").stringValue())
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted {
                    assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM inbox_events WHERE event_id=?",Long::class.java,eventId)).isEqualTo(1)
                }
                assertThat(notification.jdbc.queryForObject("SELECT count(*) FROM message_quarantine WHERE event_id=?",Long::class.java,eventId)).isZero()
            }
        }
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings=["1000000.00000000001","1e400"])
    fun `invalid raw numeric literals are rejected without writes`(literal:String) {
        val u=user();val input=meal().toString().replace("\"value\":150","\"value\":$literal")
        val response=http(u,"POST","/v1/diary/meals",raw=input)
        assertThat(response.statusCode()).isEqualTo(400)
        assertThat(json(response.body()).path("code").stringValue()).isEqualTo("INVALID_INPUT")
        assertThat(count(u,"meals")).isZero();assertThat(count(u,"outbox_events")).isZero()
    }
    @Test fun `diary dates outside the Progress range leave the next sequence available`() {
        val user = user()
        fun dated(input: JsonNode, timestamp: String, date: String) = (input as ObjectNode).apply {
            put("localDate", date)
            put(timestamp, "${date}T12:00:00Z")
            put("timezone", "UTC")
        }
        for (date in listOf("0000-12-31", "+10000-01-01")) {
            val meal = http(user, "POST", "/v1/diary/meals", dated(meal(), "eatenAt", date))
            val water = http(user, "POST", "/v1/water", dated(water(), "consumedAt", date))
            assertThat(meal.statusCode()).withFailMessage(meal.body()).isEqualTo(400)
            assertThat(water.statusCode()).withFailMessage(water.body()).isEqualTo(400)
        }
        assertThat(http(user, "GET", "/v1/diary/days/0000-12-31").statusCode()).isEqualTo(400)
        assertThat(http(user, "GET", "/v1/water?date=0000-12-31").statusCode()).isEqualTo(400)
        assertThat(count(user, "meals")).isZero()
        assertThat(count(user, "water_entries")).isZero()
        assertThat(count(user, "outbox_events")).isZero()
        val meal = http(user, "POST", "/v1/diary/meals", dated(meal(), "eatenAt", "0001-01-01"))
        val water = http(user, "POST", "/v1/water", dated(water(), "consumedAt", "9999-12-31"))
        assertThat(meal.statusCode()).withFailMessage(meal.body()).isEqualTo(201)
        assertThat(water.statusCode()).withFailMessage(water.body()).isEqualTo(201)
        val facts = service.jdbc.query(
            "SELECT source_seq, envelope->'payload'->>'localDate' FROM progress_source_facts WHERE user_id=? ORDER BY source_seq",
            { row, _ -> row.getLong(1) to row.getString(2) }, user,
        )
        assertThat(facts).containsExactly(1L to "0001-01-01", 2L to "9999-12-31")
    }
    @Test fun `deletes and moves retract the original proleptic Gregorian date`() {
        val user = user()
        val originalDate = "1582-10-10"
        val newDate = "2026-10-21"
        val originalMeal = json(meal().toString().replace(newDate, originalDate))
        val originalWater = json(water().toString().replace(newDate, originalDate))
        val mealId = call(user, "createMeal", originalMeal).body!!.path("meal").path("id").asString()
        val waterId = call(user, "addWaterEntry", originalWater).body!!.path("id").asString()
        call(user, "deleteMeal", null, "mealId" to mealId, "ifMatchVersion" to 1)
        val move = json("""{"version":1,"localDate":"$newDate","consumedAt":"${newDate}T12:00:00Z"}""")
        call(user, "updateWaterEntry", move, "waterEntryId" to waterId)

        fun snapshots(type: String, field: String) = events(user)
            .filter { it.path("event_type").asString() == type }.map { it.path("payload") }
            .sortedBy { it.path("sourceSeq").longValue() }
            .map { it.path("localDate").asString() to it.path(field).longValue() }
        assertThat(snapshots("nutrition.day.changed", "mealCount"))
            .containsExactly(originalDate to 1L, originalDate to 0L)
        assertThat(snapshots("nutrition.water.changed", "totalMl"))
            .containsExactly(originalDate to 250L, originalDate to 0L, newDate to 250L)
    }
    @Test fun `existing dish and item reject nonpositive versions before conflict comparison`() {
        val u=user();val m=call(u,"createMeal",meal()).body!!.path("meal")
        val dish=m.path("dishes")[0];val item=dish.path("items")[0]
        for((path,id) in listOf("dishes" to dish.path("id").stringValue(),"items" to item.path("id").stringValue())) {
            for(v in listOf(0,-1)) assertThat(http(u,"DELETE","/v1/diary/$path/$id",version=v).statusCode()).isEqualTo(400)
            assertThat(http(u,"DELETE","/v1/diary/$path/$id",version=2).statusCode()).isEqualTo(409)
        }
        assertThat(count(u,"outbox_events")).isEqualTo(2)
        assertThat(http(u,"DELETE","/v1/diary/items/${item.path("id").stringValue()}",version=1).statusCode()).isEqualTo(204)
        assertThat(http(u,"DELETE","/v1/diary/dishes/${dish.path("id").stringValue()}",version=2).statusCode()).isEqualTo(204)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = [
        "aggregate_id", "aggregate_type", "requestedAt", "2026-10-22T00:00Z", "2026-10-22T03:00:00+03:00",
        "2026-10-22T24:00:00Z", "2026-10-22T00:00:00.Z",
    ])
    fun `inconsistent deletion cannot erase either account or consume the event id`(field: String) {
        val a = user()
        val b = user()
        for (u in listOf(a, b)) call(u, "createMeal", meal())
        val valid = deletionEvent(a)
        val invalid = valid.deepCopy()
        when (field) {
            "aggregate_id" -> invalid.put(field, b.toString())
            "aggregate_type" -> invalid.put(field, "meal")
            "requestedAt" -> (invalid.path("payload") as ObjectNode).put(field, "2026-10-22T00:00Z")
            else -> invalid.put("occurred_at", field)
        }
        failure(400) { deletion.handle(DeletionConsumer.SUBJECT, mapper.writeValueAsBytes(invalid)) }
        for (u in listOf(a, b)) {
            assertThat(count(u, "account_tombstones")).isZero()
            assertThat(count(u, "meals")).isOne()
            assertThat(count(u, "progress_source_facts")).isOne()
        }
        deletion.handle(DeletionConsumer.SUBJECT, mapper.writeValueAsBytes(valid))
        assertThat(count(a, "meals")).isZero()
        assertThat(count(b, "meals")).isOne()
    }

    private fun deletionEvent(user: UUID): ObjectNode {
        val time = Instant.parse("2026-10-22T00:00:00Z")
        return service.snapshots.obj("event_id" to UUID.randomUUID(), "event_type" to "account.deletion.requested",
            "event_version" to 1, "producer" to "identity", "occurred_at" to time, "aggregate_type" to "account",
            "aggregate_id" to user, "payload" to mapOf("accountId" to user, "deletionRequestId" to UUID.randomUUID(), "requestedAt" to time))
    }

    @Test fun `a photo removed after resolution leaves the committed snapshot readable without a second confirmation`() {
        val u = user()
        val id = UUID.randomUUID()
        val input = meal()
        (input.path("dishes")[0] as ObjectNode).putArray("mediaIds").add(id.toString())
        var removed = false
        val resolver = MediaResolver { batch ->
            assertThat(batch.mediaIds).containsExactly(id)
            if (removed) {
                assertThat(batch.attach).isFalse()
                emptyList()
            } else {
                assertThat(batch.attach).isTrue()
                // Media validated the object, then removed it before Nutrition received the response.
                removed = true
                listOf(ResolvedMedia(id, "https://photo.test/full", "https://photo.test/thumb"))
            }
        }
        assertThat(service.execute(u, "createMeal", emptyMap(), input, resolver = resolver).status).isEqualTo(201)
        val day = service.execute(u, "getDiaryDay", mapOf("date" to "2026-10-21"), null, resolver = resolver)
        val replay = service.execute(u, "createMeal", emptyMap(), input, resolver = resolver)
        assertThat(replay.status).isEqualTo(200)
        for (meal in listOf(day.body!!.path("meals")[0], replay.body!!.path("meal"))) {
            val dish = meal.path("dishes")[0]
            assertThat(dish.path("mediaIds").single().stringValue()).isEqualTo(id.toString())
            assertThat(dish.path("photos").isEmpty).isTrue()
        }
        assertThat(events(u).count { it.path("event_type").asString() == "nutrition.media.attached" }).isOne()
        assertThat(count(u, "meals")).isOne()
    }

    @Test fun `deletion between photo verification and commit blocks attachment and replay`() {
        val u = user()
        val input = meal()
        (input.path("dishes")[0] as ObjectNode).putArray("mediaIds").add(UUID.randomUUID().toString())
        failure(403) {
            service.execute(u, "createMeal", emptyMap(), input, resolver = MediaResolver { batch ->
                deletion.handle(DeletionConsumer.SUBJECT, mapper.writeValueAsBytes(deletionEvent(u)))
                batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
            })
        }
        failure(403) { call(u, "createMeal", input) }
        for (table in listOf("meals", "day_versions", "progress_source_facts", "outbox_events")) assertThat(count(u, table)).isZero()
    }

    @Test fun `legacy carbohydrate values stay unknown throughout reads replay and consumption`() {
        val u = user()
        val input = meal()
        val item = input.path("dishes")[0].path("items")[0]
        (item.path("nutritionPer100") as ObjectNode).put("carbsG", 17)
        val mealId = call(u, "createMeal", input).body!!.path("meal").path("id").asString()
        val savedId = call(u, "createSavedDish", input.path("dishes")[0]).body!!.path("id").asString()
        service.jdbc.update("UPDATE meals SET document = document #- '{dishes,0,items,0,canonicalCarbs}' WHERE user_id=?", u)
        service.jdbc.update("UPDATE saved_dishes SET document = document #- '{items,0,canonicalCarbs}' WHERE user_id=?", u)
        fun checkItems(dish: JsonNode) {
            val food = dish.path("items")[0]
            assertThat(food.path("nutritionPer100").path("carbsG").isNull).isTrue()
            assertThat(food.path("nutrition").path("carbsG").isNull).isTrue()
        }
        fun checkMeal(meal: JsonNode) {
            assertThat(meal.path("nutrition").path("carbsG").isNull).isTrue()
            val dish = meal.path("dishes")[0]
            assertThat(dish.path("nutrition").path("carbsG").isNull).isTrue()
            checkItems(dish)
        }
        val day = json(http(u, "GET", "/v1/diary/days/2026-10-21").body())
        assertThat(day.path("total").path("carbsG").isNull).isTrue()
        checkMeal(day.path("meals")[0])
        checkMeal(json(http(u, "POST", "/v1/diary/meals", input).body()).path("meal"))
        checkItems(json(http(u, "GET", "/v1/saved-dishes/$savedId").body()))
        checkItems(json(http(u, "GET", "/v1/saved-dishes").body()).path("items")[0])
        assertThat(count(u, "outbox_events")).isEqualTo(2)
        checkMeal(call(u, "updateMeal", json("""{"version":1,"eatenAt":"2026-10-21T11:00:00Z"}"""), "mealId" to mealId).body!!)
        val consume = (meal() as ObjectNode).also { it.remove("dishes") }
        checkMeal(call(u, "consumeSavedDish", consume, "savedDishId" to savedId).body!!)
        assertThat(events(u).filter { it.path("event_type").asString() == "nutrition.day.changed" }
            .maxBy { it.path("aggregate_version").longValue() }.path("payload").path("nutritionTotals").path("carbsG").isNull).isTrue()
    }

    @Test fun `recent foods compare source UUIDs by value before applying the limit`() {
        val u = user()
        val id = "a0000000-0000-4000-8000-000000000001"
        fun add(time: String, name: String, reference: String, grams: Int) {
            val input = (meal() as ObjectNode).put("eatenAt", "2026-10-21T12:00:00.${time}Z")
            val food = input.path("dishes")[0].path("items")[0] as ObjectNode
            food.put("name", name).putObject("source").put("type", "CUSTOM").put("id", reference)
            (food.path("amount") as ObjectNode).put("value", grams)
            call(u, "createMeal", input)
        }
        add("000000002", "A", id.uppercase(), 2)
        add("000000003", "A", id, 3)
        add("000000001", "B", id, 1)
        val items = json(http(u, "GET", "/v1/diary/recent-foods?limit=2").body()).path("items")
        assertThat(items.toList().map { it.path("name").asString() }).containsExactly("A", "B")
        assertThat(items[0].path("previousAmount").path("value").asInt()).isEqualTo(3)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["A\\u0000B", "A\\uD800B"])
    fun `invalid JSONB text is a permanent input error`(name: String) {
        val u = user()
        val response = http(u, "POST", "/v1/diary/meals", raw = meal().toString().replace("\"Food\"", "\"$name\""))
        assertThat(response.statusCode()).isEqualTo(400)
        assertThat(json(response.body()).path("code").asString()).isEqualTo("INVALID_INPUT")
        for (table in listOf("meals", "day_versions", "outbox_events")) assertThat(count(u, table)).isZero()
    }

    @Test fun `food name length counts Unicode code points`() {
        val u = user()
        for ((size, expected) in listOf(200 to 201, 201 to 400)) {
            val input = meal()
            (input.path("dishes")[0].path("items")[0] as ObjectNode).put("name", "🍏".repeat(size))
            assertThat(http(u, "POST", "/v1/diary/meals", input).statusCode()).isEqualTo(expected)
        }
    }

    @Test fun `food brand can be cleared when clients omit nulls`() {
        val u = user()
        val input = meal()
        (input.path("dishes")[0].path("items")[0] as ObjectNode).put("brand", "Original")
        val dish = call(u, "createMeal", input).body!!.path("meal").path("dishes")[0]
        val path = "/v1/diary/items/${dish.path("items")[0].path("id").asString()}"
        val patch = json(com.cookie.mobile.generated.infrastructure.ApiClient.JSON_DEFAULT.encodeToString(
            com.cookie.mobile.generated.model.FoodEntryPatch.serializer(),
            com.cookie.mobile.generated.model.FoodEntryPatch(1, clearBrand = true),
        ))
        val response = http(u, "PATCH", path, patch)
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(json(response.body()).path("brand").isNull).isTrue()
        assertThat(http(u, "PATCH", path, json("""{"version":2,"clearBrand":true,"brand":"B"}""")).statusCode()).isEqualTo(400)
        assertThat(http(u, "PATCH", path, json("""{"version":2,"brand":null}""")).statusCode()).isEqualTo(200)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["ALTER ROLE nutrition_runtime NOLOGIN",
        "GRANT CREATE ON DATABASE nutrition TO nutrition_runtime", "GRANT MAINTAIN ON account_tombstones TO PUBLIC",
        "GRANT UPDATE(envelope) ON outbox_events TO PUBLIC", "GRANT UPDATE(user_id) ON meals TO PUBLIC"])
    fun `runtime provisioning refuses excess authority or an unusable login`(sql: String) = rejectGrants(sql)

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["outbox_events SET envelope=envelope", "outbox_events SET subject=subject",
        "meals SET request_hash=request_hash", "water_entries SET client_generated_id=client_generated_id",
        "saved_dishes SET user_id=user_id", "day_versions SET kind=kind"])
    fun `runtime cannot rewrite event or ownership metadata`(assignment: String) {
        assertThatThrownBy { service.jdbc.update("UPDATE $assignment WHERE false") }.isInstanceOf(org.springframework.dao.DataAccessException::class.java)
    }

    @Test fun `only a single Bearer credential selects the account`() {
        val u = user()
        val url = URI("http://127.0.0.1:$port/v1/water?date=2026-10-21")
        fun status(vararg credentials: String): Int {
            val request = HttpRequest.newBuilder(url)
            for (credential in credentials) request.header("Authorization", credential)
            return HttpClient.newHttpClient().send(request.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode()
        }
        assertThat(status("Bearer ${token(u)}", "Bearer ${token(user())}")).isEqualTo(401)
        assertThat(status("bearer ${token(u)}")).isEqualTo(200)
    }

    @Test fun `Identity access lifetime and mounted key limits are enforced`(@org.junit.jupiter.api.io.TempDir dir: Path) {
        val u = user()
        val file = dir.resolve("keys")
        val verifier = AccessTokens(NutritionProperties(jwksPath = file.toString()))
        Files.writeString(file, JWKSet(key.toPublicJWK()).toString())
        failure(401) { verifier.verify(token(u, 86401)) }
        val oversized = com.nimbusds.jose.jwk.ECKey.Builder(key.toPublicJWK()).keyID("x".repeat(129)).build()
        Files.writeString(file, JWKSet(oversized).toString())
        failure(503) { verifier.verify(token(u)) }
        val valid = JWKSet(key.toPublicJWK()).toString()
        val invalid = valid.toByteArray().also { it[valid.indexOf(key.keyID)] = 0xff.toByte() }
        Files.write(file, invalid)
        assertThat(verifier.ready()).isFalse()
        failure(503) { verifier.verify(token(u)) }
        Files.writeString(file, valid)
        assertThat(verifier.verify(token(u))).isEqualTo(u)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["meal", "water", "saved"])
    fun `zone aliases unknown to Progress never consume a sequence`(operation: String) {
        val u = user()
        val input = (if (operation == "water") water() else meal()) as ObjectNode
        input.put("timezone", "UTC+00:00")
        val path = when (operation) {
            "water" -> "/v1/water"
            "meal" -> "/v1/diary/meals"
            else -> {
                val saved = call(u, "createSavedDish", input.path("dishes")[0]).body!!
                input.remove("dishes")
                "/v1/saved-dishes/${saved.path("id").asString()}/consume"
            }
        }
        assertThat(http(u, "POST", path, input).statusCode()).isEqualTo(400)
        for (table in listOf("meals", "water_entries", "day_versions", "progress_source_facts", "outbox_events"))
            assertThat(count(u, table)).isZero()
        input.put("timezone", "UTC")
        assertThat(http(u, "POST", path, input).statusCode()).isEqualTo(201)
        assertThat(events(u).single { it.path("payload").has("sourceSeq") }.path("payload").path("sourceSeq").longValue()).isOne()
    }

    @Test fun `two owners share client keys but never child ids or template access`() {
        val a = user()
        val b = user()
        val input = meal()
        val drink = water()
        val first = call(a, "createMeal", input).body!!.path("meal")
        val dish = first.path("dishes")[0]
        val item = dish.path("items")[0]
        val waterId = call(a, "addWaterEntry", drink).body!!.path("id").asString()
        val savedId = call(a, "createSavedDish", input.path("dishes")[0]).body!!.path("id").asString()
        val consume = (meal() as ObjectNode).also { it.remove("dishes") }
        val dishPath = "/v1/diary/dishes/${dish.path("id").asString()}"
        val itemPath = "/v1/diary/items/${item.path("id").asString()}"
        val savedPath = "/v1/saved-dishes/$savedId"
        val patch = json("""{"version":1,"name":"Change"}""")
        for (path in listOf(dishPath, itemPath, savedPath)) {
            assertThat(http(b, "PATCH", path, patch).statusCode()).isEqualTo(404)
            assertThat(http(b, "DELETE", path, version = 1).statusCode()).isEqualTo(404)
        }
        assertThat(http(b, "POST", "$dishPath/items", input.path("dishes")[0].path("items")[0]).statusCode()).isEqualTo(404)
        assertThat(http(b, "POST", "/v1/diary/meals/${first.path("id").asString()}/dishes", input.path("dishes")[0]).statusCode()).isEqualTo(404)
        assertThat(http(b, "GET", savedPath).statusCode()).isEqualTo(404)
        assertThat(http(b, "POST", "$savedPath/consume", consume).statusCode()).isEqualTo(404)
        assertThat(http(b, "DELETE", "/v1/water/$waterId", version = 1).statusCode()).isEqualTo(404)
        assertThat(http(b, "PATCH", "/v1/water/$waterId", json("""{"version":1,"amountMl":5}""")).statusCode()).isEqualTo(404)
        for (path in listOf("/v1/diary/recent-foods", "/v1/saved-dishes", "/v1/water?date=2026-10-21")) {
            assertThat(json(http(b, "GET", path).body()).path("items").size()).isZero()
        }
        assertThat(events(b)).isEmpty()
        assertThat(call(b, "createMeal", input).body!!.path("meal").path("id")).isNotEqualTo(first.path("id"))
        assertThat(call(b, "addWaterEntry", drink).body!!.path("id").asString()).isNotEqualTo(waterId)
        failure(409) { call(a, "addWaterEntry", (drink.deepCopy() as ObjectNode).put("amountMl", 42)) }
        assertThat(count(a, "outbox_events")).isEqualTo(3)
    }

    @Test fun `parallel food editors have one winner and advance both parents once`() {
        val u = user()
        val input = meal()
        val dish = call(u, "createMeal", input).body!!.path("meal").path("dishes")[0]
        val id = dish.path("items")[0].path("id").asString()
        val barrier = CyclicBarrier(2)
        Executors.newFixedThreadPool(2).use { pool ->
            val edits = listOf(0, 100).map { kcal ->
                pool.submit<Int> {
                    barrier.await(5, TimeUnit.SECONDS)
                    val patch = json("""{"version":1,"nutritionPer100":{"calories":$kcal,"proteinG":0}}""")
                    http(u, "PATCH", "/v1/diary/items/$id", patch).statusCode()
                }
            }
            assertThat(edits.map { it.get(10, TimeUnit.SECONDS) }).containsExactlyInAnyOrder(200, 409)
        }
        val result = call(u, "createMeal", input).body!!.path("meal")
        val after = result.path("dishes")[0]
        for (node in listOf(result, after, after.path("items")[0])) {
            assertThat(node.path("version").longValue()).isEqualTo(2)
            assertThat(node.path("nutrition").path("proteinG").decimalValue()).isEqualByComparingTo("0")
        }
        assertThat(count(u, "outbox_events")).isEqualTo(4)
    }

    @Test fun `millilitres and fractional pieces survive JSONB edits and overflow rolls back`() {
        val u = user()
        val input = meal()
        val food = input.path("dishes")[0].path("items")[0] as ObjectNode
        food.put("baseUnit", "ML")
        food.set("amount", json("""{"unit":"ML","value":12.5}"""))
        food.set("nutritionPer100", json("""{"calories":1.004,"fatG":0}"""))
        val item = call(u, "createMeal", input).body!!.path("meal").path("dishes")[0].path("items")[0]
        assertThat(item.path("nutrition").path("calories").decimalValue()).isEqualByComparingTo("0.126")
        val id = item.path("id").asString()
        val patch = json("""{"version":1,"amount":{"unit":"PIECE","value":0.5},"serving":{"baseAmount":25,"name":"cup"}}""")
        val edited = call(u, "updateFoodEntry", patch, "itemId" to id).body!!
        assertThat(edited.path("nutrition").path("calories").decimalValue()).isEqualByComparingTo("0.126")
        assertThat(edited.path("nutrition").path("fatG").decimalValue()).isEqualByComparingTo("0")
        assertThat(edited.path("nutrition").path("proteinG").isNull).isTrue()
        failure(400) { call(u, "updateFoodEntry", json("""{"version":2,"amount":{"unit":"PIECE","value":40000.000001}}"""), "itemId" to id) }
        assertThat(call(u, "createMeal", input).body!!.path("meal").path("version").longValue()).isEqualTo(2)
        assertThat(count(u, "progress_source_facts")).isEqualTo(2)
        assertThat(count(u, "outbox_events")).isEqualTo(4)
    }

    @Test fun `pending photo confirmations expose a bounded backlog gauge`() {
        val meters = SimpleMeterRegistry()
        val publisher = NutritionOutbox(service.jdbc, natsConnection, meters)
        val u = user()
        val input = meal()
        (input.path("dishes")[0] as ObjectNode).putArray("mediaIds").add(UUID.randomUUID().toString())
        service.execute(u, "createMeal", emptyMap(), input, resolver = MediaResolver { batch ->
            batch.mediaIds.map { ResolvedMedia(it, "https://photo.test/full", "https://photo.test/thumb") }
        })
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        owner.update("""UPDATE outbox_events SET occurred_at=now()-interval '23 hours'
            WHERE user_id=? AND subject='cookie.events.nutrition.media.attached.v1'""", u)
        publisher.refreshBacklog()
        val age = meters.get("cookie.nutrition.outbox.media.oldest.age.seconds").gauge()
        assertThat(age.value()).isGreaterThanOrEqualTo(23.0 * 3600)
        assertThat(meters.get("cookie.nutrition.outbox.pending").gauge().value()).isEqualTo(3.0)
        publisher.publishAvailable()
        publisher.refreshBacklog()
        assertThat(age.value()).isZero()
        assertThat(meters.get("cookie.nutrition.outbox.publish").tags("event.type", "nutrition.media.attached",
            "outcome", "success").counter().count()).isEqualTo(1.0)
    }

    @Test fun `day moves preserve immutable zones and publish both versions through an empty day`() {
        val u = user()
        val food = (meal() as ObjectNode).put("timezone", "Asia/Tokyo")
        val drink = (water() as ObjectNode).put("timezone", "America/New_York")
        val mealId = call(u, "createMeal", food).body!!.path("meal").path("id").asString()
        val waterId = call(u, "addWaterEntry", drink).body!!.path("id").asString()
        for ((op, key, id) in listOf(Triple("updateMeal", "mealId", mealId), Triple("updateWaterEntry", "waterEntryId", waterId))) {
            failure(400) { call(u, op, json("""{"version":1,"timezone":"UTC"}"""), key to id) }
        }
        for ((index, day) in listOf("22", "21").withIndex()) {
            val date = "2026-10-$day"
            val patch = service.snapshots.obj("localDate" to date, "version" to index + 1)
            call(u, "updateMeal", patch.deepCopy().put("eatenAt", "${date}T00:15:00+09:00"), "mealId" to mealId)
            call(u, "updateWaterEntry", patch.deepCopy().put("consumedAt", "${date}T23:15:00-04:00"), "waterEntryId" to waterId)
        }
        for ((event, measure, value) in listOf(Triple("nutrition.day.changed", "mealCount", 1), Triple("nutrition.water.changed", "totalMl", 250))) {
            val updates = events(u).filter { it.path("event_type").asString() == event }
                .sortedBy { it.path("payload").path("sourceSeq").longValue() }
            assertThat(updates.map { it.path("aggregate_version").longValue() }).containsExactly(1L, 2L, 1L, 2L, 3L)
            val payloads = updates.map { it.path("payload") }
            assertThat(payloads.map { it.path("localDate").asString().takeLast(2) }).containsExactly("21", "21", "22", "22", "21")
            assertThat(payloads.map { it.path(measure).intValue() }).containsExactly(value, 0, value, 0, value)
            assertThat(payloads.map { it.path("zoneProvenance").path("state").asString() })
                .containsExactly("SINGLE", "EMPTY", "SINGLE", "EMPTY", "SINGLE")
        }
        assertThat(call(u, "addWaterEntry", drink).body!!.path("version").longValue()).isEqualTo(3)
        assertThat(call(u, "createMeal", food).body!!.path("meal").path("version").longValue()).isEqualTo(3)
        assertThat(count(u, "progress_source_facts")).isEqualTo(10)
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = ["GRANT SELECT ON meals TO PUBLIC",
        "GRANT UPDATE(document) ON meals TO PUBLIC", "GRANT INSERT ON account_tombstones TO PUBLIC",
        "CREATE POLICY extra_delete ON progress_source_accounts FOR DELETE TO PUBLIC USING (true)",
        "CREATE POLICY extra_insert ON progress_source_accounts FOR INSERT TO nutrition_runtime WITH CHECK (true)"])
    fun `PUBLIC must not inherit diary permissions even when held by runtime`(sql: String) = rejectGrants(sql)

    @Test fun `exact legacy zone retries return current state without reissuing rejected provenance`() {
        val u = user()
        val owner = JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
        for ((table, operation, input) in listOf(Triple("meals", "createMeal", meal()),
            Triple("water_entries", "addWaterEntry", water()))) {
            (input as ObjectNode).put("timezone", "UTC")
            call(u, operation, input)
            input.put("timezone", "UTC+00:00")
            val hash = org.springframework.test.util.ReflectionTestUtils.invokeMethod<String>(service, "hash", input)
            owner.update("""UPDATE $table SET request_hash=?,
                document=jsonb_set(document,'{timezone}','"UTC+00:00"') WHERE user_id=?""", hash, u)
            val retry = call(u, operation, input)
            assertThat(retry.status).isEqualTo(200)
            val result = retry.body!!
            assertThat((result.get("meal") ?: result).path("timezone").asString()).isEqualTo("UTC")
        }
        assertThat(events(u)).hasSize(3)
    }

    private fun http(u: UUID,method: String,path: String,body: JsonNode?=null,version: Int?=null,token: String=token(u),raw: String?=null,requestId: String?=null): HttpResponse<String> {
        val builder=HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization","Bearer $token").header("Content-Type","application/json")
        version?.let { builder.header("If-Match-Version",it.toString()) }
        requestId?.let { builder.header("X-Request-Id",it) }
        return HttpClient.newHttpClient().send(builder.method(method,(raw ?: body?.toString())?.let { HttpRequest.BodyPublishers.ofString(it) }?:HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString())
    }
    private fun token(u: UUID, lifetime: Long = 600): String = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.keyID).type(JOSEObjectType("at+jwt")).build(),JWTClaimsSet.Builder().issuer("https://api.cookie.app").audience("cookie-api").subject(u.toString()).jwtID(user().toString()).claim("sid",user().toString()).issueTime(Date.from(Instant.now().minusSeconds(1))).expirationTime(Date.from(Instant.now().plusSeconds(lifetime))).build()).apply { sign(ECDSASigner(key)) }.serialize()
    companion object {
        val key=ECKeyGenerator(Curve.P_256).keyID("test").keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.ES256).generate()
        val jwks=Files.createTempFile("nutrition-jwks-",".json").also { Files.writeString(it,JWKSet(key.toPublicJWK()).toString());it.toFile().deleteOnExit() }
        class NatsContainer: GenericContainer<NatsContainer>("nats:2.14.6-alpine")
        @Container @JvmStatic val postgres=PostgreSQLContainer("postgres:18.6").withDatabaseName("nutrition").withUsername("owner").withPassword("test")
            .withCommand("postgres", "-c", "wal_level=logical")
        @Container @JvmStatic val nats=NatsContainer().withCommand("-js").withExposedPorts(4222)
        @DynamicPropertySource @JvmStatic fun properties(r: DynamicPropertyRegistry) {
            Flyway.configure().dataSource(postgres.jdbcUrl,postgres.username,postgres.password).load().migrate()
            val owner=JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl,postgres.username,postgres.password))
            owner.execute("CREATE ROLE nutrition_runtime LOGIN PASSWORD 'runtime-test'")
            val grants=Path.of("ops/runtime-grants.sql").toFile().readText()
            owner.execute(grants)
            r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username") { "nutrition_runtime" };r.add("spring.datasource.password") { "runtime-test" }
            r.add("cookie.nutrition.jwks-path") { jwks.toString() };r.add("cookie.nutrition.nats-url") { "nats://${nats.host}:${nats.getMappedPort(4222)}" }
        }
    }
}
