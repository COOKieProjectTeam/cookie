"""Evaluate the fixed corpus only through the authenticated local service."""
import argparse
import collections
import datetime
import hashlib
import json
import math
import os
from pathlib import Path
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    for name in ("offline", "live", "summarize"):
        mode.add_argument("--" + name, action="store_true")
    parser.add_argument("--queries", type=Path, default=Path(__file__).with_name("queries.tsv"))
    parser.add_argument("--report-dir", type=Path, default=Path(".cache/food-catalog-quality"))
    args = parser.parse_args()
    raw = args.queries.read_bytes().replace(b"\r\n", b"\n")
    sha = hashlib.sha256(raw).hexdigest()
    if sha != "799d2eab5d00d70d282011ed86bdd7a014b80127ca3b97e16bd640985c47c64d":
        parser.error("Corpus checksum mismatch")
    rows = [line.split("\t") for line in raw.decode().splitlines()[1:]]
    if [int(r[0]) for r in rows] != list(range(1,101)):
        parser.error("Corpus order mismatch")
    print(sha, collections.Counter(row[1] for row in rows))
    if args.offline:
        return
    report = args.report_dir / "result.json"
    if args.summarize:
        data = json.loads(report.read_text(encoding="utf-8"))["rows"]
        times = sorted(r["ms"] for r in data)
        for group in dict.fromkeys(r[1] for r in rows):
            scores = [r["grade"] for r in data if r["group"] == group]
            print(group, scores.count(1), "/", sum(r[1] == group for r in rows))
        print("success", sum(r["grade"] == 1 for r in data), "/100; skipped", 100-len(data),
              "ungraded", sum(r["grade"] is None for r in data),
              "errors", sum(r["status"] != 200 for r in data),
              "p50/p95 ms", [times[math.ceil(len(times)*p)-1] for p in (.5,.95)] if times else [])
        return
    if (os.getenv("COOKIE_OFF_APPROVED") != "yes" or os.getenv("COOKIE_OFF_SEARCH_BUDGET") != "6"
            or not os.getenv("COOKIE_OFF_CONTACT") or not os.getenv("COOKIE_CATALOG_TOKEN")):
        parser.error("Confirmed profile, budget, contact and token required")
    report.parent.mkdir(exist_ok=True, parents=True)
    if report.exists():
        parser.error("Use a new report directory")
    run = dict(sha=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip(),
               corpus=sha, algorithm="rank1:ru:RU:100:20", utc=datetime.datetime.now(datetime.UTC).isoformat(), rows=[])
    client = urllib.request.build_opener(NoRedirect(), urllib.request.ProxyHandler({}))
    for index, group, q in rows:
        start = time.monotonic()
        url = "http://127.0.0.1:8087/v1/foods/search?" + urllib.parse.urlencode({"q":q})
        req = urllib.request.Request(url, headers={"Authorization":"Bearer " + os.environ["COOKIE_CATALOG_TOKEN"]})
        row = dict(index=index, group=group, grade=None)
        try:
            with client.open(req, timeout=10) as response:
                body = json.load(response)
                row.update(status=response.status, partial=body["partial"], returned=len(body["items"]),
                           top=[(p["name"],p.get("brand"),p["source"]["barcode"]) for p in body["items"][:5]])
        except urllib.error.HTTPError as error:
            row.update(status=error.code)
        except (OSError, ValueError):
            row.update(status=0)
        row["ms"] = round(1000*(time.monotonic()-start))
        run["rows"].append(row)
        report.write_text(json.dumps(run, ensure_ascii=False, indent=2),encoding="utf-8")
        if row["status"] != 200:
            break
        time.sleep(10.1)


if __name__ == "__main__":
    main()
