package com.cookie.meal_planner.transport

import com.cookie.meal_planner.domain.*
import com.cookie.meal_planner.generated.api.PlanChangesApi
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
import java.util.UUID

/** Slot types and order belong to the published week. Always use today's safety constraints. */
internal fun WeekInput.forEdit(plan: CurrentPlan): WeekInput =
    copy(template=plan.publishedTemplate ?: template)

private data class Choice(val option: MealPlanAlternative,val card: PlanningCard,val score: Double)

/** Read only what this edit needs, pinning every Recipe response to the same catalogue revision. */
private class EditCatalog(private val load: (UUID?)->Pool) {
    private val byRecipe=mutableMapOf<UUID?,Pool>()
    val revision get()=byRecipe.values.firstOrNull()?.revision

    fun fetch(recipe: UUID?=null): Pool = byRecipe.getOrPut(recipe) {
        val page=load(recipe)
        if (revision!=null && page.revision!=revision) conflict("INPUT_CHANGED")
        page
    }
}

private class Inputs(val context: PlannerContext, val week: WeekInput, val catalog: EditCatalog) {
    val today = context.calendar.openDay
    val closes = context.calendar.nextBoundary
    val preferencesRevision = context.preferences.revision
    val digest = context.contextDigest
}
private data class Proposal(val entries: List<Entry>,
                            val retry: Set<UUID> = emptySet(),val shuffles: List<Pair<Entry,UUID>> = emptyList())

@Controller
@ConditionalOnProperty(name=["cookie.meal-planner.mode"],havingValue="api",matchIfMissing=true)
internal class PlanChangesController(
    private val nutrition:com.cookie.meal_planner.application.NutritionPlanningPort?,
    private val preferences: PlannerPreferences,
    private val repo: PlanChangeRepository, private val commands: PlannerCommands, private val access: PlanningAccess,
    private val sources: PlanningSources,private val mapper: ObjectMapper,private val clock: Clock,
): PlanChangesApi {
    private fun <T:Any> ok(value:T) = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value)
    private fun selection(card: PlanningCard)=mapper.convertValue(card.selection,RecipeSelection::class.java)

    private fun inputs(a: Access,s: CurrentPlan,budget: AttemptBudget): Inputs {
        val ctx=sources.context(a.period,s.job.duty,a.jwt)
        val week=ctx.week().forEdit(s)
        val catalog=EditCatalog { id -> sources.candidates(a.period,s.job.duty,week,budget,a.jwt,id) }
        return Inputs(ctx,week,catalog)
    }

    private fun choices(s: CurrentPlan,slot: Slot,old: Entry?,input: Inputs,pool: Pool,manual: Boolean): List<Choice> {
        val others=s.items.filter { it.day==slot.day && it.id!=old?.id }.fold(Nutrition.ZERO) { sum,row ->
            sum+row.estimate()
        }
        val prev=old?.estimate() ?: Nutrition.ZERO
        val same=if (old==null) emptyList() else s.items.filter { it.cook==old.cook }
        val day=input.week.days[slot.day]
        if (day.date<input.today || day.skip) return emptyList()
        return pool.cards.values.flatMap { raw ->
            val card=raw.domain()
            if (card.digest==old?.card?.digest || slot.meal !in card.meals ||
                !card.eligible(input.week,manual))
                return@flatMap emptyList()
            card.wholeSizes.map { h ->
                val row=Allocation(slot,card,h)
                val total=others+row.nutrition
                val delta=row.nutrition.values.zip(prev.values) { x,y -> (x-y).toPlainString() }
                val warnings=buildList {
                    if (!day.accepts(total)) add("OUTSIDE_TARGETS")
                    if (s.items.any { it.id!=old?.id && it.card.recipeId==card.recipeId }) add("REPEATED_RECIPE")
                    if (card.discouraged) add("DO_NOT_RECOMMEND")
                    if (old!=null && same.size>1 && !old.started) add("SHARED_COOK")
                    if (old?.started==true || same.size>1) add("RELEASED_PORTION")
                }
                val totals=total.values.map { it.toPlainString() }
                val option=MealPlanAlternative(raw.recipe.title,selection(raw),card.digest,(h/2).toString(),h/2,
                    PlanNutritionDelta(delta[0],delta[1],delta[2],delta[3],delta[4]),
                    RecipeNutrition(totals[0],totals[1],totals[2],totals[3],totals[4]),
                    day.accepts(total),listOfNotNull(old?.id),listOfNotNull(old?.cook),
                    warnings.isNotEmpty(),warnings,amount=card.amount(h).toPlainString(),unit=card.unit.name,
                    portionPolicy=raw.portionPolicy)
                Choice(option,raw,CandidateRanking.priority(input.week,row))
            }
        }.sortedWith(compareBy<Choice> { !it.option.withinTargets }.thenBy { it.score }.thenBy { it.option.selectionDigest })
    }

    private fun Choice.personal()=option.warnings.none {
        it in setOf("OUTSIDE_TARGETS","REPEATED_RECIPE","DO_NOT_RECOMMEND")
    }

    override fun listMealPlanAlternatives(planId: UUID,itemId: UUID,alternativeQuery: AlternativeQuery) =
        alternatives(planId,alternativeQuery) { state ->
            val item=state.find(itemId)
            Slot(item.day,item.meal) to item
        }

    override fun listEmptyMealSlotAlternatives(planId: UUID,date: LocalDate,mealType: String,alternativeQuery: AlternativeQuery) =
        alternatives(planId,alternativeQuery) { state ->
            val day=state.days.indexOfFirst { it.date==date }
            require(day>=0)
            Slot(day,Meal.valueOf(mealType)) to null
        }

    private fun alternatives(planId: UUID,query: AlternativeQuery,
                             target: (CurrentPlan)->Pair<Slot,Entry?>): ResponseEntity<AlternativePage> {
        val a=access.authenticate()
        val state=access.transact(a) { repo.load(a,planId,query.expectedRevision) }
        val (slot,row)=target(state)
        val budget=AttemptBudget()
        val input=inputs(a,state,budget)
        val day=input.week.days[slot.day]
        if (row==null) {
            require(slot.meal in input.week.template)
            if (day.date<input.today) conflict("DAY_CLOSED")
            if (day.skip) conflict("DAY_UNAVAILABLE")
            if (state.items.any { it.day==slot.day && it.meal==slot.meal }) conflict("SLOT_OCCUPIED")
        }
        val scope=row?.id?.toString() ?: "empty:${day.date}:${slot.meal}"
        val page=sources.search(a.period,state.job.duty,input.week,budget,a.jwt,query.explicitRecipeId,
            query.titleContains,query.cursor,"$planId:${state.revision}:$scope:${input.digest}",slot.meal)
        val found=choices(state,slot,row,input,page,manual=true)
        access.transact(a) {
            repo.version(a.account,planId,state.revision)
            preferences.checkRevision(a.account,input.preferencesRevision)
            if (clock.instant()>=input.closes)
                conflict("INPUT_CHANGED")
        }
        return ok(AlternativePage(personal=found.filter { it.personal() && it.card.domain().eligible(input.week) }.take(20).map { it.option },
            search=found.map { it.option },truncated=page.nextCursor!=null,revision=state.revision,nextCursor=page.nextCursor))
    }

    private fun selected(op: AllocationAdjustment,input: Inputs,day: Int,meal: Meal,id: UUID): Entry {
        val wanted=requireNotNull(op.selection)
        val halves=PlanChanges.halves(requireNotNull(op.servingCount),19998)
        require(halves%2==0)
        val card=input.catalog.fetch(wanted.recipeId).cards.values.singleOrNull { selection(it)==wanted }
            ?: conflict("RECIPE_UNAVAILABLE")
        if (!card.domain().permits(halves)) conflict("RECIPE_UNAVAILABLE")
        val cook=UUID.randomUUID()
        return Entry(id,day,input.week.template.indexOf(meal),meal,halves,cook,cook,"PLANNED",halves/2,card)
    }

    override fun skipMealPlanItem(planId: UUID,itemId: UUID,idempotencyKey: UUID,planItemSkipInput: PlanItemSkipInput)
        : ResponseEntity<PlanItemSkipResult> {
        val a=access.authenticate()
        val cmd=commands.intent(a.account,idempotencyKey,"SKIP",listOf(planId,itemId,planItemSkipInput))
        val (receipt,state)=access.transact(a) {
            val prior=commands.replay(cmd,PlanItemSkipResult::class.java)
            prior to if (prior==null) repo.load(a,planId,planItemSkipInput.expectedRevision) else null
        }
        if (receipt!=null) return ok(receipt)
        val current=requireNotNull(state)
        val item=current.find(itemId)
        val context=sources.context(a.period,current.job.duty,a.jwt)
        val day=context.days[item.day]
        if (day.closed || day.localDate<context.calendar.openDay) conflict("DAY_CLOSED")
        if (day.travelSkipped) conflict("DAY_UNAVAILABLE")
        val facts=nutrition?.day(a.account,day.localDate,listOf(item.id),a.jwt)
            ?: throw com.cookie.meal_planner.MealPlannerFailure("NUTRITION_UNAVAILABLE",503)
        if (item.id in facts.protected) conflict("ALREADY_EATEN")
        return ok(access.transact(a,true) {
            commands.replay(cmd,PlanItemSkipResult::class.java)?.let { return@transact it }
            if (clock.instant()>=context.calendar.nextBoundary) conflict("INPUT_CHANGED")
            commands.save(cmd,repo.skip(a.account,current,item))
        })
    }

    override fun changeMealPlanAllocations(planId: UUID,idempotencyKey: UUID,allocationChangeInput: AllocationChangeInput) =
        change(planId,allocationChangeInput.expectedRevision,idempotencyKey,"ALLOCATE",allocationChangeInput,
            allocationChangeInput.confirmationDigest) { s,input ->
            require(allocationChangeInput.changes.size in 1..28)
            val rows=s.items.associateBy { it.id }.toMutableMap()
            val retries=mutableSetOf<UUID>()
            val shuffles=mutableListOf<Pair<Entry,UUID>>()
            // Stage explicit edits first. Resolve shuffles in a stable order even if the request is reordered.
            val (automatic,explicit)=allocationChangeInput.changes.partition { it.action==AllocationAdjustment.Action.SHUFFLE }
            for (op in explicit+automatic.sortedBy { it.itemId }) {
                val action=op.action.value
                require((op.selection!=null)==(action=="REPLACE" || action=="ADD"))
                if (action=="ADD" || action=="MOVE") {
                    val day=s.days.indexOfFirst { it.date==op.date }
                    val meal=Meal.valueOf(requireNotNull(op.mealType).value)
                    require(day>=0 && meal in input.week.template)
                    if (input.week.days[day].date<input.today) conflict("DAY_CLOSED")
                    if (input.week.days[day].skip) conflict("DAY_UNAVAILABLE")
                    if (action=="ADD") {
                        require(op.itemId==null)
                        val id=UUID.randomUUID()
                        rows[id]=selected(op,input,day,meal,id)
                    } else {
                        require(op.servingCount==null)
                        val old=rows[requireNotNull(op.itemId)] ?: missing()
                        if (old.status=="CANCELLED" && input.context.days[old.day].travelSkipped) conflict("DAY_UNAVAILABLE")
                        rows[old.id]=old.copy(day=day,meal=meal,position=input.week.template.indexOf(meal))
                    }
                    continue
                }
                require(op.date==null && op.mealType==null)
                val row=rows[requireNotNull(op.itemId)] ?: missing()
                if (s.days[row.day].date<input.today) conflict("DAY_CLOSED")
                if (row.status=="CANCELLED" && input.week.days[row.day].skip) conflict("DAY_UNAVAILABLE")
                when(action) {
                    "REPLACE","SHUFFLE" -> {
                        if (input.week.days[row.day].skip) conflict("DAY_UNAVAILABLE")
                        if (action=="REPLACE") {
                            val next=selected(op,input,row.day,row.meal,row.id)
                            require(next.card.digest!=row.card.digest)
                            rows[row.id]=next.copy(position=row.position)
                        } else {
                            require(op.servingCount==null)
                            val staged=s.copy(items=rows.values.toList())
                            // choices reads each neighbouring serving's nutrition before final batch validation.
                            if (staged.items.any { it.day==row.day && !it.card.permits(it.halves) }) conflict("RECIPE_UNAVAILABLE")
                            val options=choices(staged,Slot(row.day,row.meal),row,input,input.catalog.fetch(),manual=false)
                                .filter { it.personal() }
                            // Confirmations have a new command key. A given slot and revision must still choose the same dish.
                            val picked=PlanChanges.shuffle(options.map { it.card.selection.recipeId },s.options(row),
                                row.id.leastSignificantBits xor s.revision)
                            val choice=options.firstOrNull { it.card.selection.recipeId==picked } ?: return@change null
                            val id=UUID.randomUUID()
                            val count=choice.option.requestedCookServings
                            rows[row.id]=row.copy(cook=id,family=id,raw=choice.card,status="PLANNED",
                                ordered=count,halves=count*2,skipped=false,actual=null,completed=null,total=null)
                            shuffles+=row to choice.card.selection.recipeId
                        }
                    }
                    "RESIZE" -> {
                        val h=PlanChanges.halves(requireNotNull(op.servingCount),19998)
                        if (!row.card.permits(h)) conflict("RECIPE_UNAVAILABLE")
                        rows[row.id]=row.copy(halves=h)
                    }
                    "REMOVE","RETRY_COOK" -> {
                        require(op.servingCount==null)
                        if (action=="REMOVE") rows.remove(row.id)
                        else { require(row.status=="CANCELLED"); retries.add(row.cook) }
                    }
                    else -> throw IllegalArgumentException()
                }
            }
            // Growing a shared batch would invalidate the IDs already handed to other meals.
            // Quote the edited allocations as a separate cook and require confirmation below.
            for (group in rows.values.groupBy { it.cook }.values) {
                val row=group.first()
                if (row.status!="PLANNED" || group.none { it in s.items }) continue
                val sum=group.sumOf { it.halves }
                if (sum<=row.ordered*2 || sum%2!=0 || sum>19998) continue
                val edited=group.filterNot { it in s.items }
                // Quote a correction against the real cook when the split itself is fractional.
                if (edited.sumOf { it.halves }%2!=0) continue
                val separate=UUID.randomUUID()
                for (entry in edited) {
                    rows[entry.id]=entry.copy(cook=separate,family=separate)
                }
            }
            Proposal(rows.values.toList(),retries,shuffles)
        }

    override fun undoMealPlanChange(planId: UUID,changeId: UUID,idempotencyKey: UUID,undoInput: UndoInput) =
        change(planId,undoInput.expectedRevision,idempotencyKey,"UNDO",listOf(changeId,undoInput),undoInput.confirmationDigest,undoId=changeId) { s,input ->
            val undo=requireNotNull(s.undo)
            if (undo.before.any { it.status=="CANCELLED" || input.context.days[it.day].travelSkipped })
                conflict("UNDO_UNAVAILABLE")
            Proposal(s.items.filterNot { it.id in undo.after }+undo.before)
        }

    private fun change(plan: UUID,revision: Long,key: UUID,kind: String,body: Any,confirmation: String?,
                       undoId: UUID?=null,prepare: (CurrentPlan,Inputs)->Proposal?): ResponseEntity<ChangeResult> {
        val a=access.authenticate()
        val cmd=commands.intent(a.account,key,kind,listOf(plan,revision,body))
        val (prior,state)=access.transact(a) {
            val receipt=commands.replay(cmd,ChangeResult::class.java)
            receipt to if (receipt==null) repo.load(a,plan,revision,undoId) else null
        }
        if (prior!=null) return ok(prior)
        val s=requireNotNull(state)
        val budget=AttemptBudget()
        val input=inputs(a,s,budget)
        fun finish(result: ChangeResult?=null,edit: Edit?=null,snapshots: Map<UUID,Composition> = emptyMap(),
                   warnings: List<String> = emptyList(),presentation:PlanPresentation?=null) =
            ok(access.transact(a,true) {
                commands.replay(cmd,ChangeResult::class.java)?.let { return@transact it }
                preferences.checkRevision(a.account,input.preferencesRevision)
                if (clock.instant()>=input.closes) conflict("INPUT_CHANGED")
                if (result==null) {
                    budget.check()
                    commands.save(cmd,repo.save(a.account,s,requireNotNull(edit),kind,snapshots,warnings,
                        requireNotNull(presentation)))
                } else {
                    repo.version(a.account,plan,revision)
                    commands.save(cmd,result)
                }
            })
        val proposal=prepare(s,input) ?: return finish(ChangeResult(plan,revision,ChangeResult.Status.NO_ALTERNATIVE,
            emptyList(),emptyList(),emptyList(),emptyList()))
        val entries=proposal.entries
        if (entries.distinctBy { it.day to it.position }.size!=entries.size ||
            entries.distinctBy { it.day to it.meal }.size!=entries.size) conflict("SLOT_OCCUPIED")
        val removed=(s.items-entries.toSet()).toMutableSet()
        val added=(entries-s.items.toSet()).toMutableSet()
        val touched=(removed+added).map { it.cook }.toSet()+proposal.retry
        require(touched.isNotEmpty())
        val predecessors=mutableMapOf<UUID,UUID>()
        val warnings=mutableSetOf<String>()
        val snapshots=mutableMapOf<UUID,Composition>()
        val corrections=mutableListOf<AllocationAdjustment>()
        val pins=mutableListOf<Entry>()
        for (id in touched) {
            val retry=id in proposal.retry
            // A retry gets a new identity. Leave historical assignments on the cancelled cook.
            fun included(item: Entry) = item.cook==id && (!retry || !input.week.days[item.day].skip)
            val original=s.items.filter(::included)
            val group=entries.filter(::included)
            if (group.isEmpty()) {
                if (original.any { it.started }) warnings.add("RELEASED_PORTION")
                continue
            }
            val row=group.first()
            val old=original.firstOrNull()
            val detachOnly=group.size<original.size && original.containsAll(group)
            if (row.status=="CANCELLED" && !retry && !detachOnly) conflict("COOK_CANCELLED")
            val card=row.card
            if (!card.eligible(input.week,true)) conflict("RECIPE_UNAVAILABLE")
            if (row.status=="CANCELLED" && !retry) {
                // Detaching a portion does not resize or revive the cancelled batch.
                warnings.add("SHARED_COOK")
                pins.add(row)
                continue
            }
            // A late completion can postdate a closed slot. It still counts against yield below.
            val distribution=if (row.completed!=null && detachOnly)
                group.filter { s.days[it.day].date>=input.today } else group
            if (!PlanChanges.distribution(distribution.map { it.serving },input.week,row.completed))
                conflict(if (row.completed!=null) "STORAGE_WINDOW_EXCEEDED" else "RECIPE_UNAVAILABLE")
            val unchanged=group.filter { it in original }
            val total=group.sumOf { it.halves }
            val edited=total-unchanged.sumOf { it.halves }
            val shared=!retry && row.status=="PLANNED" && unchanged.isNotEmpty()
            val keepScale=shared && (detachOnly || total<=row.ordered*2 && total%2==0)
            val fractionalSplit=shared && total>row.ordered*2 && edited%2!=0
            val batch=if (fractionalSplit) null else PlanChanges.batch(row.ordered,row.started || keepScale,group.map { it.halves })
            if (batch==null) {
                val affected=removed.toList()
                if ((affected+added).any { s.days[it.day].date<input.today }) conflict("DAY_CLOSED")
                if (!row.started) for (other in unchanged.filterNot { input.week.days[it.day].skip }) {
                    for (n in card.sizes) {
                        if (n==other.halves) continue
                        val split=unchanged.size>1 && total-other.halves+n>row.ordered*2
                        if (split && (edited+n)%2!=0) continue
                        val sizes=group.map { if(it==other) n else it.halves }
                        if (PlanChanges.batch(row.ordered,false,sizes)==null) continue
                        corrections+=AllocationAdjustment(AllocationAdjustment.Action.RESIZE,itemId=other.id,
                            servingCount=n.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString())
                    }
                }
                return finish(ChangeResult(plan,revision,ChangeResult.Status.CORRECTION_REQUIRED,
                    original.map { it.id },listOf(id),emptyList(),listOf(PlanChanges.batchCorrection(row.started,group.map { it.halves })),
                    corrections=corrections),Edit(affected,added.toList()))
            }
            val recreate=old==null || batch.replaceCook || retry
            // An unchanged assignment remains bound to its reviewed publication, even after archival.
            if (!recreate) pins.add(row)
            if (keepScale) {
                if (batch.releasedHalves>0) warnings.addAll(listOf("SHARED_COOK","RELEASED_PORTION"))
                continue
            }
            if (row.started) {
                val amount=group.sumOf { card.amount(it.halves) }
                if (row.actual!=null && amount>row.actual) conflict("YIELD_EXCEEDED")
                if (batch.releasedHalves>0) warnings.add("RELEASED_PORTION")
                continue
            }
            if (original.size>1 && original.size!=group.size) warnings.add("SHARED_COOK")
            if (!recreate) continue
            // A manual selection can be discouraged or outside the bounded recommendation pool.
            val pool=input.catalog.fetch(card.recipeId)
            val verified=pool.cards[card.digest] ?: conflict("RECIPE_UNAVAILABLE")
            if (verified.reviewDigest!=card.review || verified.selection!=row.raw.selection ||
                verified.portionPolicy!=row.raw.portionPolicy || !verified.domain().eligible(input.week,true)) conflict("RECIPE_UNAVAILABLE")
            if (old!=null && original.size>1) warnings.add("SHARED_COOK")
            val newId=UUID.randomUUID()
            if (old!=null || row.status in setOf("REMOVED","SUPERSEDED")) predecessors[newId]=id
            val current=verified.domain()
            if (group.any { !current.permits(it.halves) } || current.nutrition!=card.nutrition ||
                current.servingSize!=card.servingSize || current.unit!=card.unit) conflict("RECIPE_UNAVAILABLE")
            val pattern=CookPattern(current,group.map { Allocation(Slot(it.day,it.meal),current,it.halves) })
            val exact=sources.exact(a.period,s.job.duty,pool,Menu(listOf(pattern)),budget,a.jwt)
                ?: conflict("RECIPE_UNAVAILABLE")
            snapshots[newId]=exact.snapshots.getValue(card.digest)
            removed.addAll(original)
            added.removeAll(group.toSet())
            added.addAll(group.map { it.copy(cook=newId,status="PLANNED",ordered=batch.ordered,raw=verified) })
        }
        if ((removed+added).any { s.days[it.day].date<input.today }) conflict("DAY_CLOSED")
        val relevant=(removed+added).map { it.day }.toSet()
        for (index in relevant) {
            val total=entries.filter { it.day==index }.fold(Nutrition.ZERO) { sum,row -> sum+row.estimate() }
            if (!input.week.days[index].accepts(total)) warnings.add("OUTSIDE_TARGETS")
        }
        if (added.any { row -> entries.any { it.card.recipeId==row.card.recipeId && it.family!=row.family } })
            warnings.add("REPEATED_RECIPE")
        if (added.any { it.raw.recipe.preference=="DO_NOT_RECOMMEND" }) warnings.add("DO_NOT_RECOMMEND")
        val oldIds=removed.map { it.id }.sorted()
        val cooks=removed.map { it.cook }.distinct().sorted()
        val details=added.sortedWith(compareBy<Entry> { it.day }.thenBy { it.position }).map {
            PlanAdjustmentDetail(date=s.days[it.day].date,mealType=it.meal.name,
                servingCount=it.halves.toBigDecimal().divide(java.math.BigDecimal.TWO).toPlainString(),
                selection=selection(it.raw),requestedCookServings=it.ordered,itemId=it.id.takeIf(oldIds::contains))
        }
        val digest=commands.intent(a.account,key,"proposal",listOf(plan,revision,kind,input.digest,input.catalog.revision,
            oldIds,cooks,details,warnings.sorted())).hash
        if (confirmation!=null && confirmation!=digest) conflict("INPUT_CHANGED")
        val edit=Edit(removed.toList(),added.map { it.copy(id=UUID.randomUUID()) },predecessors,proposal.shuffles)
        if (warnings.isNotEmpty() && confirmation==null) {
            if (pins.isNotEmpty() && PinChecks(sources).check(a,s,pins).values.any { !it }) conflict("RECIPE_REVOKED")
            return finish(ChangeResult(plan,revision,ChangeResult.Status.PROPOSAL,oldIds,cooks,details,warnings.sorted(),
                confirmationDigest=digest),edit)
        }
        if (kind=="UNDO" && added.any { it.status=="CANCELLED" }) conflict("UNDO_UNAVAILABLE")
        val presentation=sources.forChange(a,s,edit,input.digest)
        return finish(edit=edit,snapshots=snapshots,warnings=warnings.sorted(),presentation=presentation)
    }
}
