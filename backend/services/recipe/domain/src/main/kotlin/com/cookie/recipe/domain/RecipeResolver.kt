package com.cookie.recipe.domain

import java.math.BigDecimal
import java.math.RoundingMode.HALF_UP
import java.util.UUID

data class Output(val value: String, val unit: String) {
    fun actualAmount(): BigDecimal {
        require(value.matches(Regex("""[0-9]{1,10}(\.[0-9]{1,20})?""")))
        val amount = value.toBigDecimal().stripTrailingZeros()
        require(amount.signum()>0 && amount.scale()<=6 && (unit=="SERVING" || (unit=="PIECE" && amount.scale()<=0)))
        return amount
    }

    fun amount(): BigDecimal = decimal(value, true).also {
        require(unit == "SERVING" || (unit == "PIECE" && it.scale() <= 0))
    }
}

data class Selection(
    val recipeId: UUID, val recipeVersion: Long, val variantId: UUID,
    val excludedLineIds: List<UUID> = emptyList(),
    val choiceSelections: List<ChoiceSelection> = emptyList(),
    val quantitySteps: List<QuantityStep> = emptyList(),
)
data class ChoiceSelection(val choiceId: UUID, val lineIds: List<UUID>)
data class QuantityStep(val lineId: UUID, val steps: Int)
data class Group(val groupId: UUID, val name: String)
data class Choice(val choiceId: UUID, val label: String, val min: Int, val max: Int, val defaultLineIds: List<UUID>)
data class Control(val minPerServing: String, val maxPerServing: String, val stepPerServing: String)
data class Rule(val type: String, val left: UUID, val right: UUID)
data class Step(val text: String, val requiresAll: List<UUID>)
data class Line(
    val lineId: UUID, val groupId: UUID, val ingredientId: UUID, val profileId: UUID,
    val name: String, val state: String, val unit: String, val amount: String, val prepared: String?,
    val nutritionPer100: Map<String,String>, val allergens: List<String>,
    val mode: String, val choiceId: UUID?, val control: Control?,
)
data class Variant(
    val variantId: UUID, val label: String, val default: Boolean, val output: Output, val serving: Output,
    val groups: List<Group>, val choices: List<Choice>, val lines: List<Line>, val rules: List<Rule>, val steps: List<Step>,
    val yieldPrompt: String = "NONE",
    val portionPolicy: PortionPolicy? = null,
) {
    fun base(): Int {
        require(yieldPrompt == "NONE" || (yieldPrompt == "COUNT" && output.unit == "PIECE"))
        require(output.unit == serving.unit && (serving.unit != "SERVING" || serving.amount().compareTo(BigDecimal.ONE)==0))
        portionPolicy?.planningHalves(serving)
        val value = output.amount().divideAndRemainder(serving.amount())
        require(value[1].signum()==0 && value[0] <= BigDecimal("9999"))
        return value[0].intValueExact().also { require(it > 0) }
    }
}

/** numerator / denominator is authoritative. display is never used for arithmetic. */
data class ExactAmount(val numerator: String, val denominator: Int, val unit: String) {
    fun nutrient(per100: String) = decimal(per100).multiply(numerator.toBigDecimal())
        .divide((denominator*100).toBigDecimal(),3,HALF_UP)
    fun display() = numerator.toBigDecimal().divide(denominator.toBigDecimal(),6,HALF_UP).stripTrailingZeros().toPlainString()

    companion object {
        fun of(n: BigDecimal, d: Int, unit: String): ExactAmount {
            // Source quantities are bounded in decimal(). Scaling a valid input can exceed that bound.
            require(n.signum() > 0 && d > 0)
            val stripped = n.stripTrailingZeros()
            // Negative scale would drop powers of ten (e.g. 300 becomes 3E+2).
            val integer = stripped.setScale(maxOf(0, stripped.scale())).unscaledValue()
            val factor = integer.gcd(d.toBigInteger()).toInt()
            return ExactAmount(stripped.divide(factor.toBigDecimal()).stripTrailingZeros().toPlainString(), d/factor, unit)
        }
    }
}

data class ResolvedLine(
    val lineId: UUID, val groupId: UUID, val ingredientId: UUID, val profileId: UUID, val name: String, val state: String,
    val input: ExactAmount, val prepared: ExactAmount?, val nutritionPer100: Map<String,String>, val allergens: List<String>,
    val sourceType: String = "RECIPE_INGREDIENT",
)
data class Composition(
    val selection: Selection, val baseServings: Int, val requestedServings: Int, val basisYield: Output, val serving: Output,
    val groups: List<Group>, val lines: List<ResolvedLine>, val steps: List<String>, val allergens: List<String>,
    val nutritionTotal: Map<String,String>,
    val portionPolicy: PortionPolicy? = null,
) {
    fun purchases(availableGroups: Set<UUID>): List<ResolvedLine> {
        require(groups.map { it.groupId }.containsAll(availableGroups))
        return lines.filterNot { it.groupId in availableGroups }
    }
}

private fun <T> List<T>.unique() = toSet().also { require(size == it.size) }
private fun List<UUID>.ordered() = sortedBy { it.toString() }

class ChoiceBudgetExceeded : IllegalArgumentException("CHOICE_BUDGET_EXCEEDED")

class RecipeResolver(private val variant: Variant) {
    private val lines = variant.lines.associateBy { it.lineId }
    private val options = variant.lines.groupBy { it.choiceId }
    private val base = variant.base()
    private val b = base.toBigDecimal()

    private fun compatible(enabled: Set<UUID>) = variant.rules.all {
        it.left !in enabled || ((it.right in enabled) == (it.type=="REQUIRES"))
    }

    private fun Line.scaled(k: Int?, n: Int): ResolvedLine {
        var adjusted = decimal(amount,true)
        if (control != null) {
            val step = decimal(control.stepPerServing,true)
            adjusted += b * (k ?: 0).toBigDecimal() * step
            require(adjusted >= decimal(control.minPerServing,true)*b && adjusted <= decimal(control.maxPerServing,true)*b)
        } else require(k==null)
        val quantity = ExactAmount.of(adjusted*n.toBigDecimal(),base,unit)
        val ready = prepared?.let {
            require(control == null)
            ExactAmount.of(decimal(it,true)*n.toBigDecimal(),base,unit)
        }
        return ResolvedLine(lineId,groupId,ingredientId,profileId,name,state,quantity,ready,nutritionPer100,allergens)
    }

    fun resolve(input: Selection, servings: Int = base): Composition {
        require(input.variantId == variant.variantId && servings in 1..9999)
        val excluded = input.excludedLineIds.unique()
        require(excluded.all { lines[it]?.mode=="OPTIONAL" })
        val enabled = variant.lines.filter { it.mode!="CHOICE" && it.lineId !in excluded }.map { it.lineId }.toMutableSet()
        val overrides = input.choiceSelections.associate { it.choiceId to it.lineIds }
        require(overrides.size==input.choiceSelections.size && variant.choices.map { it.choiceId }.containsAll(overrides.keys))
        val changes = variant.choices.mapNotNull { c ->
            val selected = (overrides[c.choiceId] ?: c.defaultLineIds).unique()
            require(selected.size in c.min..c.max && selected.all { lines[it]?.choiceId==c.choiceId })
            enabled.addAll(selected)
            if (selected == c.defaultLineIds.toSet()) null else ChoiceSelection(c.choiceId,selected.toList().ordered())
        }.sortedBy { it.choiceId.toString() }
        require(enabled.size in 1..100 && compatible(enabled))
        val controls = input.quantitySteps.associate { it.lineId to it.steps }
        require(controls.size==input.quantitySteps.size && enabled.containsAll(controls.keys))
        val canonical = input.copy(excludedLineIds=excluded.toList().ordered(),choiceSelections=changes,
            quantitySteps=input.quantitySteps.filter { it.steps!=0 }.sortedBy { it.lineId.toString() })
        val resolved = variant.lines.filter { it.lineId in enabled }.map { it.scaled(controls[it.lineId],servings) }
        val totals = nutrientNames.associateWith { key ->
            resolved.sumOf { it.input.nutrient(it.nutritionPer100.getValue(key)) }.toPlainString()
        }
        val steps = variant.steps.filter { enabled.containsAll(it.requiresAll) }.map { it.text }
        require(steps.isNotEmpty())
        val output = Output((variant.serving.amount()*servings.toBigDecimal()).toPlainString(),variant.serving.unit)
        return Composition(canonical,base,servings,output,variant.serving,variant.groups,resolved,steps,
            resolved.flatMap { it.allergens }.distinct().sorted(),totals,variant.portionPolicy)
    }

    /** Extra means it can be added to the original without removing a selected ingredient. */
    fun availableExtras(original: Composition): List<UUID> {
        val included = original.lines.map { it.lineId }.toSet()
        if (included.size >= 100) return emptyList()
        return variant.choices.filter { choice ->
            options[choice.choiceId].orEmpty().count { it.lineId in included } < choice.max
        }.flatMap { choice ->
            options[choice.choiceId].orEmpty().filter {
                it.lineId !in included && compatible(included + it.lineId)
            }.map { it.ingredientId }
        }.distinct()
    }

    /** Bounded search proves that every offered alternative has a witness. */
    fun validate(selection: Selection): Composition {
        val groups = variant.groups.map { it.groupId }.unique()
        val choices = variant.choices.map { it.choiceId }.unique()
        require(lines.size==variant.lines.size && lines.size in 1..200)
        for (line in variant.lines) {
            require(line.groupId in groups && line.mode in setOf("FIXED","OPTIONAL","CHOICE"))
            require(if (line.mode=="CHOICE") line.choiceId in choices else line.choiceId == null)
            require(line.nutritionPer100.keys == nutrientNames.toSet())
            line.nutritionPer100.values.forEach { decimal(it) }
            line.scaled(null,base)
        }
        variant.steps.forEach { require(lines.keys.containsAll(it.requiresAll.unique())) }
        variant.rules.forEach { require(it.left in lines && it.right in lines && it.left!=it.right) }
        val default = resolve(selection)
        val fixed = variant.lines.filter { it.mode=="FIXED" }.map { it.lineId }.toMutableSet()
        // Unconstrained additions can only enable more steps. For each legal core, the empty
        // extension proves the steps work and the sum of capacities bounds every extension.
        val constrained = variant.rules.flatMap { listOf(it.left, it.right) }.toSet()
        val optional = variant.lines.filter { it.mode == "OPTIONAL" }
        val reachable = optional.filterNot { it.lineId in constrained }.map { it.lineId }.toMutableSet()
        var extraCapacity = reachable.size
        val ranges = variant.choices.mapNotNull { c ->
            val ids = options[c.choiceId].orEmpty().map { it.lineId }
            require(c.min in 0..c.max && c.max in 1..ids.size)
            if (c.min == 0 && ids.none { it in constrained }) {
                // Every member fits alone, even if they cannot all be selected together.
                reachable.addAll(ids)
                extraCapacity += c.max
                null
            } else ids to (c.min..c.max)
        } + optional.filter { it.lineId in constrained }.map { listOf(it.lineId) to (0..1) }
        var bare = false
        var budget = 100000
        fun visit(group: Int, start: Int, selected: Int, extras: Boolean) {
            if (--budget < 0) throw ChoiceBudgetExceeded()
            if (variant.rules.any { it.type=="EXCLUDES" && it.left in fixed && it.right in fixed }) return
            if (group==ranges.size) {
                if (!compatible(fixed)) return
                require(fixed.isNotEmpty() && fixed.size + extraCapacity <= 100 && variant.steps.any { fixed.containsAll(it.requiresAll) })
                reachable.addAll(fixed)
                if (!extras) bare=true
                return
            }
            val (ids,range) = ranges[group]
            if (selected in range) visit(group+1,0,0,extras || (range.first==0 && selected>0))
            if (selected < range.last) for (index in start until ids.size) {
                fixed.add(ids[index])
                visit(group,index+1,selected+1,extras)
                fixed.remove(ids[index])
            }
        }
        visit(0,0,0,false)
        require(bare && reachable==lines.keys)
        return default
    }
}
