package com.cookie.recipe.operator

import com.cookie.recipe.*
import com.cookie.recipe.domain.canonicalNutrients
import com.cookie.recipe.domain.decimal
import com.cookie.recipe.domain.normalize
import com.cookie.recipe.domain.nutrientNames
import com.cookie.recipe.generated.operatorapi.api.AuditApi
import com.cookie.recipe.generated.operatorapi.api.IngredientsApi
import com.cookie.recipe.generated.operatorapi.model.IngredientDocument
import com.cookie.recipe.generated.operatorapi.model.Profile
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode
import java.util.UUID

@RestController
@OperatorOnly
class Dictionary(private val editors: Editors) : IngredientsApi, AuditApi {
    private val jdbc get() = editors.jdbc
    private val mapper get() = editors.mapper

    // Limit the parent rows first. Each aggregate reads only the children of a selected ingredient.
    private fun ingredients(key: String?, term: String, state: String?, limit: Int, offset: Int): List<Document> =
        jdbc.queryForList("""
            SELECT i.id,i.version,jsonb_build_object(
                'editorialKey',i.editorial_key,'name',i.name,'state',i.state,'baseUnit',i.base_unit,
                'active',i.active,'discoverable',i.discoverable,'primaryProfileKey',main.editorial_key,
                'aliases',ARRAY(SELECT alias FROM ingredient_aliases
                    WHERE ingredient_id=i.id ORDER BY normalized_alias),
                'allergens',ARRAY(SELECT allergen FROM ingredient_allergens
                    WHERE ingredient_id=i.id ORDER BY allergen),
                'measures',ARRAY(SELECT jsonb_build_object('label',label,'baseAmount',base_amount::text)
                    FROM ingredient_measures WHERE ingredient_id=i.id ORDER BY position,id),
                'profiles',ARRAY(SELECT jsonb_build_object(
                    'editorialKey',p.editorial_key,'label',p.label,
                    'nutritionPer100',jsonb_strip_nulls(jsonb_build_object(
                        'calories',p.calories::text,'proteinG',p.protein_g::text,'fatG',p.fat_g::text,
                        'carbsG',CASE WHEN p.total_carbohydrate_g IS NULL THEN p.carbs_g::text END,
                        'totalCarbohydrateG',p.total_carbohydrate_g::text,'fiberG',p.fiber_g::text)))
                    FROM ingredient_profiles p WHERE p.ingredient_id=i.id AND p.active ORDER BY p.editorial_key)
            )::text AS data
            FROM (
                SELECT * FROM ingredients i WHERE (?::text IS NULL OR i.editorial_key=?)
                    AND (?::text IS NULL OR i.state=?)
                    AND (strpos(i.normalized_name,?)>0 OR EXISTS (
                        SELECT FROM ingredient_aliases WHERE ingredient_id=i.id AND strpos(normalized_alias,?)>0))
                ORDER BY i.editorial_key LIMIT ? OFFSET ?
            ) i
            LEFT JOIN ingredient_profiles main ON main.ingredient_id=i.id AND main.id=i.primary_profile_id
            ORDER BY i.editorial_key
        """,key,key,state,state,term,term,limit,offset).map { row ->
            mapper.document(mapper.readTree(row["data"] as String)) +
                mapOf("ingredientId" to row.getValue("id")!!,"version" to row.getValue("version")!!)
        }

    fun get(key: String): Document = ingredients(key,"",null,1,0).singleOrNull() ?: throw RecipeFailure("NOT_FOUND",404)

    override fun getRecipeIngredientForOperator(ingredientKey: String) = editors.run { get(ingredientKey) }

    override fun listRecipeIngredientsForOperator(q: String?, state: String?, cursor: String?) = editors.run {
        editors.page(cursor) { limit,offset -> ingredients(null,normalize(q.orEmpty()),state,limit,offset) }
    }

    override fun getRecipeEditorialAudit(entityId: UUID?, operatorId: UUID?, cursor: String?) = editors.run {
        editors.page(cursor) { limit,offset ->
            jdbc.queryForList("""SELECT * FROM editorial_audit WHERE (?::uuid IS NULL OR entity_id=?)
                AND (?::uuid IS NULL OR operator_id=?) ORDER BY occurred_at DESC,id LIMIT ? OFFSET ?""",
                entityId,entityId,operatorId,operatorId,limit,offset).map { mapper.document(it) }
        }
    }

    override fun putRecipeIngredient(ingredientKey: String, idempotencyKey: UUID, ingredientDocument: IngredientDocument,
                                     ifMatch: String?, ifNoneMatch: String?): Reply {
        val expected = version(ifMatch, ifNoneMatch)
        return editors.run(idempotencyKey,ingredientDocument,expected,expected==0L) {
            store(ingredientKey,ingredientDocument,expected)
        }
    }

    override fun addRecipeIngredientProfile(ingredientKey: String, idempotencyKey: UUID, ifMatch: String, profile: Profile) =
        editors.run(idempotencyKey,profile,version(ifMatch),true) {
            validateProfile(profile)
            val old = mapper.convertValue(get(ingredientKey)-setOf("ingredientId","version"),IngredientDocument::class.java)
            store(ingredientKey,old.copy(profiles=old.profiles+profile),version(ifMatch))
        }

    private val keyPattern = Regex("[a-z][a-z0-9_-]{0,63}")
    private val allergenNames = com.cookie.recipe.generated.model.RecipeAllergen.entries.map { it.value }.toSet()

    private fun validText(text: String) {
        require(text.length in 1..160 && text.isNotBlank() && '\u0000' !in text && Charsets.UTF_8.newEncoder().canEncode(text))
    }

    private fun nutrients(profile: Profile): Map<String,java.math.BigDecimal> {
        val n = profile.nutritionPer100
        return canonicalNutrients(mapOf(
            "calories" to n.calories,"proteinG" to n.proteinG,"fatG" to n.fatG,
            "carbsG" to n.carbsG,"fiberG" to n.fiberG,"totalCarbohydrateG" to n.totalCarbohydrateG,
        ).mapNotNull { (name,value) -> value?.let { name to it } }.toMap())
    }

    fun validateProfile(profile: Profile) {
        require(keyPattern.matches(profile.editorialKey))
        validText(profile.label)
        nutrients(profile)
    }

    fun validateIngredient(ingredientDocument: IngredientDocument) = with(ingredientDocument) {
        require(keyPattern.matches(editorialKey))
        validText(name)
        validText(state)
        require(normalize(name).length in 1..160)
        for (items in listOf<List<*>>(aliases,allergens,measures,profiles)) {
            require(items.size<=100 && null !in items)
        }
        require(profiles.isNotEmpty() && profiles.distinctBy { it.editorialKey }.size==profiles.size)
        require(profiles.any { it.editorialKey==primaryProfileKey })
        profiles.forEach(::validateProfile)
        aliases.forEach {
            validText(it)
            require(normalize(it).length in 1..160)
        }
        require(allergens.all { it in allergenNames })
        require(measures.distinctBy { it.label }.size==measures.size)
        measures.forEach {
            validText(it.label)
            decimal(it.baseAmount,true)
        }
    }

    fun save(key: String, doc: JsonNode, expected: Long): Document =
        store(key,mapper.treeToValue(doc,IngredientDocument::class.java),expected)

    private fun store(key: String, doc: IngredientDocument, expected: Long): Document {
        validateIngredient(doc)
        require(key==doc.editorialKey)
        val old = jdbc.queryForList("SELECT id,version FROM ingredients WHERE editorial_key=?",key).singleOrNull()
        expect(old?.get("version") as? Long ?: 0L,expected)
        val id = old?.get("id") as? UUID ?: UUID.randomUUID()
        val name = normalize(doc.name)
        if (jdbc.queryForObject("SELECT EXISTS(SELECT FROM ingredients WHERE normalized_name=? AND state=? AND base_unit=? AND id<>?)",
                Boolean::class.java,name,doc.state,doc.baseUnit.value,id)==true) throw RecipeFailure("INGREDIENT_EXISTS",409)
        jdbc.update("""INSERT INTO ingredients(id,editorial_key,name,normalized_name,state,base_unit,active,discoverable)
            VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,normalized_name=excluded.normalized_name,
            state=excluded.state,base_unit=excluded.base_unit,active=excluded.active,discoverable=excluded.discoverable,
            updated_at=now(),version=ingredients.version+1""",
            id,key,doc.name,name,doc.state,doc.baseUnit.value,doc.active,doc.discoverable)
        jdbc.update("UPDATE ingredient_profiles SET active=false WHERE ingredient_id=? AND active",id)
        for (profile in doc.profiles) {
            val values = nutrients(profile)
            val total = profile.nutritionPer100.totalCarbohydrateG?.let { decimal(it) }
            val pid = jdbc.queryForObject("""INSERT INTO ingredient_profiles(id,ingredient_id,editorial_key,label,version,active,
                calories,protein_g,fat_g,carbs_g,fiber_g,total_carbohydrate_g) VALUES(?,?,?,?,?,true,?,?,?,?,?,?)
                ON CONFLICT(ingredient_id,editorial_key) DO UPDATE SET active=true,label=excluded.label,version=excluded.version,
                calories=excluded.calories,protein_g=excluded.protein_g,fat_g=excluded.fat_g,carbs_g=excluded.carbs_g,
                fiber_g=excluded.fiber_g,total_carbohydrate_g=excluded.total_carbohydrate_g RETURNING id""",
                UUID::class.java,UUID.randomUUID(),id,profile.editorialKey,profile.label,expected+1,
                *nutrientNames.map(values::get).toTypedArray(),total)
            if (profile.editorialKey==doc.primaryProfileKey) jdbc.update("UPDATE ingredients SET primary_profile_id=? WHERE id=?",pid,id)
        }
        for (table in listOf("ingredient_aliases","ingredient_measures","ingredient_allergens"))
            jdbc.update("DELETE FROM $table WHERE ingredient_id=?",id)
        doc.aliases.distinctBy(::normalize).forEach {
            jdbc.update("INSERT INTO ingredient_aliases VALUES(?,?,?)",id,it,normalize(it))
        }
        doc.allergens.distinct().forEach { jdbc.update("INSERT INTO ingredient_allergens VALUES(?,?)",id,it) }
        doc.measures.forEachIndexed { index,measure ->
            jdbc.update("INSERT INTO ingredient_measures VALUES(?,?,?,?,?)",UUID.randomUUID(),id,measure.label,decimal(measure.baseAmount,true),index)
        }
        editors.invalidateCatalog()
        return get(key)
    }
}
