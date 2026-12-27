package com.cookie.identity.owners

import com.cookie.identity.generated.internalapi.api.OwnersApi
import com.cookie.identity.generated.internalapi.model.OwnerActivation
import com.cookie.identity.generated.internalapi.model.OwnerActivationProof
import com.cookie.identity.generated.internalapi.model.OwnerActivationStart
import com.cookie.identity.generated.internalapi.model.OwnerLogin
import com.cookie.identity.generated.internalapi.model.OwnerLoginResult
import com.cookie.identity.generated.internalapi.model.OwnerSession
import com.cookie.identity.generated.internalapi.model.OwnerSessionProof
import com.cookie.identity.transport.ClientIpResolver
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.ExceptionHandler
import java.time.Instant

@Controller
internal class OwnerController(
    private val request: HttpServletRequest,
    private val response: HttpServletResponse,
    private val ips: ClientIpResolver,
    private val access: OwnerAccess,
    private val owners: OwnerAuthentication,
) : OwnersApi {
    override fun startOwnerActivation(ownerActivationStart: OwnerActivationStart): ResponseEntity<OwnerActivation> {
        val setup = owners.start(authorize(), ownerActivationStart.secret, ownerActivationStart.password, ips.resolve(request))
        return ResponseEntity.ok(OwnerActivation(setup.id, setup.uri, setup.deadline))
    }

    override fun confirmOwnerActivation(ownerActivationProof: OwnerActivationProof): ResponseEntity<Unit> {
        owners.confirm(authorize(), ownerActivationProof.activationId, ownerActivationProof.code, ips.resolve(request))
        return ResponseEntity.noContent().build()
    }

    override fun loginOwner(ownerLogin: OwnerLogin): ResponseEntity<OwnerLoginResult> {
        val session = owners.login(authorize(), ownerLogin.login, ownerLogin.password, ownerLogin.code, ips.resolve(request))
        return ResponseEntity.ok(OwnerLoginResult(session.id, session.token, session.deadline))
    }

    override fun checkOwnerSession(ownerSessionProof: OwnerSessionProof): ResponseEntity<OwnerSession> {
        val session = owners.check(authorize(), ownerSessionProof.sessionToken)
        return ResponseEntity.ok(OwnerSession(session.id, session.deadline))
    }

    override fun logoutOwner(ownerSessionProof: OwnerSessionProof): ResponseEntity<Unit> {
        owners.logout(authorize(), ownerSessionProof.sessionToken)
        return ResponseEntity.noContent().build()
    }

    private fun authorize(): Instant {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
        return access.authorize(request)
    }

    @ExceptionHandler(OwnerAccessDenied::class)
    fun forbidden(): ResponseEntity<Unit> = ResponseEntity.status(403).build()

    @ExceptionHandler(OwnerKeysUnavailable::class)
    fun keysUnavailable(): ResponseEntity<Unit> =
        ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "1").build()
}
