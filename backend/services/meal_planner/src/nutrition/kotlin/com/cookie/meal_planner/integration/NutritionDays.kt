package com.cookie.meal_planner.integration

import com.cookie.meal_planner.application.NutritionPlanningPort
import com.cookie.meal_planner.config.MealPlannerProperties
import com.cookie.meal_planner.domain.DayFacts
import com.cookie.meal_planner.domain.Nutrition
import com.cookie.nutrition.client.NutritionClient
import com.cookie.platform.web.outgoingTrace
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.UUID

@Component
@ConditionalOnProperty(name=["cookie.meal-planner.nutrition-origin"])
class NutritionDays(private val settings:MealPlannerProperties, environment:Environment):NutritionPlanningPort {
    private val local=environment.activeProfiles.isNotEmpty() && environment.activeProfiles.all { it in setOf("dev","test") }
    private val client=NutritionClient(URI.create(settings.nutritionOrigin),local)

    override fun day(account:UUID,date:LocalDate,items:List<UUID>,delegatedToken:String):DayFacts? = try {
        val token=Files.newInputStream(Path.of(settings.nutritionWorkloadPath)).use {
            it.readNBytes(8193).decodeToString().trim().also { value -> require(value.length in 1..8192) }
        }
        val result=client.day(account,date,items,token,delegatedToken,outgoingTrace())
        val total=if (!result.complete) null else with(result.total) {
            Nutrition(requireNotNull(calories).toBigDecimal(),requireNotNull(proteinG).toBigDecimal(),
                requireNotNull(fatG).toBigDecimal(),requireNotNull(carbsG).toBigDecimal(),requireNotNull(fiberG).toBigDecimal())
        }
        val counts=result.linkedCounts.mapKeys { UUID.fromString(it.key) }
        DayFacts(result.revision,total,counts.keys,result.digest,counts)
    } catch (e:InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_:Exception) {
        null
    }
}
