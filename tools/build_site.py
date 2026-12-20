#!/usr/bin/env python3
"""Build Zephyr's dependency-free Pages site from published release metadata."""
from __future__ import annotations

import argparse
import html
import json
import os
from pathlib import Path
import re
import shutil
import stat
import sys
import tempfile

REPOSITORY = "https://github.com/worxbend/Zephyr"
SITE_URL = "https://worxbend.github.io/Zephyr/"
FORMATS = ("AppImage", "flatpak", "snap")
ARCHITECTURES = ("amd64", "arm64")
ROOT = Path(__file__).resolve().parents[1]


def release_values(release: object) -> dict[str, str]:
    """Fail closed on unpublished releases, missing assets or foreign links."""
    if not isinstance(release, dict):
        raise ValueError("Release metadata must be a JSON object")
    if release.get("draft") is not False or release.get("prerelease") is not False:
        raise ValueError("Downloads require a published, stable release")
    tag = release.get("tag_name", "")
    if not isinstance(tag, str) or not re.fullmatch(r"v(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)", tag):
        raise ValueError("Expected a stable numeric release tag")
    version = tag[1:]
    release_url = f"{REPOSITORY}/releases/tag/{tag}"
    if release.get("html_url") != release_url:
        raise ValueError("Release URL must belong to the canonical repository and tag")
    assets = release.get("assets")
    if not isinstance(assets, list):
        raise ValueError("Expected an asset list")
    urls = {}
    for asset in assets:
        if not isinstance(asset, dict):
            raise ValueError("Invalid release asset")
        name = asset.get("name")
        if not isinstance(name, str) or name in urls:
            raise ValueError("Duplicate or invalid asset name")
        size = asset.get("size")
        if type(size) is not int or size <= 0:
            raise ValueError("Release assets must have a positive size")
        expected = f"{REPOSITORY}/releases/download/{tag}/{name}"
        if asset.get("browser_download_url") != expected:
            raise ValueError("Asset URL must match its release and filename")
        urls[name] = expected
    required = {"SHA256SUMS", "BUILD-MANIFEST.txt"}
    required.update(f"Zephyr-{version}-linux-{arch}.{fmt}" for arch in ARCHITECTURES for fmt in FORMATS)
    if not required.issubset(urls):
        raise ValueError(f"Release is missing assets: {sorted(required - urls.keys())}")
    values = {"VERSION": version, "RELEASE_URL": release_url, "CHECKSUMS_URL": urls["SHA256SUMS"]}
    for arch in ARCHITECTURES:
        for fmt in FORMATS:
            values[f"{fmt.upper()}_{arch.upper()}"] = urls[f"Zephyr-{version}-linux-{arch}.{fmt}"]
    return values


PLACEHOLDER_PATTERN = re.compile(r"\{\{([A-Z0-9_]+)\}\}")


def render(template: str, values: dict[str, str]) -> str:
    keys = {match.group(1) for match in PLACEHOLDER_PATTERN.finditer(template)}
    if unknown := keys - values.keys():
        raise ValueError(f"Unknown template placeholders: {sorted(unknown)}")
    remainder = PLACEHOLDER_PATTERN.sub("", template)
    if "{{" in remainder or "}}" in remainder:
        raise ValueError("Unresolved template placeholder")
    return PLACEHOLDER_PATTERN.sub(
        lambda match: html.escape(values[match.group(1)], quote=True),
        template,
    )


def _validate_input_path(
    resolved_root: Path,
    relative_path: Path,
    *,
    expect_dir: bool = False,
    label: str = "site input",
) -> Path:
    if (
        relative_path.is_absolute()
        or not relative_path.parts
        or any(part in ("", ".", "..") for part in relative_path.parts)
    ):
        raise ValueError(f"Invalid {label} path: {relative_path}")
    current = resolved_root
    for component in relative_path.parts:
        current = current / component
        if current.is_symlink():
            raise ValueError(f"Missing or linked {label}: {current}")
    valid = current.is_dir() if expect_dir else current.is_file()
    if not valid:
        raise ValueError(f"Missing or linked {label}: {current}")
    return current


def _resolve_output_path(root: Path, output: Path) -> Path:
    resolved_root = root.resolve()
    # Resolve relative paths against the repository root (not caller cwd) and
    # inspect raw segments below root before normalization so `..` cannot cross
    # symlinked build children.
    raw_output = output if output.is_absolute() else resolved_root / output
    matched_prefix: Path | None = None
    for candidate in reversed(raw_output.parents):
        try:
            resolved_candidate = candidate.resolve()
        except (OSError, RuntimeError) as exc:
            raise ValueError("Site output paths cannot contain symbolic links") from exc
        if resolved_candidate == resolved_root:
            matched_prefix = candidate
            break
    if matched_prefix is None:
        raise ValueError("Site output must be a subdirectory of the repository build directory")
    relative = raw_output.relative_to(matched_prefix)
    if ".." in relative.parts:
        raise ValueError("Site output path cannot contain '..' segments")
    if len(relative.parts) < 2 or relative.parts[0] != "build":
        raise ValueError("Site output must be a subdirectory of the repository build directory")
    current = resolved_root
    for component in relative.parts:
        current = current / component
        if current.is_symlink():
            raise ValueError("Site output paths cannot contain symbolic links")
        if current.exists() and not current.is_dir():
            raise ValueError(f"Site output path must be a directory: {current}")
    return current


def build(root: Path, output: Path, release: object, source_sha: str = "local") -> None:
    # Validate everything before changing the output directory.
    values = release_values(release)
    resolved_root = root.resolve()
    _validate_input_path(resolved_root, Path("site"), expect_dir=True, label="site source directory")
    index_path = _validate_input_path(resolved_root, Path("site/index.html"), label="site template")
    rendered = render(index_path.read_text(encoding="utf-8"), values)
    copies = {
        "assets/styles.css": _validate_input_path(resolved_root, Path("site/assets/styles.css"), label="site asset"),
        "assets/app.js": _validate_input_path(resolved_root, Path("site/assets/app.js"), label="site asset"),
        "assets/icon.png": _validate_input_path(
            resolved_root,
            Path("packaging/linux/com.worxbend.zephyr.png"),
            label="site asset",
        ),
        **{
            f"assets/screenshot-{i}.png": _validate_input_path(
                resolved_root,
                Path(f"Screenshot-{i}.png"),
                label="site asset",
            )
            for i in range(1, 4)
        },
    }
    resolved_output = _resolve_output_path(resolved_root, output)
    resolved_output.parent.mkdir(parents=True, exist_ok=True)
    staging_dir = Path(
        tempfile.mkdtemp(
            prefix=f".{resolved_output.name}.staging-",
            dir=resolved_output.parent,
        )
    )
    backup_container: Path | None = None
    backup_target: Path | None = None
    try:
        os.chmod(staging_dir, stat.S_IMODE(resolved_output.parent.stat().st_mode))
        (staging_dir / "assets").mkdir()
        (staging_dir / "index.html").write_text(rendered, encoding="utf-8")
        for destination, path in copies.items():
            shutil.copyfile(path, staging_dir / destination)
        (staging_dir / ".nojekyll").touch()
        (staging_dir / "robots.txt").write_text(
            f"User-agent: *\nAllow: /\nSitemap: {SITE_URL}sitemap.xml\n",
            encoding="utf-8",
        )
        (staging_dir / "sitemap.xml").write_text(
            f'<?xml version="1.0" encoding="UTF-8"?>\n<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9"><url><loc>{SITE_URL}</loc></url></urlset>\n',
            encoding="utf-8",
        )
        release_tag = f"v{values['VERSION']}"
        metadata = {"source_sha": source_sha, "release_tag": release_tag, "release_url": values["RELEASE_URL"]}
        (staging_dir / "build-meta.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")

        if resolved_output.exists():
            backup_container = Path(
                tempfile.mkdtemp(
                    prefix=f".{resolved_output.name}.backup-",
                    dir=resolved_output.parent,
                )
            )
            backup_target = backup_container / resolved_output.name
            os.replace(resolved_output, backup_target)
        try:
            os.replace(staging_dir, resolved_output)
        except BaseException:
            if backup_target is not None and backup_target.exists() and not resolved_output.exists():
                os.replace(backup_target, resolved_output)
            raise
        if backup_container is not None and backup_container.exists():
            shutil.rmtree(backup_container)
    except BaseException:
        if staging_dir.exists():
            shutil.rmtree(staging_dir, ignore_errors=True)
        if backup_container is not None and backup_container.exists():
            if backup_target is None or not backup_target.exists():
                shutil.rmtree(backup_container, ignore_errors=True)
        raise
    print(f"Built {resolved_output}: published {release_tag}, source {source_sha}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--release-json", type=Path, default=ROOT / "site/release.json")
    parser.add_argument("--output", type=Path, default=ROOT / "build/site")
    parser.add_argument("--source-sha", default="local")
    args = parser.parse_args(argv)
    try:
        release = json.loads(args.release_json.read_text(encoding="utf-8"))
        build(ROOT, args.output, release, args.source_sha)
    except (OSError, ValueError) as failure:
        print(f"Site build failed: {failure}", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
