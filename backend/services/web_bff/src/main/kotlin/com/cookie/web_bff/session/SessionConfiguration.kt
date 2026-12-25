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
)

@Configuration(proxyBeanMethods = false)
class SessionConfiguration(env: Environment) {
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
        val master = Base64.getDecoder().decode(env.getRequiredProperty("web-bff.key"))
        secrets = SessionSecrets(master, realm, origin)
        binding = StoreBinding(realm, origin, master)
    }

    @Bean
    fun storeBinding() = binding

    @Bean
    fun browserSettings() = BrowserSettings(
        realm == "admin", origin, if (realm == "admin") "__Host-admin" else "__Host-web", secrets.csrfKey,
    )

    @Bean
    fun sessionService(dataSource: DataSource): SessionService {
        val db = JdbcTemplate(dataSource)
        binding.requireReady(db)
        val store = SessionStore(db, JdbcTransactionManager(dataSource), secrets)
        return SessionService(store, DemoIdentity(password, secrets), enabled = password.isNotEmpty())
    }
}
