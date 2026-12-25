package com.cookie.web_bff

import com.cookie.web_bff.session.StoreBinding
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment

class WebBffApplicationTest {
    @Test
    fun cannotMountRuntimeProbesUnderTheBrowserPrefix() {
        WebBffApplication(MockEnvironment())
        assertThrows<IllegalArgumentException> {
            WebBffApplication(MockEnvironment().withProperty("api.base-path", "/api"))
        }
    }

    @Test
    fun invalidModesCannotAccidentallyStartAnApiWithMigrationCredentials() {
        assertThrows<IllegalArgumentException> { main(arrayOf("--web-bff.mode=unknown")) }
        assertThrows<IllegalArgumentException> { main(arrayOf("--web-bff.mode=migrate", "--server.port=8091")) }
    }

    @Test
    fun migrationRejectsInvalidOrSwappedProvisioningDataBeforeRunningSql() {
        val bootstrap = StoreBinding("admin", "https://admin.localhost", ByteArray(32)).bootstrap
        StoreBinding.provisioned("admin", bootstrap)
        assertThrows<IllegalArgumentException> { StoreBinding.provisioned("site", bootstrap) }
        assertThrows<IllegalArgumentException> { StoreBinding.provisioned("admin", "admin:") }
        assertThrows<IllegalArgumentException> { StoreBinding.provisioned("admin", "admin:" + "'".repeat(43)) }
    }
}
