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
    parser.add_argument("--resume", action="store_true", help="Retry the first unauthorized row with a new token")
    args = parser.parse_args()
    if args.resume and not args.live:
        parser.error("--resume requires --live")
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
    identity = dict(sha=subprocess.check_output(["git","rev-parse","HEAD"],text=True).strip(),
                    corpus=sha, algorithm="rank2:ru:RU:100:20")
    if args.resume:
        if not report.is_file():
            parser.error("No previous run")
        run = json.loads(report.read_bytes())
        if any(run.get(key) != value for key, value in identity.items()):
            parser.error("Revision, corpus or algorithm changed")
        done = run["rows"]
        if (not 1 <= len(done) <= len(rows) or done[-1]["status"] != 401
                or any(item["status"] != 200 for item in done[:-1])
                or any((item["index"], item["group"]) != (index, group)
                       for item, (index, group, _) in zip(done, rows))):
            parser.error("Expected an ordered prefix ending at the first 401")
        run["interruptions"].append(done.pop())
        rows = rows[len(done):]
        time.sleep(10.1)
    else:
        if report.exists():
            parser.error("Use a new report directory")
        run = dict(**identity, utc=datetime.datetime.now(datetime.UTC).isoformat(), rows=[], interruptions=[])
    client = urllib.request.build_opener(NoRedirect(), urllib.request.ProxyHandler({}))
    for index, group, q in rows:
        start = time.monotonic()
        url = "http://127.0.0.1:8090/v1/foods/search?" + urllib.parse.urlencode({"q":q})
        req = urllib.request.Request(url, headers={"Authorization":"Bearer " + os.environ["COOKIE_CATALOG_TOKEN"]})
        row = dict(index=index, group=group, grade=None)
        try:
            with client.open(req, timeout=10) as response:
                body = json.load(response)
                row.update(status=response.status, partial=body["partial"], returned=len(body["items"]),
                           top=[(p["name"],p.get("brand"),p["source"]["barcode"]) for p in body["items"][:5]])
        except urllib.error.HTTPError as error:
            error.close()
            row.update(status=error.code)
        except (OSError, ValueError):
            row.update(status=0)
        row["ms"] = round(1000*(time.monotonic()-start))
        run["rows"].append(row)
        pending = report.with_suffix(".tmp")
        pending.write_text(json.dumps(run, ensure_ascii=False, indent=2),encoding="utf-8")
        pending.replace(report)
        if row["status"] != 200:
            break
        time.sleep(10.1)


if __name__ == "__main__":
    main()
