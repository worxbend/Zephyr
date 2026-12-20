#!/usr/bin/env python3
"""Query OSV for the resolved Gradle inventory; print JSON, never suppress findings.

Run ./gradlew dependencyInventory first. Network access is explicit and is not
part of offline root check. Exit 0 means no reported advisories, 1 means findings,
and 2 means the inventory or service response could not be fully checked.
"""
from __future__ import annotations

import argparse
import http.client
import json
from pathlib import Path
import sys
from urllib.request import HTTPRedirectHandler, Request, build_opener

ROOT = Path(__file__).resolve().parents[1]
OSV_QUERY_URL = "https://api.osv.dev/v1/querybatch"
MAX_RESPONSE_BYTES = 10 * 1_024 * 1_024


class _NoRedirectHandler(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise ValueError(f"OSV request rejected unexpected HTTP redirect ({code})")

    def http_error_302(self, req, fp, code, msg, headers):
        raise ValueError(f"OSV request rejected unexpected HTTP redirect ({code})")

    http_error_301 = http_error_303 = http_error_307 = http_error_308 = http_error_302


def read_inventory(content: str) -> list[dict]:
    scopes: dict[tuple[str, str], set[str]] = {}
    for line in content.splitlines():
        fields = line.split("\t")
        if len(fields) != 4 or any(not field.strip() or field != field.strip() for field in fields):
            raise ValueError("Expected four trimmed non-empty Gradle inventory fields")
        group, artifact, version, scope = fields
        scopes.setdefault((f"{group}:{artifact}", version), set()).add(scope)
    if not scopes:
        raise ValueError("The Gradle inventory is empty")
    return [{"name": name, "version": version, "scopes": sorted(contexts)}
            for (name, version), contexts in sorted(scopes.items())]


def request_json(payload: dict) -> dict:
    request = Request(OSV_QUERY_URL, data=json.dumps(payload).encode("utf-8"),
                      headers={"Content-Type": "application/json", "User-Agent": "Zephyr-dependency-review"})
    opener = build_opener(_NoRedirectHandler())
    with opener.open(request, timeout=30) as response:
        status = getattr(response, "status", None)
        if status != 200:
            raise ValueError(f"OSV returned unexpected HTTP status: {status}")
        body = response.read(MAX_RESPONSE_BYTES + 1)
    if len(body) > MAX_RESPONSE_BYTES:
        raise ValueError("OSV response exceeds the safety limit")
    result = json.loads(body)
    if not isinstance(result, dict):
        raise ValueError("OSV response must be an object")
    return result


def audit(packages: list[dict], query=request_json) -> dict:
    findings = []
    for start in range(0, len(packages), 100):
        batch = packages[start:start + 100]
        response = query({"queries": [{"package": {"ecosystem": "Maven", "name": item["name"]},
                                       "version": item["version"]} for item in batch]})
        if not isinstance(response, dict):
            raise ValueError("OSV response must be an object")
        if set(response) - {"results"}:
            raise ValueError("OSV returned unsupported top-level response fields")
        results = response.get("results")
        if not isinstance(results, list) or len(results) != len(batch):
            raise ValueError("OSV returned an incomplete batch")
        for package, result in zip(batch, results):
            if not isinstance(result, dict) or not isinstance(result.get("vulns", []), list):
                raise ValueError("OSV returned an invalid package result")
            if set(result) - {"vulns", "next_page_token"} or result.get("next_page_token"):
                raise ValueError("OSV returned an unsupported or incomplete package result")
            ids = []
            for vulnerability in result.get("vulns", []):
                if not isinstance(vulnerability, dict):
                    raise ValueError("OSV returned an invalid advisory")
                advisory_id = vulnerability.get("id")
                if not isinstance(advisory_id, str) or not advisory_id.strip():
                    raise ValueError("OSV returned an invalid advisory")
                ids.append(advisory_id.strip())
            if ids:
                findings.append({**package, "advisories": sorted(set(ids))})
    return {"database": "OSV", "ecosystem": "Maven", "packages_checked": len(packages), "findings": findings}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", type=Path, default=ROOT / "build/reports/dependencies/inventory.tsv")
    args = parser.parse_args(argv)
    try:
        report = audit(read_inventory(args.inventory.read_text(encoding="utf-8")))
    except (ValueError, OSError, http.client.HTTPException) as failure:
        print(f"Dependency audit incomplete: {failure}", file=sys.stderr)
        return 2
    print(json.dumps(report, indent=2))
    return 1 if report["findings"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
