package com.cookie.meal_planner.transport

import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.generated.api.PlanChangesApi
import com.cookie.meal_planner.generated.model.*
import com.cookie.meal_planner.integration.*
import com.cookie.meal_planner.persistence.*
import com.cookie.meal_planner.security.*
import com.cookie.recipe.client.generated.model.RecipeCandidate
import com.cookie.recipe.client.generated.model.RecipeAllergen
import com.cookie.recipe.client.generated.model.RecipePreview as Composition
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Controller
import tools.jackson.databind.ObjectMapper
import java.time.*
import java.util.UUID

internal fun WeekInput.constrain(patch: WeekSettingsPatch?): WeekInput {
    if (patch==null) return this
    return copy(allergies=allergies+patch.additionalAllergies.orEmpty(),
        restrictions=restrictions+patch.additionalRestrictions.orEmpty(),
        excluded=excluded+patch.excludedIngredientIds.orEmpty(),
        batch=patch.batchCookingPreference?.let { BatchPreference.valueOf(it.value) } ?: batch,
        difficulty=patch.preferredDifficulty?.let { Difficulty.valueOf(it.value) } ?: difficulty,
        weekdayMinutes=patch.weekdayActiveMinutes ?: weekdayMinutes,weekendMinutes=patch.weekendActiveMinutes ?: weekendMinutes)
        .also { require(it.excluded.size<=512) }
}

private data class Choice(val option: MealPlanAlternative,val card: RecipeCandidate,val score: Double)
private data class Inputs(val week: WeekInput,val pool: Pool,val digest: String,val today: LocalDate,
                          val closes: Instant,val targets: List<String?>, val travel: Set<Int>)
private data class Proposal(val entries: List<Entry>,val days: Map<Int,String> = emptyMap(),
                            val retry: Set<UUID> = emptySet(),val shuffle: Pair<Entry,UUID>? = null)

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PlanChangesController(
    private val repo: PlanChangeRepository, private val commands: PlannerCommands, private val access: PlanningAccess,
    private val sources: PlanningSources,private val mapper: ObjectMapper,private val clock: Clock,
): PlanChangesApi {
    private fun <T:Any> ok(value:T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun selection(card: RecipeCandidate)=mapper.convertValue(card.selection,RecipeSelection::class.java)
    override fun updateMealPlanSettings(planId: UUID,idempotencyKey: UUID,weekSettingsPatch: WeekSettingsPatch) =
        access.authenticate().let { a ->
            val cmd=commands.intent(a.account,idempotencyKey,"settings",listOf(planId,weekSettingsPatch))
            ok(access.transact(a,true) {
                commands.replay(cmd,MealPlanMutationResult::class.java)?.let { return@transact it }
                with(weekSettingsPatch) {
                    require(additionalAllergies.orEmpty().all { code -> RecipeAllergen.entries.any { it.value==code } })
                    require(additionalRestrictions.orEmpty().all { it in setOf("VEGAN","VEGETARIAN","PESCATARIAN","GLUTEN_FREE","LACTOSE_FREE") })
                    require(excludedIngredientIds.orEmpty().size<=256)
                    require(listOfNotNull(weekdayActiveMinutes,weekendActiveMinutes).all { it>0 })
                }
                commands.save(cmd,repo.settings(a.account,planId,weekSettingsPatch))
            })
        }

    private fun inputs(a: Access,s: CurrentPlan,budget: AttemptBudget,explicit: UUID?=null): Inputs {
        val ctx=sources.context(a.period,s.job.duty,a.jwt)
        val week=ctx.week().constrain(s.settings)
        val targets=ctx.days.map { day -> if (day.cheatDay) null else day.targets?.let { mapper.writeValueAsString(it) } }
        var pool=sources.candidates(a.period,s.job.duty,week,budget,a.jwt)
        if (explicit!=null) {
            val more=sources.candidates(a.period,s.job.duty,week,budget,a.jwt,explicit)
            if (pool.revision!=more.revision) conflict("INPUT_CHANGED")
            pool=pool.copy(cards=pool.cards+more.cards)
        }
        val travel=ctx.days.indices.filter { ctx.days[it].calendarState.value=="TRAVEL_SKIPPED" }.toSet()
        return Inputs(week,pool,ctx.contextDigest,ctx.calendar.openDay,ctx.calendar.nextBoundary,targets,travel)
    }

    private fun choices(s: CurrentPlan,old: Entry,input: Inputs,explicit: UUID?,title: String?): List<Choice> {
        val others=s.items.filter { it.day==old.day && it.id!=old.id }.fold(Nutrition.ZERO) { sum,row ->
            sum+row.estimate()
        }
        val prev=old.estimate()
        val same=s.items.filter { it.cook==old.cook }
        val day=input.week.days[old.day]
        if (day.date<input.today || day.skip || old.status=="CANCELLED") return emptyList()
        return input.pool.cards.values.flatMap { raw ->
            val card=raw.domain()
            if (card.digest==old.card.digest || old.meal !in card.meals ||
                !card.eligible(input.week,card.recipeId==explicit) || !raw.title.contains(title.orEmpty(),true))
                return@flatMap emptyList()
            listOf(2,4).filter(card::permits).map { h ->
                val row=Allocation(Slot(old.day,old.meal),card,h)
                val total=others+row.nutrition
                val delta=row.nutrition.values.zip(prev.values) { x,y -> (x-y).toPlainString() }
                val warnings=buildList {
                    if (!day.accepts(total)) add("OUTSIDE_TARGETS")
                    if (s.items.any { it.id!=old.id && it.card.recipeId==card.recipeId }) add("REPEATED_RECIPE")
                    if (card.discouraged) add("DO_NOT_RECOMMEND")
                    if (same.size>1 && !old.started) add("SHARED_COOK")
                    if (old.started) add("RELEASED_PORTION")
                    if (!old.started && old.halves%2!=0) add("FRACTIONAL_REMAINDER")
                }
                val totals=total.values.map { it.toPlainString() }
                val option=MealPlanAlternative(raw.title,selection(raw),card.digest,(h/2).toString(),h/2,
                    PlanNutritionDelta(delta[0],delta[1],delta[2],delta[3],delta[4]),
                    RecipeNutrition(totals[0],totals[1],totals[2],totals[3],totals[4]),
                    day.accepts(total),if (old.started) listOf(old.id) else same.map { it.id },listOf(old.cook),
                    warnings.isNotEmpty(),warnings)
                Choice(option,raw,CandidateRanking.priority(input.week,row))
            }
        }.sortedWith(compareBy<Choice> { !it.option.withinTargets }.thenBy { it.score }.thenBy { it.option.selectionDigest })
    }

    private fun Choice.personal()=option.warnings.none {
        it in setOf("OUTSIDE_TARGETS","REPEATED_RECIPE","DO_NOT_RECOMMEND","FRACTIONAL_REMAINDER")
    }

    override fun listMealPlanAlternatives(planId: UUID,itemId: UUID,alternativeQuery: AlternativeQuery): ResponseEntity<AlternativePage> {
        val a=access.authenticate()
        val state=access.transact(a) { repo.load(a,planId,alternativeQuery.expectedRevision) }
        val row=state.find(itemId)
        val explicit=alternativeQuery.explicitRecipeId
        val input=inputs(a,state,AttemptBudget(),explicit)
        val list=choices(state,row,input,explicit,alternativeQuery.titleContains)
        val found=list.filter { explicit==null || it.card.selection.recipeId==explicit }
        access.transact(a) { repo.version(a.account,planId,state.revision) }
        return ok(AlternativePage(list.filter { it.personal() }.take(20).map { it.option },found.take(30).map { it.option },
            input.pool.truncated || found.size>30,state.revision))
    }

    override fun replaceMealPlanItem(planId: UUID,itemId: UUID,idempotencyKey: UUID,replacementInput: ReplacementInput) =
        with(replacementInput) {
            val shuffle=mode==ReplacementInput.Mode.SHUFFLE
            require(if (shuffle) selection==null && servingCount==null && correction==null else selection!=null && servingCount!=null)
            change(planId,expectedRevision,idempotencyKey,mode.value,listOf(itemId,this),confirmationDigest,selection?.recipeId) { s,input ->
                val old=s.find(itemId)
                val options=choices(s,old,input,selection?.recipeId,null)
                val choice=if (shuffle) {
                    val pool=options.filter { it.personal() && !it.option.requiresConfirmation }
                    val picked=PlanChanges.shuffle(pool.map { it.card.selection.recipeId },s.options(old),idempotencyKey.leastSignificantBits)
                    pool.firstOrNull { it.card.selection.recipeId==picked } ?: return@change null
                } else options.singleOrNull { it.option.selection==selection &&
                    PlanChanges.halves(it.option.servingCount)==PlanChanges.halves(requireNotNull(servingCount)) }
                    ?: conflict("RECIPE_UNAVAILABLE")
                val id=UUID.randomUUID()
                val next=old.copy(cook=id,family=id,raw=choice.card,status="PLANNED",ordered=choice.option.requestedCookServings,
                    halves=choice.option.requestedCookServings*2,actual=null,completed=null,total=null)
                val remaining=s.items-old
                val adjusted=correction?.let { adjustment ->
                    require(!old.started && old.halves%2!=0 && adjustment.action.value=="RESIZE" &&
                        adjustment.date==null && adjustment.mealType==null)
                    val other=remaining.singleOrNull { it.id==adjustment.itemId && it.cook==old.cook }
                        ?: throw IllegalArgumentException()
                    val halves=PlanChanges.halves(requireNotNull(adjustment.servingCount))
                    require(kotlin.math.abs(other.halves-halves)==1 && other.card.permits(halves))
                    remaining-other+other.copy(halves=halves)
                } ?: remaining
                Proposal(adjusted+next,shuffle=if (shuffle) old to choice.card.selection.recipeId else null)
            }
        }

    override fun changeMealPlanAllocations(planId: UUID,idempotencyKey: UUID,allocationChangeInput: AllocationChangeInput) =
        change(planId,allocationChangeInput.expectedRevision,idempotencyKey,"ALLOCATE",allocationChangeInput,
            allocationChangeInput.confirmationDigest) { s,input ->
            require(allocationChangeInput.changes.size in 1..28)
            val rows=s.items.associateBy { it.id }.toMutableMap()
            val days=mutableMapOf<Int,String>()
            val retries=mutableSetOf<UUID>()
            for (op in allocationChangeInput.changes) {
                if (op.itemId==null) {
                    val day=s.days.indexOfFirst { it.date==op.date }
                    require(day>=0 && op.mealType==null && op.servingCount==null && day !in days)
                    val goal=input.week.days[day]
                    if (goal.date<input.today) conflict("DAY_CLOSED")
                    val restore=op.action.value=="RESTORE_TARGETS"
                    require(restore || op.action.value in setOf("KEEP_CHEAT_DAY","CLEAR_CHEAT_DAY"))
                    if (goal.skip==restore || day in input.travel) conflict("INPUT_CHANGED")
                    days[day]=if(restore) "ORDINARY" else "CHEAT_DAY"
                    if (op.action.value=="CLEAR_CHEAT_DAY") rows.values.removeIf { it.day==day }
                    continue
                }
                val row=rows[op.itemId] ?: missing()
                when(op.action.value) {
                    "MOVE" -> {
                        val day=s.days.indexOfFirst { it.date==op.date }
                        val meal=Meal.valueOf(requireNotNull(op.mealType).value)
                        require(day>=0 && meal in input.week.template && op.servingCount==null)
                        if (input.week.days[day].skip) conflict("DAY_UNAVAILABLE")
                        rows[row.id]=row.copy(day=day,meal=meal,position=input.week.template.indexOf(meal))
                    }
                    "RESIZE" -> {
                        require(op.date==null && op.mealType==null)
                        rows[row.id]=row.copy(halves=PlanChanges.halves(requireNotNull(op.servingCount)))
                    }
                    "REMOVE","RETRY_COOK" -> {
                        require(op.date==null && op.mealType==null && op.servingCount==null)
                        if(op.action.value=="REMOVE") rows.remove(row.id)
                        else { require(row.status=="CANCELLED"); retries.add(row.cook) }
                    }
                    else -> throw IllegalArgumentException()
                }
            }
            Proposal(rows.values.toList(),days,retries)
        }

    override fun undoMealPlanChange(planId: UUID,changeId: UUID,idempotencyKey: UUID,undoInput: UndoInput) =
        change(planId,undoInput.expectedRevision,idempotencyKey,"UNDO",listOf(changeId,undoInput),undoInput.confirmationDigest,undoId=changeId) { s,input ->
            val undo=requireNotNull(s.undo)
            if (undo.before.any { it.started || it.status=="CANCELLED" } ||
                s.items.any { it.id in undo.after && it.status!="PLANNED" } ||
                undo.days.any { (i,v) -> s.days[i].date<input.today || i in input.travel ||
                    v=="TRAVEL_SKIPPED" || input.week.days[i].skip!=(v=="CHEAT_DAY") }) conflict("UNDO_UNAVAILABLE")
            Proposal(s.items.filterNot { it.id in undo.after }+undo.before,undo.days)
        }

    private fun change(plan: UUID,revision: Long,key: UUID,kind: String,body: Any,confirmation: String?,
                       explicit: UUID?=null,undoId: UUID?=null,prepare: (CurrentPlan,Inputs)->Proposal?): ResponseEntity<ChangeResult> {
        val a=access.authenticate()
        val cmd=commands.intent(a.account,key,kind,listOf(plan,revision,body))
        val (prior,state)=access.transact(a) {
            val receipt=commands.replay(cmd,ChangeResult::class.java)
            receipt to if (receipt==null) repo.load(a,plan,revision,undoId) else null
        }
        if (prior!=null) return ok(prior)
        val s=requireNotNull(state)
        val budget=AttemptBudget()
        val input=inputs(a,s,budget,explicit)
        fun finish(result: ChangeResult,edit: Edit?=null,snapshots: Map<UUID,Composition> = emptyMap()) =
            ok(access.transact(a,true) {
                commands.replay(cmd,ChangeResult::class.java)?.let { return@transact it }
                if (clock.instant()>=input.closes) conflict("INPUT_CHANGED")
                if (result.status==ChangeResult.Status.APPLIED) {
                    repo.save(a.account,s,requireNotNull(edit),kind,snapshots,requireNotNull(result.changeId))
                } else {
                    repo.version(a.account,plan,revision)
                    if (edit!=null) repo.checkProtection(a.account,plan,edit)
                }
                commands.save(cmd,result)
            })
        val proposal=prepare(s,input) ?: return finish(ChangeResult(plan,revision,ChangeResult.Status.NO_ALTERNATIVE,
            emptyList(),emptyList(),emptyList(),emptyList()))
        val entries=proposal.entries
        if (entries.distinctBy { it.day to it.position }.size!=entries.size ||
            entries.distinctBy { it.day to it.meal }.size!=entries.size) conflict("SLOT_OCCUPIED")
        val removed=(s.items-entries.toSet()).toMutableSet()
        val added=(entries-s.items.toSet()).toMutableSet()
        val touched=(removed+added).map { it.cook }.toSet()+proposal.retry
        require(touched.isNotEmpty() || proposal.days.isNotEmpty())
        val predecessors=mutableMapOf<UUID,UUID>()
        val warnings=mutableSetOf<String>()
        val snapshots=mutableMapOf<UUID,Composition>()
        val corrections=mutableListOf<AllocationAdjustment>()
        val pins=mutableListOf<Entry>()
        for (id in touched) {
            val original=s.items.filter { it.cook==id }
            val group=entries.filter { it.cook==id }
            if (group.isEmpty()) {
                if (original.any { it.started }) warnings.add("RELEASED_PORTION")
                continue
            }
            val row=group.first()
            val old=original.firstOrNull()
            if (row.status=="CANCELLED" && id !in proposal.retry) conflict("COOK_CANCELLED")
            val card=row.card
            if (!card.eligible(input.week,true)) conflict("RECIPE_UNAVAILABLE")
            if (!PlanChanges.distribution(group.map { it.serving },input.week,row.completed))
                conflict(if (row.completed!=null) "STORAGE_WINDOW_EXCEEDED" else "RECIPE_UNAVAILABLE")
            val batch=PlanChanges.batch(row.ordered,row.started,group.map { it.halves })
            if (batch==null) {
                val affected=if (row.started) removed.toList() else (removed+original).toList()
                if ((affected+added).any { s.days[it.day].date<input.today }) conflict("DAY_CLOSED")
                if (!row.started) for (other in group.filter { it in original }) {
                    for (n in listOf(other.halves-1,other.halves+1).filter(card::permits)) {
                        corrections+=AllocationAdjustment(AllocationAdjustment.Action.RESIZE,itemId=other.id,
                            servingCount=n.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString())
                    }
                }
                return finish(ChangeResult(plan,revision,ChangeResult.Status.CORRECTION_REQUIRED,
                    original.map { it.id },listOf(id),emptyList(),listOf(if(row.started) "YIELD_EXCEEDED" else "FRACTIONAL_REMAINDER"),
                    corrections=corrections),Edit(affected,added.toList()))
            }
            val recreate=old==null || batch.replaceCook || id in proposal.retry
            // An unchanged assignment remains bound to its reviewed publication, even after archival.
            if (!recreate) pins.add(row)
            if (row.started) {
                val amount=group.sumOf { card.amount(it.halves) }
                if (row.actual!=null && amount>row.actual) conflict("YIELD_EXCEEDED")
                if (batch.releasedHalves>0) warnings.add("RELEASED_PORTION")
                continue
            }
            if (original.size>1 && original.size!=group.size) warnings.add("SHARED_COOK")
            if (!recreate) continue
            val verified=input.pool.cards[card.digest] ?: conflict("RECIPE_UNAVAILABLE")
            if (verified.reviewDigest!=card.review || verified.selection!=row.raw.selection) conflict("RECIPE_UNAVAILABLE")
            if (old!=null && original.size>1) warnings.add("SHARED_COOK")
            val newId=UUID.randomUUID()
            if (old!=null || row.status in setOf("REMOVED","SUPERSEDED")) predecessors[newId]=id
            val pattern=CookPattern(card,group.map { Allocation(Slot(it.day,it.meal),card,it.halves) })
            val exact=sources.exact(a.period,s.job.duty,input.pool,Menu(listOf(pattern)),budget,a.jwt)
                ?: conflict("RECIPE_UNAVAILABLE")
            snapshots[newId]=exact.snapshots.getValue(card.digest)
            removed.addAll(original)
            added.removeAll(group.toSet())
            added.addAll(group.map { it.copy(cook=newId,status="PLANNED",ordered=batch.ordered) })
        }
        if (pins.isNotEmpty() && PinChecks(sources).check(a,s,pins).values.any { !it }) conflict("RECIPE_REVOKED")
        if ((removed+added).any { s.days[it.day].date<input.today }) conflict("DAY_CLOSED")
        if (proposal.days.any { (index,kind) -> kind=="CHEAT_DAY" && removed.any { it.day==index } })
            warnings.add("CLEAR_CHEAT_DAY")
        val relevant=(removed+added).map { it.day }.toSet()+proposal.days.keys
        for (index in relevant) {
            val total=entries.filter { it.day==index }.fold(Nutrition.ZERO) { sum,row -> sum+row.estimate() }
            if (!input.week.days[index].accepts(total)) warnings.add("OUTSIDE_TARGETS")
        }
        if (added.any { row -> entries.any { it.card.recipeId==row.card.recipeId && it.family!=row.family } })
            warnings.add("REPEATED_RECIPE")
        if (added.any { it.raw.preference=="DO_NOT_RECOMMEND" }) warnings.add("DO_NOT_RECOMMEND")
        val oldIds=removed.map { it.id }.sorted()
        val cooks=removed.map { it.cook }.distinct().sorted()
        val details=added.sortedWith(compareBy<Entry> { it.day }.thenBy { it.position }).map {
            PlanAdjustmentDetail(date=s.days[it.day].date,mealType=it.meal.name,
                servingCount=it.halves.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString(),
                selection=selection(it.raw),requestedCookServings=it.ordered,itemId=it.id.takeIf(oldIds::contains))
        }
        val digest=commands.intent(a.account,key,"proposal",listOf(plan,revision,kind,input.digest,input.pool.revision,
            oldIds,cooks,details,proposal.days.toSortedMap(),warnings.sorted())).hash
        if (confirmation!=null && confirmation!=digest) conflict("INPUT_CHANGED")
        val edit=Edit(removed.toList(),added.map { it.copy(id=UUID.randomUUID()) },proposal.days,predecessors,proposal.shuffle,
            proposal.days.keys.associateWith { input.targets[it] })
        if (warnings.isNotEmpty() && confirmation==null)
            return finish(ChangeResult(plan,revision,ChangeResult.Status.PROPOSAL,oldIds,cooks,details,warnings.sorted(),
                confirmationDigest=digest),edit)
        if (kind=="UNDO" && added.any { it.status=="CANCELLED" }) conflict("UNDO_UNAVAILABLE")
        val fresh=sources.context(a.period,s.job.duty,a.jwt)
        if(fresh.contextDigest!=input.digest) conflict("INPUT_CHANGED")
        return finish(ChangeResult(plan,revision+1,ChangeResult.Status.APPLIED,oldIds,cooks,details,warnings.sorted(),
            changeId=UUID.randomUUID()),edit,snapshots)
    }
}
