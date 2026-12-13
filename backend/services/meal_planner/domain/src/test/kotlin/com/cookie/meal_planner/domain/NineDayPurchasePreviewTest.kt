package com.cookie.meal_planner.domain

import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Test

class NineDayPurchasePreviewTest {
    @Test fun wholeBatchesAcrossTwoPlans() {
        val start=LocalDate.of(2026,12,19)
        val a=UUID.randomUUID()
        val b=UUID.randomUUID()
        val c=UUID.randomUUID()
        val rows=List(3) { PurchaseAssignment(start.plusDays(it.toLong()+2),a,"PLANNED") }+
            PurchaseAssignment(start,b,"PLANNED")+PurchaseAssignment(start.plusDays(8),c,"COMPLETED")
        fun select(first:Int,last:Int,exclude:Set<UUID> = emptySet(),include:Set<UUID> = emptySet()) =
            PurchaseSelection.choose(rows,start.plusDays(first.toLong()),start.plusDays(last.toLong()),exclude,include)
        check(select(2,2)==setOf(a) && select(2,4)==setOf(a))
        check(select(0,8)==setOf(a,b))
        check(select(0,8,setOf(a),setOf(c))==setOf(b,c))
        val key=IngredientKey(UUID.randomUUID(),"RAW","G")
        val line=IngredientSource(UUID.randomUUID(),a,UUID.randomUUID(),UUID.randomUUID(),key,"Rice",Fraction.of("0.5",3))
        val other=line.copy(plan=UUID.randomUUID(),cook=b,quantity=Fraction.of("2.50",3))
        val sums=PurchaseSelection.aggregate(listOf(line,other,other.copy(key=key.copy(state="COOKED")),
            other.copy(key=key.copy(unit="ML"))))
        check(sums.size==3 && sums.first().sources.size==2 && sums.first().total.display()=="1")
        check(line.quantity.display()=="0.166667" && sums.first().total.denominator.toString()=="1")
        val large=(9970..9999).map { Fraction.of("1",it) }.reduce(Fraction::plus)
        check(large.denominator.bitLength()>64)
    }
}
