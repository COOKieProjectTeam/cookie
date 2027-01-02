package com.cookie.notification.persistence

import com.cookie.notification.application.ports.NotificationRepository
import com.cookie.notification.application.ports.ReminderDeadlineIndex
import com.cookie.notification.domain.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.security.MessageDigest
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

@Repository
class JdbcNotificationRepository(
    private val jdbc: JdbcTemplate,
    private val transactions: TransactionTemplate,
    private val deadlineIndex: ReminderDeadlineIndex? = null,
) : NotificationRepository {
    override fun settings(userId: UUID): NotificationSettings = transaction(userId) {
        ensureSettings(userId)
        readSettings(userId)!!
    }

    override fun updateSettings(userId: UUID, command: SettingsCommand): NotificationSettings = transaction(userId) {
        ensureSettings(userId)
        val old = readSettings(userId)!!
        // The account lock covers command lookup, version check, merge and schedule writes.
        // Look up a committed intent first, even if a later edit has advanced the version.
        val patch = command.patch
        val hash = patch.fingerprint()
        val replay = jdbc.query("""SELECT expected_version = ? AND patch_hash = ? FROM settings_commands
            WHERE user_id = ? AND command_id = ?""",
            { rs, _ -> rs.getBoolean(1) }, command.expectedVersion, hash, userId, command.key).singleOrNull()
        if (replay == true) return@transaction old
        if (replay == false || old.version != command.expectedVersion) throw SettingsConflict(old)

        val now = now()
        val updated = old.apply(patch, now)
        jdbc.update("""INSERT INTO settings_commands(user_id, command_id, expected_version, patch_hash)
            VALUES (?, ?, ?, ?)""", userId, command.key, command.expectedVersion, hash)
        jdbc.update("""UPDATE settings SET version=version+1,water_enabled=?,food_enabled=?,food_inactive_minutes=?,weigh_enabled=?,weigh_time=?,
            goal_warning_enabled=?,meal_planner_enabled=?,quiet_start=?,quiet_end=?,timezone=?,locale=?,locale_overridden=(locale_overridden OR ?),scheduling_started_at=?,
            food_started_at=CASE WHEN ? THEN ? ELSE food_started_at END,
            water_started_at=CASE WHEN ? THEN ? ELSE water_started_at END,updated_at=? WHERE user_id=?""",
            updated.waterEnabled,updated.foodEnabled,updated.foodInactiveMinutes,updated.weighEnabled,java.sql.Time.valueOf(updated.weighTime),
            updated.goalWarningEnabled,updated.mealPlannerEnabled,java.sql.Time.valueOf(updated.quietStart),java.sql.Time.valueOf(updated.quietEnd),updated.timezone,updated.locale,patch.locale!=null,
            updated.schedulingStartedAt?.let(Timestamp::from),
            (!old.foodEnabled && updated.foodEnabled) || (old.timezone == null && updated.timezone != null), Timestamp.from(now),
            (!old.waterEnabled && updated.waterEnabled) || (old.timezone == null && updated.timezone != null), Timestamp.from(now),Timestamp.from(now),userId)
        if (old.timezone != updated.timezone && updated.timezone != null) {
            reconcileDailyExpiry(userId, ZoneId.of(updated.timezone), now)
        }
        if (old.timezone != updated.timezone || old.quietStart != updated.quietStart || old.quietEnd != updated.quietEnd) {
            // A quiet-hours retry may now fall after expiry. Recheck under the delivery lock
            // with the new settings, leaving provider backoff and in-flight leases untouched.
            jdbc.update("""UPDATE delivery_jobs SET next_attempt_at=clock_timestamp()
                WHERE user_id=? AND channel='PUSH' AND status='PENDING' AND last_code='QUIET_HOURS'
                AND next_attempt_at>clock_timestamp() AND expires_at>clock_timestamp()""", userId)
        }
        dirty(userId,now)
        updated
    }

    // Stable field order and explicit absence. Preserve this encoding for existing commands
    // when adding fields. No raw request, historical preferences or response are stored.
    private fun SettingsPatch.fingerprint(): ByteArray {
        val fields = listOf(waterEnabled, foodEnabled, foodInactiveMinutes, weighEnabled, weighTime,
            goalWarningEnabled, mealPlannerEnabled, quietStart, quietEnd, timezone, locale)
        val canonical = fields.joinToString("") { value ->
            value?.toString()?.let { "${it.length}:$it" } ?: "-"
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
    }

    private fun reconcileDailyExpiry(userId: UUID, zone: ZoneId, now: Instant) {
        val today = now.atZone(zone).toLocalDate()
        val occurrences = jdbc.query("""SELECT DISTINCT o.id,o.cycle_key FROM reminder_occurrences o
            JOIN delivery_jobs j ON j.occurrence_id=o.id WHERE o.user_id=?
            AND o.kind IN ('WEIGH','CALORIES_EXCEEDED','CALORIES_UNDER_TARGET')
            AND (j.status IN ('PENDING','CLAIMED') OR
                (j.status='EXPIRED' AND j.last_code='EXPIRED' AND o.last_submitted_at IS NULL))""",
            { row, _ -> row.getObject("id", UUID::class.java) to LocalDate.parse(row.getString("cycle_key")) }, userId)
        occurrences.forEach { (id, date) ->
            reconcileExpiry(id,date.plusDays(1).atStartOfDay(zone).toInstant(),date==today)
        }
    }

    /** Called under the same user lock and transaction as the accepted intent revision. */
    fun reconcilePlannerExpiry(userId: UUID, kind: String, cycle: String, expiry: Instant) {
        val id=jdbc.queryForList("""SELECT id FROM reminder_occurrences
            WHERE user_id=? AND kind=? AND cycle_key=?""",UUID::class.java,userId,kind,cycle).singleOrNull() ?: return
        reconcileExpiry(id,expiry,expiry>now())
    }

    // Keep active leases/backoff. Only naturally expired occurrences with no prior submission can reopen.
    private fun reconcileExpiry(id:UUID,expiry:Instant,reopen:Boolean) {
        jdbc.update("""UPDATE delivery_jobs SET expires_at=?,
                next_attempt_at=CASE WHEN status='EXPIRED' AND (
                    SELECT a.safe_code FROM delivery_attempts a WHERE a.delivery_id=delivery_jobs.id
                    ORDER BY a.started_at DESC LIMIT 1
                )='QUIET_HOURS' THEN clock_timestamp() ELSE next_attempt_at END,
                status=CASE WHEN status='EXPIRED' THEN 'PENDING' ELSE status END,
                finished_at=CASE WHEN status='EXPIRED' THEN NULL ELSE finished_at END,
                last_code=CASE WHEN status='EXPIRED' THEN NULL ELSE last_code END
                WHERE occurrence_id=? AND (status IN ('PENDING','CLAIMED') OR
                    (status='EXPIRED' AND last_code='EXPIRED' AND ? AND EXISTS (
                        SELECT 1 FROM reminder_occurrences o WHERE o.id=occurrence_id AND o.last_submitted_at IS NULL)))""",
            Timestamp.from(expiry), id, reopen)
    }

    override fun registerDevice(userId: UUID, command: RegisterDevice): DeviceRegistration = transaction(userId) {
        ensureSettings(userId)
        // FCM registration tokens are opaque and case-sensitive on both platforms.
        val token = command.token
        // Serialize token movement across accounts; a token belongs to one active installation.
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", Any::class.java, "notification:token:FCM:$token")
        // Compare the complete token as well: a digest collision must never transfer another token.
        // The unique digest index rejects a colliding registration atomically instead.
        jdbc.update("""UPDATE push_devices SET enabled=false,updated_at=clock_timestamp()
            WHERE push_token_hash=sha256(convert_to(?,'UTF8')) AND push_token=?
            AND NOT(user_id=? AND device_id=?)""", token,token,userId,command.deviceId)
        val existing = jdbc.query("SELECT * FROM push_devices WHERE user_id=? AND device_id=?", ::mapDevice,userId,command.deviceId).singleOrNull()
        val id = existing?.id ?: UUID.randomUUID()
        jdbc.update("""INSERT INTO push_devices(id,user_id,platform,device_id,push_token,enabled,created_at,updated_at)
            VALUES (?,?,?,?,?,true,clock_timestamp(),clock_timestamp()) ON CONFLICT(user_id,device_id) DO UPDATE
            SET platform=EXCLUDED.platform,push_token=EXCLUDED.push_token,enabled=true,updated_at=clock_timestamp()""",
            id,userId,command.platform.name,command.deviceId,token)
        dirty(userId,now())
        DeviceRegistration(PushDevice(id,userId,command.platform,command.deviceId,token),existing == null)
    }

    override fun unregisterDevice(userId: UUID, deviceId: String): Unit = transaction(userId) {
        if (jdbc.update("DELETE FROM push_devices WHERE user_id=? AND device_id=?",userId,deviceId) == 0) throw NotificationDeviceNotFound()
    }

    override fun unregisterDeviceByRegistrationId(userId: UUID, registrationId: UUID): Unit = transaction(userId) {
        if (jdbc.update("DELETE FROM push_devices WHERE user_id=? AND id=?", userId, registrationId) == 0) {
            throw NotificationDeviceNotFound()
        }
    }

    fun lockUser(userId: UUID) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", Any::class.java,"notification:user:$userId")
    }
    fun isDeleted(userId: UUID): Boolean = jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?)",Boolean::class.java,userId) == true
    fun now(): Instant = jdbc.queryForObject("SELECT clock_timestamp()",Timestamp::class.java)!!.toInstant()
    fun ensureSettings(userId: UUID) { jdbc.update("INSERT INTO settings(user_id) VALUES (?) ON CONFLICT DO NOTHING",userId) }
    fun dirty(userId: UUID, at: Instant) {
        check(TransactionSynchronizationManager.isSynchronizationActive()) { "Schedule change requires a transaction" }
        val committedHint=jdbc.query("INSERT INTO reminder_deadlines(user_id,due_at) VALUES (?,?) ON CONFLICT(user_id) DO UPDATE SET due_at=LEAST(reminder_deadlines.due_at,EXCLUDED.due_at),generation=reminder_deadlines.generation+1 RETURNING due_at,generation",
            {rs,_->rs.getTimestamp(1).toInstant() to rs.getLong(2)},userId,Timestamp.from(at)).single()
        TransactionSynchronizationManager.registerSynchronization(object:TransactionSynchronization {
            override fun afterCommit() {
                // PostgreSQL has committed. A best-effort index failure must never turn success into HTTP 500.
                runCatching { deadlineIndex?.put(userId,committedHint.first,committedHint.second) }
            }
        })
    }
    fun readSettings(userId: UUID): NotificationSettings? = jdbc.query("SELECT * FROM settings WHERE user_id=?",::mapSettings,userId).singleOrNull()
    fun devices(userId: UUID): List<PushDevice> = jdbc.query("SELECT * FROM push_devices WHERE user_id=? AND enabled",::mapDevice,userId)

    private fun <T : Any> transaction(userId: UUID, block: () -> T): T = transactions.execute {
        lockUser(userId)
        if (isDeleted(userId)) throw NotificationAccountDeleted()
        block()
    }

    private fun mapDevice(rs: ResultSet, row: Int) = PushDevice(rs.getObject("id",UUID::class.java),rs.getObject("user_id",UUID::class.java),DevicePlatform.valueOf(rs.getString("platform")),rs.getString("device_id"),rs.getString("push_token"),rs.getBoolean("enabled"))
    private fun mapSettings(rs: ResultSet,row: Int) = NotificationSettings(
        rs.getObject("user_id",UUID::class.java),rs.getBoolean("water_enabled"),rs.getBoolean("food_enabled"),rs.getInt("food_inactive_minutes"),
        rs.getBoolean("weigh_enabled"),rs.getObject("weigh_time",LocalTime::class.java),rs.getBoolean("goal_warning_enabled"),
        rs.getObject("quiet_start",LocalTime::class.java),rs.getObject("quiet_end",LocalTime::class.java),rs.getString("timezone"),rs.getString("locale"),rs.getTimestamp("scheduling_started_at")?.toInstant(),rs.getBoolean("meal_planner_enabled"),
        rs.getLong("version"))
}
