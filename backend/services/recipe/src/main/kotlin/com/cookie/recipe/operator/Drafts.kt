package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.normalize
import com.cookie.recipe.generated.operatorapi.api.DraftsApi
import com.cookie.recipe.generated.operatorapi.api.ImportsApi
import com.cookie.recipe.generated.operatorapi.model.*
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

@RestController
@OperatorOnly
class Drafts(
    private val editors: Editors, private val dictionary: Dictionary, private val schema: EditorialSchema,
) : DraftsApi, ImportsApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    private fun query(sql: String, vararg args: Any) = jdbc.queryForList(sql, *args).map { mapper.document(it) }

    fun card(key: String) = jdbc.queryForList("SELECT * FROM recipes WHERE editorial_key=?", key).singleOrNull()
        ?: throw RecipeFailure("NOT_FOUND", 404)

    fun draft(key: String): Document {
        val recipe = card(key)
        val id = recipe.getValue("id") as UUID
        val row = jdbc.queryForList("SELECT document::text,validation_state,validation_report::text,review_digest FROM recipe_drafts WHERE recipe_id=?",id)
            .singleOrNull() ?: throw RecipeFailure("DRAFT_NOT_FOUND", 404)
        return buildMap {
            put("recipeId",id)
            put("editVersion",recipe.getValue("edit_version")!!)
            put("document",mapper.readTree(row["document"] as String))
            put("validationState",row["validation_state"]!!)
            put("errors",mapper.readTree(row["validation_report"] as String))
            row["review_digest"]?.let { put("reviewDigest",it) }
            put("bindings",query("""SELECT variant_key,line_key,requirement_id,ingredient_id,profile_id,binding_mode,confirmed
                FROM draft_ingredient_bindings WHERE recipe_id=? ORDER BY variant_key,line_key""",id))
        }
    }

    override fun getRecipeDraft(editorialKey: String) = editors.run { draft(editorialKey) }

    override fun listRecipesForOperator(q: String?, status: String?, cursor: String?) = editors.run {
        editors.page(jdbc.queryForList("""SELECT id,editorial_key,status,current_version,edit_version,d.recipe_id IS NOT NULL has_draft
            FROM recipes r LEFT JOIN recipe_drafts d ON r.id=d.recipe_id
            WHERE (?::text IS NULL OR status=?) AND strpos(lower(editorial_key),?)>0 ORDER BY editorial_key""",
            status,status,q.orEmpty().lowercase()).map { mapper.document(it) }, cursor)
    }

    fun batch(operator: UUID): UUID = UUID.randomUUID().also {
        jdbc.update("INSERT INTO import_batches(id,operator_id,format_version) VALUES(?,?,1)",it,operator)
    }

    private fun report(batch: UUID): Document {
        val version = jdbc.queryForList("SELECT version FROM import_batches WHERE id=?",batch).singleOrNull()?.get("version")
            ?: throw RecipeFailure("NOT_FOUND",404)
        val requirements = jdbc.queryForList("""SELECT id,status,version,requirement::text,candidates::text,selected_profile_id
            FROM import_requirements WHERE batch_id=? ORDER BY match_key""",batch).map { row ->
            mapper.document(row + listOf("requirement","candidates").associateWith { mapper.readTree(row[it] as String) })
        }
        return mapOf("batchId" to batch, "version" to version, "requirements" to requirements,
            "items" to query("""SELECT i.position,i.editorial_key,i.status,i.errors::text,i.recipe_id,i.draft_version,
                r.edit_version,d.validation_state FROM import_items i LEFT JOIN recipes r ON i.recipe_id=r.id
                LEFT JOIN recipe_drafts d ON d.recipe_id=r.id WHERE i.batch_id=? ORDER BY position""",batch))
    }

    override fun getRecipeImport(batchId: UUID) = editors.run { report(batchId) }

    private fun candidates(spec: JsonNode): Pair<String, List<Document>> {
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

    fun save(batch: UUID, operator: UUID, doc: JsonNode, expected: Long, restore: Boolean = false): UUID {
        schema.validate(doc)
        val key = doc.text("editorialKey")
        val hash = mapper.digest(doc)
        val old = jdbc.queryForList("""SELECT r.id,r.edit_version,d.document_hash FROM recipes r
            LEFT JOIN recipe_drafts d ON r.id=d.recipe_id WHERE editorial_key=?""",key).singleOrNull()
        val id = old?.get("id") as? UUID ?: UUID.randomUUID()
        if (old?.get("document_hash") == hash && !restore) return id
        if (old != null && !restore && old["document_hash"] == null) {
            val published = jdbc.queryForList("""SELECT document->'metadata' AS content FROM recipe_versions v JOIN recipes r
                ON v.recipe_id=r.id AND v.version_number=r.current_version WHERE r.id=?""",id).singleOrNull()
            if (published != null && mapper.digest(mapper.readTree(published["content"].toString())) == hash)
                throw RecipeFailure("UNCHANGED_PUBLICATION",409)
        }
        expect(old?.get("edit_version") as? Long ?: 0, expected)
        if (old == null) jdbc.update("INSERT INTO recipes(id,editorial_key) VALUES(?,?)",id,key)
        jdbc.update("DELETE FROM recipe_drafts WHERE recipe_id=?",id)
        jdbc.update("""INSERT INTO recipe_drafts(recipe_id,based_on_version,document,document_hash,validation_state,updated_by)
            SELECT id,current_version,?::jsonb,?,'INCOMPLETE',? FROM recipes WHERE id=?""",doc.toString(),hash,operator,id)
        val variants = mutableSetOf<String>()
        for (variant in doc.rows("variants")) {
            require(variants.add(variant.text("key")))
            val lines = mutableSetOf<String>()
            for (line in variant.rows("lines")) {
                require(lines.add(line.text("key")))
                val requirement = requirement(batch,line.path("ingredient"))
                jdbc.update("""INSERT INTO draft_ingredient_bindings(recipe_id,variant_key,line_key,requirement_id)
                    VALUES(?,?,?,?)""",id,variant.text("key"),line.text("key"),requirement)
            }
        }
        refresh(id,operator)
        return id
    }

    fun refresh(id: UUID, operator: UUID) {
        val doc = mapper.readTree(jdbc.queryForObject("SELECT document::text FROM recipe_drafts WHERE recipe_id=?",String::class.java,id)!!)
        val missing = schema.missing(doc)
        val unresolved = jdbc.queryForObject("""SELECT count(*) FROM draft_ingredient_bindings b
            LEFT JOIN ingredients i ON b.ingredient_id=i.id LEFT JOIN ingredient_profiles p ON b.profile_id=p.id
            WHERE b.recipe_id=? AND (NOT confirmed OR (frozen IS NULL AND (NOT i.active OR NOT p.active
            OR i.version<>b.ingredient_version OR p.version<>b.profile_version)))""",Int::class.java,id)!!
        val status = when {
            missing.isNotEmpty() -> "INCOMPLETE"
            unresolved > 0 -> "NEEDS_MAPPING"
            else -> "READY_FOR_REVIEW"
        }
        jdbc.update("""UPDATE recipe_drafts SET validation_state=?,validation_report=?::jsonb,review_digest=NULL,
            updated_by=?,updated_at=now() WHERE recipe_id=?""",status,mapper.writeValueAsString(missing),operator,id)
        jdbc.update("UPDATE recipes SET edit_version=edit_version+1,updated_at=now() WHERE id=?",id)
    }

    override fun putRecipeDraft(editorialKey: String, idempotencyKey: UUID, recipeDocument: RecipeDocument,
                                ifMatch: String?, ifNoneMatch: String?): Reply {
        val expected = version(ifMatch,ifNoneMatch)
        val doc = mapper.node(recipeDocument)
        require(doc.text("editorialKey") == editorialKey)
        return editors.run(idempotencyKey,doc,expected,expected==0L) { operator ->
            val batch = batch(operator)
            save(batch,operator,doc,expected)
            draft(editorialKey) + ("batchId" to batch)
        }
    }

    override fun importRecipeBatch(idempotencyKey: UUID, importBatch: ImportBatch): Reply {
        require(importBatch.formatVersion == 1 && importBatch.items.size in 1..100)
        val items = mapper.node(importBatch).rows("items")
        val duplicate = items.groupingBy { it.path("document").text("editorialKey") }.eachCount().filterValues { it>1 }.keys
        return editors.run(idempotencyKey,importBatch,created=true) { operator ->
            val batch = batch(operator)
            items.forEachIndexed { index,item ->
                val doc = item.path("document")
                val key = doc.text("editorialKey")
                var error: String? = null
                val id = try {
                    require(item.isObject && item.size()==2 && item.path("expectedEditVersion").isIntegralNumber &&
                        item.path("expectedEditVersion").canConvertToLong())
                    if (key.isNotEmpty() && key in duplicate) throw RecipeFailure("DUPLICATE_KEY")
                    val tx = org.springframework.jdbc.datasource.DataSourceUtils.getConnection(jdbc.dataSource!!)
                    val point = tx.setSavepoint()
                    try {
                        save(batch,operator,doc,item.path("expectedEditVersion").asLong())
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
                jdbc.update("""INSERT INTO import_items(batch_id,position,editorial_key,recipe_id,draft_version,status,errors)
                    VALUES(?,?,?,?,(SELECT edit_version FROM recipes WHERE id=?),?,?::jsonb)""",
                    batch,index,key.take(64),id,id,if (id==null) "ERROR" else "SAVED",mapper.writeValueAsString(listOfNotNull(error)))
            }
            report(batch)
        }
    }

    private fun bind(operator: UUID, spec: JsonNode, choice: JsonNode, requirement: UUID,
                     override: Triple<UUID,String,String>? = null) {
        val key = choice.text("ingredientKey").ifBlank { choice.path("newIngredient").text("editorialKey") }
        val pk = choice.text("profileKey").ifBlank { choice.path("newProfile").text("editorialKey") }
        val row = jdbc.queryForList("""SELECT i.id,i.version,p.id pid,p.version pv FROM ingredients i
            JOIN ingredient_profiles p ON p.ingredient_id=i.id WHERE i.editorial_key=? AND i.active AND p.active
            AND i.state=? AND i.base_unit=? AND ((?='' AND i.primary_profile_id=p.id) OR p.editorial_key=?)""",
            key,spec.text("state"),spec.text("baseUnit"),pk,pk).singleOrNull() ?: throw RecipeFailure("INCOMPATIBLE_PROFILE")
        val affected = if (override == null) {
            jdbc.update("""UPDATE import_requirements SET selected_profile_id=?,status='CONFIRMED',version=version+1
                WHERE id=?""",row["pid"],requirement)
            jdbc.queryForList("""UPDATE draft_ingredient_bindings SET ingredient_id=?,ingredient_version=?,profile_id=?,
                profile_version=?,confirmed=true WHERE requirement_id=? AND binding_mode='BATCH' RETURNING recipe_id""",
                UUID::class.java,row["id"],row["version"],row["pid"],row["pv"],requirement)
        } else jdbc.queryForList("""UPDATE draft_ingredient_bindings SET ingredient_id=?,ingredient_version=?,profile_id=?,
            profile_version=?,confirmed=true,frozen=NULL,binding_mode='OVERRIDE' WHERE recipe_id=? AND variant_key=? AND line_key=?
            RETURNING recipe_id""",UUID::class.java,row["id"],row["version"],row["pid"],row["pv"],override.first,override.second,override.third)
        if (affected.isEmpty()) throw RecipeFailure("STALE_MAPPING",409)
        affected.distinct().forEach { refresh(requireNotNull(it),operator) }
    }

    override fun overrideRecipeDraftIngredient(editorialKey: String, variantKey: String, lineKey: String,
                                               idempotencyKey: UUID, ifMatch: String, binding: Binding) =
        editors.run(idempotencyKey,binding,version(ifMatch)) { operator ->
            val card = card(editorialKey)
            expect(card["edit_version"] as Long,version(ifMatch))
            val id = card["id"] as UUID
            val row = jdbc.queryForList("""SELECT r.id,r.requirement::text FROM draft_ingredient_bindings b
                JOIN import_requirements r ON b.requirement_id=r.id WHERE b.recipe_id=? AND b.variant_key=? AND b.line_key=?""",
                id,variantKey,lineKey).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
            bind(operator,mapper.readTree(row["requirement"] as String),mapper.node(binding),row["id"] as UUID,Triple(id,variantKey,lineKey))
            draft(editorialKey)
        }

    override fun resolveRecipeImportRequirement(batchId: UUID, requirementId: UUID, idempotencyKey: UUID, ifMatch: String,
                                                resolution: Resolution) =
        editors.run(idempotencyKey,resolution,version(ifMatch)) { operator ->
            val row = jdbc.queryForList("SELECT requirement::text,version FROM import_requirements WHERE id=? AND batch_id=?",
                requirementId,batchId).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)
            expect(row["version"] as Long,version(ifMatch))
            val spec = mapper.readTree(row["requirement"] as String)
            require(resolution.newIngredient == null || resolution.newProfile == null)
            resolution.newIngredient?.let {
                if (candidates(spec).second.isNotEmpty()) throw RecipeFailure("CANDIDATES_CHANGED",409)
                dictionary.save(it.editorialKey,mapper.node(it),0)
            }
            resolution.newProfile?.let { profile ->
                val key = requireNotNull(resolution.ingredientKey)
                val old = dictionary.get(key)
                val next = old - setOf("version","ingredientId") + ("profiles" to (mapper.node(old).rows("profiles")+listOf(mapper.node(profile))))
                dictionary.save(key,mapper.node(next),old["version"] as Long)
            }
            bind(operator,spec,mapper.node(resolution),requirementId)
            jdbc.update("UPDATE import_batches SET version=version+1 WHERE id=?",batchId)
            report(batchId)
        }

    override fun revalidateRecipeImport(batchId: UUID, idempotencyKey: UUID, ifMatch: String) =
        editors.run(idempotencyKey,expected=version(ifMatch)) { operator ->
            expect(report(batchId)["version"] as Long,version(ifMatch))
            jdbc.queryForList("SELECT id,requirement::text FROM import_requirements WHERE batch_id=?",batchId).forEach {
                val (status,choices) = candidates(mapper.readTree(it["requirement"] as String))
                jdbc.update("""UPDATE import_requirements r SET candidates=?::jsonb,version=version+1,status=CASE
                    WHEN EXISTS(SELECT FROM draft_ingredient_bindings b JOIN ingredients i ON b.ingredient_id=i.id
                        WHERE b.requirement_id=r.id AND b.ingredient_version<>i.version) THEN 'STALE_MAPPING'
                    WHEN selected_profile_id IS NOT NULL THEN 'CONFIRMED' ELSE ? END WHERE id=?""",
                    mapper.writeValueAsString(choices),status,it["id"])
            }
            jdbc.queryForList("""SELECT DISTINCT recipe_id FROM draft_ingredient_bindings b
                JOIN import_requirements r ON b.requirement_id=r.id WHERE batch_id=?""",UUID::class.java,batchId)
                .forEach { refresh(requireNotNull(it),operator) }
            jdbc.update("UPDATE import_batches SET version=version+1 WHERE id=?",batchId)
            report(batchId)
        }
}
