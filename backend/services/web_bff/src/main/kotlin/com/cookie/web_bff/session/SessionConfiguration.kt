package com.cookie.web_bff.session

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import java.net.URI
import java.util.Base64
import javax.crypto.SecretKey
import javax.sql.DataSource

class BrowserSettings(
    val admin: Boolean,
    val origin: String,
    val cookieName: String,
    val csrfKey: SecretKey,
    val live: Boolean = false,
)

@Configuration(proxyBeanMethods = false)
class SessionConfiguration(private val env: Environment) {
    private val live = env.getProperty("web-bff.identity-origin", "").isNotBlank()
    private val realm = env.getRequiredProperty("web-bff.realm")
    private val origin = env.getRequiredProperty("web-bff.origin")
    private val password = env.getProperty("web-bff.demo-password", "")
    private val secrets: SessionSecrets
    private val binding: StoreBinding

    init {
        require(realm == "site" || realm == "admin") { "Expected site or admin realm" }
        val uri = URI(origin)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
            uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null &&
            uri.port != 0 && uri.port <= 65535) { "Expected an exact HTTPS origin" }
        require(password.isEmpty() || (realm == "site" && uri.host == "site.localhost" && password.isNotBlank())) {
            "The synthetic login is restricted to the local site"
        }
        require(!live || password.isEmpty()) { "Real and demo providers cannot share a deployment" }
        require(realm == "admin" || env.getProperty("web-bff.workload-key", "").isBlank())
        val master = Base64.getDecoder().decode(env.getRequiredProperty("web-bff.key"))
        secrets = SessionSecrets(master, realm, origin)
        binding = StoreBinding(realm, origin, master)
    }

    @Bean
    fun storeBinding() = binding

    @Bean
    fun browserSettings() = BrowserSettings(
        realm == "admin", origin, if (realm == "admin") "__Host-admin" else "__Host-web", secrets.csrfKey, live,
    )

    @Bean
    fun sessionService(
        dataSource: DataSource, mapper: tools.jackson.databind.ObjectMapper,
        owners: org.springframework.beans.factory.ObjectProvider<OwnerSessions>,
    ): SessionService {
        val db = JdbcTemplate(dataSource)
        binding.requireReady(db)
        val store = SessionStore(db, JdbcTransactionManager(dataSource), secrets)
        val provider = when {
            !live -> DemoIdentity(password, secrets)
            realm == "site" -> SiteIdentity(env, mapper)
            else -> requireNotNull(owners.ifAvailable) { "Owner Identity client is required for a live admin instance" }
        }
        return SessionService(store, provider, enabled = live || password.isNotEmpty())
    }
}
