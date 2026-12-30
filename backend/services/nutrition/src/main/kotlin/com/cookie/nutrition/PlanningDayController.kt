package com.cookie.nutrition

import com.cookie.nutrition.generated.internalapi.api.NutritionPlanningApi
import com.cookie.nutrition.generated.internalapi.model.Nutrition
import com.cookie.nutrition.generated.internalapi.model.NutritionPlanningDay
import com.cookie.nutrition.generated.internalapi.model.NutritionPlanningQuery
import com.cookie.platform.web.security.InvalidWorkloadToken
import com.cookie.platform.web.security.WorkloadKeysUnavailable
import com.cookie.platform.web.security.WorkloadTokenVerifier
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import java.net.URI
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Controller
class PlanningDayController(private val diary: NutritionService, private val request: HttpServletRequest,
                            properties: NutritionProperties) : NutritionPlanningApi {
    private val verifier = properties.workloadIssuer.takeIf { it.isNotBlank() }?.let {
        require(properties.workloadJwksPath.isNotBlank())
        WorkloadTokenVerifier(URI.create(it),"nutrition",Path.of(properties.workloadJwksPath),Clock.systemUTC())
    }

    private fun authenticate(): Instant {
        val header = request.getHeaders("Authorization").toList().singleOrNull()
        if (header == null || !header.startsWith("Bearer ")) throw NutritionFailure(401,"UNAUTHORIZED")
        val principal = try {
            (verifier ?: unavailable()).authenticate(header.drop(7))
        } catch (_: InvalidWorkloadToken) {
            throw NutritionFailure(401,"UNAUTHORIZED")
        } catch (_: WorkloadKeysUnavailable) {
            unavailable()
        }
        if (principal.subject != "meal_planner" || request.getHeader("X-Cookie-Planning-Grant") != null)
            throw NutritionFailure(403,"ACCESS_DENIED")
        return principal.validUntil
    }

    override fun readNutritionPlanningDay(xCookieUserToken: String, nutritionPlanningQuery: NutritionPlanningQuery,
                                           traceparent: String?): ResponseEntity<NutritionPlanningDay> {
        val until = minOf(authenticate(), request.getAttribute("nutrition.validUntil") as Instant)
        val user = request.getAttribute("nutrition.user") as UUID
        if (user != nutritionPlanningQuery.accountId || xCookieUserToken != request.getAttribute("nutrition.token"))
            throw NutritionFailure(403,"ACCESS_DENIED")
        val date = nutritionPlanningQuery.localDate
        val ids = nutritionPlanningQuery.planItemIds
        if (date.year !in 1..9999 || ids.size > 1000 || ids.filterNotNull().distinct().size != ids.size) invalid()
        val snapshot = diary.tx.execute {
            diary.lockActive(user)
            if (Instant.now() >= until) throw NutritionFailure(401,"UNAUTHORIZED")
            val revision = diary.dayVersion(user,date)
            val sums = diary.snapshots.total(diary.documents("meals",user,date))
            fun nutrient(key: String) = sums.path(key).takeIf { it.isNumber }?.decimalValue()?.toPlainString()
            val total = Nutrition(requireNotNull(nutrient("calories")),nutrient("proteinG"),nutrient("fatG"),
                nutrient("carbsG"),nutrient("fiberG"))
            val counts = if (ids.isEmpty()) emptyMap() else diary.jdbc.query("""
                SELECT dish->'recipeFact'->>'planItemId', count(*) FROM meals
                CROSS JOIN LATERAL jsonb_array_elements(document->'dishes') dish
                WHERE user_id=? AND document IS NOT NULL
                  AND dish->'recipeFact'->>'planItemId' IN (${ids.joinToString { "?" }})
                GROUP BY 1 ORDER BY 1""", { rs, _ -> rs.getString(1) to rs.getInt(2) },
                user, *ids.map(UUID::toString).toTypedArray()).toMap()
            val linked = counts.keys.map(UUID::fromString)
            val digest = diary.hash(diary.snapshots.obj("user" to user,"date" to date.toString(),"revision" to revision,
                "total" to sums,"query" to ids.map(UUID::toString).sorted(),"counts" to counts))
            NutritionPlanningDay(user,date,revision,digest,diary.snapshots.nutrients.all { nutrient(it) != null },
                total,linked,counts)
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(requireNotNull(snapshot))
    }
}
