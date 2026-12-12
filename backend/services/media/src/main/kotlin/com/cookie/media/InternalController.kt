package com.cookie.media

import com.cookie.media.generated.internalapi.api.MediaInternalApi
import com.cookie.media.generated.internalapi.model.ResolveMediaRequest
import com.cookie.media.generated.internalapi.model.ResolveMediaResponse
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller

@Controller
internal class InternalController(
    private val service: MediaService,
    private val auth: MediaAuth,
    private val request: HttpServletRequest,
) : MediaInternalApi {
    override fun resolveMedia(
        resolveMediaRequest: ResolveMediaRequest,
        xCookieUserToken: String?,
        traceparent: String?,
    ): ResponseEntity<ResolveMediaResponse> {
        val owner = auth.delegatedOwner(request, xCookieUserToken)
        val ids = resolveMediaRequest.mediaIds
        if (ids.size !in 1..100 || ids.distinct().size != ids.size || ids.filterNotNull().size != ids.size) {
            throw MediaFailure(400, "INVALID_INPUT")
        }
        return ResponseEntity.ok(service.resolve(owner, ids, resolveMediaRequest.purpose.value, resolveMediaRequest.attach))
    }
}
