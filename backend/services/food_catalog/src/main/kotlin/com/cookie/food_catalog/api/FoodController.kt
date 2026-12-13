package com.cookie.food_catalog.api

import com.cookie.food_catalog.application.*
import com.cookie.food_catalog.domain.*
import com.cookie.food_catalog.generated.api.FoodApi
import com.cookie.food_catalog.generated.model.*
import com.cookie.food_catalog.infrastructure.messaging.AccountDeletionConsumer
import com.cookie.food_catalog.security.IdentityTokens
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.bind.MissingServletRequestParameterException
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.concurrent.TimeUnit

@RestController
class FoodController(
    searchSource: SearchSource, store: SnapshotStore, private val metrics: io.micrometer.core.instrument.MeterRegistry,
    private val request: HttpServletRequest, private val access: Access, private val tokens: IdentityTokens,
    private val consumer: AccountDeletionConsumer, source: ProductSource, cache: CardCache, budget: Budget,
) : FoodApi {
    private val search = Search(searchSource,store,budget)
    override fun searchFoods(q: String, cursor: String?) = guarded {
        val page = search.page(q,cursor)
        if (page.partial) metrics.counter("cookie.catalog.search.partial").increment()
        CatalogSearchPage(page.items.map { it.publicProduct() },page.partial,page.next)
    }
    private val lookup = Lookup(source, cache, budget)
    override fun getFoodByBarcode(barcode: String) = guarded { lookup.card(barcode).publicProduct() }

    private fun <T : Any> guarded(block: () -> T): ResponseEntity<T> {
        val start = System.nanoTime()
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ", true)) throw CatalogFailure("INVALID_ACCESS_TOKEN", 401)
        return com.cookie.food_catalog.Deadline.run {
            val user = tokens.verify(header.substring(7))
            fun checkAccess() {
                if (!consumer.ready()) unavailable()
                access.check(user)
                if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(8)) unavailable()
            }
            checkAccess()
            val result = try { block() } finally { checkAccess() }
            ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result)
        }
    }
}

internal fun catalogError(request: HttpServletRequest, code: String) = CatalogError(code,
    java.util.UUID.fromString(request.getAttribute(com.cookie.platform.web.RequestIdFilter.REQUEST_ID_ATTRIBUTE) as String))

@RestControllerAdvice
class Failures {
    @ExceptionHandler(Exception::class)
    fun error(e: Exception, request: HttpServletRequest): ResponseEntity<CatalogError> {
        val failure = when (e) {
            is CatalogFailure -> e
            is HandlerMethodValidationException, is MissingServletRequestParameterException,
            is jakarta.validation.ConstraintViolationException -> CatalogFailure("INVALID_INPUT", 400)
            is org.springframework.dao.DataAccessException, is org.springframework.transaction.TransactionException,
            is java.util.concurrent.TimeoutException, is InterruptedException -> CatalogFailure("SOURCE_UNAVAILABLE", 503)
            is org.springframework.web.ErrorResponse -> if (e.statusCode.is4xxClientError)
                CatalogFailure("HTTP_ERROR", e.statusCode.value()) else CatalogFailure("INTERNAL_ERROR", 500)
            else -> CatalogFailure("INTERNAL_ERROR", 500)
        }
        val response = ResponseEntity.status(failure.status)
        if (e is org.springframework.web.ErrorResponse && e.statusCode.is4xxClientError) response.headers(e.headers)
        response.cacheControl(CacheControl.noStore()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
        if (failure.status == 401) response.header("WWW-Authenticate", "Bearer")
        failure.retry?.let { response.header("Retry-After", it.toString()) }
        return response.body(catalogError(request, failure.code))
    }
}

internal fun Food.publicProduct(): CatalogProduct {
    fun BigDecimal.exact() = stripTrailingZeros().toPlainString()
    fun BigDecimal.rounded() = setScale(3, RoundingMode.HALF_UP).toPlainString()
    val n = nutrients
    val measures = listOfNotNull(
        serving?.let { CatalogMeasure(CatalogMeasure.Kind.SERVING, it.name, it.amount.exact()) },
        pack?.let { CatalogMeasure(CatalogMeasure.Kind.PACKAGE, it.name, it.amount.exact()) })
    return CatalogProduct(
        CatalogSource(CatalogSource.Type.OPEN_FOOD_FACTS, code), name, CatalogProduct.BaseUnit.valueOf(base.name),
        CatalogNutritionPer100(n.kcal.exact(), n.protein?.exact(), n.fat?.exact(), n.carbs?.exact(), n.fiber?.exact(), n.total?.exact()),
        CatalogDisplayQuantity("100", CatalogDisplayQuantity.Unit.valueOf(base.name)),
        CatalogDisplayNutrition(n.kcal.rounded(), n.protein?.rounded(), n.fat?.rounded(), n.availableCarbs()?.rounded(), n.fiber?.rounded()),
        measures, category, CatalogAttribution("Open Food Facts", java.net.URI.create("https://world.openfoodfacts.org/product/$code"),
            "ODbL-1.0", java.net.URI.create("https://opendatacommons.org/licenses/odbl/1-0/"),
            "DbCL-1.0", java.net.URI.create("https://opendatacommons.org/licenses/dbcl/1-0/")),
        brand)
}
