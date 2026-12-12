package com.cookie.media

import com.cookie.media.generated.api.MediaApi
import com.cookie.media.generated.model.MediaObject
import com.cookie.media.generated.model.MediaUpload
import com.cookie.media.generated.model.MediaUploadRequest
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.util.UUID

@Controller
internal class MediaController(
    private val service: MediaService,
    private val auth: MediaAuth,
    private val request: HttpServletRequest,
) : MediaApi {
    override fun createMediaUpload(idempotencyKey: UUID, mediaUploadRequest: MediaUploadRequest): ResponseEntity<MediaUpload> {
        val account = auth.owner(request)
        val rawKey = request.getHeaders("Idempotency-Key").toList().singleOrNull()
        if (!idempotencyKey.toString().equals(rawKey, ignoreCase = true)) {
            throw MediaFailure(400, "INVALID_INPUT")
        }
        val upload = service.create(
            account, idempotencyKey, mediaUploadRequest.purpose.value, mediaUploadRequest.contentType.value, mediaUploadRequest.sizeBytes,
        )
        return ResponseEntity.status(201).body(upload)
    }

    override fun completeMediaUpload(mediaId: UUID): ResponseEntity<MediaObject> =
        ResponseEntity.ok(service.complete(auth.owner(request), mediaId))

    override fun getMedia(mediaId: UUID): ResponseEntity<MediaObject> =
        ResponseEntity.ok(service.get(auth.owner(request), mediaId))

    override fun deleteMedia(mediaId: UUID): ResponseEntity<Unit> {
        service.delete(auth.owner(request), mediaId)
        return ResponseEntity.noContent().build()
    }
}
