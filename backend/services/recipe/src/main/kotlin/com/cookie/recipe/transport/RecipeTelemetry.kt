package com.cookie.recipe.transport

import io.micrometer.core.instrument.MeterRegistry
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.util.concurrent.TimeUnit

/** Labels are defined by the controller, never derived from a URL, query string or principal. */
@Component
class RecipeTelemetry(private val metrics: MeterRegistry, environment: Environment) : HandlerInterceptor, WebMvcConfigurer {
    private val log = LoggerFactory.getLogger(javaClass)
    private val profile = environment.activeProfiles.firstOrNull() ?: "default"
    private val traceId = Regex("[0-9a-f]{32}")

    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(this)
    }

    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        request.setAttribute("recipe.started",System.nanoTime())
        return true
    }

    override fun afterCompletion(request: HttpServletRequest, response: HttpServletResponse, handler: Any, ex: Exception?) {
        if (handler !is HandlerMethod || !handler.beanType.packageName.startsWith("com.cookie.recipe.")) return
        val operation = handler.method.name
        val duration = System.nanoTime() - (request.getAttribute("recipe.started") as Long)
        val code = request.getAttribute("recipe.error") as? String ?: if (response.status < 400) "OK" else "HTTP_ERROR"
        val status = response.status.toString()
        metrics.counter("cookie.recipe.http.requests","operation",operation,"status",status).increment()
        metrics.timer("cookie.recipe.http.duration","operation",operation).record(duration,TimeUnit.NANOSECONDS)
        when (operation) {
            "previewRecipe", "previewRecipeDraft" -> metrics.timer("cookie.recipe.preview.duration").record(duration,TimeUnit.NANOSECONDS)
            "searchIngredients", "listRecipes" -> metrics.timer("cookie.recipe.search.duration").record(duration,TimeUnit.NANOSECONDS)
            "publishRecipeDrafts" -> if (response.status>=400) metrics.counter("cookie.recipe.publication.failures").increment()
        }
        val count = when (code) {
            "INVALID_ACCESS_TOKEN" -> "jwt.invalid"
            "AUTHENTICATION_UNAVAILABLE" -> "jwt.unavailable"
            "INVALID_WORKLOAD","RESOLVE_DENIED" -> "workload.denied"
            "INVALID_OPERATOR","TOO_MANY_ATTEMPTS" -> "operator.auth.failures"
            "IDEMPOTENCY_CONFLICT" -> "commands.conflicts"
            "ACTIVE_SESSION_EXISTS","SESSION_STATE_CONFLICT","VERSION_CONFLICT" -> "cooking.conflicts"
            else -> null
        }
        if (count!=null) metrics.counter("cookie.recipe.$count").increment()
        if (response.status in setOf(409,412) && handler.beanType.packageName.endsWith(".operator"))
            metrics.counter("cookie.recipe.operator.conflicts").increment()
        log.info("service=recipe environment={} operation={} requestId={} traceId={} result={} durationNanos={} errorCode={}",
            profile,operation,MDC.get("requestId"),MDC.get("traceId")?.takeIf(traceId::matches) ?: "-",status,duration,code)
    }
}
