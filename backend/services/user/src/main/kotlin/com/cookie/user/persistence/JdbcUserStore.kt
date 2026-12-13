package com.cookie.user.persistence

import com.cookie.platform.messaging.EventEnvelope
import com.cookie.platform.postgres.ProgressSourceJournal
import com.cookie.user.application.UserStore
import com.cookie.user.domain.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

@Repository
class JdbcUserStore(val jdbc: JdbcTemplate, val transactions: TransactionTemplate,
                    val mapper: ObjectMapper, val clock: Clock,
                    private val calendarClock: () -> Instant = {
                        jdbc.queryForObject("SELECT clock_timestamp()", java.time.OffsetDateTime::class.java)!!.toInstant()
                    }) : UserStore {
    internal fun calendarNow(): Instant = calendarClock()
    internal val progress = ProgressSourceJournal(jdbc, transactions, { lock(it) }, UserProgressEvents(this)::evidence)

    /** Shared readers run concurrently; mutations and lifecycle use the exclusive form. */
    fun lock(userId: UUID, shared: Boolean = false) {
        check(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
        val function = if (shared) "pg_advisory_xact_lock_shared" else "pg_advisory_xact_lock"
        jdbc.queryForObject("SELECT $function(?)", Any::class.java, userId.mostSignificantBits xor userId.leastSignificantBits)
    }
    fun deleted(userId: UUID) = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?)", Boolean::class.java, userId) == true
    fun active(userId: UUID) {
        if (deleted(userId)) throw UserFailure("ACCOUNT_DELETED",403)
        // A verified, unexpired Identity access token is sufficient to bootstrap
        // an older account whose activation is no longer retained by JetStream.
        // The caller holds the same lock used by deletion; tombstones win above.
        val created=jdbc.update("INSERT INTO profiles(user_id,locale) VALUES (?,'ru') ON CONFLICT DO NOTHING",userId)
        if(created==1) profileEvent(loadProfile(userId),listOf("created"))
    }
    private fun checkAccess(until: Instant?) {
        if (until != null && calendarNow() >= until) throw UserFailure("INVALID_ACCESS_TOKEN", 401)
    }

    internal fun <T : Any> read(userId: UUID, until: Instant? = null, block: () -> T): T {
        val result = transactions.execute {
            lock(userId, shared = true)
            checkAccess(until)
            val exists = jdbc.query("""SELECT
                EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?) AS deleted,
                EXISTS(SELECT 1 FROM profiles WHERE user_id=?) AS present""", { row, _ ->
                if (row.getBoolean("deleted")) throw UserFailure("ACCOUNT_DELETED",403)
                row.getBoolean("present")
            }, userId, userId).single()
            if (exists) block() else null
        }
        if (result != null) return result
        // Release the shared lock before acquiring exclusive ownership: concurrent
        // first reads must not deadlock while upgrading. Recheck tombstones under it.
        return requireNotNull(transactions.execute { lock(userId); checkAccess(until); active(userId); block() })
    }
    internal fun <T : Any> command(userId: UUID, key: UUID, operation: String, input: Any, type: Class<T>,
                                   legacyOperation: String? = null, until: Instant? = null, block: () -> T): T =
        requireNotNull(transactions.execute {
            lock(userId); checkAccess(until); active(userId)
            ensure(key.version() == 4 && key.variant() == 2)
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(canonical(mapper.valueToTree(input)).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            // V004 changed the command names without changing the route or the fingerprint.
            // Prefer a receipt issued under the current API if both namespaces were used.
            fun lookup(name: String) = jdbc.query(
                "SELECT fingerprint,response::text FROM idempotency_commands WHERE user_id=? AND operation=? AND key=?",
                { rs, _ -> rs.getString(1) to rs.getString(2) }, userId, name, key,
            ).singleOrNull()
            val previous = lookup(operation) ?: legacyOperation?.let(::lookup)
            if (previous != null) {
                if(previous.first != fingerprint) throw UserFailure("IDEMPOTENCY_CONFLICT",409)
                if (type == Profile::class.java) {
                    // Follow V004 for retired activity categories without modifying the stored receipt.
                    val response = mapper.readTree(previous.second) as ObjectNode
                    if (response.path("activityLevel").asString("") in setOf("LOW", "MODERATE", "HIGH")) {
                        response.putNull("activityLevel")
                    }
                    mapper.treeToValue(response, type)
                } else mapper.readValue(previous.second, type)
            } else {
                val result = block()
                jdbc.update("INSERT INTO idempotency_commands(user_id,operation,key,fingerprint,response) VALUES (?,?,?,?,?::jsonb)",
                    userId,operation,key,fingerprint,mapper.writeValueAsString(result))
                result
            }
        })
    /** JSON numbers compare by value, not BigDecimal scale or exponent spelling. */
    private fun canonical(node: tools.jackson.databind.JsonNode): String = when {
        node.isNumber -> node.decimalValue().stripTrailingZeros().toPlainString()
        node.isObject -> node.properties().sortedBy { it.key }.joinToString(",", "{", "}") {
            mapper.writeValueAsString(it.key) + ":" + canonical(it.value)
        }
        node.isArray -> node.joinToString(",", "[", "]") { canonical(it) }
        else -> node.toString()
    }
    override fun profile(userId: UUID) = read(userId) { loadProfile(userId) }
    fun loadProfile(userId: UUID): Profile = jdbc.query("SELECT * FROM profiles WHERE user_id=?", { r, _ ->
        Profile(userId,r.getString("sex")?.let(Sex::valueOf),r.getObject("birth_date",LocalDate::class.java),r.getBigDecimal("height_cm"),
            r.getString("activity_level")?.let(ActivityLevel::valueOf),r.getString("timezone"),r.getString("locale"),
            jdbc.query("SELECT diet_type FROM diet_preferences WHERE user_id=? ORDER BY diet_type",{ row,_ -> DietType.valueOf(row.getString(1)) },userId).toSet(),
            jdbc.query("SELECT allergen FROM allergies WHERE user_id=? ORDER BY allergen",{ row,_ -> Allergen.valueOf(row.getString(1)) },userId).toSet(),
            r.getBoolean("onboarding_completed"),r.getLong("profile_version"))
    },userId).single()
    override fun update(userId: UUID,key: UUID,value: ProfileChange): Profile = command(userId,key,"profile",value,Profile::class.java) {
        val old = loadProfile(userId)
        val changesAssessment = value.heightCm != null || value.activityLevel != null || value.timezone != null ||
            value.dietPreferences != null || value.allergies != null
        if (changesAssessment && jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM goal_attempts WHERE user_id=? AND status='PENDING')",
                Boolean::class.java,userId) == true) throw UserFailure("ATTEMPT_IN_PROGRESS",409)
        if(old.version != value.version) throw UserFailure("VERSION_CONFLICT",409)
        jdbc.update("""UPDATE profiles SET height_cm=COALESCE(?,height_cm),activity_level=COALESCE(?,activity_level),
            timezone=COALESCE(?,timezone),locale=COALESCE(?,locale),profile_version=profile_version+1,
            aggregate_version=aggregate_version+1,updated_at=now() WHERE user_id=?""",
            value.heightCm,value.activityLevel?.name,value.timezone,value.locale,userId)
        value.dietPreferences?.let { values ->
            jdbc.update("DELETE FROM diet_preferences WHERE user_id=?",userId)
            values.forEach { jdbc.update("INSERT INTO diet_preferences VALUES (?,?)",userId,it.name) }
        }
        value.allergies?.let { values ->
            jdbc.update("DELETE FROM allergies WHERE user_id=?",userId)
            values.forEach { jdbc.update("INSERT INTO allergies VALUES (?,?)",userId,it.name) }
        }
        val updated = loadProfile(userId)
        val changed = listOfNotNull(value.heightCm?.let { "heightCm" },value.activityLevel?.let { "activityLevel" },
            value.timezone?.let { "timezone" },value.locale?.let { "locale" },value.dietPreferences?.let { "dietPreferences" },value.allergies?.let { "allergies" })
        profileEvent(updated,changed)
        updated
    }
    fun profileEvent(profile: Profile,changed: List<String>) = event(profile.userId,"user.profile.updated",
        jdbc.queryForObject("SELECT aggregate_version FROM profiles WHERE user_id=?",Long::class.java,profile.userId)!!,
        mapOf("userId" to profile.userId,"changedFields" to changed,"timezone" to profile.timezone,"locale" to profile.locale,
            "onboardingCompleted" to profile.onboardingCompleted, "baseline" to ("created" in changed),
            "goalRevision" to jdbc.queryForObject("SELECT goal_revision FROM profiles WHERE user_id=?", Long::class.java, profile.userId),
            "hasAcceptedGoal" to jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM accepted_goal_versions WHERE user_id=?)", Boolean::class.java, profile.userId,
            )))
    fun event(userId: UUID,type: String,version: Long,payload: Any,wireVersion: Int = 1) {
        val id = newId()
        val occurredAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val node = mapper.valueToTree<JsonNode>(payload)
        if (type in progressFactTypes) {
            progress.append(userId, id) { seq ->
                (node as ObjectNode).put("sourceSeq", seq)
                mapper.writeValueAsString(EventEnvelope(id, type, wireVersion, occurredAt, "user", "user", userId.toString(), node, version))
            }
        }
        insertOutbox(id, userId, type, version, wireVersion, occurredAt, node)
    }

    internal fun insertOutbox(id: UUID, userId: UUID, type: String, version: Long, wireVersion: Int, occurred: Instant, payload: JsonNode) {
        jdbc.update("""INSERT INTO outbox_events(event_id,user_id,event_type,aggregate_version,event_version,occurred_at,payload)
             VALUES (?,?,?,?,?,?,?::jsonb)""", id, userId, type, version, wireVersion,
            occurred.atOffset(ZoneOffset.UTC), mapper.writeValueAsString(payload))
    }

    private val progressFactTypes = setOf("user.profile.updated", "user.goal.changed", "user.goal_override.changed", "user.hydration_goal.changed")
    internal fun bump(userId: UUID): Long = jdbc.queryForObject("UPDATE profiles SET aggregate_version=aggregate_version+1 WHERE user_id=? RETURNING aggregate_version",Long::class.java,userId)!!
    private fun today(userId: UUID): LocalDate {
        val timezone = jdbc.queryForObject("SELECT timezone FROM profiles WHERE user_id=?",String::class.java,userId)!!
        return LocalDate.now(clock.withZone(ZoneId.of(timezone)))
    }
    override fun hydration(userId: UUID) = read(userId) {
        jdbc.query("SELECT * FROM hydration_goal_versions WHERE user_id=? AND effective_from<=? ORDER BY effective_from DESC,revision DESC LIMIT 1",
            { r,_ -> HydrationGoal(r.getObject("id",UUID::class.java),r.getObject("effective_from",LocalDate::class.java),r.getLong("revision"),r.getInt("target_ml")) },userId,today(userId))
            .singleOrNull() ?: throw UserFailure("GOAL_NOT_FOUND",404)
    }
    override fun setHydration(userId: UUID,key: UUID,targetMl: Int): HydrationGoal = command(userId,key,"hydration",targetMl,HydrationGoal::class.java) {
        val revision = jdbc.queryForObject("UPDATE profiles SET hydration_revision=hydration_revision+1 WHERE user_id=? RETURNING hydration_revision",Long::class.java,userId)!!
        val goal=HydrationGoal(newId(),today(userId),revision,targetMl)
        jdbc.update("INSERT INTO hydration_goal_versions(id,user_id,revision,effective_from,target_ml,source) VALUES (?,?,?,?,?,'MANUAL')",
            goal.id,userId,goal.revision,goal.effectiveFrom,targetMl)
        event(userId,"user.hydration_goal.changed",bump(userId),mapOf("userId" to userId,"targetMl" to targetMl,
            "effectiveFrom" to goal.effectiveFrom, "id" to goal.id, "revision" to goal.revision))
        goal
    }
    override fun override(userId: UUID,date: LocalDate) = read(userId) { slots.requireSettled(userId,date); loadOverride(userId,date) ?: throw UserFailure("OVERRIDE_NOT_FOUND",404) }
    internal fun loadOverride(userId: UUID,date: LocalDate) = jdbc.query("SELECT * FROM daily_goal_overrides WHERE user_id=? AND local_date=?",{ r,_ ->
        DailyOverride(r.getObject("id",UUID::class.java),date,OverrideCommand(OverrideType.valueOf(r.getString("type")),r.getBigDecimal("calorie_target"),
            r.getBigDecimal("protein_g"),r.getBigDecimal("fat_g"),r.getBigDecimal("carbs_g"),r.getBigDecimal("fiber_g"),r.getBoolean("unlimited_calories")),r.getLong("revision")) },userId,date).singleOrNull()
    private val slots = CheatMonthSlots(this)

    override fun setOverride(userId: UUID, key: UUID, date: LocalDate, value: OverrideCommand): DailyOverride {
        ensure(value.type == OverrideType.CHEAT_DAY)
        value.validate()
        val operation = "cheat-day:$date"
        return slots.confirm(userId, key, operation) {
            command(userId, key, operation, value, DailyOverride::class.java, "override:$date") {
                slots.reserve(userId, key, operation, date, date)
            }
        }
    }

    override fun deleteOverride(userId: UUID, key: UUID, date: LocalDate) {
        val operation = "delete-cheat-day:$date"
        slots.confirm(userId, key, operation) {
            command(userId, key, operation, date, String::class.java, "delete-override:$date") {
                slots.reserve(userId, key, operation, date, null)
                "deleted"
            }
        }
    }

    override fun moveOverride(userId: UUID, key: UUID, date: LocalDate, target: LocalDate, expected: Long): DailyOverride {
        val operation = "move-cheat-day:$date"
        return slots.confirm(userId, key, operation) {
            command(userId, key, operation, listOf(target, expected), DailyOverride::class.java) {
                slots.reserve(userId, key, operation, date, target, expected)
            }
        }
    }

    fun newId(): UUID {
        val random=SecureRandom()
        val high=(clock.millis() shl 16) or 0x7000L or (random.nextLong() and 0xfff)
        return UUID(high,(random.nextLong() and 0x3fffffffffffffffL) or Long.MIN_VALUE)
    }
}
