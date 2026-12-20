import contextlib
import http.client
from http.server import BaseHTTPRequestHandler, HTTPServer
import io
import json
import os
from pathlib import Path
import tempfile
import threading
import unittest
from unittest import mock
import urllib.error

import audit_dependencies
from audit_dependencies import MAX_RESPONSE_BYTES, audit, main, read_inventory, request_json

PROXY_ENV_VARS = (
    "HTTP_PROXY",
    "http_proxy",
    "HTTPS_PROXY",
    "https_proxy",
    "ALL_PROXY",
    "all_proxy",
    "NO_PROXY",
    "no_proxy",
)


def _without_proxy_env() -> dict[str, str]:
    return {key: value for key, value in os.environ.items() if key not in PROXY_ENV_VARS}


class FakeUrlopenResponse:
    def __init__(self, body: bytes, status: int = 200):
        self._buffer = io.BytesIO(body)
        self.status = status

    def read(self, size: int = -1) -> bytes:
        return self._buffer.read(size)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self._buffer.close()
        return False


class FakeOpener:
    def __init__(self, *, return_value=None, side_effect=None):
        self._return_value = return_value
        self._side_effect = side_effect

    def open(self, request, timeout=None):
        if self._side_effect is not None:
            if isinstance(self._side_effect, BaseException):
                raise self._side_effect
            return self._side_effect(request, timeout)
        return self._return_value


def patch_opener(*, return_value=None, side_effect=None):
    return mock.patch.object(
        audit_dependencies,
        "build_opener",
        return_value=FakeOpener(return_value=return_value, side_effect=side_effect),
    )


class DependencyAuditTest(unittest.TestCase):
    def test_inventory_deduplicates_versions_but_retains_every_scope(self):
        packages = read_inventory("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath\n"
                                  "org.example\tlib\t1.0\t:shared:jvmTestRuntimeClasspath\n"
                                  "org.example\tlib\t2.0\t:desktopApp:runtimeClasspath\n")
        self.assertEqual([p["version"] for p in packages], ["1.0", "2.0"])
        self.assertEqual(len(packages[0]["scopes"]), 2)

    def test_invalid_or_empty_inventory_cannot_be_a_clean_audit(self):
        for content in (
            "",
            "group\tartifact\tversion",
            "group\t\tversion\tscope",
            " group\tartifact\t1.0\tscope",
            "group \tartifact\t1.0\tscope",
            "group\t artifact\t1.0\tscope",
            "group\tartifact \t1.0\tscope",
            "group\tartifact\t 1.0\tscope",
            "group\tartifact\t1.0 \tscope",
            "group\tartifact\t1.0\t scope",
            "group\tartifact\t1.0\tscope ",
        ):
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
                         {"results": [{"vulns": [{"id": "OSV-fixture"}], "next_page_token": "more"}]},
                         {"results": [{}], "next_page_token": "more"},
                         {"results": [{}], "error": "partial"},
                         {"results": [{}], "unexpected": True}):
            with self.subTest(response=response), self.assertRaises(ValueError):
                audit(packages, lambda _: response)

    def test_request_json_handles_valid_oversized_and_malformed_responses(self):
        captured = {}

        def fake_open(request, timeout):
            captured["url"] = request.full_url
            captured["timeout"] = timeout
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return FakeUrlopenResponse(b'{"results": [{}]}')

        with patch_opener(side_effect=fake_open):
            payload = {"queries": [{"package": {"ecosystem": "Maven", "name": "org.example:lib"}, "version": "1.0"}]}
            self.assertEqual(request_json(payload), {"results": [{}]})
        self.assertEqual(captured["url"], audit_dependencies.OSV_QUERY_URL)
        self.assertEqual(captured["timeout"], 30)
        self.assertEqual(captured["body"], payload)

        for status in (201, 202, 204, None):
            with self.subTest(status=status):
                with patch_opener(return_value=FakeUrlopenResponse(b'{"results": [{}]}', status=status)):
                    with self.assertRaisesRegex(ValueError, "unexpected HTTP status"):
                        request_json({"queries": []})

        oversized = b"x" * (MAX_RESPONSE_BYTES + 1)
        with patch_opener(return_value=FakeUrlopenResponse(oversized)):
            with self.assertRaisesRegex(ValueError, "safety limit"):
                request_json({"queries": []})

        for invalid_body in (b"{not-json", b"[]", b"null", b'"string"'):
            with self.subTest(invalid_body=invalid_body):
                with patch_opener(return_value=FakeUrlopenResponse(invalid_body)):
                    with self.assertRaises(ValueError):
                        request_json({"queries": []})

    def test_request_json_rejects_http_redirects_and_non_200_over_loopback(self):
        state = {"status": 302, "location": "/redirected", "body": b'{"results": [{}]}'}

        class StubHandler(BaseHTTPRequestHandler):
            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                if length:
                    self.rfile.read(length)
                self.send_response(state["status"])
                if state["location"] is not None:
                    self.send_header("Location", state["location"])
                self.send_header("Content-Type", "application/json")
                self.end_headers()
                if state["status"] != 204:
                    self.wfile.write(state["body"])

            def log_message(self, format, *args):
                return

        server = HTTPServer(("127.0.0.1", 0), StubHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        url = f"http://127.0.0.1:{server.server_address[1]}/v1/querybatch"

        with (
            mock.patch.dict(os.environ, _without_proxy_env(), clear=True),
            mock.patch.object(audit_dependencies, "OSV_QUERY_URL", url),
        ):
            for redirect_code in (301, 302, 303, 307, 308):
                state["status"] = redirect_code
                state["location"] = f"{url}/next"
                with self.subTest(redirect_code=redirect_code):
                    with self.assertRaisesRegex(ValueError, f"redirect \\({redirect_code}\\)"):
                        request_json({"queries": []})

            # Even a malformed redirect without a Location header must fail closed.
            state["status"] = 302
            state["location"] = None
            with self.assertRaisesRegex(ValueError, "redirect \\(302\\)"):
                request_json({"queries": []})

            # Non-200 2xx responses must be rejected.
            state["status"] = 202
            state["location"] = None
            with self.assertRaisesRegex(ValueError, "unexpected HTTP status: 202"):
                request_json({"queries": []})

            # Exact 200 OK succeeds.
            state["status"] = 200
            self.assertEqual(request_json({"queries": []}), {"results": [{}]})

    def test_loopback_request_test_ignores_ambient_proxy_environment(self):
        ambient_proxies = {
            "http_proxy": "http://127.0.0.1:1",
            "HTTP_PROXY": "http://127.0.0.1:1",
            "https_proxy": "http://127.0.0.1:1",
            "HTTPS_PROXY": "http://127.0.0.1:1",
            "all_proxy": "http://127.0.0.1:1",
            "ALL_PROXY": "http://127.0.0.1:1",
            "no_proxy": "",
            "NO_PROXY": "",
        }
        with mock.patch.dict(os.environ, ambient_proxies, clear=False):
            self.test_request_json_rejects_http_redirects_and_non_200_over_loopback()

    def test_main_exit_codes_for_clean_findings_and_incomplete_audits(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            inventory = Path(tmp) / "inventory.tsv"
            inventory.write_text("org.example\tlib\t1.0\t:shared:jvmRuntimeClasspath\n", encoding="utf-8")

            stdout = io.StringIO()
            with patch_opener(
                return_value=FakeUrlopenResponse(b'{"results": [{}]}'),
            ), contextlib.redirect_stdout(stdout):
                code = main(["--inventory", str(inventory)])
            self.assertEqual(code, 0)
            clean_report = json.loads(stdout.getvalue())
            self.assertEqual(clean_report["findings"], [])
            self.assertEqual(clean_report["packages_checked"], 1)

            stdout = io.StringIO()
            with patch_opener(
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
            with patch_opener(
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
                    with patch_opener(**patch_kwargs), contextlib.redirect_stderr(stderr):
                        code = main(["--inventory", str(inventory)])
                    self.assertEqual(code, 2)
                    self.assertTrue(
                        stderr.getvalue().startswith("Dependency audit incomplete:"),
                        stderr.getvalue(),
                    )


if __name__ == "__main__":
    unittest.main()
