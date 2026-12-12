"""Exercise the actual operator transport against PostgreSQL via editorial_acceptance.py."""
import copy
import json
from pathlib import Path
from urllib.parse import quote
import uuid


def run(request, get, review, publish):
    examples = Path(__file__).resolve().parents[2] / "examples"
    original = json.loads((examples / "rice.json").read_bytes())
    doc = dict(
        original,
        editorialKey="dictionary-roundtrip",
        name="Тестовое молоко",
        state="PASTEURIZED",
        baseUnit="ML",
        aliases=["Молочный тест", "  МОЛОЧНЫЙ   тест "],
        allergens=["MILK", "MILK"],
        measures=[dict(label="Стакан", baseAmount="250"), dict(label="Ложка", baseAmount="15")],
    )
    path = "ingredients/" + doc["editorialKey"]
    create_key = str(uuid.uuid4())
    created = request("PUT", path, doc, 0, expected=(201,), idem=create_key)
    assert created == get(path) == request("PUT", path, doc, 0, expected=(200,), idem=create_key)
    assert created["aliases"] == ["Молочный тест"] and created["allergens"] == ["MILK"]
    assert created["measures"] == doc["measures"] and created["baseUnit"] == "ML"
    for query in ["МОЛОЧНЫЙ ТЕСТ", doc["name"]]:
        assert get("ingredients?q=" + quote(query))["items"] == [created]

    audit = "audit?entityId=" + created["ingredientId"]
    before = get(audit)["items"]
    assert len(before) == 1
    key = str(uuid.uuid4())
    for where in [("aliases", 1), ("profiles", 0, "label"), ("measures", 1, "label")]:
        broken = copy.deepcopy(doc)
        node = broken
        for field in where[:-1]:
            node = node[field]
        node[where[-1]] += "\x00"
        request("PUT", path, broken, 1, expected=(400,), idem=key)
    secondary = dict(
        editorialKey="second", label="Второй",
        nutritionPer100=dict(calories="60", proteinG="3", fatG="3", totalCarbohydrateG="5"),
    )
    request("POST", path + "/profiles", dict(secondary, label="Bad\x00"), 1, expected=(400,), idem=key)
    assert get(path) == created and get(audit)["items"] == before
    added = request("POST", path + "/profiles", secondary, 1, expected=(201,), idem=key)
    assert added["version"] == 2 and added == get(path) and secondary in added["profiles"]
    assert len(get(audit)["items"]) == 2
    assert request("POST", path + "/profiles", secondary, 1, expected=(200,), idem=key) == added

    # A rejected shared mapping must not consume the key or modify the requirement.
    source = json.loads((examples / "standard.json").read_bytes())
    source["editorialKey"] = "dictionary-requirement"
    spec = source["variants"][0]["lines"][0]["ingredient"]
    spec["name"] = "Проверка вложенных полей"
    batch = request("POST", "imports", dict(formatVersion=1, items=[dict(document=source, expectedEditVersion=0)]))
    req = next(x for x in batch["requirements"] if x["requirement"]["name"] == spec["name"])
    batch_path = "imports/" + batch["batchId"]
    bind_path = batch_path + "/requirements/" + req["id"]
    candidate = dict(original, editorialKey="dictionary-from-mapping", name=spec["name"],
                     state=spec["state"], baseUnit=spec["baseUnit"], aliases=[])
    mapping_key = str(uuid.uuid4())
    request("PUT", bind_path, dict(newIngredient=dict(candidate, aliases=["bad\x00"])),
            req["version"], expected=(400,), idem=mapping_key)
    assert get(batch_path) == batch
    request("GET", "ingredients/" + candidate["editorialKey"], expected=(404,))
    request("PUT", bind_path, dict(newIngredient=candidate), req["version"], idem=mapping_key)
    assert get("ingredients/" + candidate["editorialKey"])["version"] == 1
    print("Ingredient round trips, rejected nested inputs, unchanged audit and successful key reuse OK", flush=True)
