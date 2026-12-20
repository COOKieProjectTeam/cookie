"""Cross-editor regressions, executed by the disposable Recipe process fixture."""

import copy
import json
from pathlib import Path
import uuid


examples = Path(__file__).resolve().parents[2] / "examples"
rice = json.loads((examples / "rice.json").read_bytes())
standard = json.loads((examples / "standard.json").read_bytes())
left = dict(ingredientKey="draft-left", profileKey="standard")
right = dict(ingredientKey="draft-right", profileKey="standard")


def ingredient(key, name):
    return dict(copy.deepcopy(rice), editorialKey=key, name=name, aliases=[])


def document(key, *names):
    doc = dict(copy.deepcopy(standard), editorialKey=key, catalogVisible=False)
    variant = doc["variants"][0]
    variant["lines"] = variant["lines"][: len(names)]
    variant["steps"] = variant["steps"][: len(names)]
    for line, name in zip(variant["lines"], names):
        line["ingredient"].update(name=name, state="DRY")
    return doc


def run(request, get, review, publish):
    def send(*docs, version=0):
        batch = dict(formatVersion=1, items=[dict(document=d, expectedEditVersion=version) for d in docs])
        return request("POST", "imports", batch)

    def changes(entity):
        return [(e["before_version"], e["after_version"]) for e in get(f"audit?entityId={entity}")["items"]]

    primary = ingredient("draft-left", "Первый для черновика")
    other = ingredient("draft-right", "Второй для черновика")
    for item in [primary, other]:
        request("PUT", "ingredients/" + item["editorialKey"], item, 0)
    name = primary["name"]

    def etag(intervening):
        report = send(document("etag-" + str(int(intervening)), name, other["name"]))
        batch = report["batchId"]
        a, b = [r["id"] for r in report["requirements"]]
        request("PUT", f"imports/{batch}/requirements/{a}", left, 1)
        path = f"imports/{batch}/requirements/{b}"
        idem = str(uuid.uuid4())
        receipt, tag = request("PUT", path, left, 1, idem=idem, with_etag=True)
        if intervening:
            request("PUT", path, right, 2, login="editor-b")
            request("PUT", path, left, int(tag.strip('"')), expected=(412,))
        else:
            request("PUT", path, right, int(tag.strip('"')))
        assert tag == '"2"' and receipt["version"] == 2 and receipt["requirementId"] == b
        assert "items" not in receipt and "requirements" not in receipt
        assert request("PUT", path, left, 1, idem=idem, with_etag=True) == (receipt, tag)
        current = get("imports/" + batch)
        latest = next(r for r in current["requirements"] if r["id"] == b)
        assert current["version"] == 4 and latest["version"] == 3
        assert latest["selected_profile_id"] != receipt["selected_profile_id"]
        assert changes(b) == [(2, 3), (1, 2)]
        assert changes(batch) == [(3, 4), (2, 3), (1, 2), (0, 1)]

    def replaced():
        doc = document("replaced-draft", name)
        first = send(doc)
        second = send(dict(doc, title="Замена"), version=1)
        path = "imports/" + second["batchId"]
        request("PUT", path + "/requirements/" + second["requirements"][0]["id"], left, 1)
        old = get("imports/" + first["batchId"])["items"][0]
        assert old["status"] == "SAVED" and old["draft_version"] == 1 and not old["current"]
        assert "edit_version" not in old and "validation_state" not in old
        review_path = "recipes/replaced-draft/draft/review"
        request("POST", review_path, ver=old["draft_version"], expected=(412,))
        live = get(path)["items"][0]
        assert live["current"] and live["validation_state"] == "READY_FOR_REVIEW"
        request("POST", review_path, ver=live["edit_version"])

    def revalidate():
        source = ingredient("draft-check", "Только для проверки")
        request("PUT", "ingredients/draft-check", source, 0)
        data = send(document("reviewed-draft", source["name"]))
        path = "imports/" + data["batchId"]
        req = data["requirements"][0]["id"]
        request("PUT", f"{path}/requirements/{req}", dict(ingredientKey="draft-check"), 1)
        old, tag = request("GET", path, with_etag=True)
        draft = "recipes/reviewed-draft/draft"
        checked = request("POST", draft + "/review", ver=old["items"][0]["edit_version"], login="editor-b")
        request("POST", path + "/revalidate", ver=int(tag.strip('"')), expected=(412,))
        current = get(path)
        assert current["version"] == old["version"] + 1
        fresh = request("POST", path + "/revalidate", ver=current["version"])
        assert fresh["items"][0]["validation_state"] == "REVIEWED"
        live = get(draft)
        assert live["editVersion"] == checked["editVersion"] and live["reviewDigest"] == checked["reviewDigest"]
        source["profiles"][0]["nutritionPer100"]["calories"] = "311"
        request("PUT", "ingredients/draft-check", source, 1)
        assert publish([checked], (409,))["code"] == "STALE_MAPPING"
        changed = request("POST", path + "/revalidate", ver=fresh["version"])
        assert changed["requirements"][0]["status"] == "STALE_MAPPING" and "reviewDigest" not in get(draft)

    def override():
        pinned = ingredient("draft-override", "Для ручного выбора")
        request("PUT", "ingredients/draft-override", pinned, 0)
        batch = send(document("override-one", name), document("override-two", name))
        path = "imports/" + batch["batchId"]
        req = batch["requirements"][0]["id"]
        target = f"{path}/requirements/{req}"
        first = "recipes/override-one/draft"
        original = request(
            "PUT",
            first + "/bindings/classic/rice",
            dict(ingredientKey="draft-override", profileKey="standard"),
            1,
            login="editor-b",
        )
        request("PUT", target, left, 1, expected=(412,))
        current = get(path)
        assert current["version"] == 2 and current["requirements"][0]["version"] == 2
        assert changes(req) == [(1, 2)] and changes(batch["batchId"])[0] == (1, 2)
        request("PUT", target, left, current["requirements"][0]["version"])
        assert get(first) == original
        second = get("recipes/override-two/draft")
        assert second["bindings"][0]["confirmed"] and second["bindings"][0]["binding_mode"] == "BATCH"
        pinned["profiles"][0]["nutritionPer100"]["calories"] = "321"
        request("PUT", "ingredients/draft-override", pinned, 1)
        result = request("POST", path + "/revalidate", ver=get(path)["version"])
        assert result["requirements"][0]["status"] == "CONFIRMED"
        assert result["items"][0]["stale_bindings"] == [
            dict(variant_key="classic", line_key="rice", binding_mode="OVERRIDE")
        ]
        assert result["items"][1]["stale_bindings"] == [] and get("recipes/override-two/draft") == second

    def stale_neighbor():
        source = ingredient("draft-neighbor", "Для соседнего требования")
        request("PUT", "ingredients/draft-neighbor", source, 0)
        # Repeated A rows on two cards must invalidate their shared requirement only once.
        report = send(
            document("neighbor-both", source["name"], name, source["name"]),
            document("neighbor-only-a", source["name"]),
        )
        path = "imports/" + report["batchId"]
        by_name = {r["requirement"]["name"]: r["id"] for r in report["requirements"]}
        a, b = by_name[source["name"]], by_name[name]
        target = path + "/requirements/" + a
        choice = dict(ingredientKey="draft-neighbor", profileKey="standard")
        _, tag = request("PUT", target, choice, 1, with_etag=True)
        assert tag == '"2"'
        prior = review("neighbor-only-a")
        source["profiles"][0]["nutritionPer100"]["calories"] = "311"
        request("PUT", "ingredients/draft-neighbor", source, 1, login="editor-b")
        request("PUT", path + "/requirements/" + b, left, 1, login="editor-b")
        stale = get(path)
        requirement = next(r for r in stale["requirements"] if r["id"] == a)
        states = [(item["validation_state"], len(item["stale_bindings"])) for item in stale["items"]]
        assert states == [("NEEDS_MAPPING", 2), ("NEEDS_MAPPING", 1)], states
        sibling = get("recipes/neighbor-only-a/draft")
        assert "reviewDigest" not in sibling and sibling["editVersion"] == prior["editVersion"] + 1
        status = request("PUT", target, choice, int(tag.strip('"')), expected=None)
        assert (requirement["status"], requirement["version"], status) == ("STALE_MAPPING", 3, 412), (
            requirement["status"], requirement["version"], status
        )
        assert get(path) == stale and changes(a).count((2, 3)) == 1
        request("PUT", target, choice, requirement["version"])
        ready = get(path)
        assert all(i["validation_state"] == "READY_FOR_REVIEW" for i in ready["items"])
        source["profiles"][0]["nutritionPer100"]["calories"] = "312"
        request("PUT", "ingredients/draft-neighbor", source, 2)
        refreshed = request("POST", path + "/revalidate", ver=ready["version"])
        again = next(r for r in refreshed["requirements"] if r["id"] == a)
        assert (again["status"], again["version"]) == ("STALE_MAPPING", 5)
        assert changes(a).count((4, 5)) == 1

    def resolution(create):
        added = ingredient("draft-added", "Добавление из требования")
        profile = dict(copy.deepcopy(rice["profiles"][0]), editorialKey="light", label="Лёгкий")
        profile["nutritionPer100"]["calories"] = "111"
        added["profiles"].append(profile)
        doc = document("resolution-" + str(int(create)), added["name"] if create else name)
        batch = send(doc)
        path = "imports/" + batch["batchId"]
        target = path + "/requirements/" + batch["requirements"][0]["id"]
        key = str(uuid.uuid4())
        draft = "recipes/" + doc["editorialKey"] + "/draft"
        before = get(draft)
        valid = dict(newIngredient=added, profileKey="light") if create else dict(
            ingredientKey="draft-left", newProfile=profile
        )
        conflict = dict(valid, ingredientKey="draft-left", profileKey="standard")
        request("PUT", target, conflict, 1, expected=(400,), idem=key)
        if create:
            request("GET", "ingredients/draft-added", expected=(404,))
        assert get("ingredients/draft-left")["version"] == 1
        assert get(draft) == before and get(path) == batch
        # The rejected command cannot have committed a success receipt under this key.
        result = request("PUT", target, valid, 1, idem=key)
        assert get(draft)["bindings"][0]["profile_id"] == result["selected_profile_id"]
        checked = review(doc["editorialKey"])
        assert checked["variants"][0]["original"]["nutritionTotal"]["calories"] == "333.000"

    def direct_aliases_and_rollback():
        source = ingredient("draft-alias", "Крупа для сопоставления")
        source["aliases"] = ["Сухая крупа для проверки"]
        request("PUT", "ingredients/draft-alias", source, 0)
        doc = document("explicit-alias", source["name"], "СУХАЯ  крупа для проверки")
        lines = doc["variants"][0]["lines"]
        for line in lines:
            line["ingredient"].update(ingredientKey="draft-alias", profileKey="standard")
        path = "recipes/explicit-alias/draft"
        saved = request("PUT", path, doc, 0)
        assert len(saved["bindings"]) == 2 and len({b["profile_id"] for b in saved["bindings"]}) == 1
        checked = review("explicit-alias")
        before = get(path)
        # A bad final row must undo replacement of the earlier reviewed draft.
        for change in (dict(name="Другой ингредиент"), dict(state="RAW"), dict(baseUnit="ML")):
            invalid = copy.deepcopy(doc)
            last = invalid["variants"][0]["lines"][-1]
            last["ingredient"].update(change)
            if "baseUnit" in change:
                last["input"]["unit"] = change["baseUnit"]
            assert request("PUT", path, invalid, checked["editVersion"], expected=(400,))["code"] == "INCOMPATIBLE_PROFILE"
            assert get(path) == before
        request("PUT", "ingredients/draft-alias", dict(source, active=False), 1)
        request("PUT", path, doc, checked["editVersion"], expected=(400,))
        assert get(path) == before

    def direct():
        source = ingredient("draft-direct", "Прямая привязка")
        source["allergens"] = ["MILK"]
        reference = dict(ingredientKey="draft-direct", profileKey="standard")
        request("PUT", "ingredients/draft-direct", source, 0)
        doc = document("explicit-draft", source["name"])
        spec = doc["variants"][0]["lines"][0]["ingredient"]
        spec.update(reference)
        path = "recipes/explicit-draft/draft"
        spec["profileKey"] = "absent"
        request("PUT", path, doc, 0, expected=(400,))
        request("GET", path, expected=(404,))
        spec.update(reference)
        draft = request("PUT", path, doc, 0)
        assert "batchId" not in draft and draft["validationState"] == "READY_FOR_REVIEW"
        binding = draft["bindings"][0]
        assert binding["confirmed"] and binding["binding_mode"] == "DIRECT" and "requirement_id" not in binding
        repeat = send(doc, version=draft["editVersion"])
        assert repeat["items"][0]["status"] == "UNCHANGED" and not repeat["items"][0]["current"]
        checked = review("explicit-draft")
        assert checked["title"] == doc["title"] and checked["recipeVersion"] == 1
        assert checked["type"] == doc["type"] and not checked["catalogVisible"]
        original = checked["variants"][0]["original"]
        assert original["nutritionTotal"]["calories"] == "1050.000" and original["allergens"] == ["MILK"]
        assert original["steps"] == [doc["variants"][0]["steps"][0]["text"]]
        source["profiles"][0]["nutritionPer100"]["calories"] = "303"
        request("PUT", "ingredients/draft-direct", source, 1)
        assert publish([checked], (409,))["code"] == "STALE_MAPPING"
        request("PUT", path, doc, draft["editVersion"], expected=(412,))
        refreshed = request("PUT", path, doc, checked["editVersion"])
        assert "batchId" not in refreshed and "reviewDigest" not in refreshed
        checked = review("explicit-draft")
        assert checked["variants"][0]["original"]["nutritionTotal"]["calories"] == "909.000"
        publication = publish([checked])["items"][0]
        version = publication["editVersion"]
        assert request("PUT", path, doc, version, expected=(409,))["code"] == "UNCHANGED_PUBLICATION"
        source["profiles"][0]["nutritionPer100"]["calories"] = "311"
        request("PUT", "ingredients/draft-direct", source, 2)
        request("PUT", path, doc, version)
        assert review("explicit-draft")["variants"][0]["original"]["nutritionTotal"]["calories"] == "933.000"
        frozen = get("recipes/explicit-draft/versions/1")
        assert frozen["variants"][0]["original"]["nutritionTotal"]["calories"] == "909.000"
        # Restoring is a frozen copy until a conditional PUT explicitly chooses live keys.
        restored = request("POST", "recipes/explicit-draft/versions/1/restore", ver=get(path)["editVersion"])
        assert restored["bindings"][0]["binding_mode"] == "RESTORED"
        pinned = review("explicit-draft")
        assert pinned["variants"][0]["original"]["nutritionTotal"]["calories"] == "909.000"
        invalid = copy.deepcopy(doc)
        invalid["variants"][0]["lines"][0]["ingredient"]["profileKey"] = "missing"
        request("PUT", path, invalid, pinned["editVersion"], expected=(400,))
        assert get(path)["reviewDigest"] == pinned["reviewDigest"]
        rebound = request("PUT", path, doc, pinned["editVersion"])
        assert rebound["editVersion"] == pinned["editVersion"] + 1, (pinned["editVersion"], rebound["editVersion"],
                                                                    rebound["bindings"][0]["binding_mode"])
        assert "reviewDigest" not in rebound and "batchId" not in rebound
        assert rebound["bindings"][0]["binding_mode"] == "DIRECT"
        publish([pinned], (412,))
        assert publish([dict(pinned, editVersion=rebound["editVersion"])], (409,))["code"] == "REVIEW_REQUIRED"
        current = review("explicit-draft")
        assert current["variants"][0]["original"]["nutritionTotal"]["calories"] == "933.000"
        assert get("recipes/explicit-draft/versions/1") == frozen
        audit = get("audit?entityId=" + draft["recipeId"])["items"]
        assert any(e["entity_type"] == "recipe" and e["after_version"] == 2 for e in audit)
        assert any(e["entity_type"] == "publication" and e["after_version"] == 1 for e in audit)

    etag(False)
    etag(True)
    replaced()
    revalidate()
    override()
    stale_neighbor()
    resolution(True)
    resolution(False)
    direct()
    direct_aliases_and_rollback()
    print("requirement ETags, history, retained review, override, resolution choices and direct draft OK", flush=True)
