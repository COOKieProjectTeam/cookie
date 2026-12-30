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

    @Test fun allocationRoundsExactLinesOnce() {
        val recipe = variant(line("1","1"), line("1","1"))
        val resolver = RecipeResolver(recipe)
        val selection = recipe.selection()
        val vectors = resolver.resolve(selection).allocationNutrition()
        check(vectors.getValue("1")["calories"] == "0.002")
        check(vectors.getValue("2")["calories"] == "0.004")
        check(vectors.getValue("4")["calories"] == "0.006")
        check(resolver.resolve(selection, 9999).allocationNutrition() == vectors)
        val pieces = recipe.copy(output=Output("6","PIECE"), serving=Output("1","PIECE"))
        check(RecipeResolver(pieces).resolve(selection).allocationNutrition().keys == setOf("2","4"))
    }

    @Test fun pieceInputCanUseHalvesWhilePlanningAndCookingKeepWholePieces() {
        val policy = PortionPolicy(1,"PIECE","3",listOf(PortionMeasure("PIECE","1","0.5")),PlanningRange("2","6","1"))
        val recipe = variant(line("600","100")).copy(output=Output("6","PIECE"),serving=Output("1","PIECE"),portionPolicy=policy)
        val composition = RecipeResolver(recipe).resolve(recipe.selection())
        check(composition.portionPolicy == policy)
        val vectors = composition.allocationNutrition()
        check(vectors.keys == setOf("4","6","8","10","12"))
        check(vectors.getValue("8")["calories"] == "400.000")
        check(RecipeResolver(recipe).resolve(recipe.selection(),4).allocationNutrition() == vectors)
        check(policy.copy(defaultAmount="2.5").planningHalves(recipe.serving) == listOf(4,6,8,10,12))
        check(policy.copy(measures=listOf(PortionMeasure("PIECE","2","0.5")))
            .planningHalves(Output("2","PIECE")) == listOf(2,3,4,5,6))
        assertThrows<IllegalArgumentException> { Output("2.5","PIECE").actualAmount() }
        assertThrows<IllegalArgumentException> { policy.copy(planning=PlanningRange("2","6","0.5")).planningHalves(recipe.serving) }
        assertThrows<IllegalArgumentException> { policy.planningHalves(Output("2","PIECE")) }
    }

    @Test fun measuresUseTheVariantServingAndRejectLossyOrUnboundedRanges() {
        val serving = Output("1","SERVING")
        val plate = PortionMeasure("PLATE","1","0.25")
        val ml = PortionMeasure("ML","350","1")
        val policy = PortionPolicy(1,"PLATE","1",listOf(plate,ml),PlanningRange("0.5","2","0.5"))
        val halves = policy.planningHalves(serving)
        check(halves == listOf(1,2,3,4))
        check(policy.copy(primaryUnit="ML",defaultAmount="350",planning=PlanningRange("175","700","175"))
            .planningHalves(serving) == halves)
        for (invalid in listOf(
            policy.copy(version=2), policy.copy(primaryUnit="G"), policy.copy(measures=listOf(plate,plate)),
            policy.copy(measures=listOf(plate,ml.copy(unitsPerServing="0"))),
            policy.copy(measures=listOf(plate,ml.copy(inputStep="0"))),
            policy.copy(measures=listOf(plate,ml.copy(unit="SERVING"))),
            policy.copy(defaultAmount="0.3"), policy.copy(defaultAmount="1000001"),
            policy.copy(planning=PlanningRange("0.25","1","0.25")),
            policy.copy(planning=PlanningRange("1","2","0.75")),
            policy.copy(planning=PlanningRange("2","1","1")),
            policy.copy(planning=PlanningRange("1","33","1")),
            policy.copy(planning=PlanningRange("10000","10000","1")),
        )) assertThrows<IllegalArgumentException> { invalid.planningHalves(serving) }
    }

    @Test fun removingAllOptionalOccurrencesRequiresAReviewedResult() {
        val fixed = line("25", "300")
        val milk = line("50", "80").copy(mode="OPTIONAL", allergens=listOf("MILK"))
        val second = milk.copy(lineId=UUID.randomUUID())
        val recipe = variant(fixed, milk, second)
        val original = recipe.selection()
        val candidate = RecipeResolver(recipe).resolve(original.copy(excludedLineIds=listOf(milk.lineId,second.lineId)))
        val blocked = setOf(milk.ingredientId)
        check(recipe.adaptForPlanning(original,blocked,emptySet(),listOf(original)) == null)
        check(recipe.adaptForPlanning(original,blocked,emptySet(),listOf(candidate.selection)) == candidate)
        val stillUnsafe = recipe.copy(lines=listOf(fixed.copy(allergens=listOf("MILK")),milk,second))
        check(stillUnsafe.adaptForPlanning(original,blocked,setOf("MILK"),listOf(candidate.selection)) == null)
        val distribution = DistributionPolicy(true,48,"REFRIGERATED",listOf("test"),true,1,true)
        val profile = PlanningProfile("reviewed","example",listOf("LUNCH"),"EASY",60,90,true,true,
            emptyList(),emptyList(),emptyList(),distribution)
        profile.verify(candidate)
        assertThrows<IllegalArgumentException> { profile.copy(allergensReviewed=false).verify(candidate) }
        assertThrows<IllegalArgumentException> { profile.verify(RecipeResolver(recipe).resolve(original)) }
        assertThrows<IllegalArgumentException> { distribution.copy(reviewed=false).validate() }
        val start = java.time.Instant.EPOCH
        check(distribution.permits(start,start.plusSeconds(48*3600L)))
        check(!distribution.permits(start,start.plusSeconds(48*3600L+1)))
    }

    @Test fun extrasRespectFreeSlotsRatherThanGroupMinimum() {
        val fruit = UUID.randomUUID()
        val banana = line("60","100").copy(mode="CHOICE",choiceId=fruit)
        val apple = banana.copy(lineId=UUID.randomUUID(),ingredientId=UUID.randomUUID())
        fun extras(max: Int, rules: List<Rule>) : List<UUID> {
            val choice = Choice(fruit,"Fruit",1,max,listOf(banana.lineId))
            val v = variant(line("100","80"),banana,apple).copy(choices=listOf(choice),rules=rules)
            val resolver = RecipeResolver(v)
            return resolver.availableExtras(resolver.validate(v.selection()))
        }
        check(extras(2,emptyList()) == listOf(apple.ingredientId))
        check(extras(1,emptyList()).isEmpty())
        check(extras(2,listOf(Rule("EXCLUDES",banana.lineId,apple.lineId))).isEmpty())
    }

    @Test fun independentOptionalsHaveLinearValidationCost() {
        val base = line("100","73")
        fun checkSize(size: Int) {
            val additions = List(size) { line("1","1").copy(mode="OPTIONAL") }
            val v = variant(base,*additions.toTypedArray()).copy(steps=listOf(Step("Cook",listOf(base.lineId))))
            check(RecipeResolver(v).validate(v.selection()).lines.size==size+1)
        }
        listOf(15,16,99).forEach(::checkSize)
        assertThrows<IllegalArgumentException> { checkSize(100) }
        val c = UUID.randomUUID()
        val ok = line("5","1").copy(mode="CHOICE",choiceId=c)
        val impossible = line("10","1").copy(mode="CHOICE",choiceId=c)
        val v = variant(base,ok,impossible).copy(
            choices=listOf(Choice(c,"Fruit",1,1,listOf(ok.lineId))),
            rules=listOf(Rule("EXCLUDES",base.lineId,impossible.lineId)))
        assertThrows<IllegalArgumentException> { RecipeResolver(v).validate(v.selection()) }
    }

    @Test fun disabledChoiceAdditionsOnlyUseTheirCapacity() {
        val base = line("100","80")
        fun disabled(size: Int, separate: Boolean, capacity: Int = size): Variant {
            val groups = List(if (separate) size else 1) {
                Choice(UUID.randomUUID(),"Toppings",0,if (separate) 1 else capacity,emptyList())
            }
            val additions = List(size) { line("1","1").copy(mode="CHOICE",choiceId=groups[it % groups.size].choiceId) }
            return variant(base,*additions.toTypedArray()).copy(choices=groups,steps=listOf(Step("Cook",listOf(base.lineId))))
        }
        for (separate in listOf(false,true)) {
            for (size in listOf(15,16,99)) {
                val v = disabled(size,separate)
                val resolver = RecipeResolver(v)
                val original = resolver.validate(v.selection())
                check(original.lines.single().lineId == base.lineId && resolver.availableExtras(original).size == size)
            }
            val tooMany = disabled(100,separate)
            val failure = assertThrows<IllegalArgumentException> { RecipeResolver(tooMany).validate(tooMany.selection()) }
            check(failure !is ChoiceBudgetExceeded)
        }
        val singleSlot = disabled(100,false,1)
        val resolver = RecipeResolver(singleSlot)
        val original = resolver.validate(singleSlot.selection())
        // Search matches alternatives individually. A single slot still rejects a combined choice.
        check(resolver.availableExtras(original).size == 100)
        val both = ChoiceSelection(singleSlot.choices.single().choiceId,singleSlot.lines.drop(1).take(2).map { it.lineId })
        assertThrows<IllegalArgumentException> { resolver.resolve(original.selection.copy(choiceSelections=listOf(both))) }
    }

    @Test fun constraintsStillApplyToDisabledGroups() {
        val base = line("100","80")
        val choice = Choice(UUID.randomUUID(),"Fruit",0,1,emptyList())
        val fruit = line("10","40").copy(mode="CHOICE",choiceId=choice.choiceId)
        val v = variant(base,fruit).copy(choices=listOf(choice),rules=listOf(Rule("EXCLUDES",base.lineId,fruit.lineId)))
        assertThrows<IllegalArgumentException> { RecipeResolver(v).validate(v.selection()) }
        val missingStep = v.copy(rules=emptyList(),choices=listOf(choice.copy(defaultLineIds=listOf(fruit.lineId))),
            steps=listOf(Step("Mix",listOf(fruit.lineId))))
        check(RecipeResolver(missingStep).resolve(missingStep.selection()).steps == listOf("Mix"))
        assertThrows<IllegalArgumentException> { RecipeResolver(missingStep).validate(missingStep.selection()) }
    }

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

    @Test fun normalizesWholeAmountsAndPreservesFractions() {
        check(ExactAmount.of("300".toBigDecimal(),6,"G") == ExactAmount("50",1,"G"))
        for (d in 1..100) for (value in listOf("0.000001","13.50000","100","9000")) {
            val n = value.toBigDecimal()
            val ratio = ExactAmount.of(n,d,"G")
            check((ratio.numerator.toBigDecimal()*d.toBigDecimal()).compareTo(n*ratio.denominator.toBigDecimal())==0)
        }
    }

    @Test fun actualPieceBasisAndCorrection() {
        val dish = variant(line("600","360")).copy(output=Output("27","PIECE"),serving=Output("1","PIECE"))
        val kcal = RecipeResolver(dish).validate(dish.selection()).nutritionTotal.getValue("calories").toBigDecimal()
        fun portion(consumed: Int, yield: Int) = (kcal * consumed.toBigDecimal() / yield.toBigDecimal()).intValueExact()
        check(portion(3,27)==240 && portion(3,24)==270 && portion(2,24)==180)
        assertThrows<IllegalArgumentException> { Output("1.5","PIECE").amount() }
        assertThrows<IllegalArgumentException> { dish.copy(output=Output("26","PIECE"),serving=Output("3","PIECE")).base() }
    }

    @Test fun wholeServingLimitAppliesToCountAndSourceOnly() {
        val dish = variant(line("150","90")).copy(output=Output("1","SERVING"))
        val chosen = RecipeResolver(dish).resolve(dish.selection(),9999)
        check(chosen.lines.single().input == ExactAmount("1499850",1,"G"))
        val pieces = dish.copy(output=Output("1001","PIECE"),serving=Output("1001","PIECE"))
        check(RecipeResolver(pieces).resolve(pieces.selection(),9999).basisYield.actualAmount().intValueExact()==10008999)
        assertThrows<IllegalArgumentException> { RecipeResolver(dish).resolve(dish.selection(),10000) }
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

    @Test fun permutationsScalingAndRepeatedIngredients() {
        val random = kotlin.random.Random(20261212)
        repeat(300) {
            val b = random.nextInt(1,10000)
            val n = random.nextInt(1,10000)
            val base = line(java.math.BigDecimal.valueOf(random.nextLong(1,1_000_000_000L),6).toPlainString(),"97.5")
            val topping = base.copy(groupId=extra.groupId,lineId=UUID.randomUUID(),mode="OPTIONAL")
            val options = List(3) { line("1","0").copy(mode="OPTIONAL") }
            val choices = List(2) { Choice(UUID.randomUUID(),"extras",0,3,emptyList()) }
            val candidates = choices.flatMap { choice ->
                List(3) { line((b*5).toString(),"2").copy(mode="CHOICE",choiceId=choice.choiceId,
                    control=Control("1","10","1"),allergens=listOf("GLUTEN")) }
            }
            val variant = variant(base,topping,*(options+candidates).toTypedArray()).copy(
                choices=choices,output=Output(b.toString(),"SERVING"))
            val resolver = RecipeResolver(variant)
            val chosen = choices.map { group ->
                ChoiceSelection(group.choiceId,candidates.filter { it.choiceId==group.choiceId }
                    .shuffled(random).take(random.nextInt(1,4)).map { it.lineId })
            }
            val steps = chosen.flatMap { it.lineIds }.map { QuantityStep(it,random.nextInt(-4,6)) }
            val input = variant.selection().copy(excludedLineIds=options.map { it.lineId },
                choiceSelections=chosen,quantitySteps=steps)
            val actual = resolver.resolve(input,n)
            val permuted = input.copy(excludedLineIds=input.excludedLineIds.shuffled(random),
                choiceSelections=chosen.shuffled(random).map { it.copy(lineIds=it.lineIds.shuffled(random)) },
                quantitySteps=steps.shuffled(random))
            check(actual==resolver.resolve(permuted,n))
            check(actual==resolver.resolve(actual.selection,n))
            check(actual.lines.count { it.ingredientId==base.ingredientId }==2)
            check(actual.allergens==listOf("GLUTEN"))
            check(actual.lines.size==steps.size+2)
            for (row in actual.lines) {
                val k = steps.singleOrNull { it.lineId==row.lineId }?.steps
                val q = if (k==null) base.amount.toBigDecimal() else (b*(5+k)).toBigDecimal()
                val amount = row.input
                check((amount.numerator.toBigDecimal()*b.toBigDecimal()).compareTo(
                    q*n.toBigDecimal()*amount.denominator.toBigDecimal())==0)
            }
            val back = resolver.resolve(actual.selection,b).lines.first().input
            check(back.numerator.toBigDecimal().compareTo(base.amount.toBigDecimal()*back.denominator.toBigDecimal())==0)
            assertThrows<IllegalArgumentException> { resolver.resolve(input.copy(quantitySteps=steps+steps.first())) }
        }
    }

    @Test fun fillingAlreadyAtHomeOnlyAffectsShopping() {
        val sauce = Group(UUID.randomUUID(),"Соус")
        val dish = variant(line("120","260"),line("160","120").copy(groupId=extra.groupId),
            line("40","20").copy(groupId=extra.groupId),line("50","73").copy(groupId=sauce.groupId))
            .copy(groups=listOf(group,extra,sauce))
        val batch = RecipeResolver(dish).validate(dish.selection())
        val total = batch.nutritionTotal
        check(batch.purchases(setOf(extra.groupId)).map { it.input.display() }==listOf("120","50"))
        check(batch.lines.size==4 && batch.nutritionTotal==total && total["calories"]=="548.500")
    }

    @Test fun authoredVariantsAndIndependentLayers() {
        val mango = variant(line("500","60")).copy(label="Манговая пастила",
            output=Output("10","PIECE"),serving=Output("2","PIECE"))
        val berry = mango.copy(variantId=UUID.randomUUID(),label="Ягодная пастила",default=false,
            output=Output("14","PIECE"),lines=listOf(line("400","50")))
        val original = mango.selection()
        val a = RecipeResolver(mango).validate(original)
        val b = RecipeResolver(berry).validate(original.copy(variantId=berry.variantId))
        check(a.selection.recipeId==b.selection.recipeId && a.basisYield!=b.basisYield)
        check(a.nutritionTotal["calories"]=="300.000" && b.nutritionTotal["calories"]=="200.000")
        val banana = line("50","89").copy(name="Банан")
        val top = banana.copy(lineId=UUID.randomUUID(),mode="OPTIONAL",groupId=extra.groupId,amount="30")
        val dish = variant(banana,top).copy(steps=listOf(Step("Основа",listOf(banana.lineId)),Step("Сверху",listOf(top.lineId))))
        val withoutTop = RecipeResolver(dish).resolve(dish.selection().copy(excludedLineIds=listOf(top.lineId)))
        check(withoutTop.lines.single().lineId==banana.lineId && withoutTop.steps==listOf("Основа"))
        val chicken = variant(line("160","100").copy(name="Курица")).copy(steps=listOf(Step("Запечь",emptyList())))
        val beef = chicken.copy(variantId=UUID.randomUUID(),default=false,
            lines=listOf(line("180","200").copy(name="Говядина")),steps=listOf(Step("Тушить",emptyList())))
        val chosen = chicken.selection()
        val swapped = RecipeResolver(beef).resolve(chosen.copy(variantId=beef.variantId))
        check(swapped.steps==listOf("Тушить") && swapped.lines.single().input.display()=="180")
        assertThrows<IllegalArgumentException> { RecipeResolver(chicken).resolve(swapped.selection) }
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
        check(resolver.availableExtras(selected).isEmpty())
    }
}
