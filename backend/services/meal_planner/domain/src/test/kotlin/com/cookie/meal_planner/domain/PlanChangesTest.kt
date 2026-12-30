package com.cookie.meal_planner.domain

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class PlanChangesTest {
    @Test fun sharedCookReplacement() {
        assertEquals(BatchChange(3,0,true), PlanChanges.batch(4,false,listOf(2,4)))
        assertEquals(BatchChange(4,2,false), PlanChanges.batch(4,true,listOf(2,4)))
        assertNull(PlanChanges.batch(4,true,listOf(4,4,1)))
    }
    @Test fun wholeBatchLimitIsNotAFractionalRemainder() {
        assertEquals(9999,PlanChanges.batch(9999,false,listOf(9998,10000))!!.ordered)
        val over=listOf(10000,10000)
        assertNull(PlanChanges.batch(9999,false,over))
        assertEquals("BATCH_SIZE_EXCEEDED",PlanChanges.batchCorrection(false,over))
        assertEquals("YIELD_EXCEEDED",PlanChanges.batchCorrection(true,over))
    }

    @Test fun fractionalRemainderProposal() {
        assertEquals(3,PlanChanges.halves("1.50"))
        assertNull(PlanChanges.batch(3,false,listOf(3)))
        assertEquals(2,PlanChanges.batch(3,false,listOf(4))!!.ordered)
        listOf("0","0.1","1.501","2.5","2e0","-1").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { PlanChanges.halves(value) }
        }
    }
    @Test fun avoidRecentSuggestionsUntilExhaustion() {
        val ids=List(6) { UUID.randomUUID() }
        val recent=ids.take(5).toSet()
        assertEquals(ids.last(),PlanChanges.shuffle(ids,recent,42))
        assertEquals(PlanChanges.shuffle(ids,emptySet(),42),PlanChanges.shuffle(ids,ids.toSet(),42))
        assertNull(PlanChanges.shuffle(emptyList(),recent,42))
    }
}
