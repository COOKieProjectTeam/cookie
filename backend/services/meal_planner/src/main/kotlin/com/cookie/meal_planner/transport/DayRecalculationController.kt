package com.cookie.meal_planner.transport

import com.cookie.meal_planner.MealPlannerFailure
import com.cookie.meal_planner.application.NutritionPlanningPort
import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.generated.api.PlanRecalculationApi
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.*
import com.cookie.recipe.client.generated.model.RecipePreview as Composition
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.*
import java.math.BigDecimal
import java.util.UUID

private data class DailyEdit(
    val factsDigest:String,val preview:RecalculationPreview,val plan:CurrentPlan,val edit:Edit,val exact:Map<UUID,Composition>,
)

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class DayRecalculationController(
    private val repo:PlanChangeRepository,private val commands:PlannerCommands,private val access:PlanningAccess,
    private val db:MealPlannerDatabase,private val mapper:ObjectMapper,private val sources:PlanningSources,
    private val clock:Clock,private val provider:NutritionPlanningPort?,
): PlanRecalculationApi {
    private val sql get()=db.jdbc
    private fun <T:Any> ok(value:T)=ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun unavailable():Nothing=throw MealPlannerFailure("NUTRITION_UNAVAILABLE",503)
    private fun checkVersion(a:UUID,plan:UUID,date:LocalDate,revision:Long,version:Long) {
        repo.version(a,plan,revision)
        if(sql.queryForObject("""SELECT EXISTS(SELECT FROM diary_day_versions
            WHERE account_id=? AND local_date=? AND version>?)""",Boolean::class.java,a,date,version)==true)
            conflict("FACTS_CHANGED")
    }

    private fun calculate(a:Access,plan:UUID,date:LocalDate,revision:Long,id:UUID):DailyEdit {
        val state=access.transact(a) { repo.load(a,plan,revision) }
        val index=state.days.indexOfFirst { it.date==date }
        if(index<0) missing()
        val facts=provider?.day(a.account,date) ?: unavailable()
        if(facts.consumed==null || facts.digest.isBlank()) unavailable()
        val context=sources.context(a.period,state.job.duty,a.jwt)
        val week=context.week().constrain(state.settings)
        if(date!=context.calendar.openDay || week.days[index].skip) conflict("DAY_UNAVAILABLE")
        val budget=AttemptBudget()
        val pool=sources.candidates(a.period,state.job.duty,week,budget,a.jwt)
        val remaining=state.items.filter { it.day==index && it.id !in facts.protected }
        if(remaining.isEmpty()) conflict("NO_REMAINING_MEALS")
        val exact=mutableMapOf<UUID,Composition>()
        val available=mutableMapOf<UUID,BigDecimal>()
        val batches=state.items.groupBy { it.cook }
        val options=remaining.map { old ->
            val same=batches.getValue(old.cook)
            val group=same.filterNot { it in remaining }
            val candidates=mutableListOf<DayOption>()
            val pinned=old.card
            val used=group.sumOf { it.card.amount(it.halves) }
            val expected=old.ordered.toBigDecimal()*pinned.servingSize.toBigDecimal()
            available[old.cook]=(old.actual ?: expected)-used
            val validStorage=old.completed?.let { time ->
                time.atZone(week.zone).toLocalDate()==date || pinned.policy?.let {
                    time.plusSeconds(3600L*it.hours)>=date.plusDays(1).atStartOfDay(week.zone).toInstant()
                }==true
            } ?: true
            if (old.status!="CANCELLED" && validStorage && pinned.eligible(week,true) &&
                pool.cards[pinned.digest]?.reviewDigest==pinned.review) {
                val sizes=if(old.status=="COMPLETED") (1..4).toList() else listOf(old.halves)
                for(h in sizes.filter(pinned::permits)) {
                    val portion=pinned.amount(h)
                    val nutrition=if(old.actual!=null) {
                        val total=access.transact(a) {
                            val raw=sql.queryForObject("""SELECT snapshot#>>'{composition,nutritionTotal}' FROM planned_cooks
                                WHERE account_id=? AND plan_id=? AND planned_cook_id=?""",String::class.java,a.account,plan,old.cook)
                            mapper.readValue(requireNotNull(raw),RecipeNutrition::class.java)
                        }
                        fun scaled(value:String)=DayRecalculation.energy(value.toBigDecimal(),portion,old.actual)
                        Nutrition(scaled(total.calories),scaled(total.proteinG),scaled(total.fatG),scaled(total.carbsG),scaled(total.fiberG))
                    } else pinned.nutrition.getValue(h)
                    candidates+=DayOption(old.id,pinned.recipeId,old.cook,pinned.digest,h,portion,nutrition,
                        false,false,if(h==old.halves) 0.0 else 1.0)
                }
            }
            // Never resize an unstarted shared cook used outside the recalculation.
            if (old.started || same.size==1) for(raw in pool.cards.values) {
                val card=raw.domain()
                if(old.meal !in card.meals || !card.eligible(week)) continue
                for(h in listOf(2,4).filter(card::permits)) {
                    val row=Allocation(Slot(index,old.meal),card,h)
                    candidates+=DayOption(old.id,card.recipeId,null,card.digest,h,card.amount(h),row.nutrition,
                        true,card.digest!=pinned.digest,CandidateRanking.priority(week,row))
                }
            }
            candidates
        }
        val result=DayRecalculation.solve(week.days[index],facts,options,available)
            ?: conflict(if(pool.truncated) "SEARCH_BUDGET_EXHAUSTED" else "TARGETS_NOT_REACHED")
        if(result.selected.isEmpty()) conflict("SEARCH_BUDGET_EXHAUSTED")
        val before=mutableListOf<Entry>()
        val after=mutableListOf<Entry>()
        val lineage=mutableMapOf<UUID,UUID>()
        val details=mutableListOf<PlanAdjustmentDetail>()
        for (choice in result.selected) {
            val old=state.find(choice.item)
            val raw=pool.cards.getValue(choice.digest)
            val card=raw.domain()
            if(!choice.newCook && choice.halves==old.halves) continue
            before+=old
            val count=if(choice.newCook) choice.halves/2 else old.ordered
            val cook=choice.cook ?: UUID.randomUUID()
            if(choice.newCook) {
                val pattern=CookPattern(card,listOf(Allocation(Slot(index,old.meal),card,choice.halves)))
                val checked=sources.exact(a.period,state.job.duty,pool,Menu(listOf(pattern)),budget,a.jwt)
                    ?: conflict("RECIPE_UNAVAILABLE")
                exact[cook]=checked.snapshots.getValue(choice.digest)
                if(!choice.replacement && !old.started) lineage[cook]=old.cook
            }
            val family=if(choice.newCook && cook !in lineage) cook else old.family
            after+=old.copy(id=UUID.randomUUID(),halves=choice.halves,cook=cook,family=family,raw=raw,ordered=count)
            details+=PlanAdjustmentDetail(date,old.meal.name,choice.halves.toBigDecimal().divide(BigDecimal.TWO).toPlainString(),
                mapper.convertValue(raw.selection,RecipeSelection::class.java),count,old.id)
        }
        if(before.isEmpty()) conflict("NO_CHANGES_NEEDED")
        val digest=commands.intent(a.account,id,"daily",listOf(plan,revision,date,context.contextDigest,pool.revision,
            facts.revision,facts.digest,details)).hash
        val preview=RecalculationPreview(id,revision,facts.revision,digest,
            minOf(clock.instant().plusSeconds(300),context.calendar.closesAt.toInstant()).atOffset(ZoneOffset.UTC),
            details,if(result.exhausted) listOf("PARTIAL_SEARCH") else emptyList())
        return DailyEdit(facts.digest,preview,state,Edit(before,after,predecessors=lineage),exact)
    }

    override fun previewMealPlanDayRecalculation(planId:UUID,date:LocalDate,recalculationInput:RecalculationInput)=
        access.authenticate().let { a ->
            val value=calculate(a,planId,date,recalculationInput.expectedRevision,UUID.randomUUID())
            ok(access.transact(a,true) {
                val p=value.preview
                checkVersion(a.account,planId,date,p.revision,p.factsRevision)
                repo.checkProtection(a.account,planId,value.edit)
                sql.update("""INSERT INTO recalculation_previews VALUES(?,?,?,?,?,?,?,?,?::jsonb)""",
                    a.account,planId,p.revision,p.previewId,date,p.factsRevision,p.digest,p.expiresAt,mapper.writeValueAsString(p))
                p
            })
        }

    override fun confirmMealPlanDayRecalculation(planId:UUID,date:LocalDate,idempotencyKey:UUID,
                                                 recalculationConfirmation:RecalculationConfirmation):ResponseEntity<ChangeResult> {
        val a=access.authenticate()
        val cmd=commands.intent(a.account,idempotencyKey,"recalculate",listOf(planId,date,recalculationConfirmation))
        val old=access.transact(a) { listOfNotNull(commands.replay(cmd,ChangeResult::class.java)) }.firstOrNull()
        if(old!=null) return ok(old)
        val input=recalculationConfirmation
        val value=calculate(a,planId,date,input.expectedRevision,input.previewId)
        if(value.preview.digest!=input.digest) conflict("FACTS_CHANGED")
        val facts=provider?.day(a.account,date) ?: unavailable()
        if(facts.digest!=value.factsDigest || facts.revision!=value.preview.factsRevision || facts.consumed==null) conflict("FACTS_CHANGED")
        return ok(access.transact(a,true) {
            commands.replay(cmd,ChangeResult::class.java)?.let { return@transact it }
            checkVersion(a.account,planId,date,input.expectedRevision,facts.revision)
            if(sql.queryForObject("""SELECT EXISTS(SELECT FROM recalculation_previews WHERE account_id=? AND plan_id=?
                AND local_date=? AND preview_id=? AND revision=? AND digest=? AND expires_at>clock_timestamp())""",
                Boolean::class.java,a.account,planId,date,input.previewId,input.expectedRevision,input.digest)!=true)
                conflict("PREVIEW_EXPIRED")
            val change=UUID.randomUUID()
            val revision=repo.save(a.account,value.plan,value.edit,"RECALCULATION",value.exact,change)
            commands.save(cmd,ChangeResult(planId,revision,ChangeResult.Status.APPLIED,value.edit.before.map { it.id },
                value.edit.before.map { it.cook }.distinct(),value.preview.allocations,value.preview.warnings,change))
        })
    }
}
