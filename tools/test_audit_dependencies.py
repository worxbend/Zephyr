import contextlib
import http.client
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.error

import audit_dependencies
from audit_dependencies import MAX_RESPONSE_BYTES, audit, main, read_inventory, request_json


class FakeUrlopenResponse:
    def __init__(self, body: bytes):
        self._buffer = io.BytesIO(body)

    def read(self, size: int = -1) -> bytes:
        return self._buffer.read(size)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self._buffer.close()
        return False


class DependencyAuditTest(unittest.TestCase):
    def test_inventory_deduplicates_versions_but_retains_every_scope(self):
        packages = read_inventory("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath\n"
                                  "org.example\tlib\t1.0\t:shared:jvmTestRuntimeClasspath\n"
                                  "org.example\tlib\t2.0\t:desktopApp:runtimeClasspath\n")
        self.assertEqual([p["version"] for p in packages], ["1.0", "2.0"])
        self.assertEqual(len(packages[0]["scopes"]), 2)

    def test_invalid_or_empty_inventory_cannot_be_a_clean_audit(self):
        for content in ("", "group\tartifact\tversion", "group\t\tversion\tscope"):
            with self.subTest(content=content), self.assertRaises(ValueError):
                read_inventory(content)

    def test_advisories_keep_package_version_and_reachability_context(self):
        packages = read_inventory("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath")
        requests = []

        def query(payload):
            requests.append(payload)
            return {"results": [{"vulns": [{"id": "OSV-fixture"}, {"id": "OSV-fixture"}]}]}

        report = audit(packages, query)
        self.assertEqual(requests[0]["queries"][0], {"package": {"ecosystem": "Maven", "name": "org.example:lib"}, "version": "1.0"})
        self.assertEqual(report["findings"], [{**packages[0], "advisories": ["OSV-fixture"]}])
        self.assertEqual(report["packages_checked"], 1)

    def test_every_batch_is_checked(self):
        packages = read_inventory("\n".join(f"org.example\tlib{i}\t1.0\ttest" for i in range(205)))
        sizes = []

        def query(payload):
            sizes.append(len(payload["queries"]))
            return {"results": [{} for _ in payload["queries"]]}

        report = audit(packages, query)
        self.assertEqual(sizes, [100, 100, 5])
        self.assertEqual(report["packages_checked"], 205)
        self.assertEqual(report["findings"], [])

    def test_incomplete_or_malformed_responses_fail_closed(self):
        packages = read_inventory("org.example\tlib\t1.0\ttest")
        for response in (None, [], "invalid", {}, {"results": []}, {"results": [None]}, {"results": [{"vulns": "invalid"}]},
                         {"results": [{"vulns": [{"id": ""}]}]},
                         {"results": [{"vulns": [{"id": "   \t\n"}]}]},
                         {"results": [{"error": "timeout"}]},
                         {"results": [{"vulns": [{"id": "OSV-fixture"}], "next_page_token": "more"}]}):
            with self.subTest(response=response), self.assertRaises(ValueError):
                audit(packages, lambda _: response)

    def test_request_json_handles_valid_oversized_and_malformed_responses(self):
        captured = {}

        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["timeout"] = timeout
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return FakeUrlopenResponse(b'{"results": [{}]}')

        with mock.patch.object(audit_dependencies, "urlopen", side_effect=fake_urlopen):
            payload = {"queries": [{"package": {"ecosystem": "Maven", "name": "org.example:lib"}, "version": "1.0"}]}
            self.assertEqual(request_json(payload), {"results": [{}]})
        self.assertEqual(captured["url"], audit_dependencies.OSV_QUERY_URL)
        self.assertEqual(captured["timeout"], 30)
        self.assertEqual(captured["body"], payload)

        oversized = b"x" * (MAX_RESPONSE_BYTES + 1)
        with mock.patch.object(audit_dependencies, "urlopen", return_value=FakeUrlopenResponse(oversized)):
            with self.assertRaisesRegex(ValueError, "safety limit"):
                request_json({"queries": []})

        for invalid_body in (b"{not-json", b"[]", b"null", b'"string"'):
            with self.subTest(invalid_body=invalid_body):
                with mock.patch.object(audit_dependencies, "urlopen", return_value=FakeUrlopenResponse(invalid_body)):
                    with self.assertRaises(ValueError):
                        request_json({"queries": []})

    def test_main_exit_codes_for_clean_findings_and_incomplete_audits(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            inventory = Path(tmp) / "inventory.tsv"
            inventory.write_text("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath\n", encoding="utf-8")

            stdout = io.StringIO()
            with mock.patch.object(
                audit_dependencies,
                "urlopen",
                return_value=FakeUrlopenResponse(b'{"results": [{}]}'),
            ), contextlib.redirect_stdout(stdout):
                code = main(["--inventory", str(inventory)])
            self.assertEqual(code, 0)
            clean_report = json.loads(stdout.getvalue())
            self.assertEqual(clean_report["findings"], [])
            self.assertEqual(clean_report["packages_checked"], 1)

            stdout = io.StringIO()
            with mock.patch.object(
                audit_dependencies,
                "urlopen",
                return_value=FakeUrlopenResponse(b'{"results": [{"vulns": [{"id": "OSV-2026-0001"}]}]}'),
            ), contextlib.redirect_stdout(stdout):
                code = main(["--inventory", str(inventory)])
            self.assertEqual(code, 1)
            finding_report = json.loads(stdout.getvalue())
            self.assertEqual(finding_report["findings"][0]["advisories"], ["OSV-2026-0001"])

            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = main(["--inventory", str(Path(tmp) / "missing.tsv")])
            self.assertEqual(code, 2)
            self.assertIn("Dependency audit incomplete:", stderr.getvalue())

            stderr = io.StringIO()
            with mock.patch.object(
                audit_dependencies,
                "urlopen",
                side_effect=TimeoutError("simulated timeout"),
            ), contextlib.redirect_stderr(stderr):
                code = main(["--inventory", str(inventory)])
            self.assertEqual(code, 2)
            self.assertIn("Dependency audit incomplete:", stderr.getvalue())

    def test_main_exits_two_on_incomplete_read_and_url_error(self):
        class TruncatedResponse(FakeUrlopenResponse):
            def read(self, size: int = -1) -> bytes:
                raise http.client.IncompleteRead(b'{"results":')

        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            inventory = Path(tmp) / "inventory.tsv"
            inventory.write_text("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath\n", encoding="utf-8")

            cases = (
                ("incomplete_read", {"return_value": TruncatedResponse(b"")}),
                ("url_error", {"side_effect": urllib.error.URLError("simulated network failure")}),
            )
            for label, patch_kwargs in cases:
                with self.subTest(case=label):
                    stderr = io.StringIO()
                    with mock.patch.object(
                        audit_dependencies,
                        "urlopen",
                        **patch_kwargs,
                    ), contextlib.redirect_stderr(stderr):
                        code = main(["--inventory", str(inventory)])
                    self.assertEqual(code, 2)
                    self.assertTrue(
                        stderr.getvalue().startswith("Dependency audit incomplete:"),
                        stderr.getvalue(),
                    )


if __name__ == "__main__":
    unittest.main()
