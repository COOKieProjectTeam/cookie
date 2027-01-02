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
import java.time.YearMonth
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
    internal fun checkAccess(until: Instant?) {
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
                                   until: Instant? = null, block: () -> T): T =
        requireNotNull(transactions.execute {
            lock(userId); checkAccess(until); active(userId)
            ensure(key.version() == 4 && key.variant() == 2)
            val fingerprintInput = mapper.valueToTree<JsonNode>(input)
            // Preserve the exact pre-cutover fingerprint when replaying earlier PATCHes.
            if (input is ProfileChange && fingerprintInput is ObjectNode) {
                if (input.sex == null) fingerprintInput.remove("sex")
                if (input.birthDate == null) fingerprintInput.remove("birthDate")
            }
            val fingerprint = MessageDigest.getInstance("SHA-256").digest(canonical(fingerprintInput).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            val previous = jdbc.query(
                "SELECT fingerprint,response::text FROM idempotency_commands WHERE user_id=? AND operation=? AND key=?",
                { rs, _ -> rs.getString(1) to rs.getString(2) }, userId, operation, key,
            ).singleOrNull()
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
        if(old.version != value.version) throw UserFailure("VERSION_CONFLICT",409)
        val today = LocalDate.now(clock.withZone(ZoneId.of(value.timezone ?: old.timezone)))
        (value.birthDate ?: old.birthDate)?.let {
            ensure(it.year in 1..9999 && it <= today)
            if (it.plusYears(14) > today) throw UserFailure("MINIMUM_AGE", 403)
        }
        // Old special profiles remain readable. Changing unrelated preferences must
        // neither silently clear them nor opt a new account into such a regime.
        value.dietPreferences?.let { requested ->
            val special = setOf(DietType.HIGH_PROTEIN, DietType.LOW_CARB, DietType.KETO)
            if ((requested - old.dietPreferences).any { it in special }) throw UserFailure("BALANCED_ONLY", 400)
        }
        jdbc.update("""UPDATE profiles SET sex=COALESCE(?,sex),birth_date=COALESCE(?,birth_date),height_cm=COALESCE(?,height_cm),activity_level=COALESCE(?,activity_level),
            timezone=COALESCE(?,timezone),locale=COALESCE(?,locale),profile_version=profile_version+1,
            aggregate_version=aggregate_version+1,updated_at=now() WHERE user_id=?""",
            value.sex?.name,value.birthDate,value.heightCm,value.activityLevel?.name,value.timezone,value.locale,userId)
        value.dietPreferences?.let { values ->
            jdbc.update("DELETE FROM diet_preferences WHERE user_id=?",userId)
            values.forEach { jdbc.update("INSERT INTO diet_preferences VALUES (?,?)",userId,it.name) }
        }
        value.allergies?.let { values ->
            jdbc.update("DELETE FROM allergies WHERE user_id=?",userId)
            values.forEach { jdbc.update("INSERT INTO allergies VALUES (?,?)",userId,it.name) }
        }
        val updated = loadProfile(userId)
        val changed = listOfNotNull(value.sex?.let { "sex" }, value.birthDate?.let { "birthDate" },
            value.heightCm?.let { "heightCm" },value.activityLevel?.let { "activityLevel" },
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
                "SELECT onboarding_completed AND goal_revision > 0 FROM profiles WHERE user_id=?", Boolean::class.java, profile.userId,
            )))
    fun event(userId: UUID,type: String,version: Long,payload: Any,wireVersion: Int = 1) {
        val id = newId()
        val occurredAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val node = mapper.valueToTree<JsonNode>(payload)
        if (type in progressFactTypes) {
            progress.append(userId, id) { seq ->
                (node as ObjectNode).put("sourceSeq", seq)
                mapper.writeValueAsString(envelope(id, userId, type, version, wireVersion, occurredAt, node))
            }
        }
        insertOutbox(id, userId, type, version, wireVersion, occurredAt, node)
    }

    internal fun envelope(id: UUID, userId: UUID, type: String, version: Long, wireVersion: Int, occurred: Instant, payload: JsonNode) =
        EventEnvelope(id, type, wireVersion, occurred, "user", "user", userId.toString(), payload, version)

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
    internal fun requireArchiveCurrent(user: UUID) {
        if (jdbc.queryForObject("""SELECT health_goal_seq>0 OR EXISTS
                (SELECT FROM pending_health_changes WHERE user_id=?) FROM profiles WHERE user_id=?""",
                Boolean::class.java, user, user) == true) throw UserFailure("GOAL_MOVED_TO_HEALTH", 409)
    }

    override fun hydration(userId: UUID) = read(userId) {
        requireArchiveCurrent(userId)
        jdbc.query("SELECT * FROM hydration_goal_versions WHERE user_id=? AND effective_from<=? ORDER BY effective_from DESC,revision DESC LIMIT 1",
            { r,_ -> HydrationGoal(r.getObject("id",UUID::class.java),r.getObject("effective_from",LocalDate::class.java),r.getLong("revision"),r.getInt("target_ml")) },userId,today(userId))
            .singleOrNull() ?: throw UserFailure("GOAL_NOT_FOUND",404)
    }
    override fun setHydration(userId: UUID,key: UUID,targetMl: Int): HydrationGoal = command(userId,key,"hydration",targetMl,HydrationGoal::class.java) {
        throw UserFailure("GOAL_MOVED_TO_HEALTH", 409)
    }

    private val slots = CheatMonthSlots(this)

    override fun cheatDays(userId: UUID, month: YearMonth, until: Instant) = requireNotNull(transactions.execute {
        lock(userId)
        checkAccess(until)
        active(userId)
        slots.list(userId, month)
    })

    override fun createCheatDay(userId: UUID, key: UUID, date: LocalDate, until: Instant) =
        changeCheatDay(userId, key, "create-cheat-day", until, target = date)

    override fun moveCheatDay(userId: UUID, key: UUID, id: UUID, target: LocalDate, expected: Long, until: Instant) =
        changeCheatDay(userId, key, "move-cheat-day", until, id, target, expected)

    override fun deleteCheatDay(userId: UUID, key: UUID, id: UUID, expected: Long, until: Instant) {
        changeCheatDay(userId, key, "delete-cheat-day", until, id, null, expected)
    }

    private fun changeCheatDay(
        user: UUID, key: UUID, operation: String, until: Instant,
        id: UUID? = null, target: LocalDate?, expected: Long? = null,
    ) = slots.confirm(user, key, operation, until) {
        // Check the receipt before resolving the ID. A retry can follow a later move or deletion.
        command(user, key, operation, listOf(id, target, expected), CheatDayRecord::class.java, until) {
            slots.reserve(user, key, operation, id, target, expected)
        }
    }

    fun newId(): UUID {
        val random=SecureRandom()
        val high=(clock.millis() shl 16) or 0x7000L or (random.nextLong() and 0xfff)
        return UUID(high,(random.nextLong() and 0x3fffffffffffffffL) or Long.MIN_VALUE)
    }
}
