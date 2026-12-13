"""CLI output contract, including failures from an intermediary before Recipe."""
import contextlib
import io
import http.client
import json
from pathlib import Path
import runpy
import unittest
from unittest.mock import patch
import uuid


class OperatorCliTest(unittest.TestCase):
    def invoke(self, status, body, action="report", exit_code=1):
        cli = Path(__file__).resolve().parents[2] / "ops" / "recipe-operator.py"
        request_id = str(uuid.uuid4())
        stdout, stderr = io.StringIO(), io.StringIO()
        with (
            patch("sys.argv", [str(cli), action, "--profile", "editor-a", "--batch-id", str(uuid.uuid4())]),
            patch("getpass.getpass", return_value="secret"),
            patch("ssl.create_default_context"),
            patch("http.client.HTTPSConnection") as https,
            contextlib.redirect_stdout(stdout),
            contextlib.redirect_stderr(stderr),
        ):
            response = https.return_value.getresponse.return_value
            response.status = status
            if isinstance(body, Exception):
                response.read.side_effect = body
            else:
                response.read.return_value = body
            response.getheader.return_value = request_id
            try:
                runpy.run_path(str(cli), run_name="__main__")
                actual = 0
            except SystemExit as failure:
                actual = failure.code
            self.assertEqual(actual, exit_code)
        return stdout.getvalue(), stderr.getvalue(), request_id

    def test_batch_example_tracks_standard_and_builder(self):
        from pathlib import Path
        examples = Path(__file__).resolve().parents[2] / "examples"
        standard, builder, batch = [json.loads((examples / (key + ".json")).read_bytes())
                                    for key in ("standard", "builder", "batch-20")]
        items = [dict(expectedEditVersion=0, document=dict(standard if n < 5 else builder,
                 editorialKey=f"sample-{n}", title=f"Блюдо {n}")) for n in range(20)]
        self.assertEqual(batch, dict(formatVersion=1, items=items))

    def test_import_status_preserves_report(self):
        for statuses, code in ((["SAVED"], 0), (["UNCHANGED"], 0), (["SAVED","ERROR"], 2), (["ERROR"], 3)):
            with self.subTest(statuses=statuses):
                report = {"batchId": str(uuid.uuid4()), "items": [{"status": s} for s in statuses]}
                out, _, _ = self.invoke(201, json.dumps(report).encode(), "import", code)
                self.assertEqual(json.loads(out), report)

    def test_bad_upstream_response(self):
        for body in (b"", b"<html>private upstream</html>", b"\xff", b"{" * 2000):
            with self.subTest(body=body[:20]):
                out, err, request_id = self.invoke(502, body)
                self.assertEqual(out, "")
                self.assertIn("502", err)
                self.assertIn(request_id, err)
                self.assertNotIn("private", err)
                self.assertNotIn("secret", err)

    def test_truncated_or_nonstandard_response(self):
        for body in (http.client.IncompleteRead(b"private", 50), b'{"value":NaN}'):
            with self.subTest(body=body):
                out, err, request_id = self.invoke(502, body)
                self.assertEqual(out, "")
                self.assertIn("502", err)
                self.assertIn(request_id, err)
                self.assertNotIn("private", err)

    def test_json_is_machine_readable_even_on_error(self):
        out, _, _ = self.invoke(409, b'{"code":"REVIEW_REQUIRED"}')
        self.assertEqual(json.loads(out), {"code": "REVIEW_REQUIRED"})


if __name__ == "__main__":
    unittest.main()
