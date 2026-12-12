package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.normalize
import com.cookie.recipe.generated.operatorapi.api.DraftsApi
import com.cookie.recipe.generated.operatorapi.api.ImportsApi
import com.cookie.recipe.generated.operatorapi.model.*
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

@Component
@OperatorOnly
class DraftStore(private val editors: Editors, private val schema: EditorialSchema) {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private fun query(sql: String, vararg args: Any) = jdbc.queryForList(sql, *args).map { row ->
        mapper.document(row.filterValues { it != null }.mapValues { (field, value) ->
            if (field in setOf("errors", "stale_bindings") && value is String) mapper.readTree(value) else value
        })
    }

    fun card(key: String) = jdbc.queryForList("SELECT * FROM recipes WHERE editorial_key=?", key).singleOrNull()
        ?: throw RecipeFailure("NOT_FOUND", 404)

    fun draft(key: String): Document {
        val recipe = card(key)
        val id = recipe.getValue("id") as UUID
        val row = jdbc.queryForList("SELECT document::text,source_batch_id,validation_state,validation_report::text,review_digest FROM recipe_drafts WHERE recipe_id=?",id)
            .singleOrNull() ?: throw RecipeFailure("DRAFT_NOT_FOUND", 404)
        return buildMap {
            put("recipeId",id)
            row["source_batch_id"]?.let { put("batchId",it) }
            put("editVersion",recipe.getValue("edit_version")!!)
            put("document",mapper.readTree(row["document"] as String))
            put("validationState",row["validation_state"]!!)
            put("errors",mapper.readTree(row["validation_report"] as String))
            row["review_digest"]?.let { put("reviewDigest",it) }
            put("bindings",query("""SELECT variant_key,line_key,requirement_id,ingredient_id,profile_id,binding_mode,confirmed
                FROM draft_ingredient_bindings WHERE recipe_id=? ORDER BY variant_key,line_key""",id))
        }
    }

    internal fun batch(operator: UUID): UUID = UUID.randomUUID().also {
        jdbc.update("INSERT INTO import_batches(id,operator_id,format_version) VALUES(?,?,1)",it,operator)
    }

    internal fun batchVersion(batch: UUID) =
        jdbc.queryForList("SELECT version FROM import_batches WHERE id=?",Long::class.java,batch).singleOrNull()
            ?: throw RecipeFailure("NOT_FOUND",404)

    internal fun report(batch: UUID): Document {
        val version = batchVersion(batch)
        val requirements = jdbc.queryForList("""SELECT id,status,version,requirement::text,candidates::text,selected_profile_id
            FROM import_requirements WHERE batch_id=? ORDER BY match_key""",batch).map { row ->
            mapper.document(row + listOf("requirement","candidates").associateWith { mapper.readTree(row[it] as String) })
        }
        // UNCHANGED links to the original batch. Only its own SAVED row can supply a live edit version.
        return mapOf("batchId" to batch, "version" to version, "requirements" to requirements,
            "items" to query("""SELECT i.position,i.editorial_key,i.status,i.errors::text,i.recipe_id,i.draft_version,
                r.edit_version,d.validation_state,i.source_batch_id,d.recipe_id IS NOT NULL AS "current",
                COALESCE((SELECT jsonb_agg(jsonb_build_object('variant_key',b.variant_key,'line_key',b.line_key,
                    'binding_mode',b.binding_mode) ORDER BY b.variant_key,b.line_key)
                    FROM draft_ingredient_bindings b WHERE b.recipe_id=d.recipe_id
                    AND NOT b.confirmed AND b.ingredient_id IS NOT NULL),'[]'::jsonb)::text AS stale_bindings
                FROM import_items i LEFT JOIN recipe_drafts d ON d.recipe_id=i.recipe_id
                    AND d.source_batch_id=i.batch_id AND d.source_batch_id=i.source_batch_id
                LEFT JOIN recipes r ON r.id=d.recipe_id WHERE i.batch_id=? ORDER BY i.position""",batch))
    }

    internal fun candidates(spec: JsonNode): Pair<String, List<Document>> {
        val term = normalize(spec.text("name"))
        val key = spec.text("ingredientKey")
        val found = query("""SELECT DISTINCT i.editorial_key AS "ingredientKey",i.name,i.base_unit AS "baseUnit",
            p.editorial_key AS "profileKey",p.id AS "profileId",p.id=i.primary_profile_id AS "primary"
            FROM ingredients i JOIN ingredient_profiles p ON p.ingredient_id=i.id
            LEFT JOIN ingredient_aliases a ON a.ingredient_id=i.id
            WHERE i.active AND p.active AND i.state=? AND (i.normalized_name=? OR a.normalized_alias=?)
            AND (?='' OR i.editorial_key=?) AND (?='' OR p.editorial_key=?)
            ORDER BY "primary" DESC,"ingredientKey","profileKey" """, spec.text("state"),term,term,key,key,
            spec.text("profileKey"),spec.text("profileKey"))
        val options = found.filter { it["baseUnit"] == spec.text("baseUnit") }
        val state = when {
            found.isEmpty() -> "MISSING"
            options.isEmpty() -> "INCOMPATIBLE_UNIT"
            options.map { it["ingredientKey"] }.distinct().size > 1 -> "AMBIGUOUS"
            options.size > 1 -> "MULTIPLE_PROFILES"
            else -> "SINGLE_MATCH"
        }
        return state to options
    }

    private fun requirement(batch: UUID, spec: JsonNode): UUID {
        val match = mapper.digest(listOf(normalize(spec.text("name")),spec.text("state"),spec.text("baseUnit"),
            spec.text("ingredientKey"),spec.text("profileKey")))
        jdbc.queryForList("SELECT id FROM import_requirements WHERE batch_id=? AND match_key=?",UUID::class.java,batch,match)
            .singleOrNull()?.let { return it }
        val (status, options) = candidates(spec)
        val id = UUID.randomUUID()
        jdbc.update("""INSERT INTO import_requirements(id,batch_id,match_key,requirement,status,candidates)
            VALUES(?,?,?,?::jsonb,?,?::jsonb)""",id,batch,match,spec.toString(),status,mapper.writeValueAsString(options))
        return id
    }

    internal fun bumpBatch(operator: UUID, batch: UUID) {
        val after = jdbc.queryForObject("UPDATE import_batches SET version=version+1 WHERE id=? RETURNING version",
            Long::class.java,batch)!!
        editors.audit(operator,"batch",batch,after-1,after,mapper.digest(listOf(batch,after)))
    }

    fun touchReport(operator: UUID, id: UUID) {
        jdbc.queryForList("SELECT source_batch_id FROM recipe_drafts WHERE recipe_id=? AND source_batch_id IS NOT NULL",
            UUID::class.java,id).singleOrNull()?.let { bumpBatch(operator,it) }
    }

    internal fun bumpRequirement(operator: UUID, id: UUID) {
        val after = jdbc.queryForObject("UPDATE import_requirements SET version=version+1 WHERE id=? RETURNING version",
            Long::class.java,id)!!
        editors.audit(operator,"requirement",id,after-1,after,mapper.digest(listOf(id,after)))
    }

    fun removeDraft(id: UUID, operator: UUID) {
        // Membership is part of the precondition for a bulk choice, even if other drafts remain.
        jdbc.queryForList("""SELECT DISTINCT requirement_id FROM draft_ingredient_bindings
            WHERE recipe_id=? AND binding_mode='BATCH'""", UUID::class.java,id)
            .forEach { bumpRequirement(operator,requireNotNull(it)) }
        touchReport(operator,id)
        jdbc.update("DELETE FROM recipe_drafts WHERE recipe_id=?",id)
    }

    internal fun selectedProfile(spec: JsonNode, ingredient: String, profile: String) =
        jdbc.queryForList("""SELECT i.id,i.version,p.id pid,p.version pv FROM ingredients i
            JOIN ingredient_profiles p ON p.ingredient_id=i.id WHERE i.editorial_key=? AND i.active AND p.active
            AND i.state=? AND i.base_unit=? AND ((?='' AND i.primary_profile_id=p.id) OR p.editorial_key=?)""",
            ingredient,spec.text("state"),spec.text("baseUnit"),profile,profile).singleOrNull()
            ?: throw RecipeFailure("INCOMPATIBLE_PROFILE")

    private fun directBinding(id: UUID, variantKey: String, line: JsonNode) {
        val spec = line.path("ingredient")
        if (spec.text("baseUnit") != line.path("input").text("unit") || candidates(spec).second.size != 1)
            throw RecipeFailure("INCOMPATIBLE_PROFILE")
        val row = selectedProfile(spec,spec.text("ingredientKey"),spec.text("profileKey"))
        jdbc.update("""INSERT INTO draft_ingredient_bindings(recipe_id,variant_key,line_key,ingredient_id,
            ingredient_version,profile_id,profile_version,binding_mode,confirmed)
            VALUES(?,?,?,?,?,?,?,'DIRECT',true)""",
            id,variantKey,line.text("key"),row["id"],row["version"],row["pid"],row["pv"])
    }

    fun save(importBatch: UUID?, operator: UUID, doc: JsonNode, expected: Long, restore: Boolean = false): UUID {
        schema.validate(doc)
        val key = doc.text("editorialKey")
        val hash = mapper.digest(doc)
        val old = jdbc.queryForList("""SELECT r.id,r.edit_version,d.document_hash FROM recipes r
            LEFT JOIN recipe_drafts d ON r.id=d.recipe_id WHERE editorial_key=?""",key).singleOrNull()
        val id = old?.get("id") as? UUID ?: UUID.randomUUID()
        expect(old?.get("edit_version") as? Long ?: 0, expected)
        val rawLines = doc.rows("variants").flatMap { it.rows("lines") }
        val direct = importBatch == null && !restore && rawLines.isNotEmpty() && rawLines.all {
            val ingredient = it.path("ingredient")
            ingredient.has("ingredientKey") && ingredient.has("profileKey")
        }
        if (old?.get("document_hash") == hash && !restore) {
            // A conditional PUT can pin the explicit keys of an unresolved import or refresh stale direct links.
            val needsBinding = direct && jdbc.queryForObject("""SELECT EXISTS(
                SELECT FROM draft_ingredient_bindings b WHERE b.recipe_id=? AND (
                    b.binding_mode IN ('BATCH','OVERRIDE') OR NOT b.confirmed OR (b.binding_mode='DIRECT' AND NOT EXISTS (
                        SELECT FROM ingredients i JOIN ingredient_profiles p ON p.ingredient_id=i.id
                        WHERE i.id=b.ingredient_id AND p.id=b.profile_id AND i.active AND p.active
                            AND i.version=b.ingredient_version AND p.version=b.profile_version))))""",
                Boolean::class.java,id) == true
            if (!needsBinding) return id
        }
        val previous = if (old != null && !restore && old["document_hash"] == null) {
            jdbc.queryForList("""SELECT document::text FROM recipe_versions v JOIN recipes r
                ON v.recipe_id=r.id AND v.version_number=r.current_version WHERE r.id=?""",String::class.java,id)
                .singleOrNull()?.let { mapper.readTree(it) }?.takeIf { mapper.digest(it.path("metadata")) == hash }
        } else null
        if (previous != null && !direct) throw RecipeFailure("UNCHANGED_PUBLICATION",409)
        val source = if (direct) null else importBatch ?: batch(operator)
        if (old == null) jdbc.update("INSERT INTO recipes(id,editorial_key) VALUES(?,?)",id,key)
        if (old?.get("document_hash") != null) removeDraft(id,operator)
        jdbc.update("""INSERT INTO recipe_drafts(recipe_id,based_on_version,document,document_hash,validation_state,updated_by,source_batch_id)
            SELECT id,current_version,?::jsonb,?,'INCOMPLETE',?,? FROM recipes WHERE id=?""",doc.toString(),hash,operator,source,id)
        val variants = mutableSetOf<String>()
        for (variant in doc.rows("variants")) {
            require(variants.add(variant.text("key")))
            val lines = mutableSetOf<String>()
            for (line in variant.rows("lines")) {
                require(lines.add(line.text("key")))
                if (source == null) directBinding(id,variant.text("key"),line)
                else {
                    val requirement = requirement(source,line.path("ingredient"))
                    jdbc.update("""INSERT INTO draft_ingredient_bindings(recipe_id,variant_key,line_key,requirement_id)
                        VALUES(?,?,?,?)""",id,variant.text("key"),line.text("key"),requirement)
                }
            }
        }
        if (previous != null) {
            // Identical editorial JSON may now point to a different profile or revised nutrient values.
            val same = try {
                mapper.node(BoundVariants(editors).load(id,doc)) == mapper.node(previous.rows("variants").map { it.path("variant") })
            } catch (failure: RecipeFailure) {
                if (failure.code!="MISSING_NUTRIENT") throw failure
                false // incomplete profiles can still be saved for review
            }
            if (same) throw RecipeFailure("UNCHANGED_PUBLICATION",409)
        }
        refresh(id,operator)
        if (importBatch == null && source != null) recordItem(source,0,key,id,"SAVED",null)
        return id
    }

    internal fun refresh(id: UUID, operator: UUID, revalidating: Boolean = false) {
        // Persist exactly which checked rows went stale, including overrides. Report reads must
        // not observe dictionary changes until revalidation has also advanced the batch version.
        val changed = jdbc.update("""UPDATE draft_ingredient_bindings b SET confirmed=false
            WHERE b.recipe_id=? AND b.confirmed AND b.frozen IS NULL AND NOT EXISTS (
                SELECT FROM ingredients i JOIN ingredient_profiles p ON p.ingredient_id=i.id
                WHERE i.id=b.ingredient_id AND p.id=b.profile_id AND i.active AND p.active
                    AND i.version=b.ingredient_version AND p.version=b.profile_version)""",id)
        if (revalidating && changed == 0) return
        val doc = mapper.readTree(jdbc.queryForObject("SELECT document::text FROM recipe_drafts WHERE recipe_id=?",String::class.java,id)!!)
        val missing = schema.missing(doc)
        val unresolved = jdbc.queryForObject("""SELECT count(*) FROM draft_ingredient_bindings
            WHERE recipe_id=? AND NOT confirmed""",Int::class.java,id)!!
        val status = when {
            missing.isNotEmpty() -> "INCOMPLETE"
            unresolved > 0 -> "NEEDS_MAPPING"
            else -> "READY_FOR_REVIEW"
        }
        jdbc.update("""UPDATE recipe_drafts SET validation_state=?,validation_report=?::jsonb,review_digest=NULL,
            updated_by=?,updated_at=now() WHERE recipe_id=?""",status,mapper.writeValueAsString(missing),operator,id)
        val edit = jdbc.queryForObject("UPDATE recipes SET edit_version=edit_version+1,updated_at=now() WHERE id=? RETURNING edit_version",
            Long::class.java,id)!!
        editors.audit(operator,"draft",id,edit-1,edit,mapper.digest(doc))
    }

    internal fun recordItem(batch: UUID, position: Int, key: String, id: UUID?, status: String, error: String?) {
        jdbc.update("""INSERT INTO import_items(batch_id,position,editorial_key,recipe_id,draft_version,status,errors,source_batch_id)
            VALUES(?,?,?,?,(SELECT edit_version FROM recipes WHERE id=?),?,?::jsonb,
                (SELECT source_batch_id FROM recipe_drafts WHERE recipe_id=?))""",
            batch,position,key,id,id,status,mapper.writeValueAsString(listOfNotNull(error)),id)
    }

    internal fun bindBatch(operator: UUID, spec: JsonNode, choice: JsonNode, requirement: UUID): UUID {
        val key = choice.text("ingredientKey").ifBlank { choice.path("newIngredient").text("editorialKey") }
        val pk = choice.text("profileKey").ifBlank { choice.path("newProfile").text("editorialKey") }
        val row = selectedProfile(spec,key,pk)
        if (jdbc.queryForObject("""SELECT NOT EXISTS(SELECT FROM draft_ingredient_bindings
                WHERE requirement_id=? AND binding_mode='BATCH')""",Boolean::class.java,requirement) == true)
            throw RecipeFailure("STALE_MAPPING",409)
        jdbc.update("""UPDATE import_requirements SET selected_profile_id=?,status='CONFIRMED',version=version+1
            WHERE id=?""",row["pid"],requirement)
        jdbc.queryForList("""UPDATE draft_ingredient_bindings SET ingredient_id=?,ingredient_version=?,profile_id=?,
            profile_version=?,confirmed=true WHERE requirement_id=? AND binding_mode='BATCH'
            AND (NOT confirmed OR (ingredient_id,ingredient_version,profile_id,profile_version) IS DISTINCT FROM (?,?,?,?))
            RETURNING recipe_id""",UUID::class.java,row["id"],row["version"],row["pid"],row["pv"],requirement,
            row["id"],row["version"],row["pid"],row["pv"]).distinct().forEach { refresh(requireNotNull(it),operator) }
        return row["pid"] as UUID
    }
}

@RestController
@OperatorOnly
class Drafts(
    private val editors: Editors, private val dictionary: Dictionary, private val store: DraftStore,
) : DraftsApi, ImportsApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private val editorialKeyPattern = Regex("[a-z][a-z0-9_-]{0,63}")

    override fun getRecipeDraft(editorialKey: String) = editors.run { store.draft(editorialKey) }

    override fun listRecipesForOperator(q: String?, status: String?, cursor: String?) = editors.run {
        editors.page(cursor) { limit, offset ->
            jdbc.queryForList("""SELECT id,editorial_key,status,current_version,edit_version,d.recipe_id IS NOT NULL has_draft
                FROM recipes r LEFT JOIN recipe_drafts d ON r.id=d.recipe_id
                WHERE (?::text IS NULL OR status=?) AND strpos(lower(editorial_key),?)>0 ORDER BY editorial_key
                LIMIT ? OFFSET ?""", status,status,q.orEmpty().lowercase(),limit,offset).map { mapper.document(it) }
        }
    }

    override fun getRecipeImport(batchId: UUID) = editors.run { store.report(batchId) }

    override fun putRecipeDraft(editorialKey: String, idempotencyKey: UUID, recipeDocument: RecipeDocument,
                                ifMatch: String?, ifNoneMatch: String?): Reply {
        val expected = version(ifMatch,ifNoneMatch)
        val doc = mapper.node(recipeDocument)
        require(doc.text("editorialKey") == editorialKey)
        return editors.run(idempotencyKey,doc,expected,expected==0L) { operator ->
            store.save(null,operator,doc,expected)
            store.draft(editorialKey)
        }
    }

    override fun importRecipeBatch(idempotencyKey: UUID, importBatch: ImportBatch): Reply {
        require(importBatch.formatVersion == 1 && importBatch.items.size in 1..100)
        val items = mapper.node(importBatch).rows("items")
        val duplicate = items.groupingBy { it.path("document").text("editorialKey") }.eachCount().filterValues { it>1 }.keys
        return editors.run(idempotencyKey,importBatch,created=true) { operator ->
            val batch = store.batch(operator)
            items.forEachIndexed { index,item ->
                val doc = item.path("document")
                val key = doc.text("editorialKey").takeIf { editorialKeyPattern.matches(it) }.orEmpty()
                var error: String? = null
                val id = try {
                    require(item.isObject && item.size()==2 && item.path("expectedEditVersion").isIntegralNumber &&
                        item.path("expectedEditVersion").canConvertToLong())
                    if (key.isNotEmpty() && key in duplicate) throw RecipeFailure("DUPLICATE_KEY")
                    val tx = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(jdbc.dataSource!!)
                    val point = tx.setSavepoint()
                    try {
                        store.save(batch,operator,doc,item.path("expectedEditVersion").asLong())
                    } catch (e: RuntimeException) {
                        tx.rollback(point)
                        throw e
                    } finally {
                        tx.releaseSavepoint(point)
                        org.springframework.jdbc.datasource.DataSourceUtils.releaseConnection(tx,jdbc.dataSource)
                    }
                } catch (e: RecipeFailure) {
                    error=e.code
                    null
                } catch (_: IllegalArgumentException) {
                    error="INVALID_DOCUMENT"
                    null
                }
                val status = when {
                    id==null -> "ERROR"
                    store.card(key)["edit_version"] == item.path("expectedEditVersion").asLong() -> "UNCHANGED"
                    else -> "SAVED"
                }
                store.recordItem(batch,index,key,id,status,error)
            }
            store.report(batch)
        }.also { reply ->
            if (reply.statusCode.value()==201) {
                val report = mapper.node(reply.body!!)
                val metrics = editors.db.metrics
                metrics.counter("cookie.recipe.import.items").increment(report.rows("items").size.toDouble())
                metrics.counter("cookie.recipe.import.mapping.unresolved").increment(
                    report.rows("requirements").count { it.text("status")!="CONFIRMED" }.toDouble())
            }
        }
    }

    override fun overrideRecipeDraftIngredient(editorialKey: String, variantKey: String, lineKey: String,
                                               idempotencyKey: UUID, ifMatch: String, binding: Binding) =
        editors.run(idempotencyKey,binding,version(ifMatch)) { operator ->
            require(editorialKeyPattern.matches(binding.ingredientKey) && editorialKeyPattern.matches(binding.profileKey))
            val card = store.card(editorialKey)
            expect(card["edit_version"] as Long,version(ifMatch))
            val id = card["id"] as UUID
            val row = jdbc.queryForList("""SELECT r.id,r.requirement::text,b.binding_mode FROM draft_ingredient_bindings b
                JOIN import_requirements r ON b.requirement_id=r.id WHERE b.recipe_id=? AND b.variant_key=? AND b.line_key=?""",
                id,variantKey,lineKey).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
            val chosen = store.selectedProfile(mapper.readTree(row["requirement"] as String),binding.ingredientKey,binding.profileKey)
            if (row["binding_mode"] == "BATCH") store.bumpRequirement(operator,row["id"] as UUID)
            jdbc.update("""UPDATE draft_ingredient_bindings SET ingredient_id=?,ingredient_version=?,profile_id=?,
                profile_version=?,confirmed=true,frozen=NULL,binding_mode='OVERRIDE'
                WHERE recipe_id=? AND variant_key=? AND line_key=?""",
                chosen["id"],chosen["version"],chosen["pid"],chosen["pv"],id,variantKey,lineKey)
            store.refresh(id,operator)
            store.touchReport(operator,id)
            store.draft(editorialKey)
        }

    override fun resolveRecipeImportRequirement(batchId: UUID, requirementId: UUID, idempotencyKey: UUID, ifMatch: String,
                                                resolution: Resolution) =
        editors.run(idempotencyKey,resolution,version(ifMatch)) { operator ->
            val row = jdbc.queryForList("SELECT requirement::text,version FROM import_requirements WHERE id=? AND batch_id=?",
                requirementId,batchId).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
            expect(row["version"] as Long,version(ifMatch))
            val spec = mapper.readTree(row["requirement"] as String)
            require((resolution.newIngredient == null) != (resolution.ingredientKey == null))
            require(resolution.newProfile == null || (resolution.ingredientKey != null && resolution.profileKey == null))
            require(listOfNotNull(resolution.ingredientKey,resolution.profileKey).all(editorialKeyPattern::matches))
            resolution.newIngredient?.let(dictionary::validateIngredient)
            resolution.newProfile?.let(dictionary::validateProfile)
            resolution.newIngredient?.let {
                if (store.candidates(spec).second.isNotEmpty()) throw RecipeFailure("CANDIDATES_CHANGED",409)
                val saved = dictionary.save(it.editorialKey,mapper.node(it),0)
                editors.audit(operator,"ingredient",saved.getValue("ingredientId") as UUID,0,1,mapper.digest(it))
            }
            resolution.newProfile?.let { profile ->
                val key = requireNotNull(resolution.ingredientKey)
                val old = dictionary.get(key)
                val next = old - setOf("version","ingredientId") + ("profiles" to (mapper.node(old).rows("profiles")+listOf(mapper.node(profile))))
                val before = old["version"] as Long
                val saved = dictionary.save(key,mapper.node(next),before)
                editors.audit(operator,"ingredient",saved.getValue("ingredientId") as UUID,before,before+1,mapper.digest(next))
            }
            val selected = store.bindBatch(operator,spec,mapper.node(resolution),requirementId)
            store.bumpBatch(operator,batchId)
            // Persist only the result for this requirement. Replays return this original resource ETag.
            mapOf("batchId" to batchId,"requirementId" to requirementId,"version" to version(ifMatch)+1,
                "status" to "CONFIRMED","selected_profile_id" to selected)
        }

    override fun revalidateRecipeImport(batchId: UUID, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,expected=version(ifMatch)) { operator ->
            expect(store.batchVersion(batchId),version(ifMatch))
            jdbc.queryForList("SELECT recipe_id FROM recipe_drafts WHERE source_batch_id=?",UUID::class.java,batchId)
                .forEach { store.refresh(requireNotNull(it),operator,revalidating=true) }
            jdbc.queryForList("SELECT id,version,requirement::text FROM import_requirements WHERE batch_id=?",batchId).forEach {
                val (status,choices) = store.candidates(mapper.readTree(it["requirement"] as String))
                val id = it["id"] as UUID
                val before = it["version"] as Long
                jdbc.update("""UPDATE import_requirements r SET candidates=?::jsonb,version=version+1,status=CASE
                    WHEN EXISTS(SELECT FROM draft_ingredient_bindings b WHERE b.requirement_id=r.id
                        AND b.binding_mode='BATCH' AND NOT b.confirmed AND b.ingredient_id IS NOT NULL) THEN 'STALE_MAPPING'
                    WHEN selected_profile_id IS NOT NULL THEN 'CONFIRMED' ELSE ? END WHERE id=?""",
                    mapper.writeValueAsString(choices),status,id)
                editors.audit(operator,"requirement",id,before,before+1,mapper.digest(choices))
            }
            jdbc.update("UPDATE import_batches SET version=version+1 WHERE id=?",batchId)
            store.report(batchId)
        }
}
