package com.cookie.web_bff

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
}
