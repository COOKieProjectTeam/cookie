package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.*
import com.cookie.recipe.generated.operatorapi.api.AuditApi
import com.cookie.recipe.generated.operatorapi.api.IngredientsApi
import com.cookie.recipe.generated.operatorapi.model.*
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

@RestController
@OperatorOnly
class Dictionary(private val editors: Editors) : IngredientsApi, AuditApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    fun get(key: String): Document {
        val row = jdbc.queryForList("SELECT id,version,document::text FROM ingredients WHERE editorial_key=?", key)
            .singleOrNull() ?: throw RecipeFailure("NOT_FOUND", 404)
        return mapper.document(mapper.readTree(row["document"] as String)) +
            mapOf("ingredientId" to row.getValue("id")!!, "version" to row.getValue("version")!!)
    }

    override fun getRecipeIngredientForOperator(ingredientKey: String) = editors.run { get(ingredientKey) }

    override fun listRecipeIngredientsForOperator(q: String?, state: String?, cursor: String?) = editors.run {
        editors.page(jdbc.queryForList("""SELECT editorial_key FROM ingredients WHERE strpos(normalized_name,?)>0
            AND (?::text IS NULL OR state=?) ORDER BY editorial_key""", String::class.java, normalize(q.orEmpty()), state, state)
            .map { get(requireNotNull(it)) }, cursor)
    }

    override fun getRecipeEditorialAudit(entityId: UUID?, operatorId: UUID?, cursor: String?) = editors.run {
        editors.page(jdbc.queryForList("""SELECT * FROM editorial_audit WHERE (?::uuid IS NULL OR entity_id=?)
            AND (?::uuid IS NULL OR operator_id=?) ORDER BY occurred_at DESC,id""", entityId, entityId, operatorId, operatorId)
            .map { mapper.document(it) }, cursor)
    }

    override fun putRecipeIngredient(ingredientKey: String, idempotencyKey: UUID, ingredientDocument: IngredientDocument,
                                     ifMatch: String?, ifNoneMatch: String?): Reply {
        val expected = version(ifMatch, ifNoneMatch)
        return editors.run(idempotencyKey, ingredientDocument, expected, expected == 0L) {
            save(ingredientKey, mapper.node(ingredientDocument), expected)
        }
    }

    override fun addRecipeIngredientProfile(ingredientKey: String, idempotencyKey: UUID, ifMatch: String, profile: Profile) =
        editors.run(idempotencyKey, profile, version(ifMatch), true) {
            val doc = mapper.node(get(ingredientKey)) as ObjectNode
            doc.remove("ingredientId")
            doc.remove("version")
            (doc.path("profiles") as tools.jackson.databind.node.ArrayNode).add(mapper.node(profile))
            save(ingredientKey, doc, version(ifMatch))
        }

    fun save(key: String, doc: JsonNode, expected: Long): Document {
        val pattern = Regex("[a-z][a-z0-9_-]{0,63}")
        require(key == doc.text("editorialKey") && pattern.matches(key))
        val name = doc.text("name")
        val state = doc.text("state")
        require(normalize(name).length in 1..160 && state.length in 1..80)
        val old = jdbc.queryForList("SELECT id,version FROM ingredients WHERE editorial_key=?", key).singleOrNull()
        expect(old?.get("version") as? Long ?: 0L, expected)
        val id = old?.get("id") as? UUID ?: UUID.randomUUID()
        val primary = doc.text("primaryProfileKey")
        val profiles = doc.rows("profiles")
        require(profiles.size in 1..100 && profiles.map { it.text("editorialKey") }.distinct().size == profiles.size)
        require(profiles.any { it.text("editorialKey") == primary })
        val unit = doc.text("baseUnit")
        if (jdbc.queryForObject("SELECT EXISTS(SELECT FROM ingredients WHERE normalized_name=? AND state=? AND base_unit=? AND id<>?)",
                Boolean::class.java, normalize(name), state, unit, id) == true) throw RecipeFailure("INGREDIENT_EXISTS", 409)
        jdbc.update("""INSERT INTO ingredients(id,editorial_key,name,normalized_name,state,base_unit,active,discoverable,document)
            VALUES(?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET name=excluded.name,normalized_name=excluded.normalized_name,
            state=excluded.state,base_unit=excluded.base_unit,active=excluded.active,discoverable=excluded.discoverable,
            document=excluded.document,updated_at=now(),version=ingredients.version+1""",
            id,key,name,normalize(name),state,unit,doc.path("active").asBoolean(),doc.path("discoverable").asBoolean(),doc.toString())
        jdbc.update("UPDATE ingredient_profiles SET active=false WHERE ingredient_id=?", id)
        for (profile in profiles) {
            val pk = profile.text("editorialKey")
            require(pattern.matches(pk) && profile.text("label").length in 1..160)
            val nutrients = profile.path("nutritionPer100")
            val values = canonicalNutrients(nutrients.propertyNames().filter { !nutrients.path(it).isNull }.associateWith(nutrients::text))
            val pid = jdbc.queryForObject("""INSERT INTO ingredient_profiles(id,ingredient_id,editorial_key,label,version,active,
                calories,protein_g,fat_g,carbs_g,fiber_g) VALUES(?,?,?,?,?,true,?,?,?,?,?) ON CONFLICT(ingredient_id,editorial_key)
                DO UPDATE SET active=true,label=excluded.label,version=excluded.version,calories=excluded.calories,
                protein_g=excluded.protein_g,fat_g=excluded.fat_g,carbs_g=excluded.carbs_g,fiber_g=excluded.fiber_g RETURNING id""",
                UUID::class.java, UUID.randomUUID(),id,pk,profile.text("label"),expected+1,*nutrientNames.map(values::get).toTypedArray())
            if (pk == primary) jdbc.update("UPDATE ingredients SET primary_profile_id=? WHERE id=?", pid, id)
        }
        require(listOf("aliases", "allergens", "measures").all { doc.rows(it).size <= 100 })
        val labels = doc.rows("measures").map { it.text("label") }
        require(labels.distinct().size == labels.size && labels.all { it.isNotBlank() && it.length <= 160 })
        for (table in listOf("ingredient_aliases","ingredient_measures","ingredient_allergens"))
            jdbc.update("DELETE FROM $table WHERE ingredient_id=?", id)
        doc.rows("aliases").map { it.asString() }.distinctBy(::normalize).forEach {
            require(normalize(it).length in 1..160)
            jdbc.update("INSERT INTO ingredient_aliases VALUES(?,?,?)", id,it,normalize(it))
        }
        doc.rows("allergens").map { it.asString() }.distinct().forEach {
            require(it in setOf("GLUTEN", "CRUSTACEANS", "EGGS", "FISH", "PEANUTS", "SOY", "MILK", "TREE_NUTS", "CELERY", "MUSTARD", "SESAME", "SULPHITES", "LUPIN", "MOLLUSCS"))
            jdbc.update("INSERT INTO ingredient_allergens VALUES(?,?)", id,it)
        }
        doc.rows("measures").forEachIndexed { index, measure ->
            jdbc.update("INSERT INTO ingredient_measures VALUES(?,?,?,?,?)",UUID.randomUUID(),id,measure.text("label"),
                decimal(measure.text("baseAmount"),true),index)
        }
        jdbc.update("UPDATE catalog_state SET revision=revision+1,updated_at=now()")
        return get(key)
    }
}
