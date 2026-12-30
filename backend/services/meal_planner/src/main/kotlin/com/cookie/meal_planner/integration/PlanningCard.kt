package com.cookie.meal_planner.integration

import com.cookie.meal_planner.generated.model.PlannerPortionPolicy
import com.cookie.recipe.client.generated.model.RecipeCandidate
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/** Keep the reviewed policy with the candidate even when reading an older Recipe client model. */
data class PlanningCard(val recipe: RecipeCandidate, val portionPolicy: PlannerPortionPolicy?) {
    val selection get()=recipe.selection
    val reviewDigest get()=recipe.reviewDigest

    private val candidate=recipe.domain(portionPolicy?.grid(recipe.serving.unit.value,recipe.serving.value.toBigDecimal()))
    init {
        val keys=candidate.sizes.map { it.toString() }.toSet()
        if (portionPolicy!=null) {
            require(keys==recipe.allocations.keys && candidate.sizes.toSet()==candidate.planningGrid)
        } else {
            // Before variant policies only keys 1..4 were meaningful.
            require(recipe.allocations.keys.all { it in setOf("1","2","3","4") })
        }
    }

    fun domain()=candidate

    fun snapshot(mapper:ObjectMapper):ObjectNode = mapper.valueToTree<ObjectNode>(recipe).apply {
        if (portionPolicy!=null) set("portionPolicy",mapper.valueToTree(portionPolicy))
    }
}

private val decimal=Regex("[0-9]{1,7}([.][0-9]{1,6})?")
private val units=setOf("SERVING","PIECE","G","ML","SLICE","PLATE","LADLE","GLASS","SPOON")

private fun String.quantity():BigDecimal {
    require(matches(decimal))
    return toBigDecimal().also { require(it.signum()>0 && it<=1000000.toBigDecimal()) }
}

/** Translate primary units to half-serving vector keys exactly. No interpolation or rounding. */
internal fun PlannerPortionPolicy.grid(output:String,serving:BigDecimal):Set<Int> {
    require(version==1 && measures.size in 1..9 && measures.distinctBy { it.unit }.size==measures.size)
    val byUnit=measures.associateBy { it.unit }
    for (measure in measures) {
        require(measure.unit in units)
        val factor=measure.unitsPerServing.quantity()
        measure.inputStep.quantity()
        if (measure.unit=="SERVING") require(factor.compareTo(BigDecimal.ONE)==0)
    }
    if (output=="PIECE") require(byUnit.getValue("PIECE").unitsPerServing.quantity().compareTo(serving)==0)
    val primary=byUnit.getValue(primaryUnit)
    val factor=primary.unitsPerServing.quantity()
    val increment=primary.inputStep.quantity()
    require(defaultAmount.quantity().remainder(increment).signum()==0)
    var value=planning.min.quantity()
    val max=planning.max.quantity()
    val step=planning.step.quantity()
    val keys=linkedSetOf<Int>()
    while (true) {
        require(keys.size<32 && value<=max && value.remainder(increment).signum()==0)
        val halves=(value*BigDecimal.TWO).divide(factor).intValueExact()
        require(halves in 1..19998 && keys.add(halves))
        if (output=="PIECE") require(halves%2==0 || serving.intValueExact()%2==0)
        if (value.compareTo(max)==0) return keys
        value+=step
    }
}
