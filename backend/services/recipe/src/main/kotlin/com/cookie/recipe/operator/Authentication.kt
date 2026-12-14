package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.persistence.RecipeDatabase
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.Normalizer
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Semaphore

@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
@ConditionalOnProperty(name = ["cookie.recipe.mode"], havingValue = "operator")
annotation class OperatorOnly

private val encoder = Argon2PasswordEncoder(16, 32, 1, 19456, 2)
private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFC)
private fun pin(certificate: X509Certificate): String {
    certificate.checkValidity()
    return sha(certificate.publicKey.encoded)
}

fun provision(args: Array<String>) {
    fun option(k: String) = args.single { it.startsWith("--$k=") }.substringAfter('=')
    val login = option("login").also { require(it.matches(Regex("[a-z][a-z0-9_-]{1,63}"))) }
    val revoke = "--revoke" in args
    val fingerprint = if (revoke) null else Files.newInputStream(Path.of(option("certificate"))).use {
        pin(CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate)
    }
    val hash = if (revoke) null else {
        val password = normalized(if ("--password-stdin" in args) requireNotNull(readlnOrNull())
            else String(requireNotNull(System.console()).readPassword("Operator password: ")))
        require(password.codePointCount(0, password.length) in 15..128)
        encoder.encode(password)
    }
    val source = DriverManagerDataSource(System.getenv("COOKIE_RECIPE_DATABASE_URL"), "recipe_provisioner",
        System.getenv("COOKIE_RECIPE_DATABASE_PASSWORD"))
    val jdbc = JdbcTemplate(source)
    TransactionTemplate(DataSourceTransactionManager(source)).apply {
        isolationLevel = org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED
    }.executeWithoutResult {
        changeOperator(jdbc,login,revoke,fingerprint,hash)
        jdbc.update("UPDATE operator_principals SET confirm_planning=?,revoke_versions=? WHERE login=?",
            !revoke && "--confirm-planning" in args, !revoke && "--revoke-versions" in args, login)
    }
}

internal fun changeOperator(jdbc: JdbcTemplate, login: String, revoke: Boolean, fingerprint: String?, hash: String?) {
    check(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
    jdbc.execute("SELECT pg_advisory_xact_lock(91,2)")
    jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?,1))", { _ -> }, login)
    val id = jdbc.queryForList("SELECT id FROM operator_principals WHERE login=?", UUID::class.java, login).singleOrNull()
    if (id == null) {
        require(!revoke && jdbc.queryForObject("SELECT count(*) FROM operator_principals", Int::class.java)!! < 2)
        jdbc.update("INSERT INTO operator_principals(id,login,certificate_spki_sha256,password_hash,enabled) VALUES(?,?,?,?,true)",
            UUID.randomUUID(), login, fingerprint, hash)
    } else jdbc.update("""UPDATE operator_principals SET enabled=?,credential_epoch=credential_epoch+1,
        certificate_spki_sha256=coalesce(?,certificate_spki_sha256),password_hash=coalesce(?,password_hash),
        updated_at=now() WHERE id=?""", !revoke, fingerprint, hash, id)
    jdbc.update("""INSERT INTO editorial_audit(id,actor_type,action,entity_type,entity_id,request_id,change_digest)
        SELECT ?,'PROVISIONER',?,'principal',id,?,? FROM operator_principals WHERE login=?""", UUID.randomUUID(),
        if (revoke) "REVOKE" else "PROVISION", UUID.randomUUID(), sha(login.toByteArray()), login)
}

data class Principal(val id: UUID, val login: String, val epoch: Long, val fingerprint: String)

@Component
@OperatorOnly
class Authentication(private val db: RecipeDatabase, environment: Environment) {
    init {
        require(environment.getProperty("server.ssl.enabled") == "true")
        require(environment.getProperty("server.ssl.client-auth").equals("need", true))
    }
    private val permits = Semaphore(4)
    private fun deny(): Nothing = throw RecipeFailure("INVALID_OPERATOR", 401)

    fun authenticate(request: HttpServletRequest): Principal {
        if (!request.isSecure) deny()
        val certs = request.getAttribute("jakarta.servlet.request.X509Certificate") as? Array<*> ?: deny()
        val fingerprint = runCatching { pin(certs.first() as X509Certificate) }.getOrElse { deny() }
        val header = request.getHeaders("Authorization").toList().singleOrNull() ?: deny()
        if (!header.startsWith("Basic ") || header.length > 1024) deny()
        val pair = runCatching { String(Base64.getDecoder().decode(header.drop(6)), Charsets.UTF_8) }.getOrElse { deny() }
        val login = pair.substringBefore(':')
        val row = db.jdbc.queryForList("""SELECT p.id,p.password_hash,p.credential_epoch,
            CASE WHEN a.blocked_until > now()
                THEN ceil(extract(epoch FROM a.blocked_until - now()))::bigint END retry_after
            FROM operator_principals p LEFT JOIN operator_auth_attempts a ON p.id=a.operator_id
            WHERE login=? AND certificate_spki_sha256=? AND enabled""", login, fingerprint).singleOrNull() ?: deny()
        val id = row["id"] as UUID
        (row["retry_after"] as? Number)?.let {
            throw RecipeFailure("TOO_MANY_ATTEMPTS", 429, retryAfterSeconds = it.toLong())
        }
        if (!permits.tryAcquire()) throw RecipeFailure("TOO_MANY_ATTEMPTS", 429)
        val valid = try { encoder.matches(normalized(pair.substringAfter(':', "")), row["password_hash"] as String) }
            finally { permits.release() }
        if (!valid) {
            db.transact { db.jdbc.update("""INSERT INTO operator_auth_attempts AS a(operator_id,failures) VALUES(?,1)
                ON CONFLICT(operator_id) DO UPDATE SET
                failures=CASE WHEN a.window_start<now()-interval '5 min' THEN 1 ELSE a.failures+1 END,
                window_start=CASE WHEN a.window_start<now()-interval '5 min' THEN now() ELSE a.window_start END,
                blocked_until=CASE WHEN a.failures>=4 AND a.window_start>=now()-interval '5 min' THEN now()+interval '5 min' END""", id) }
            deny()
        }
        db.transact { db.jdbc.update("DELETE FROM operator_auth_attempts WHERE operator_id=?", id) }
        return Principal(id, login, row["credential_epoch"] as Long, fingerprint)
    }

    fun recheck(principal: Principal) {
        db.jdbc.query("SELECT pg_advisory_xact_lock_shared(hashtextextended(?,1))", { _ -> }, principal.login)
        if (db.jdbc.queryForObject("""SELECT EXISTS(SELECT FROM operator_principals WHERE id=? AND
            enabled AND credential_epoch=? AND certificate_spki_sha256=?)""", Boolean::class.java,
                principal.id, principal.epoch, principal.fingerprint) != true) deny()
    }
}
