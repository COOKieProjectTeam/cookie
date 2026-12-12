"""Offline transport simulation. No HTTP, real tokens or wall-clock waits."""
import contextlib
import io
import json
import os
from pathlib import Path
import runpy
import tempfile
import unittest
import urllib.error
from unittest.mock import patch


class EvaluationTest(unittest.TestCase):
    def test_expired_token_resumes_without_replaying_answers(self):
        script = Path(__file__).with_name("run-search-evaluation.py")
        with tempfile.TemporaryDirectory() as output:
            report = Path(output) / "result.json"
            starts = []
            clock = 0

            def sleep(seconds):
                nonlocal clock
                clock += seconds

            def receive(request, timeout):
                starts.append((clock, request.full_url))
                if clock >= 900 and request.get_header("Authorization") == "Bearer expired-marker":
                    raise urllib.error.HTTPError(request.full_url, 401, "expired", {}, None)
                response = io.BytesIO(b'{"partial":false,"items":[]}')
                response.status = 200
                return response

            def run(*options, sha="123", token="fresh-marker"):
                env = dict(COOKIE_OFF_APPROVED="yes", COOKIE_OFF_SEARCH_BUDGET="6",
                           COOKIE_OFF_CONTACT="contact-marker", COOKIE_CATALOG_TOKEN=token)
                with patch.dict(os.environ, env), patch("subprocess.check_output", return_value=sha), \
                     patch("urllib.request.build_opener") as client, patch("time.sleep", sleep), \
                     patch("time.monotonic", lambda: clock), \
                     patch("sys.argv", [str(script), "--live", "--report-dir", output, *options]):
                    client.return_value.open.side_effect = receive
                    runpy.run_path(str(script),run_name="__main__")

            run(token="expired-marker")
            self.assertEqual(len(starts),91)
            self.assertEqual(json.loads(report.read_bytes())["rows"][-1]["status"],401)
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                run("--resume",sha="different")
            self.assertEqual(len(starts),91)
            run("--resume")
            self.assertEqual(len(starts),101)
            self.assertEqual(starts[90][1],starts[91][1])
            self.assertTrue(all(b[0]-a[0] >= 10 for a,b in zip(starts,starts[1:])))
            self.assertNotIn("-marker",report.read_text(encoding="utf-8"))
            result = json.loads(report.read_bytes())
            self.assertEqual([int(row["index"]) for row in result["rows"]],list(range(1,101)))
            self.assertEqual(result["interruptions"][0]["status"],401)
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                run("--resume")
            self.assertEqual(len(starts),101)


if __name__ == "__main__":
    unittest.main()
