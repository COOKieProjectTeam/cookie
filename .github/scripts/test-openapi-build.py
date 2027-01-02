#!/usr/bin/env python3
"""Exercise the actual root OpenAPI tasks in a disposable, offline Gradle build."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from urllib.parse import urljoin

ROOT = Path(__file__).resolve().parents[2]
WRAPPER = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
API = Path("contracts/openapi")
CLIENT = "backend:clients:recipe"
OPERATION = "resolveRecipeForNutrition"


class OpenApiBuildTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cache = ROOT / ".cache"
        cache.mkdir(exist_ok=True)
        temporary = tempfile.TemporaryDirectory(dir=cache)
        cls.addClassCleanup(temporary.cleanup)
        cls.root = Path(temporary.name)
        # Keep the real task implementations, contracts and generator. Only the
        # project graph is minimal, so no Kotlin service needs compiling here.
        for file in ("gradle/libs.versions.toml", "docs/architecture/model/services.yaml",
                     "backend/services/recipe/service.yaml", "contracts/recipe/recipe-document-v2.schema.json",
                     API / "planned.yaml", API / "internal/recipe.yaml", API / "operator/recipe.yaml",
                     API / "browser/web_bff.yaml"):
            (cls.root / file).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / file, cls.root / file)
        shutil.copytree(ROOT / API / "public", cls.root / API / "public")
        (cls.root / "settings.gradle.kts").write_text("""
pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
rootProject.name = "contract-fixture"
include("backend:services:recipe", "backend:services:nutrition", "backend:clients:recipe")
""", encoding="utf-8")
        for module in (CLIENT, "backend:services:recipe", "backend:services:nutrition"):
            directory = cls.root / module.replace(":", "/")
            directory.mkdir(parents=True, exist_ok=True)
            if module != CLIENT:
                (directory / "build.gradle").write_text("""
configurations { implementation; runtimeOnly; testImplementation }
def scope = providers.gradleProperty(project.name).orNull
if (scope) dependencies.add(scope, project(':backend:clients:recipe'))
""", encoding="utf-8")
        # Use the same YAML parser as the build, without a Python dependency.
        (cls.root / "build.gradle.kts").write_text(
            (ROOT / "build.gradle.kts").read_text(encoding="utf-8") + """
tasks.register("inspectContracts") {
    dependsOn("generateKmpPublicClient")
    val bundle = layout.buildDirectory.file("generated/openapi/bundled/public.yaml")
    val files = listOf(bundle.get().asFile, file("contracts/openapi/planned.yaml"),
        file("contracts/openapi/public/recipe.yaml"), file("contracts/openapi/internal/recipe.yaml"),
        file("contracts/openapi/operator/recipe.yaml"), file("contracts/openapi/browser/web_bff.yaml"))
    val target = file("inspection.json")
    doLast {
        val yaml = Yaml(SafeConstructor(LoaderOptions()))
        target.writeText(groovy.json.JsonOutput.toJson(files.map { yaml.load<Any>(it.readText()) }))
    }
}
""", encoding="utf-8")

    def gradle(self, *args, error=None):
        command = [str(WRAPPER), "--offline", "--max-workers=2", "--no-watch-fs", "--console=plain", *args]
        run = subprocess.run(command, cwd=self.root, stdout=subprocess.PIPE,
                             stderr=subprocess.STDOUT, text=True, errors="replace", timeout=180)
        if error is None:
            self.assertEqual(0, run.returncode, run.stdout)
        else:
            self.assertNotEqual(0, run.returncode, f"Unexpected success: {args}")
            self.assertIn(error, run.stdout)

    def test_internal_grants_and_dependencies(self):
        graph = self.root / "docs/architecture/model/sync-calls.yaml"
        for status, operations, dependency, denied in (
            (None, [], "-Precipe=testImplementation", "Internal callers"),
            ("implmented", [], "-Precipe=testImplementation", "Internal callers"),
            ("planned", [], "-Precipe=testImplementation", "Internal callers"),
            ("provider_ready", [], "-Precipe=testImplementation", "Internal callers"),
            ("provider_ready", ["otherOperation"], "-Precipe=testImplementation", "Internal callers"),
            ("provider_ready", [OPERATION, "stale"], "-Precipe=testImplementation", "provider_ready operations"),
            ("provider_ready", [OPERATION], "-Precipe=testImplementation", None),
            ("provider_ready", [OPERATION], "-Precipe=implementation", "Internal client"),
            ("provider_ready", [OPERATION], "-Pnutrition=implementation", "Internal client"),
            ("provider_ready", [OPERATION], "-Pnutrition=runtimeOnly", "Internal client"),
            ("provider_ready", [OPERATION], "-Pnutrition=testImplementation", "Internal client"),
            ("implemented", [], "-Pnutrition=implementation", None),
        ):
            with self.subTest(status=status, operations=operations, dependency=dependency):
                edge = {"caller": "nutrition", "callee": "recipe"}
                if status is not None:
                    edge["implementation"] = status
                if operations:
                    edge["provider_operations"] = operations
                # Exercise the Nutrition edge independently of the real Planner grants on Recipe.
                planner = {"caller": "meal_planner", "callee": "recipe", "implementation": "implemented"}
                graph.write_text(json.dumps({"calls": [planner, edge]}), encoding="utf-8")
                self.gradle("validateInternalAccessPolicies", dependency, error=denied)

    def test_public_references_are_confined_to_owned_schemas(self):
        planner = self.root / API / "public/meal_planner.yaml"
        source = planner.read_text(encoding="utf-8")
        self.addCleanup(planner.write_text, source, encoding="utf-8")
        selection = "./recipe.yaml#/components/schemas/RecipeSelection"
        self.assertIn(selection, source)
        for ref, reason in (
            ("../internal/recipe.yaml#/components/schemas/RecipeSelection", "Unsupported public contract reference"),
            ("./user.yaml#/components/schemas/RecipeSelection", "Unknown public schema owner"),
        ):
            with self.subTest(reference=ref):
                planner.write_text(source.replace(selection, ref, 1), encoding="utf-8")
                self.gradle("bundlePublicOpenApi", error=reason)

    def test_bundle_and_generated_client(self):
        # Nutrition already declares the inherited accessToken security.
        recipe = self.root / API / "public/recipe.yaml"
        original = recipe.read_text(encoding="utf-8")
        self.addCleanup(recipe.write_text, original, encoding="utf-8")
        recipe.write_text(original + "\nsecurity: [{accessToken: []}]\n", encoding="utf-8")
        self.gradle("inspectContracts")
        bundle, planned, public, internal, operator, browser = json.loads(
            (self.root / "inspection.json").read_text(encoding="utf-8"))
        self.assertEqual([{"accessToken": []}], bundle["security"])
        self.assertNotIn("security", bundle["paths"]["/diary/days/{date}"]["get"])
        self.assertTrue(all(path.startswith("contracts/openapi/public/") for path in bundle["x-service-contracts"]))
        generated = self.root / "apps/mobile/shared/build/generated/openapi/src/commonMain/kotlin"
        client = "\n".join(f.read_text(encoding="utf-8") for f in generated.rglob("*.kt"))
        self.assertTrue("fun searchIngredients(" in client, "Missing generated Recipes API")
        diary_method = client.partition("fun getDiaryDay(")[2].partition("localVariableBody")[0]
        self.assertIn('"accessToken"', diary_method, "Diary API lost inherited security")
        bundle_text = json.dumps(bundle)
        for operation in ("listMealPlans", "regenerateMealPlan", "getPlanningPreferences",
                          "getMealPlanGenerationStatus", "listEmptyMealSlotAlternatives", "changeMealPlanAllocations", "getMealPlanIngredients"):
            self.assertTrue(f"fun {operation}(" in client, f"Missing generated public API: {operation}")
        for removed in ("getMealPlan", "getMealPlanByDate", "startMealPlanGeneration",
                        "replaceMealPlanItem", "approveMealPlan", "updateMealPlanSettings"):
            self.assertFalse(f"fun {removed}(" in client, f"Obsolete operation exposed: {removed}")
        calendar = bundle["paths"]["/meal-plans"]["get"]
        self.assertEqual("listMealPlans", calendar["operationId"])
        self.assertEqual({"from", "to"}, {item["name"] for item in calendar["parameters"]
                                          if item["in"] == "query" and item.get("required")})
        self.assertEqual({"from", "to"}, set(bundle["components"]["schemas"]["PurchasePreviewInput"]["required"]))
        self.assertIn("#/components/schemas/RecipeSelection", bundle_text)
        self.assertNotIn("./recipe.yaml#", bundle_text)
        private_ids = {op["operationId"] for spec in (operator, internal, browser) for route in spec["paths"].values()
                       for op in route.values() if isinstance(op, dict) and "operationId" in op}
        self.assertIn(OPERATION, private_ids)
        self.assertIn("importRecipeBatch", private_ids)
        self.assertIn("getBrowserSession", private_ids)
        for private in private_ids | {"/operator/", "/internal/", "/healthz", "/readyz", "operatorPassword",
                                      "/api/session", "__Host-web", "X-CSRF-Token"}:
            self.assertFalse(private in bundle_text or private in client, f"Private API leaked into public output: {private}")
        recipe.write_text(original + "\nsecurity: []\n", encoding="utf-8")
        self.gradle("bundlePublicOpenApi", error="conflicting top-level security")
        self.check_amount_examples(planned, public, internal, bundle)

    def check_amount_examples(self, planned, public, internal, bundle):
        schemas = planned["components"]["schemas"]
        for owner, field in (("FoodEntryInput", "amount"), ("ShoppingListItem", "requiredAmount"),
                             ("ShoppingListItem", "extraAmount"), ("ShoppingListItem", "haveDeduction"),
                             ("ShoppingListItem", "buyAmount")):
            reference = schemas[owner]["properties"][field]["$ref"]
            self.assertEqual("#/components/schemas/Amount", reference)
        amount = schemas["Amount"]
        self.assertEqual({"value", "unit"}, set(amount["required"]))
        for example, expected in (({"value": 300, "unit": "G"}, True), ({"value": 500, "unit": "ML"}, True),
                                  ({"value": 2, "unit": "PIECE"}, True), ({"value": 1, "unit": "SERVING"}, False)):
            with self.subTest(example=example):
                props = amount["properties"]
                types = {"number": (int, float), "string": str}
                accepted = all(isinstance(example[key], types[spec["type"]])
                               and ("enum" not in spec or example[key] in spec["enum"])
                               for key, spec in props.items())
                self.assertEqual(expected, accepted)
        # No JSON number conversion when the recipe snapshot is copied to a diary fact.
        basis = bundle["components"]["schemas"]["RecipeDiaryFact"]["properties"]["basisYield"]["$ref"]
        snapshot = internal["components"]["schemas"]["RecipeSnapshot"]["properties"]["basisYield"]["$ref"]
        self.assertEqual("#/components/schemas/RecipeOutputAmount", basis)
        self.assertEqual("/public/recipe.yaml#/components/schemas/RecipeOutputAmount", urljoin("/internal/recipe.yaml", snapshot))
        output = public["components"]["schemas"]["RecipeOutputAmount"]["properties"]
        self.assertEqual("string", output["value"]["type"])
        self.assertRegex("1234567890.12345678901234567890", output["value"]["pattern"])
        self.assertEqual({"SERVING", "PIECE"}, set(output["unit"]["enum"]))

    def test_schema_drift(self):
        self.gradle("validateRecipeSchema", "validatePlannedOpenApi")
        for path, before, after, error in (
            ("contracts/openapi/operator/recipe.yaml", "    RecipeQuantityStep:\n      type: object",
             "    RecipeQuantityStep:\n      type: string", "RecipeQuantityStep"),
            ("contracts/recipe/recipe-document-v2.schema.json", '"RecipeVariant": {',
             '"RecipeVariant": {"description":"drift",', "RecipeVariant"),
            ("contracts/recipe/recipe-document-v2.schema.json", '"PlanningProfile": {',
             '"PlanningProfile": {"description":"drift",', "PlanningProfile"),
        ):
            with self.subTest(path=path):
                file = self.root / path
                original = file.read_text(encoding="utf-8")
                self.assertIn(before, original)
                try:
                    file.write_text(original.replace(before, after, 1), encoding="utf-8")
                    self.gradle("validateRecipeSchema", error=error)
                finally:
                    file.write_text(original, encoding="utf-8")


if __name__ == "__main__":
    unittest.main(verbosity=2)
