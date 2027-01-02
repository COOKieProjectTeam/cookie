package com.cookie.nutrition

import com.cookie.platform.messaging.EventEnvelope
import com.cookie.platform.messaging.subject
import com.cookie.platform.postgres.ProgressSourceJournal
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

@Service
class NutritionService(val jdbc: JdbcTemplate, val tx: TransactionTemplate, val mapper: ObjectMapper,
    private val metrics: io.micrometer.core.instrument.MeterRegistry? = null,
    @org.springframework.beans.factory.annotation.Value("\${cookie.nutrition.dish-confirmations-enabled:false}")
    private val confirmationsEnabled: Boolean = false,
    internal val calendar: DiaryCalendarSource? = null) {
    val snapshots = Snapshots(mapper)
    internal val progress = ProgressSourceJournal(jdbc, tx, ::lock, NutritionProgressEvents(jdbc, mapper)::evidence)
    data class Result(val status: Int, val body: JsonNode? = null)
    private data class Row(val id: UUID, val version: Long, val day: LocalDate?, val document: ObjectNode?)

    fun execute(user: UUID, operation: String, args: Map<String, Any?>, input: JsonNode? = null,
                correlationId: UUID? = null, resolver: MediaResolver? = null, token: String = "",
                trace: String? = null, validUntil: Instant = Instant.MAX): Result {
        val photos = DiaryPhotos(snapshots, resolver) { purpose, ids ->
            // Runs only in the committing mutation, never during the external check or a replay.
            event(user, "nutrition.media.attached", "media_attachment", UUID.randomUUID().toString(), 1L,
                snapshots.obj("userId" to user, "purpose" to purpose.value, "mediaIds" to ids), correlationId)
        }
        return photos.execute {
            // Each pass after Media gets a fresh window, and checks replay first.
            val access = FoodAccess(calendar,user,token,trace,validUntil)
            fun attempt() = executeLocal(user, operation, args, input, correlationId, photos, access)
            attempt() ?: run {
                access.load()
                requireNotNull(attempt())
            }
        }
    }

    private fun executeLocal(user: UUID, operation: String, args: Map<String, Any?>, input: JsonNode?,
                             correlationId: UUID?, photos: DiaryPhotos, access: FoodAccess): Result? =
        tx.execute {
            lockActive(user)
            val p=input ?: snapshots.obj()
            fun arg(name: String): String = args[name]?.toString() ?: invalid()
            fun id(name: String): UUID = try { UUID.fromString(arg(name)) } catch (_: IllegalArgumentException) { invalid() }
            fun expected(): Long = expectedVersion(args)
            try { when(operation) {
                "getDiaryDay" -> {
                    val date = snapshots.date(arg("date"))
                    val editing = access.describe(snapshots,date)
                    Result(200,day(user,date).also { if (editing != null) it.set("foodEditing",editing) })
                }
                "createMeal" -> createMeal(user,p,photos,access,correlationId=correlationId)
                "updateMeal" -> {
                    val old=editableMeal(user,id("mealId"))
                    val changed=snapshots.merge(old.document!!,p,setOf("eatenAt","localDate"))
                    access.checkDate(old.day!!)
                    access.checkTime(snapshots,changed)
                    if (old.day != snapshots.date(changed)) snapshots.advanceChildVersions(changed)
                    saveMeal(user,old,changed,correlationId); Result(200,changed)
                }
                "deleteMeal" -> {
                    val old=row("meals",user,id("mealId")); checkVersion(old,expected())
                    access.checkDate(old.day!!)
                    deleteMeal(user,old,correlationId)
                }
                "addDishToMeal" -> confirmDish(user,id("mealId"),p,correlationId,photos,access)
                "addFoodEntry" -> confirmCreation(user, operation, args, p, id("dishId")) {
                    mutateChild(user,operation,args,p,correlationId,photos,access)
                }
                "updateDish","deleteDish","updateFoodEntry","deleteFoodEntry","updateDiaryRecipeAmount" ->
                    mutateChild(user,operation,args,p,correlationId,photos,access)
                "getRecentFoods" -> Result(200, recentFoods(jdbc, snapshots, user, limit(args)))
                "createSavedDish" -> confirmCreation(user, operation, args, p) {
                    snapshots.fields(p,setOf("name","items","mediaId"),setOf("name","items"))
                    val value=snapshots.obj("id" to UUID.randomUUID(),"name" to snapshots.text(p,"name"),"items" to snapshots.entries(p.path("items")),"version" to 1L)
                    photos.attachSaved(p)
                    if (p.hasNonNull("mediaId")) value.set("mediaId", p.get("mediaId"))
                    jdbc.update("INSERT INTO saved_dishes(id,user_id,version,document) VALUES (?,?,1,?::jsonb)",UUID.fromString(value.path("id").stringValue()),user,value.toString())
                    Result(201,value)
                }
                "getSavedDish" -> Result(200,row("saved_dishes",user,id("savedDishId")).document)
                "listSavedDishes" -> {
                    val limit=limit(args)
                    val cursor=args["cursor"]?.toString()?.let { try { UUID.fromString(it) } catch (_: IllegalArgumentException) { invalid() } }
                    val docs=jdbc.query("SELECT document::text FROM saved_dishes WHERE user_id=? AND (?::uuid IS NULL OR id>?::uuid) ORDER BY id LIMIT ?",
                        { rs,_ -> snapshots.document(rs.getString(1)) },user,cursor,cursor,limit+1)
                    Result(200,snapshots.obj("items" to docs.take(limit),"nextCursor" to if(docs.size>limit) docs[limit-1].path("id").stringValue() else null))
                }
                "updateSavedDish" -> {
                    val old=row("saved_dishes",user,id("savedDishId"))
                    val changed=snapshots.merge(old.document!!,snapshots.savedPatch(p),setOf("name","items","mediaId"))
                    snapshots.text(changed,"name")
                    if(p.has("items")) changed.set("items",mapper.valueToTree(snapshots.entries(p.path("items"))))
                    photos.attachSaved(p)
                    jdbc.update("UPDATE saved_dishes SET version=?,document=?::jsonb WHERE id=? AND user_id=?",snapshots.version(changed),changed.toString(),old.id,user)
                    Result(200,changed)
                }
                "deleteSavedDish" -> {
                    val old=row("saved_dishes",user,id("savedDishId"));checkVersion(old,expected())
                    jdbc.update("DELETE FROM saved_dishes WHERE id=? AND user_id=?",old.id,user); Result(204)
                }
                "listDiaryPlanItemFacts" -> {
                    snapshots.fields(p, setOf("planItemIds"), setOf("planItemIds"))
                    val ids = p.path("planItemIds")
                    if (!ids.isArray || ids.size() !in 1..100) invalid()
                    val items = ids.toList().map { snapshots.uuid(it.asString()) }.toSet()
                    if (items.size != ids.size()) invalid()
                    val facts = linkedFacts(user,items)
                    Result(200, mapper.valueToTree(facts))
                }
                "previewSavedDish" -> {
                    snapshots.fields(p, setOf("expectedSavedDishVersion","multiplier"), setOf("expectedSavedDishVersion"))
                    val template = row("saved_dishes",user,id("savedDishId"))
                    checkVersion(template, snapshots.version(p,"expectedSavedDishVersion"))
                    val items = snapshots.scaledItems(template.document!!, p.get("multiplier"))
                        .map { snapshots.entry(it, storedSource = true) }
                    Result(200, snapshots.obj("multiplier" to (p.get("multiplier")?.asString() ?: "1"),
                        "nutrition" to snapshots.total(items)))
                }
                "consumeSavedDish" -> {
                    val required = setOf("clientGeneratedId","localDate","eatenAt","timezone")
                    snapshots.fields(p, required + setOf("expectedSavedDishVersion","multiplier"), required)
                    if (p.has("multiplier") && !p.has("expectedSavedDishVersion")) invalid()
                    val expected = if (p.has("expectedSavedDishVersion")) snapshots.version(p,"expectedSavedDishVersion") else null
                    val savedId=id("savedDishId")
                    val hash=hash(snapshots.obj("savedDishId" to savedId,"input" to p))
                    val clientId=snapshots.uuid(p,"clientGeneratedId")
                    replay("meals",user,clientId,hash)?.let { return@execute Result(200,it) }
                    val template = row("saved_dishes",user,savedId)
                    if (expected != null) checkVersion(template,expected)
                    val saved = template.document!!
                    val meal=(p.deepCopy() as ObjectNode)
                    meal.remove(listOf("expectedSavedDishVersion","multiplier"))
                    meal.set("dishes",mapper.valueToTree(listOf(snapshots.obj("name" to saved.path("name"),"items" to snapshots.scaledItems(saved,p.get("multiplier"))))))
                    val created=createMeal(user,meal,photos,access,hash,correlationId, fromSavedDish = true)
                    Result(201,created.body!!.path("meal"))
                }
                "listWaterEntries" -> Result(200,snapshots.obj("items" to documents("water_entries",user,snapshots.date(arg("date")))))
                "addWaterEntry" -> {
                    snapshots.fields(p,setOf("clientGeneratedId","amountMl","consumedAt","localDate","timezone"),setOf("clientGeneratedId","amountMl","consumedAt","localDate","timezone"))
                    validateWater(p)
                    val clientId=snapshots.uuid(p,"clientGeneratedId"); val hash=hash(p)
                    val previous=replay("water_entries",user,clientId,hash)
                    if(previous!=null) Result(200,previous) else {
                        val value=(p.deepCopy() as ObjectNode);value.remove("clientGeneratedId")
                        val entryId=UUID.randomUUID();value.put("id",entryId.toString());value.put("version",1L)
                        insert("water_entries",user,entryId,clientId,hash,value)
                        waterEvent(user,snapshots.date(value),correlationId); Result(201,value)
                    }
                }
                "updateWaterEntry" -> {
                    val old=row("water_entries",user,id("waterEntryId"))
                    val changed=snapshots.merge(old.document!!,p,setOf("amountMl","consumedAt","localDate"))
                    validateWater(changed)
                    update("water_entries",user,old.id,changed)
                    setOf(old.day!!,snapshots.date(changed)).forEach { waterEvent(user,it,correlationId) }
                    Result(200,changed)
                }
                "deleteWaterEntry" -> {
                    val old=row("water_entries",user,id("waterEntryId"));checkVersion(old,expected())
                    jdbc.update("UPDATE water_entries SET document=NULL,version=version+1 WHERE id=? AND user_id=?",old.id,user)
                    waterEvent(user,old.day!!,correlationId);Result(204)
                }
                else -> error("Unimplemented operation $operation")
            }.also { access.finish(jdbc) }
            } catch (_: NeedCalendar) {
                // All access checks precede the first write or Media attachment.
                null
            }
        }

    internal fun lockActive(user: UUID) {
        lock(user)
        if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM account_tombstones WHERE user_id=?)",Boolean::class.java,user)==true)
            throw NutritionFailure(403,"ACCOUNT_DELETED")
    }

    fun lock(user: UUID) {
        check(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
        // A collision only reduces concurrency; it never changes ownership checks.
        jdbc.query("SELECT pg_advisory_xact_lock(?)", { _,_ -> Unit }, user.mostSignificantBits xor user.leastSignificantBits)
    }
    private fun expectedVersion(args: Map<String,Any?>): Long = args["ifMatchVersion"]?.toString()?.toLongOrNull()?.takeIf { it>0 } ?: invalid()
    private fun limit(args: Map<String,Any?>): Int = (args["limit"]?.toString()?.toIntOrNull() ?: 20).also { if(it !in 1..100) invalid() }
    private fun checkVersion(row: Row, version: Long) { if(row.version!=version) conflict() }
    private fun row(table: String,user: UUID,id: UUID): Row = jdbc.query(
        "SELECT id,version,${if(table=="saved_dishes") "NULL::date" else "local_date"} AS local_date,document::text FROM $table WHERE id=? AND user_id=? AND document IS NOT NULL",
        { rs,_ -> Row(rs.getObject("id",UUID::class.java),rs.getLong("version"),rs.getObject("local_date",LocalDate::class.java),snapshots.document(rs.getString("document"))) },id,user).singleOrNull() ?: missing()
    private fun documents(table: String,user: UUID,date: LocalDate? = null): List<JsonNode> = jdbc.query(
        "SELECT document::text FROM $table WHERE user_id=? AND document IS NOT NULL" + if(date==null) " ORDER BY id" else " AND local_date=? ORDER BY id",
        { rs,_ -> snapshots.document(rs.getString(1)) },*if(date==null) arrayOf<Any>(user) else arrayOf<Any>(user,date))
    internal fun hash(n: JsonNode): String {
        fun canonical(v: JsonNode): Any? = when {
            v.isObject -> v.properties().sortedBy { it.key }.associate { it.key to canonical(it.value) }
            v.isArray -> v.toList().map(::canonical)
            v.isNumber -> try { v.decimalValue().stripTrailingZeros() } catch (_: Exception) { invalid() }
            v.isNull -> null
            v.isBoolean -> v.booleanValue()
            else -> v.stringValue()
        }
        return MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(canonical(n))).joinToString("") { "%02x".format(it) }
    }
    internal fun replay(table: String,user: UUID,clientId: UUID,hash: String): ObjectNode? = jdbc.query(
        "SELECT request_hash,document::text FROM $table WHERE user_id=? AND client_generated_id=?", { rs,_ ->
            if(rs.getString(1)!=hash || rs.getString(2)==null) conflict()
            snapshots.document(rs.getString(2)).also {
                if (table == "meals" && !hasFoodInMeal(it)) conflict()
            }
        },user,clientId).singleOrNull()
    private fun insert(table: String,user: UUID,id: UUID,clientId: UUID,hash: String,value: ObjectNode) {
        jdbc.update("INSERT INTO $table(id,user_id,client_generated_id,request_hash,local_date,version,document) VALUES (?,?,?,?,?,1,?::jsonb)",id,user,clientId,hash,snapshots.date(value),value.toString())
    }
    private fun update(table: String,user: UUID,id: UUID,value: ObjectNode) {
        jdbc.update("UPDATE $table SET local_date=?,version=?,document=?::jsonb WHERE id=? AND user_id=?",snapshots.date(value),snapshots.version(value),value.toString(),id,user)
    }
    private fun createMeal(user: UUID,p: JsonNode,photos: DiaryPhotos,access: FoodAccess,requestHash: String = hash(p),correlationId: UUID? = null, fromSavedDish: Boolean = false): Result {
        snapshots.fields(p,setOf("clientGeneratedId","localDate","eatenAt","timezone","dishes"),setOf("clientGeneratedId","localDate","eatenAt","timezone","dishes"))
        snapshots.foodZone(p)
        val clientId=snapshots.uuid(p,"clientGeneratedId")
        val previous=replay("meals",user,clientId,requestHash)
        if(previous!=null) return Result(200,snapshots.obj("meal" to previous,"dayTotals" to day(user,snapshots.date(previous)).path("total")))
        access.checkTime(snapshots,p)
        val inputDishes=p.path("dishes");if(!inputDishes.isArray || inputDishes.size() !in 1..50) invalid()
        val id=UUID.randomUUID()
        val dishes=inputDishes.toList().map { snapshots.dish(it,id.toString(), storedSource = fromSavedDish) }
        val value=snapshots.obj("id" to id,"localDate" to p.path("localDate"),"eatenAt" to snapshots.timestamp(p,"eatenAt").toInstant().toString(),
            "timezone" to p.path("timezone"),"dishes" to dishes,"nutrition" to snapshots.total(dishes),"version" to 1L)
        photos.attachDishes(dishes)
        insert("meals",user,id,clientId,requestHash,value)
        mealEvent(user,value,"created",correlationId)
        val totals=dayEvent(user,snapshots.date(value),correlationId)
        return Result(201,snapshots.obj("meal" to value,"dayTotals" to totals))
    }
    // Called only inside execute's account-locked transaction, before the 50-dish check.
    private fun confirmDish(user: UUID, meal: UUID, input: JsonNode, correlationId: UUID?, photos: DiaryPhotos, access: FoodAccess): Result {
        if (!confirmationsEnabled) throw NutritionFailure(503, "TEMPORARILY_UNAVAILABLE")
        snapshots.fields(input, setOf("clientGeneratedId", "name", "items", "mediaIds"), setOf("clientGeneratedId", "items"))
        val key = snapshots.uuid(input, "clientGeneratedId")
        val dish = (input.deepCopy() as ObjectNode).also { it.remove("clientGeneratedId") }
        val digest = hash(snapshots.obj("operation" to "addDishToMeal", "mealId" to meal, "body" to dish))
        fun conflicting(): Nothing {
            metrics?.counter("cookie.nutrition.dish.conflict")?.increment()
            conflict()
        }
        val prior = jdbc.query("""
            SELECT c.request_hash, c.dish_id, m.document::text
            FROM meal_dish_confirmations c JOIN meals m ON (m.user_id,m.id)=(c.user_id,c.meal_id)
            WHERE c.user_id=? AND c.meal_id=? AND c.client_generated_id=?
        """, { rs, _ ->
            if (rs.getString(1) != digest) conflicting()
            val document = rs.getString(3) ?: conflicting()
            snapshots.document(document).path("dishes").firstOrNull { it.path("id").asString() == rs.getString(2) }
                ?.takeIf(::hasFood) ?: conflicting()
        }, user, meal, key).singleOrNull()
        if (prior != null) {
            metrics?.counter("cookie.nutrition.dish.replay")?.increment()
            return Result(200, prior)
        }

        val result = mutateChild(user, "addDishToMeal", mapOf("mealId" to meal), dish, correlationId, photos, access)
        jdbc.update("""INSERT INTO meal_dish_confirmations
            (user_id,meal_id,client_generated_id,request_hash,dish_id) VALUES (?,?,?,?,?)""",
            user, meal, key, digest, snapshots.uuid(requireNotNull(result.body),"id"))
        return result
    }

    private fun mealForChild(user: UUID, childId: String, isDish: Boolean): UUID? {
        val path=if(isDish) "$.dishes[*] ? (@.id == \$id)" else "$.dishes[*].items[*] ? (@.id == \$id)"
        return jdbc.query("SELECT id FROM meals WHERE user_id=? AND document IS NOT NULL AND jsonb_path_exists(document,?::jsonpath,jsonb_build_object('id',?::text))",{ rs,_ -> rs.getObject(1,UUID::class.java) },user,path,childId).singleOrNull()
    }

    // The account lock covers lookup, mutation and receipt, including the second pass after Media.
    private fun confirmCreation(
        user: UUID, operation: String, args: Map<String,Any?>, body: JsonNode,
        dishId: UUID? = null, create: () -> Result,
    ): Result {
        val key = args["idempotencyKey"]?.let { snapshots.uuid(it.toString()) } ?: return create()
        val digest = hash(snapshots.obj("dishId" to dishId, "body" to body))
        val prior = jdbc.query("""
            SELECT request_hash, result_id FROM creation_receipts
            WHERE user_id=? AND operation=? AND idempotency_key=?
        """, { rs, _ ->
            if (rs.getString(1) != digest) conflict()
            rs.getObject(2, UUID::class.java)
        }, user, operation, key).singleOrNull()
        if (prior != null) {
            val current = if (dishId == null) {
                jdbc.query("SELECT document::text FROM saved_dishes WHERE user_id=? AND id=?",
                    { rs, _ -> snapshots.document(rs.getString(1)) }, user, prior).singleOrNull()
            } else {
                val mealId = mealForChild(user, dishId.toString(), isDish = true) ?: conflict()
                row("meals", user, mealId).document!!.path("dishes")
                    .firstOrNull { it.path("id").asString() == dishId.toString() }
                    ?.path("items")?.firstOrNull { it.path("id").asString() == prior.toString() }
            }
            return Result(200, current ?: conflict())
        }

        val created = create()
        jdbc.update("""INSERT INTO creation_receipts
            (user_id, operation, idempotency_key, request_hash, result_id) VALUES (?,?,?,?,?)""",
            user, operation, key, digest, snapshots.uuid(requireNotNull(created.body), "id"))
        return created
    }

    // Called after checking the version of the requested meal, dish or item under the account lock.
    private fun deleteMeal(user: UUID, old: Row, correlationId: UUID?): Result {
        jdbc.update("UPDATE meals SET document=NULL,version=version+1 WHERE id=? AND user_id=?",old.id,user)
        event(user,"nutrition.meal.deleted","meal",old.id.toString(),old.version+1,
            snapshots.obj("mealId" to old.id,"userId" to user),correlationId)
        dayEvent(user,old.day!!,correlationId)
        changedFacts(user,old.document!!,null,correlationId)
        return Result(204)
    }

    private fun hasFood(dish: JsonNode) = dish.hasNonNull("recipeFact") || !dish.path("items").isEmpty

    // Older writers could leave a live document with no food. Only explicit deletion can retire it.
    private fun editableMeal(user: UUID, id: UUID) =
        row("meals",user,id).takeIf { hasFoodInMeal(it.document!!) } ?: missing()

    private fun mutateChild(user: UUID,op: String,args: Map<String,Any?>,p: JsonNode,correlationId: UUID?,photos: DiaryPhotos,access: FoodAccess): Result {
        val childId=args["dishId"]?.toString() ?: args["itemId"]?.toString()
        val mealId=if(op=="addDishToMeal") UUID.fromString(args["mealId"].toString()) else {
            mealForChild(user, childId ?: invalid(), args.containsKey("dishId")) ?: missing()
        }
        val old=editableMeal(user,mealId);val meal=old.document!!.deepCopy()
        // Removing a legacy item does not record a new instant. Its parent
        // may predate calendar-based attribution, just like deleteMeal.
        if (op == "deleteDish" || op == "deleteFoodEntry") access.checkDate(old.day!!)
        else access.checkTime(snapshots,meal)
        val dishes=meal.path("dishes").toList().map { (it.deepCopy() as ObjectNode) }.toMutableList()
        var result: JsonNode?=null
        if(op=="addDishToMeal") { if(dishes.size>=50) invalid(); result=snapshots.dish(p,mealId.toString());dishes.add(result) }
        else {
            val dish=dishes.firstOrNull { it.path("id").stringValue()==childId || it.path("items").any { item -> item.path("id").stringValue()==childId } } ?: missing()
            if (op != "deleteDish" && !hasFood(dish)) missing()
            val items=dish.path("items").toList().map { (it.deepCopy() as ObjectNode) }.toMutableList()
            if (dish.has("recipeFact") && op == "addFoodEntry") conflict()
            when(op) {
                "updateDiaryRecipeAmount" -> {
                    snapshots.fields(p,setOf("version","consumedAmount"),setOf("version","consumedAmount"))
                    if (!dish.has("recipeFact") || snapshots.version(p) != snapshots.version(dish)) conflict()
                    val calculated = RecipePortions(snapshots,dish.path("recipeSnapshot")).calculate(p.path("consumedAmount"))
                    val fact = dish.path("recipeFact") as ObjectNode
                    fact.set("consumedAmount", calculated.path("consumedAmount"))
                    fact.set("nutrition", calculated.path("nutrition"))
                    dish.set("nutrition", calculated.path("nutrition"))
                    dish.put("version", Math.addExact(snapshots.version(dish),1))
                    result=fact
                }
                "updateDish" -> {
                    val changed=snapshots.merge(dish,p,setOf("name","mediaIds"))
                    if (p.has("name")) snapshots.text(changed,"name")
                    if (p.has("mediaIds")) changed.set("mediaIds", mapper.valueToTree(snapshots.dishPhotos(p)))
                    dishes[dishes.indexOf(dish)]=changed
                    result=changed
                }
                "deleteDish" -> { if(expectedVersion(args)!=snapshots.version(dish)) conflict();dishes.remove(dish) }
                "addFoodEntry" -> { if(items.size>=100) invalid();result=snapshots.entry(p);items.add(result) }
                "updateFoodEntry" -> {
                    val oldItem=items.first { it.path("id").stringValue()==childId }
                    result = snapshots.patchEntry(oldItem,p)
                    items[items.indexOf(oldItem)] = result
                }
                "deleteFoodEntry" -> {
                    val item=items.first { it.path("id").stringValue()==childId }
                    if(expectedVersion(args)!=snapshots.version(item)) conflict();items.remove(item)
                }
            }
            if (op == "deleteFoodEntry" && items.isEmpty() && !dish.hasNonNull("recipeFact")) {
                dishes.remove(dish)
            } else if(op in setOf("addFoodEntry","updateFoodEntry","deleteFoodEntry")) {
                dish.set("items",mapper.valueToTree(items));dish.set("nutrition",snapshots.total(items));dish.put("version",snapshots.version(dish)+1)
            }
        }
        // Old snapshots can still contain an empty ordinary dish. A recipe needs no items.
        if ((op == "deleteDish" || op == "deleteFoodEntry") && dishes.none(::hasFood)) {
            return deleteMeal(user,old,correlationId)
        }
        meal.set("dishes",mapper.valueToTree(dishes));meal.set("nutrition",snapshots.total(dishes));meal.put("version",old.version+1)
        if (op == "addDishToMeal" || (op == "updateDish" && p.has("mediaIds"))) {
            photos.attachDishes(listOf(requireNotNull(result)))
        }
        saveMeal(user,old,meal,correlationId)
        if (op == "updateDiaryRecipeAmount" || op == "updateDish") {
            val current = meal.path("dishes").single { it.path("id").asString() == childId }
            result = if (op == "updateDish") current else current.path("recipeFact")
        }
        return Result(if(op.startsWith("delete")) 204 else if(op.startsWith("add")) 201 else 200,result)
    }
    private val timeFields = listOf("eatenAt","localDate","timezone")

    internal fun historyDish(user: UUID, source: JsonNode): JsonNode {
        val id = snapshots.uuid(source, "historyDishId").toString()
        val meal = mealForChild(user, id, true) ?: missing()
        val dish = row("meals",user,meal).document!!.path("dishes").single { it.path("id").asString() == id }
        if (!dish.has("recipeFact")) invalid()
        if (snapshots.version(dish) != snapshots.version(source,"historyVersion")) conflict()
        return dish
    }

    internal fun createRecipe(user: UUID, key: UUID, hash: String, input: JsonNode, basis: JsonNode,
                              fact: ObjectNode, correlation: UUID): JsonNode {
        val mealId = UUID.randomUUID()
        val dishId = UUID.randomUUID()
        val meal = snapshots.obj("id" to mealId, "version" to 1L, "localDate" to input.path("localDate"),
            "timezone" to input.path("timezone"), "eatenAt" to snapshots.timestamp(input,"eatenAt").toInstant().toString())
        fact.put("mealId", mealId.toString()).put("dishId", dishId.toString()).put("version", 1L)
        timeFields.forEach { fact.set(it, meal.path(it)) }
        for (name in listOf("plannedAmount","cookingSessionId","cookingSessionVersion")) {
            if (basis.hasNonNull(name)) fact.set(name, basis.path(name))
        }
        val dish = snapshots.obj("id" to dishId, "mealId" to mealId, "name" to basis.path("title"), "version" to 1L,
            "mediaIds" to emptyList<UUID>(), "photos" to emptyList<String>(), "items" to emptyList<String>(),
            "nutrition" to fact.path("nutrition"), "canonicalCarbs" to true, "recipeSnapshot" to basis)
        if (input.path("source").has("planItemId")) {
            for (name in listOf("planId","planItemId","plannedCookId"))
                fact.put(name,snapshots.uuid(input.path("source"), name).toString())
            fact.put("planRevision", snapshots.version(input.path("source"),"planRevision"))
        }
        dish.set("recipeFact",fact)
        meal.set("dishes",mapper.valueToTree(listOf(dish)))
        meal.set("nutrition",fact.path("nutrition"))
        insert("meals",user,mealId,key,hash,meal)
        mealEvent(user,meal,"created",correlation)
        dayEvent(user,snapshots.date(meal),correlation)
        if (fact.has("planItemId")) linkEvent(user,fact,true,null,correlation)
        return fact
    }

    private fun linkedFacts(user: UUID, items: Collection<UUID>): List<JsonNode> {
        if (items.isEmpty()) return emptyList()
        return jdbc.query("""SELECT (dish->'recipeFact')::text
                        FROM meals CROSS JOIN LATERAL jsonb_array_elements(document->'dishes') dish
                        WHERE user_id=? AND document IS NOT NULL
                        AND dish->'recipeFact'->>'planItemId' IN (${items.joinToString { "?" }})
                        ORDER BY local_date,id""", { rs, _ -> mapper.readTree(rs.getString(1)) },
                        user, *items.map(UUID::toString).toTypedArray())
    }

    internal fun dayVersion(user: UUID, date: LocalDate): Long = jdbc.queryForObject(
        "SELECT coalesce((SELECT version FROM day_versions WHERE user_id=? AND local_date=? AND kind='day'),0)",
        Long::class.java,user,date)!!

    private fun changedFacts(user: UUID, before: JsonNode, after: JsonNode?, correlation: UUID?) {
        for (old in before.path("dishes").filter { it.path("recipeFact").has("planItemId") }) {
            val current = after?.path("dishes")?.firstOrNull { it.path("id") == old.path("id") }
            if (current != null && snapshots.version(old) == snapshots.version(current)) continue
            val fact = (current ?: old).path("recipeFact")
            val previous = snapshots.date(before).takeUnless { it == snapshots.date(fact) }
            linkEvent(user, fact, current != null, previous, correlation)
        }
    }

    // Full replacement, including a terminal version for deletion delivered before creation.
    private fun linkEvent(user: UUID, fact: JsonNode, active: Boolean, previous: LocalDate?, correlation: UUID?) {
        val version = if (active) snapshots.version(fact) else Math.addExact(snapshots.version(fact), 1)
        val day = snapshots.date(fact)
        val dish = snapshots.uuid(fact, "dishId")
        val payload = snapshots.obj("accountId" to user, "mealId" to fact.path("mealId"), "dishId" to dish,
            "planItemId" to fact.path("planItemId"), "plannedCookId" to fact.path("plannedCookId"),
            "factVersion" to version, "eatenDate" to day.toString(), "dayVersion" to dayVersion(user,day),
            "active" to active)
        if (previous != null) payload.put("previousDate",previous.toString())
            .put("previousDayVersion",dayVersion(user,previous))
        event(user,"nutrition.plan_item_fact.changed","dish",dish.toString(),version,payload,correlation)
    }

    private fun saveMeal(user: UUID,old: Row,value: ObjectNode,correlationId: UUID?) {
        value.put("eatenAt",snapshots.timestamp(value,"eatenAt").toInstant().toString())
        for (dish in value.path("dishes").filter { it.has("recipeFact") }) {
            val fact = dish.path("recipeFact") as ObjectNode
            if (snapshots.version(fact) == snapshots.version(dish) &&
                timeFields.any { fact.path(it) != value.path(it) }) {
                (dish as ObjectNode).put("version", Math.addExact(snapshots.version(dish),1))
            }
            fact.put("version", snapshots.version(dish))
            timeFields.forEach { fact.set(it, value.path(it)) }
        }
        update("meals",user,old.id,value);mealEvent(user,value,"updated",correlationId)
        setOf(old.day!!,snapshots.date(value)).forEach { dayEvent(user,it,correlationId) }
        changedFacts(user,old.document!!,value,correlationId)
    }
    private fun validateWater(value: JsonNode) {
        val amount=value.path("amountMl")
        if(!amount.isIntegralNumber) invalid()
        snapshots.number(amount,true,java.math.BigDecimal(100000));snapshots.validateTime(value,"consumedAt")
    }
    private fun hasFoodInMeal(meal: JsonNode) = meal.path("dishes").any(::hasFood)

    internal fun mealsOnDay(user: UUID, date: LocalDate) =
        documents("meals",user,date).filter(::hasFoodInMeal)

    private fun day(user: UUID,date: LocalDate): ObjectNode {
        val meals=mealsOnDay(user,date).sortedBy { snapshots.timestamp(it,"eatenAt").toInstant() }
        return snapshots.obj("date" to date,"meals" to meals,"total" to snapshots.total(meals))
    }
    private fun nextDayVersion(user: UUID,date: LocalDate,kind: String): Long = jdbc.queryForObject(
        "INSERT INTO day_versions(user_id,local_date,kind,version) VALUES (?,?,?,1) ON CONFLICT(user_id,local_date,kind) DO UPDATE SET version=day_versions.version+1 RETURNING version",Long::class.java,user,date,kind)!!
    private fun mealEvent(user: UUID,value: ObjectNode,action: String,correlationId: UUID?) = event(user,"nutrition.meal.$action","meal",value.path("id").stringValue(),snapshots.version(value),
        snapshots.obj("mealId" to value.path("id"),"userId" to user,"eatenAt" to value.path("eatenAt")),correlationId)
    private fun dayEvent(user: UUID,date: LocalDate,correlationId: UUID?): JsonNode {
        val meals = mealsOnDay(user,date)
        val totals = snapshots.total(meals)
        event(user,"nutrition.day.changed","nutrition_day","$user:$date",nextDayVersion(user,date,"day"),
            snapshots.obj("userId" to user,"localDate" to date,"nutritionTotals" to totals,
                "mealCount" to meals.size, "hasFoodEntries" to meals.isNotEmpty(),
                "zoneProvenance" to zoneProvenance(meals)),correlationId, wireVersion = 3)
        return totals
    }
    private fun waterEvent(user: UUID,date: LocalDate,correlationId: UUID?) {
        // In each UTC hour the first and last drink cover every intermediate drink's
        // two-hour inactivity window. Progress needs the full volume of that hour,
        // including drinks at the same instant. At most 60 UTC hours fit a local date.
        class Hour(var first: Instant, var last: Instant, var amountMl: Long = 0)
        val entries = documents("water_entries", user, date)
        val hours = sortedMapOf<Instant, Hour>()
        var total = 0L
        for (entry in entries) {
            val amount = entry.path("amountMl").longValue()
            total += amount
            if (total !in 0..Int.MAX_VALUE.toLong()) invalid()
            val time = snapshots.timestamp(entry, "consumedAt").toInstant()
            val hour = hours.getOrPut(time.truncatedTo(ChronoUnit.HOURS)) { Hour(time, time) }
            hour.first = minOf(hour.first, time)
            hour.last = maxOf(hour.last, time)
            hour.amountMl += amount
        }
        val times = hours.values.flatMap { listOf(it.first, it.last) }.distinct()
        event(user,"nutrition.water.changed","water_day","$user:$date",nextDayVersion(user,date,"water"),snapshots.obj("userId" to user,"localDate" to date,
            "totalMl" to total,"lastConsumedAt" to times.lastOrNull(), "hourlyConsumptionTimes" to times,
            "hourlyConsumptionMl" to hours.values.map { it.amountMl },
            "zoneProvenance" to zoneProvenance(entries)),correlationId)
    }

    private fun zoneProvenance(entries: List<JsonNode>): JsonNode {
        val zones = entries.map { it.path("timezone").stringValue() }.distinct()
        return when {
            entries.isEmpty() -> snapshots.obj("state" to "EMPTY")
            zones.size == 1 && zones.single() != null -> snapshots.obj("state" to "SINGLE", "timezone" to zones.single())
            else -> snapshots.obj("state" to "MIXED")
        }
    }

    private fun event(user: UUID,type: String,aggregate: String,id: String,version: Long,payload: JsonNode,correlationId: UUID?, wireVersion: Int = 1) {
        val envelope=EventEnvelope(UUID.randomUUID(),type,wireVersion,Instant.now(),"nutrition",aggregate,id,payload,version,correlationId=correlationId)
        val body = if (type == "nutrition.day.changed" || type == "nutrition.water.changed") {
            progress.append(user, envelope.eventId) { seq ->
                val sequenced = (payload.deepCopy() as ObjectNode).put("sourceSeq", seq)
                mapper.writeValueAsString(envelope.copy(payload = sequenced))
            }
        } else mapper.writeValueAsString(envelope)
        jdbc.update("INSERT INTO outbox_events(event_id,user_id,envelope,subject) VALUES (?,?,?::jsonb,?)",envelope.eventId,user,body,envelope.subject())
    }
}
