package com.cookie.meal_planner.messaging

import com.cookie.meal_planner.persistence.GenerationJobs
import com.cookie.meal_planner.persistence.MealPlannerDatabase
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A full state per entity. Incoming IDs always refer to the original assignment, even after an edit. */
@Component
class AssignmentFacts(
    private val db:MealPlannerDatabase,private val jobs:GenerationJobs,private val mapper:ObjectMapper,
) {
    enum class Source(val type:String,val producer:String,val aggregate:String,val id:String,val version:String,val durable:String) {
        RECIPE("recipe.cooking_session.changed","recipe","cooking_session","sessionId","version","meal-planner-cooks-v1"),
        NUTRITION("nutrition.plan_item_fact.changed","nutrition","dish","dishId","factVersion","meal-planner-diary-v1");
        val subject="cookie.events.$type.v1"
    }

    private val sql get()=db.jdbc
    private fun JsonNode.text(name:String) = path(name).also { require(it.isString) }.asString()
    private fun JsonNode.uuid(name:String) = text(name).let { value ->
        UUID.fromString(value).also { require(value.equals(it.toString(),true)) }
    }
    private fun JsonNode.number(name:String) = path(name).also { require(it.isIntegralNumber) }
        .asString().toLong().also { require(it>0) }

    private fun JsonNode.instant(name:String)=Instant.parse(text(name)).also {
        require(it.epochSecond in -62135596800L..253402300799L) // 0001..9999 UTC
    }
    private fun JsonNode.date(name:String)=LocalDate.parse(text(name)).also { require(it.year in 1..9999) }

    fun handle(source:Source,body:ByteArray):Boolean {
        try {
            require(body.size<=65536)
            val event=mapper.readTree(body)
            require(event.text("event_type")==source.type && event.number("event_version")==1L)
            require(event.text("producer")==source.producer && event.text("aggregate_type")==source.aggregate)
            val occurred=event.instant("occurred_at")
            val eventId=event.uuid("event_id")
            val payload=event.path("payload")
            val owner=payload.uuid("accountId")
            val entity=payload.uuid(source.id)
            val version=payload.number(source.version)
            val cook=payload.uuid("plannedCookId")
            require(event.uuid("aggregate_id")==entity && event.number("aggregate_version")==version)
            return db.transact {
                db.lock(owner)
                if (sql.update("""INSERT INTO inbox_events(consumer_name,event_id,event_type)
                        VALUES (?,?,?) ON CONFLICT DO NOTHING""",source.durable,eventId,source.type)==0 || db.deleted(owner))
                    return@transact false
                when(source) {
                    Source.RECIPE -> session(owner,cook,entity,version,payload)
                    Source.NUTRITION -> diary(owner,cook,entity,version,payload,occurred)
                }
            }
        } catch (_:IllegalArgumentException) {
            throw InvalidMealPlannerEvent("invalid_assignment_fact")
        } catch (_:java.time.DateTimeException) {
            throw InvalidMealPlannerEvent("invalid_assignment_date")
        } catch (_:tools.jackson.core.JacksonException) {
            throw InvalidMealPlannerEvent("invalid_assignment_json")
        }
    }

    private fun session(owner:UUID,cook:UUID,id:UUID,version:Long,p:JsonNode):Boolean {
        val status=p.text("status")
        require(status in setOf("IN_PROGRESS","COMPLETED","CANCELLED"))
        val completed=status=="COMPLETED"
        require(p.has("completedAt")==completed && (completed || !p.has("actualYield")))
        val at=if (completed) p.instant("completedAt").also { require(it.nano%1000==0) } else null
        val amount=if(p.has("actualYield")) p.text("actualYield").also {
            require(it.matches(Regex("[0-9]{1,10}([.][0-9]{1,9})?")))
        }.toBigDecimal().also { require(it.signum()>0) } else null
        val row=sql.queryForList("""SELECT c.planned_unit,c.plan_id,c.status,p.status AS plan_status,
                EXISTS(SELECT FROM plan_items i WHERE i.account_id=c.account_id
                    AND i.planned_cook_id=c.planned_cook_id AND i.active) AS live
            FROM planned_cooks c JOIN plans p USING(account_id,plan_id)
            WHERE c.account_id=? AND c.planned_cook_id=?""",owner,cook).singleOrNull()
        require(row!=null && (amount==null || row["planned_unit"]!="PIECE" || amount.stripTrailingZeros().scale()<=0))
        val existing=sql.queryForList("""SELECT * FROM cook_session_facts WHERE account_id=?
            AND (session_id=? OR planned_cook_id=?)""",owner,id,cook)
        val plan=row["plan_id"] as UUID
        val time=at?.let(Timestamp::from)
        if (existing.isEmpty()) {
            sql.update("""INSERT INTO cook_session_facts(account_id,plan_id,planned_cook_id,session_id,
                version,status,actual_yield,completed_at) VALUES(?,?,?,?,?,?,?,?)""",owner,plan,cook,id,version,status,amount,time)
        } else {
            val old=existing.single()
            require(old["session_id"]==id && old["planned_cook_id"]==cook)
            val prior=old["version"] as Long
            if (prior>version) return false
            if (prior==version) {
                require(old["status"]==status && old["completed_at"]==time &&
                    (old["actual_yield"] as? java.math.BigDecimal)?.stripTrailingZeros()==amount?.stripTrailingZeros())
                return false
            }
            require(old["status"]=="IN_PROGRESS" || (old["status"]=="COMPLETED" && completed && old["completed_at"]==time))
            sql.update("""UPDATE cook_session_facts SET status=?,version=?,actual_yield=?,completed_at=?
                WHERE account_id=? AND session_id=?""",status,version,amount,time,owner,id)
        }
        // A superseded cook keeps its lineage and original snapshot. Its session is historical.
        if (row["status"] !in setOf("REMOVED","SUPERSEDED")) {
            sql.update("UPDATE planned_cooks SET status=?,version=version+1 WHERE account_id=? AND planned_cook_id=?",
                status,owner,cook)
            if (row["plan_status"]!="ARCHIVED" && row["live"]==true) jobs.revise(owner,plan,"PUBLISHED","COOK_FACT")
        }
        return true
    }

    private fun day(owner:UUID,date:LocalDate,version:Long) {
        sql.update("""INSERT INTO diary_day_versions AS d VALUES(?,?,?) ON CONFLICT(account_id,local_date)
            DO UPDATE SET version=greatest(d.version,excluded.version)""",owner,date,version)
    }

    private fun diary(owner:UUID,cook:UUID,id:UUID,version:Long,p:JsonNode,occurred:Instant):Boolean {
        val item=p.uuid("planItemId")
        val meal=p.uuid("mealId")
        val date=p.date("eatenDate")
        require(p.path("active").isBoolean && p.has("previousDate")==p.has("previousDayVersion"))
        val active=p.path("active").asBoolean()
        val row=sql.queryForList("""SELECT i.plan_id FROM plan_items i
            WHERE i.account_id=? AND i.plan_item_id=? AND i.planned_cook_id=?""",owner,item,cook).singleOrNull()
        require(row!=null)
        val plan=row["plan_id"] as UUID
        val old=sql.queryForList("SELECT * FROM diary_fact_links WHERE account_id=? AND dish_id=?",owner,id).singleOrNull()
        day(owner,date,p.number("dayVersion"))
        if(p.has("previousDate")) {
            val previous=p.date("previousDate")
            require(previous!=date)
            day(owner,previous,p.number("previousDayVersion"))
        }
        if (old!=null) {
            require(old["plan_item_id"]==item)
            val prior=old["fact_version"] as Long
            if (prior>version) return false
            if (prior==version) {
                val snapshot=mapper.readTree(old["snapshot"].toString())
                require(old["active"]==active && old["meal_id"]==meal &&
                    (old["eaten_date"] as java.sql.Date).toLocalDate()==date &&
                    listOf("dayVersion","previousDate","previousDayVersion").all { snapshot.path(it)==p.path(it) })
                return false
            }
            require(old["active"]==true || !active)
        }
        sql.update("""INSERT INTO diary_fact_links VALUES(?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(account_id,dish_id)
            DO UPDATE SET meal_id=excluded.meal_id,fact_version=excluded.fact_version,eaten_date=excluded.eaten_date,
                active=excluded.active,snapshot=excluded.snapshot""",owner,plan,item,id,meal,version,date,active,p.toString())
        // Delivery time is not the time of the user's action. A delayed pre-skip deletion
        // (including removal before creation) must not undo the later explicit skip.
        if (active || old==null) sql.update("""UPDATE plan_items SET skipped_at=NULL
            WHERE account_id=? AND plan_item_id=? AND skipped_at<=?""",owner,item,Timestamp.from(occurred))
        return true
    }
}
