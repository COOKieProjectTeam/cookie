package com.cookie.recipe.domain

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class SelectionCalculatorTest {
    private val group = Group(UUID.randomUUID(),"Основа")
    private val extra = Group(UUID.randomUUID(),"Начинка")
    private fun line(q: String, kcal: String) = Line(UUID.randomUUID(),group.groupId,UUID.randomUUID(),UUID.randomUUID(),
        "Рис","DRY","G",q,null,nutrientNames.associateWith { kcal },emptyList(),"FIXED",null,null)
    private fun variant(vararg lines: Line) = Variant(UUID.randomUUID(),"Original",true,Output("6","SERVING"),
        Output("1","SERVING"),listOf(group,extra),emptyList(),lines.toList(),emptyList(),listOf(Step("Cook",emptyList())))
    private fun Variant.selection() = Selection(UUID.randomUUID(),1,variantId)

    @Test fun exactScaleAndPreparedAmount() {
        val pepper = line("180","0").copy(groupId=extra.groupId,mode="OPTIONAL",control=Control("5","60","5"))
        val rice = line("300","350").copy(prepared="700")
        val dish = variant(rice,pepper)
        val resolver = RecipeResolver(dish)
        val input = dish.selection().copy(quantitySteps=listOf(QuantityStep(pepper.lineId,2)))
        val batch = resolver.resolve(input)
        check(batch.nutritionTotal["calories"]=="1050.000")
        check(batch.purchases(setOf(extra.groupId)).single().input.display()=="300")
        check(batch.lines.first().prepared!!.display()=="700")
        for (n in 1..100) check(resolver.resolve(input,n).lines.last().input.display()==(40*n).toString())
        assertThrows<IllegalArgumentException> { resolver.resolve(input.copy(excludedLineIds=listOf(pepper.lineId))) }
    }

    @Test fun roundingIsPerLine() {
        val a = line("1","0.05")
        val dish = variant(a,a.copy(lineId=UUID.randomUUID()))
        check(RecipeResolver(dish).validate(dish.selection()).nutritionTotal["calories"]=="0.002")
        check(ExactAmount.of(1.toBigDecimal(),6,"G").denominator==6)
        check(dish.copy(output=Output("12","PIECE"),serving=Output("2","PIECE")).base()==6)
        val maximum = variant(*Array(100) { line("1000000","1000000") })
        check(RecipeResolver(maximum).validate(maximum.selection()).nutritionTotal["calories"]=="1000000000000.000")
        assertThrows<IllegalArgumentException> { RecipeResolver(maximum.copy(lines=maximum.lines+line("1","1"))).validate(maximum.selection()) }
    }

    @Test fun equivalentChoicesAndDependentSteps() {
        val id = UUID.randomUUID()
        val milk = line("50","70").copy(mode="CHOICE",choiceId=id)
        val oat = milk.copy(lineId=UUID.randomUUID(),allergens=listOf("GLUTEN"))
        val dish = variant(milk,oat).copy(choices=listOf(Choice(id,"Liquid",1,1,listOf(milk.lineId))),
            steps=listOf(Step("Milk", listOf(milk.lineId)),Step("Oats",listOf(oat.lineId))))
        val resolver = RecipeResolver(dish)
        val original = dish.selection()
        val selected = resolver.validate(original)
        check(resolver.resolve(original.copy(choiceSelections=listOf(ChoiceSelection(id,listOf(milk.lineId)))))==selected)
        val changed = resolver.resolve(original.copy(choiceSelections=listOf(ChoiceSelection(id,listOf(oat.lineId)))))
        check(changed.steps==listOf("Oats") && changed.allergens==listOf("GLUTEN"))
    }
}
