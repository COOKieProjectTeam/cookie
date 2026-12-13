"""Publish three cards sharing the same ingredient keys through the private TLS endpoint."""
import copy
import json
from pathlib import Path


def run(request, review, publish):
    examples = Path(__file__).resolve().parents[2] / "examples"
    base = json.loads((examples / "standard.json").read_bytes())
    original = json.loads((examples / "rice.json").read_bytes())
    lines, steps = [], []
    for pos, (key, name) in enumerate([("yogurt", "Йогурт"), ("banana", "Банан"), ("apple", "Яблоко")], 1):
        ingredient = dict(original, editorialKey="fruit-" + key, name=name + " FruitTest",
                          state="READY_TO_EAT", aliases=[], allergens=["MILK"] if pos == 1 else [])
        request("PUT", "ingredients/" + ingredient["editorialKey"], ingredient, 0)
        ref = dict(ingredientKey=ingredient["editorialKey"], profileKey="standard", name=ingredient["name"],
                   baseUnit="G", state=ingredient["state"])
        line = dict(key=key, position=pos, groupKey="base", ingredient=ref,
                    input=dict(value=str(pos * 30), unit="G"), mode="FIXED")
        if pos > 1:
            line.update(mode="CHOICE", choiceKey="fruit")
        lines.append(line)
        steps.append(dict(key=key, position=pos, text="Добавить " + name, requiresAll=[key]))
    entries = []
    for suffix, maximum in [("extra", 2), ("replace", 1), ("exclusive", 2)]:
        key = "yogurt-" + suffix
        doc = dict(copy.deepcopy(base), editorialKey=key, isDemo=True, type="BUILDER", title="Йогурт " + suffix)
        variant = doc["variants"][0]
        variant.update(lines=lines, steps=steps, groups=variant["groups"][:1],
                       choices=[dict(key="fruit", label="Фрукты", min=1, max=maximum, defaultLineKeys=["banana"])])
        if suffix == "exclusive":
            variant["rules"] = [dict(type="EXCLUDES", left="banana", right="apple")]
        saved = request("PUT", "recipes/" + key + "/draft", doc, 0)
        assert "batchId" not in saved
        checked = review(key)
        assert checked["variants"][0]["original"]["steps"] == ["Добавить Йогурт", "Добавить Банан"]
        assert bool(checked["variants"][0]["availableIngredientIds"]) == (suffix == "extra")
        entries.append(checked)
        if suffix == "extra":
            Path("yogurt-v2.json").write_text(json.dumps(dict(doc, title="Йогурт новая версия")), encoding="utf-8")
    publish(entries)
