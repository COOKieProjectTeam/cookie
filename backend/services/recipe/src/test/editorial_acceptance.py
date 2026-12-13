"""Run from the process fixture with a disposable operator port and two secrets on stdin."""

import base64
import concurrent.futures
import copy
from contextlib import closing
import http.client
import json
from pathlib import Path
import ssl
import subprocess
import sys
import threading
import uuid

directory = Path(".cache/recipe")
examples = Path(__file__).resolve().parents[2] / "examples"
port = int(sys.argv[1])
profiles = ["editor-a", "editor-b"]
passwords = json.load(sys.stdin)


def request(
    method, path, body=None, ver=None, expected=(200, 201), login="editor-a", cert=None, pw=None, idem=None, with_etag=False
):
    ctx = ssl.create_default_context(cafile=str(directory / "ca.pem"))
    cert = cert or login
    ctx.load_cert_chain(directory / (cert + ".pem"), directory / (cert + ".key"))
    with closing(http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=22)) as conn:
        headers = {
            "Authorization": "Basic "
            + base64.b64encode((login + ":" + (pw or passwords[login])).encode()).decode(),
            "Content-Type": "application/json",
        }
        if method != "GET":
            headers["Idempotency-Key"] = idem or str(uuid.uuid4())
        if ver == 0:
            headers["If-None-Match"] = "*"
        elif ver:
            headers["If-Match"] = '"' + str(ver) + '"'
        conn.request(
            method,
            "/operator/v1/" + path,
            json.dumps(body, ensure_ascii=False).encode() if body is not None else None,
            headers,
        )
        r = conn.getresponse()
        payload = r.read()
        if r.status == 401:
            assert r.getheader("WWW-Authenticate") == 'Basic realm="Recipe operator", charset="UTF-8"'
            assert json.loads(payload) == {"code": "INVALID_OPERATOR", "requestId": r.getheader("X-Request-Id")}
        if r.status == 429:
            assert 1 <= int(r.getheader("Retry-After")) <= 300
            assert json.loads(payload) == {"code": "TOO_MANY_ATTEMPTS", "requestId": r.getheader("X-Request-Id")}
        if expected is None:
            return r.status
        assert r.status in expected, (path, r.status)
        if with_etag:
            return json.loads(payload), r.getheader("ETag")
        return json.loads(payload)


def get(path):
    return request("GET", path)


def review(key):
    v = get("recipes/" + key + "/draft")["editVersion"]
    return request("POST", "recipes/" + key + "/draft/review", ver=v)


def publish(reviews, expected=(200, 201)):
    return request(
        "POST",
        "publications",
        {
            "items": [
                {k: item[k] for k in ("editorialKey", "editVersion", "reviewDigest")} for item in reviews
            ]
        },
        expected=expected,
    )


def shared_requirements():
    assert request("GET", "ingredients", cert="editor-b", expected=None) == 401
    assert request("GET", "ingredients", pw=uuid.uuid4().hex, expected=None) == 401
    print("wrong certificate binding and wrong password denied", flush=True)
    base = json.loads((examples / "standard.json").read_bytes())
    original = json.loads((examples / "rice.json").read_bytes())

    def ingredient(key, name):
        return dict(original, editorialKey=key, name=name, aliases=["Общий рис"])

    for k in ["a", "b"]:
        request("PUT", "ingredients/rice-" + k, ingredient("rice-" + k, "Сорт " + k), 0)
    docs = []
    for i in range(20):
        x = copy.deepcopy(base)
        x["editorialKey"] = "demo-" + str(i)
        v = x["variants"][0]
        v["lines"][0]["ingredient"]["name"] = "Общий рис"
        v["lines"][1]["ingredient"]["name"] = "Тестовые овощи"
        v["lines"][2]["ingredient"]["name"] = "Другая добавка" if i >= 5 else "Дополнение к пяти рецептам"
        if i == 0:
            alternative = copy.deepcopy(v)
            alternative.update(key="second", label="Вторая порция", default=False)
            alternative["yield"] = {"unit": "PIECE", "value": "12"}
            alternative["serving"] = {"unit": "PIECE", "value": "2"}
            alternative["lines"][0]["input"]["value"] = "200"
            alternative["steps"][0]["text"] = "Вторая технология"
            x["variants"].append(alternative)
        docs.append(dict(document=x, expectedEditVersion=0))
    key = str(uuid.uuid4())
    data = {"formatVersion": 1, "items": docs}
    report = request("POST", "imports", data, idem=key)
    batch = report["batchId"]
    assert request("POST", "imports", data, idem=key)["batchId"] == batch
    assert len(report["items"]) == 20 and all(i["status"] == "SAVED" for i in report["items"])
    assert (
        len(report["requirements"]) == 4
        and sum(r["status"] == "AMBIGUOUS" for r in report["requirements"]) == 1
    )
    for i, r in enumerate(report["requirements"]):
        spec = r["requirement"]
        if r["status"] == "MISSING":
            body = dict(
                newIngredient=dict(
                    original,
                    editorialKey="new-" + str(i),
                    state=spec["state"],
                    baseUnit=spec["baseUnit"],
                    name=spec["name"],
                    aliases=[],
                )
            )
        else:
            body = dict(ingredientKey="rice-a", profileKey="standard")
        request("PUT", f"imports/{batch}/requirements/{r['id']}", body, r["version"])
    report = get("imports/" + batch)
    assert all(i["validation_state"] == "READY_FOR_REVIEW" for i in report["items"])
    print(
        "20 drafts, 4 distinct requirements, ambiguity, shared missing ingredient across 5 and replay OK",
        flush=True,
    )
    checked = [review("demo-" + str(i)) for i in range(5)]
    assert len(checked[0]["variants"]) == 2
    first, second = [v["original"] for v in checked[0]["variants"]]
    assert (
        first["nutritionTotal"] != second["nutritionTotal"]
        and first["basisYield"] != second["basisYield"]
        and first["steps"] != second["steps"]
    )
    broken = copy.deepcopy(checked)
    broken[-1]["reviewDigest"] = "0" * 64
    publish(broken, (409,))
    assert all(not get("recipes/demo-" + str(i) + "/versions")["items"] for i in range(5))
    created = publish(checked)["items"]
    assert len(created) == 5
    print("two authored variants, atomic rollback of 5, publish of 5 OK", flush=True)
    v1 = get("recipes/demo-0/versions/1")
    profile = copy.deepcopy(ingredient("rice-a", "Сорт a"))
    profile["profiles"][0]["nutritionPer100"]["calories"] = "333"
    request("PUT", "ingredients/rice-a", profile, 1)
    x = copy.deepcopy(docs[0]["document"])
    x["title"] = "Новый вариант"
    draft = request("PUT", "recipes/demo-0/draft", x, created[0]["editVersion"])
    report = get("imports/" + draft["batchId"])
    for req in report["requirements"]:
        use = next(c for c in req["candidates"] if c["ingredientKey"] != "rice-b")
        request(
            "PUT",
            f"imports/{report['batchId']}/requirements/{req['id']}",
            {"ingredientKey": use["ingredientKey"], "profileKey": use["profileKey"]},
            req["version"],
        )
    r2 = review("demo-0")
    v2 = publish([r2])["items"][0]
    assert v2["recipeVersion"] == 2 and v1 == get("recipes/demo-0/versions/1")
    assert (
        get("recipes/demo-0/versions/2")["variants"][0]["original"]["nutritionTotal"]
        != first["nutritionTotal"]
    )
    archived = request("POST", "recipes/demo-0/archive", ver=v2["editVersion"])
    request("POST", "recipes/demo-0/versions/1/restore", ver=archived["editVersion"])
    restored = review("demo-0")
    assert restored["variants"][0]["original"]["nutritionTotal"] == first["nutritionTotal"]
    created[0] = publish([restored])["items"][0]
    assert created[0]["recipeVersion"] == 3
    for index, card in enumerate(created):
        request("POST", f"recipes/demo-{index}/archive", ver=card["editVersion"])
    assert get("recipes/demo-0/versions/1") == v1
    print("profile change, v1, v2, archive, frozen v1 to v3 OK", flush=True)
    # A row override survives a subsequent bulk resolution of the same requirement.
    draft = get("recipes/demo-7/draft")
    line = docs[7]["document"]["variants"][0]["lines"][0]
    variant = docs[7]["document"]["variants"][0]["key"]
    override = request(
        "PUT",
        "recipes/demo-7/draft/bindings/" + variant + "/" + line["key"],
        dict(ingredientKey="rice-b", profileKey="standard"),
        draft["editVersion"],
    )
    pinned = next(x for x in override["bindings"] if x["binding_mode"] == "OVERRIDE")
    current = get("imports/" + batch)
    req = next(x for x in current["requirements"] if x["id"] == pinned["requirement_id"])
    request(
        "PUT",
        f"imports/{batch}/requirements/{req['id']}",
        dict(ingredientKey="rice-a", profileKey="standard"),
        req["version"],
    )
    assert pinned in get("recipes/demo-7/draft")["bindings"]
    old = get("recipes/demo-6/draft")
    barrier = threading.Barrier(2)

    def write(login):
        updated = dict(old["document"], title="Change " + login)
        barrier.wait(10)
        return request(
            "PUT", "recipes/demo-6/draft", updated, old["editVersion"], expected=None, login=login
        )

    with concurrent.futures.ThreadPoolExecutor(2) as workers:
        assert sorted(workers.map(write, profiles)) == [200, 412]
    print("two editors, same ETag, one 200 and one 412 OK", flush=True)


def size_and_nutrients():
    ctx = ssl.create_default_context(cafile=str(directory / "ca.pem"))
    try:
        conn = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=10)
        conn.request("GET", "/operator/v1/ingredients")
        assert conn.getresponse().status in (400, 401, 403)
    except (OSError, http.client.RemoteDisconnected):
        pass
    finally:
        conn.close()
    print("client certificate required", flush=True)
    ctx.load_cert_chain(directory / "editor-a.pem", directory / "editor-a.key")
    for chunked in [False, True]:
        conn = http.client.HTTPSConnection("127.0.0.1", port, context=ctx, timeout=25)
        conn.putrequest("POST", "/operator/v1/imports")
        conn.putheader(
            "Authorization",
            "Basic " + base64.b64encode(("editor-a:" + passwords["editor-a"]).encode()).decode(),
        )
        conn.putheader("Content-Type", "application/json")
        conn.putheader("Idempotency-Key", str(uuid.uuid4()))
        conn.putheader(
            "Transfer-Encoding" if chunked else "Content-Length", "chunked" if chunked else str(8388609)
        )
        conn.endheaders()
        if chunked:
            for _ in range(128):
                conn.send(b"10000\r\n" + b" " * 65536 + b"\r\n")
            conn.send(b"1\r\nx\r\n0\r\n\r\n")
        response = conn.getresponse()
        assert response.status == 413, response.status
        assert json.load(response) == {"code": "PAYLOAD_TOO_LARGE", "requestId": response.getheader("X-Request-Id")}
        conn.close()
    print("oversized Content-Length and chunked 8 MiB + 1 rejected with 413", flush=True)
    big = {"editorialKey": "too-big", "formatVersion": 1, "title": "T" * 262144}
    small = {"editorialKey": "good", "formatVersion": 1}

    def send(items):
        return request(
            "POST",
            "imports",
            dict(formatVersion=1, items=[dict(document=d, expectedEditVersion=0) for d in items]),
        )

    report = send([big, small])
    assert [r["status"] for r in report["items"]] == ["ERROR", "SAVED"] and "DOCUMENT_TOO_LARGE" in report[
        "items"
    ][0]["errors"]
    print("oversize item did not invalidate its neighbour", flush=True)
    doc = json.loads((examples / "standard.json").read_bytes())
    doc["variants"][0]["lines"] = doc["variants"][0]["lines"][:1]
    doc["variants"][0]["steps"] = doc["variants"][0]["steps"][:1]
    rice = json.loads((examples / "rice.json").read_bytes())
    rice["name"] = "Пробный рис"
    doc["variants"][0]["lines"][0]["ingredient"]["name"] = rice["name"]
    invalid = dict(rice, name="Рис" + " " * 160)
    request("PUT", "ingredients/rice-dry", invalid, 0, expected=(400,))
    profile = rice["profiles"][0]
    profile["nutritionPer100"]["fiberG"] = None
    request("PUT", "ingredients/rice-dry", rice, 0)
    report = send([doc])
    batch = report["batchId"]
    req = report["requirements"][0]["id"]

    def bind(v):
        return request(
            "PUT",
            f"imports/{batch}/requirements/{req}",
            dict(ingredientKey="rice-dry", profileKey="standard"),
            v,
        )

    bind(1)
    err = request("POST", "recipes/rice-vegetables/draft/review", ver=2, expected=(400,))
    assert err["code"] == "MISSING_NUTRIENT"
    profile["nutritionPer100"]["fiberG"] = "0"
    request("PUT", "ingredients/rice-dry", rice, 1)
    report = request("POST", f"imports/{batch}/revalidate", ver=2)
    assert report["requirements"][0]["status"] == "STALE_MAPPING"
    bind(3)
    reviewed = review("rice-vegetables")
    assert reviewed["variants"][0]["original"]["nutritionTotal"]["fiberG"] == "0.000"
    profile["nutritionPer100"]["calories"] = "333"
    request("PUT", "ingredients/rice-dry", rice, 2)
    assert publish([reviewed], (409,))["code"] == "STALE_MAPPING"
    assert not get("recipes/rice-vegetables/versions")["items"]
    print(
        "null fibre blocked review, exact zero accepted, profile drift invalidated publication", flush=True
    )


def utf8_cli():
    document = json.loads((examples / "standard.json").read_bytes())
    document["variants"][0]["steps"] = [
        dict(key=f"step-{i}", text="Я" * 1500, position=i + 1, requiresAll=[]) for i in range(10)
    ]
    batch = dict(
        formatVersion=1,
        items=[
            dict(expectedEditVersion=0, document=dict(document, editorialKey=f"utf-{i}"))
            for i in range(100)
        ],
    )
    encoded = json.dumps(batch, ensure_ascii=False).encode()
    assert len(encoded) < 8388608 < len(json.dumps(batch).encode())
    source = Path("cli-utf8.json")
    source.write_bytes(encoded)
    cli = examples.parent / "ops/recipe-operator.py"
    result = subprocess.run(
        [
            sys.executable,
            str(cli),
            "import",
            "--profile",
            "editor-a",
            "--port",
            str(port),
            "--file",
            str(source),
            "--password-stdin",
        ],
        input=passwords["editor-a"].encode() + b"\n",
        capture_output=True,
        timeout=45,
        check=True,
    )
    assert [row["status"] for row in json.loads(result.stdout)["items"]] == ["SAVED"] * 100


if __name__ == "__main__":
    subprocess.run([sys.executable, str(Path(__file__).with_name("operator_cli_test.py"))], check=True)
    if not __debug__:
        raise RuntimeError("Assertions required")
    shared_requirements()
    size_and_nutrients()
    utf8_cli()

    import catalog_acceptance
    import draft_acceptance
    import dictionary_acceptance
    draft_acceptance.run(request, get, review, publish)
    dictionary_acceptance.run(request, get, review, publish)
    catalog_acceptance.run(request, review, publish)
    # Exercise a timed lock on the second test principal immediately before revocation.
    request("GET", "ingredients", login="editor-b")
    for _ in range(5):
        request("GET", "ingredients", login="editor-b", pw=uuid.uuid4().hex, expected=(401,))
    request("GET", "ingredients", login="editor-b", expected=(429,))
    request("GET", "ingredients", login="editor-a")
