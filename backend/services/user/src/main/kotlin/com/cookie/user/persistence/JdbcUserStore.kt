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
                    val mapper: ObjectMapper, val clock: Clock) : UserStore {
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
    internal fun <T : Any> read(userId: UUID, block: () -> T): T {
        val result = transactions.execute {
            lock(userId, shared = true)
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
        return requireNotNull(transactions.execute { lock(userId); active(userId); block() })
    }
    internal fun <T : Any> command(userId: UUID, key: UUID, operation: String, input: Any, type: Class<T>,
                                   legacyOperation: String? = null, block: () -> T): T =
        requireNotNull(transactions.execute {
            lock(userId); active(userId)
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
    override fun override(userId: UUID,date: LocalDate) = read(userId) { loadOverride(userId,date) ?: throw UserFailure("OVERRIDE_NOT_FOUND",404) }
    private fun loadOverride(userId: UUID,date: LocalDate) = jdbc.query("SELECT * FROM daily_goal_overrides WHERE user_id=? AND local_date=?",{ r,_ ->
        DailyOverride(r.getObject("id",UUID::class.java),date,OverrideCommand(OverrideType.valueOf(r.getString("type")),r.getBigDecimal("calorie_target"),
            r.getBigDecimal("protein_g"),r.getBigDecimal("fat_g"),r.getBigDecimal("carbs_g"),r.getBigDecimal("fiber_g"),r.getBoolean("unlimited_calories"))) },userId,date).singleOrNull()
    override fun setOverride(userId: UUID,key: UUID,date: LocalDate,value: OverrideCommand): DailyOverride =
        command(userId,key,"cheat-day:$date",value,DailyOverride::class.java, "override:$date") {
            if (value.type != OverrideType.CHEAT_DAY) invalid()
            if(value.type==OverrideType.CHEAT_DAY && jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM daily_goal_overrides WHERE user_id=? AND cheat_month=? AND local_date<>?)",
                    Boolean::class.java,userId,date.withDayOfMonth(1),date)==true) throw UserFailure("CHEAT_DAY_LIMIT_REACHED",409)
            val id=loadOverride(userId,date)?.id ?: newId()
            jdbc.update("""INSERT INTO daily_goal_overrides(id,user_id,local_date,calorie_target,protein_g,fat_g,carbs_g,fiber_g,unlimited_calories,type)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT(user_id,local_date) DO UPDATE SET calorie_target=EXCLUDED.calorie_target,
                protein_g=EXCLUDED.protein_g,fat_g=EXCLUDED.fat_g,carbs_g=EXCLUDED.carbs_g,fiber_g=EXCLUDED.fiber_g,
                unlimited_calories=EXCLUDED.unlimited_calories,type=EXCLUDED.type,updated_at=now()""",id,userId,date,value.calories,value.proteinG,value.fatG,value.carbsG,value.fiberG,value.unlimitedCalories,value.type.name)
            val result=DailyOverride(id,date,value)
            event(userId,"user.goal_override.changed",bump(userId),mapOf("userId" to userId,"localDate" to date,"override" to "CHEAT_DAY"),2)
            result
        }
    override fun deleteOverride(userId: UUID,key: UUID,date: LocalDate) {
        command(userId,key,"delete-cheat-day:$date",date,String::class.java, "delete-override:$date") {
            val count=jdbc.update("DELETE FROM daily_goal_overrides WHERE user_id=? AND local_date=?",userId,date)
            if(count==0) throw UserFailure("OVERRIDE_NOT_FOUND",404)
            event(userId,"user.goal_override.changed",bump(userId),mapOf("userId" to userId,"localDate" to date,"override" to null),2)
            "deleted"
        }
    }
    fun newId(): UUID {
        val random=SecureRandom()
        val high=(clock.millis() shl 16) or 0x7000L or (random.nextLong() and 0xfff)
        return UUID(high,(random.nextLong() and 0x3fffffffffffffffL) or Long.MIN_VALUE)
    }
}
