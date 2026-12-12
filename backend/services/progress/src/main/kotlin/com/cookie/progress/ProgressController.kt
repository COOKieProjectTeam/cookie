package com.cookie.progress

import com.cookie.progress.generated.api.ProgressApi
import com.cookie.progress.generated.model.ProgressDay
import com.cookie.progress.generated.model.ProgressError
import com.cookie.progress.generated.model.ProgressRangeResponse
import com.cookie.progress.generated.model.ProgressWeightResponse
import com.cookie.progress.generated.runtime.api.SystemApi
import com.cookie.progress.generated.runtime.model.ProbeStatus
import jakarta.servlet.http.HttpServletRequest
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Controller
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.MissingServletRequestParameterException
import org.springframework.web.bind.WebDataBinder
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.InitBinder
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import tools.jackson.databind.ObjectMapper
import java.beans.PropertyEditorSupport
import java.time.LocalDate
import java.time.format.DateTimeParseException

internal fun <T : Any> privateResponse(body: T, status: Int = 200): ResponseEntity<T> =
    ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body)

@Controller
internal class ProgressController(
    private val reads: ProgressReads, private val tokens: ProgressTokens, private val request: HttpServletRequest,
    private val mapper: ObjectMapper,
) : ProgressApi {
    // Spring's ISO.DATE also accepts offsets, which are outside DiaryLocalDate.
    @InitBinder
    fun bindDiaryDate(binder: WebDataBinder) {
        binder.registerCustomEditor(LocalDate::class.java, object : PropertyEditorSupport() {
            override fun setAsText(text: String) {
                require(text.length == 10)
                value = try {
                    LocalDate.parse(text)
                } catch (_: DateTimeParseException) {
                    throw IllegalArgumentException("Invalid diary date")
                }
            }
        })
    }

    override fun getDailyProgress(date: LocalDate): ResponseEntity<ProgressDay> =
        privateResponse(mapper.convertValue(reads.day(user(), date), ProgressDay::class.java))

    override fun getProgressRange(from: LocalDate, to: LocalDate): ResponseEntity<ProgressRangeResponse> =
        privateResponse(mapper.convertValue(reads.range(user(), from, to), ProgressRangeResponse::class.java))

    override fun getWeightProgress(from: LocalDate, to: LocalDate): ResponseEntity<ProgressWeightResponse> =
        privateResponse(mapper.convertValue(reads.weights(user(), from, to), ProgressWeightResponse::class.java))

    private fun user() = tokens.requireUser(request.getHeader("Authorization"))
}

@Controller
internal class ProgressSystem(private val db: JdbcTemplate, private val tokens: ProgressTokens, private val gate: ProgressEvidenceGate) : SystemApi {
    override fun getLiveness() = ResponseEntity.ok(ProbeStatus(ProbeStatus.Status.ok))

    override fun getReadiness(): ResponseEntity<ProbeStatus> {
        val ready = runCatching {
            db.queryForObject("SELECT EXISTS(SELECT 1 FROM progress_accounts,source_cuts,day_results WHERE false)", Boolean::class.java) == false &&
                tokens.ready() && gate.ready()
        }.getOrDefault(false)
        return ResponseEntity.status(if (ready) 200 else 503)
            .body(ProbeStatus(if (ready) ProbeStatus.Status.ok else ProbeStatus.Status.not_ready))
    }
}

@RestControllerAdvice
internal class ProgressErrors {
    @ExceptionHandler(ProgressFailure::class)
    fun failure(error: ProgressFailure): ResponseEntity<ProgressError> = response(error.status, error.code)

    @ExceptionHandler(MissingServletRequestParameterException::class, MethodArgumentTypeMismatchException::class)
    fun request(): ResponseEntity<ProgressError> = response(400, "INVALID_DATE_RANGE")

    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(): ResponseEntity<ProgressError> = response(503, "PROGRESS_UNAVAILABLE")

    private fun response(status: Int, code: String) = privateResponse(ProgressError(code, code), status)
}
