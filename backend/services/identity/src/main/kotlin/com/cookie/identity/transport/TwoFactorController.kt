package com.cookie.identity.transport

import com.cookie.identity.application.FactorAuthentication
import com.cookie.identity.application.SecondFactorHandler
import com.cookie.identity.generated.api.TwoFactorApi
import com.cookie.identity.generated.model.TwoFactorProof
import com.cookie.identity.generated.model.TwoFactorRecoveryCodes
import com.cookie.identity.generated.model.TwoFactorSetup
import com.cookie.identity.generated.model.TwoFactorSetupRequest
import com.cookie.identity.security.AccountSecurity
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.time.ZoneOffset

@Controller
class TwoFactorController(
    private val handler: SecondFactorHandler,
    private val security: AccountSecurity,
    private val request: HttpServletRequest,
    private val clientIpResolver: ClientIpResolver,
) : TwoFactorApi {
    override fun beginTwoFactorSetup(twoFactorSetupRequest: TwoFactorSetupRequest): ResponseEntity<TwoFactorSetup> {
        val setup = handler.setup(auth(twoFactorSetupRequest.currentPassword))
        return secretResponse(TwoFactorSetup(setup.secret, setup.provisioningUri, setup.expiresAt.atOffset(ZoneOffset.UTC)))
    }

    override fun confirmTwoFactorSetup(twoFactorProof: TwoFactorProof): ResponseEntity<TwoFactorRecoveryCodes> =
        secretResponse(TwoFactorRecoveryCodes(handler.confirm(auth(twoFactorProof.currentPassword), twoFactorProof.secondFactor)))

    override fun rotateTwoFactorRecoveryCodes(twoFactorProof: TwoFactorProof): ResponseEntity<TwoFactorRecoveryCodes> =
        secretResponse(TwoFactorRecoveryCodes(handler.rotate(auth(twoFactorProof.currentPassword), twoFactorProof.secondFactor)))

    override fun disableTwoFactor(twoFactorProof: TwoFactorProof): ResponseEntity<Unit> {
        handler.disable(auth(twoFactorProof.currentPassword), twoFactorProof.secondFactor)
        return ResponseEntity.noContent().build()
    }

    private fun auth(password: String) = FactorAuthentication(security.bearer(), password, clientIpResolver.resolve(request))

    private fun <T : Any> secretResponse(body: T): ResponseEntity<T> = ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header(HttpHeaders.PRAGMA, "no-cache")
        .body(body)
}
