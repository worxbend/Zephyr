import contextlib
import copy
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from build_site import _validate_input_path, build, main, release_values, render

ROOT = Path(__file__).resolve().parents[1]


class SiteBuildTest(unittest.TestCase):
    def setUp(self):
        self.release = json.loads((ROOT / "site/release.json").read_text(encoding="utf-8"))

    def test_downloads_follow_published_release_not_gradle_source_version(self):
        values = release_values(self.release)
        self.assertEqual(values["VERSION"], self.release["tag_name"][1:])
        for arch in ("AMD64", "ARM64"):
            for fmt in ("APPIMAGE", "FLATPAK", "SNAP"):
                self.assertIn(f"/releases/download/{self.release['tag_name']}/", values[f"{fmt}_{arch}"])

    def test_drafts_and_prereleases_cannot_be_advertised(self):
        for key in ("draft", "prerelease"):
            for value in (True, None, "false"):
                with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                    release_values({**self.release, key: value})

    def test_version_and_release_url_must_match(self):
        for mutation in ({"tag_name": "v1.02.1"}, {"tag_name": "v1.2.1-rc1"}, {"html_url": "https://example.com/"}):
            with self.subTest(mutation=mutation), self.assertRaises(ValueError):
                release_values({**self.release, **mutation})

    def test_release_tag_rejects_unicode_digits(self):
        changed = copy.deepcopy(self.release)
        original_version = self.release["tag_name"][1:]
        tag = self.release["tag_name"] + "\u0661"
        changed["tag_name"] = tag
        changed["html_url"] = f"https://github.com/worxbend/Zephyr/releases/tag/{tag}"
        for asset in changed["assets"]:
            asset["name"] = asset["name"].replace(original_version, tag[1:])
            asset["browser_download_url"] = f"https://github.com/worxbend/Zephyr/releases/download/{tag}/{asset['name']}"
        with self.assertRaises(ValueError):
            release_values(changed)

    def test_all_six_architecture_format_assets_and_checksums_are_required(self):
        for asset in self.release["assets"]:
            changed = {**self.release, "assets": [a for a in self.release["assets"] if a != asset]}
            with self.subTest(asset=asset["name"]), self.assertRaises(ValueError):
                release_values(changed)

    def test_duplicate_and_empty_assets_are_rejected(self):
        duplicate = {**self.release, "assets": self.release["assets"] + [self.release["assets"][0]]}
        with self.assertRaises(ValueError):
            release_values(duplicate)
        for size in (0, -1, True, "123"):
            changed = copy.deepcopy(self.release)
            changed["assets"][0]["size"] = size
            with self.subTest(size=size), self.assertRaises(ValueError):
                release_values(changed)

    def test_foreign_or_wrong_version_asset_links_are_rejected(self):
        for url in ("javascript:alert(1)", "https://example.com/package", "https://github.com/worxbend/Zephyr/releases/download/v99.0.0/SHA256SUMS"):
            changed = copy.deepcopy(self.release)
            changed["assets"][0]["browser_download_url"] = url
            with self.subTest(url=url), self.assertRaises(ValueError):
                release_values(changed)

    def test_render_escapes_values_and_rejects_unknown_placeholders(self):
        self.assertEqual(render('{{VERSION}}', {"VERSION": '<"&'}), '&lt;&quot;&amp;')
        for template in ('{{MISSING}}', '{{version}}', '{{{{VERSION}}}}'):
            with self.subTest(template=template), self.assertRaises(ValueError):
                render(template, {"VERSION": "1.2.3"})

    def test_render_is_single_pass_so_placeholder_like_values_cannot_cascade(self):
        self.assertEqual(
            render("{{FIRST}}|{{SECOND}}", {"FIRST": "{{SECOND}}", "SECOND": "expanded"}),
            "{{SECOND}}|expanded",
        )
        self.assertEqual(
            render("{{VERSION}}", {"VERSION": '<"{{OTHER}}">'}),
            "&lt;&quot;{{OTHER}}&quot;&gt;",
        )

    def test_repository_site_template_and_assets_validate_and_render_without_writing_build(self):
        resolved_root = ROOT.resolve()
        site_dir = _validate_input_path(resolved_root, Path("site"), expect_dir=True, label="site source directory")
        self.assertEqual(site_dir, resolved_root / "site")
        index_path = _validate_input_path(resolved_root, Path("site/index.html"), label="site template")
        self.assertEqual(index_path, resolved_root / "site/index.html")

        required_assets = (
            Path("site/assets/styles.css"),
            Path("site/assets/app.js"),
            Path("packaging/linux/com.worxbend.zephyr.png"),
            Path("Screenshot-1.png"),
            Path("Screenshot-2.png"),
            Path("Screenshot-3.png"),
        )
        for rel_path in required_assets:
            with self.subTest(asset=str(rel_path)):
                validated = _validate_input_path(resolved_root, rel_path, label="site asset")
                self.assertEqual(validated, resolved_root / rel_path)

        values = release_values(self.release)
        rendered = render(index_path.read_text(encoding="utf-8"), values)
        self.assertNotIn("{{", rendered)
        self.assertNotIn("}}", rendered)
        self.assertIn(values["VERSION"], rendered)
        self.assertIn(values["RELEASE_URL"], rendered)
        self.assertIn(values["CHECKSUMS_URL"], rendered)
        for arch in ("AMD64", "ARM64"):
            for fmt in ("APPIMAGE", "FLATPAK", "SNAP"):
                self.assertIn(values[f"{fmt}_{arch}"], rendered)

    def make_source(self, root):
        (root / "site/assets").mkdir(parents=True)
        (root / "packaging/linux").mkdir(parents=True)
        (root / "site/index.html").write_text('<h1>{{VERSION}}</h1><a href="{{APPIMAGE_AMD64}}">Download</a>', encoding="utf-8")
        for name in ("styles.css", "app.js"):
            (root / "site/assets" / name).write_text("fixture", encoding="utf-8")
        (root / "packaging/linux/com.worxbend.zephyr.png").write_bytes(b"fixture-icon")
        for i in range(1, 4):
            (root / f"Screenshot-{i}.png").write_bytes(b"fixture-screen")
        (root / "site/package.json").write_text('{"private":true}', encoding="utf-8")

    def test_only_public_assets_and_rendered_metadata_enter_artifact(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            root = Path(tmp)
            self.make_source(root)
            output = root / "build/site"
            build(root, output, self.release, "verified-sha")
            expected = {"index.html", ".nojekyll", "robots.txt", "sitemap.xml", "build-meta.json", "assets/styles.css", "assets/app.js", "assets/icon.png", *(f"assets/screenshot-{i}.png" for i in range(1, 4))}
            actual = {str(p.relative_to(output)) for p in output.rglob("*") if p.is_file()}
            self.assertEqual(actual, expected)
            self.assertNotIn("{{", (output / "index.html").read_text(encoding="utf-8"))
            self.assertEqual(json.loads((output / "build-meta.json").read_text(encoding="utf-8"))["source_sha"], "verified-sha")
            self.assertIn("https://worxbend.github.io/Zephyr/", (output / "sitemap.xml").read_text(encoding="utf-8"))

    def test_invalid_input_does_not_erase_previous_artifact(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            root = Path(tmp)
            self.make_source(root)
            output = root / "build/site"
            output.mkdir(parents=True)
            (output / "index.html").write_text("previous", encoding="utf-8")
            with self.assertRaises(ValueError):
                build(root, output, {**self.release, "draft": True})
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")
            (root / "Screenshot-3.png").unlink()
            with self.assertRaises(ValueError):
                build(root, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

    def test_source_rejects_symlinked_site_directory_and_index_template(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            base = Path(tmp)
            root = base / "repo"
            self.make_source(root)
            output = root / "build/site"
            output.mkdir(parents=True)
            (output / "index.html").write_text("previous", encoding="utf-8")

            external_template = base / "external-index.html"
            external_template.write_text("<h1>{{VERSION}}</h1>", encoding="utf-8")
            (root / "site/index.html").unlink()
            (root / "site/index.html").symlink_to(external_template)
            with self.assertRaises(ValueError):
                build(root, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

            external_site = base / "external-site"
            (external_site / "assets").mkdir(parents=True)
            (external_site / "index.html").write_text("<h1>{{VERSION}}</h1>", encoding="utf-8")
            for name in ("styles.css", "app.js"):
                (external_site / "assets" / name).write_text("fixture", encoding="utf-8")
            (root / "site/index.html").unlink()
            for asset in (root / "site/assets").iterdir():
                asset.unlink()
            (root / "site/assets").rmdir()
            (root / "site/package.json").unlink()
            (root / "site").rmdir()
            (root / "site").symlink_to(external_site, target_is_directory=True)
            with self.assertRaises(ValueError):
                build(root, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

    def test_source_rejects_symlinked_intermediate_directories_and_leaf_assets(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            base = Path(tmp)
            external_assets = base / "external-assets"
            external_assets.mkdir()
            for name in ("styles.css", "app.js"):
                (external_assets / name).write_text("external", encoding="utf-8")

            external_linux = base / "external-linux"
            external_linux.mkdir()
            (external_linux / "com.worxbend.zephyr.png").write_bytes(b"external-icon")

            external_packaging = base / "external-packaging"
            (external_packaging / "linux").mkdir(parents=True)
            (external_packaging / "linux/com.worxbend.zephyr.png").write_bytes(b"external-icon")

            external_file = base / "external-file.bin"
            external_file.write_bytes(b"external-leaf")

            def prepare_repo(name: str):
                repo = base / name
                self.make_source(repo)
                output = repo / "build/site"
                output.mkdir(parents=True)
                (output / "index.html").write_text("previous", encoding="utf-8")
                return repo, output

            # Symlinked site/assets intermediate directory
            repo, output = prepare_repo("linked-site-assets")
            for asset in (repo / "site/assets").iterdir():
                asset.unlink()
            (repo / "site/assets").rmdir()
            (repo / "site/assets").symlink_to(external_assets, target_is_directory=True)
            with self.subTest(case="site/assets"), self.assertRaises(ValueError):
                build(repo, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

            # Symlinked packaging intermediate directory
            repo, output = prepare_repo("linked-packaging")
            (repo / "packaging/linux/com.worxbend.zephyr.png").unlink()
            (repo / "packaging/linux").rmdir()
            (repo / "packaging").rmdir()
            (repo / "packaging").symlink_to(external_packaging, target_is_directory=True)
            with self.subTest(case="packaging"), self.assertRaises(ValueError):
                build(repo, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

            # Symlinked packaging/linux intermediate directory
            repo, output = prepare_repo("linked-packaging-linux")
            (repo / "packaging/linux/com.worxbend.zephyr.png").unlink()
            (repo / "packaging/linux").rmdir()
            (repo / "packaging/linux").symlink_to(external_linux, target_is_directory=True)
            with self.subTest(case="packaging/linux"), self.assertRaises(ValueError):
                build(repo, output, self.release)
            self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

            # Leaf asset symlinks across site/assets, packaging/linux, and root screenshots
            for rel_asset in (
                "site/assets/styles.css",
                "packaging/linux/com.worxbend.zephyr.png",
                "Screenshot-1.png",
            ):
                repo, output = prepare_repo(f"linked-leaf-{rel_asset.replace('/', '_')}")
                target = repo / rel_asset
                target.unlink()
                target.symlink_to(external_file)
                with self.subTest(case=f"leaf:{rel_asset}"), self.assertRaises(ValueError):
                    build(repo, output, self.release)
                self.assertEqual((output / "index.html").read_text(encoding="utf-8"), "previous")

    def test_output_rejects_symlinked_build_root_and_nested_aliases(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            root = Path(tmp) / "repo"
            self.make_source(root)
            outside = Path(tmp) / "outside"
            previous = outside / "site/index.html"
            previous.parent.mkdir(parents=True)
            previous.write_text("external sentinel", encoding="utf-8")
            build_root = root / "build"
            build_root.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(ValueError):
                build(root, build_root / "site", self.release)
            self.assertEqual(previous.read_text(encoding="utf-8"), "external sentinel")

            build_root.unlink()
            build_root.mkdir()
            # An in-tree alias must not redirect deletion to a different build artifact.
            protected = build_root / "other-artifact"
            protected.mkdir()
            sentinel = protected / "sentinel"
            sentinel.write_text("owned by another task", encoding="utf-8")
            alias = build_root / "site"
            alias.symlink_to(protected, target_is_directory=True)
            with self.assertRaises(ValueError):
                build(root, alias, self.release)
            self.assertEqual(sentinel.read_text(encoding="utf-8"), "owned by another task")
            with self.assertRaises(ValueError):
                build(root, alias / "nested", self.release)
            self.assertFalse((protected / "nested").exists())

    def test_output_cannot_replace_repository_or_source_directory(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            root = Path(tmp)
            self.make_source(root)
            for output in (root, root / "site", root / "build"):
                with self.subTest(output=output), self.assertRaises(ValueError):
                    build(root, output, self.release)
            self.assertTrue((root / "site/index.html").is_file())

    def test_symlinked_workspace_ancestor_builds_while_rejecting_symlinked_build_children(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            real_parent = Path(tmp) / "real-parent"
            repo = real_parent / "repo"
            self.make_source(repo)
            linked_parent = Path(tmp) / "linked-parent"
            linked_parent.symlink_to(real_parent, target_is_directory=True)
            linked_root = linked_parent / "repo"
            output = linked_root / "build/site"

            build(linked_root, output, self.release, "ancestor-sha")

            self.assertTrue((output / "index.html").is_file())
            self.assertEqual(json.loads((output / "build-meta.json").read_text(encoding="utf-8"))["source_sha"], "ancestor-sha")

            alias = linked_root / "build/alias"
            alias.symlink_to(output, target_is_directory=True)
            with self.assertRaises(ValueError):
                build(linked_root, alias, self.release)

            cyclic = linked_root / "build/loop"
            cyclic.symlink_to(repo, target_is_directory=True)
            with self.assertRaises(ValueError):
                build(linked_root, cyclic / "build/site", self.release)

    def test_non_dict_release_payload_raises_value_error(self):
        for payload in ([], None, "v1.0.0", 42, True):
            with self.subTest(payload=payload), self.assertRaises(ValueError):
                release_values(payload)

    def test_cli_reports_clean_stderr_and_exits_non_zero_on_error(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as tmp:
            tmp_path = Path(tmp)
            isolated_output = tmp_path / "build/site-cli-test"
            missing = tmp_path / "missing-release.json"
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = main(["--release-json", str(missing), "--output", str(isolated_output)])
            self.assertEqual(code, 2)
            self.assertIn("Site build failed:", stderr.getvalue())
            self.assertNotIn("Traceback", stderr.getvalue())

            non_dict = tmp_path / "release.json"
            non_dict.write_text("[]", encoding="utf-8")
            command = [
                sys.executable,
                str(Path(__file__).with_name("build_site.py")),
                "--release-json",
                str(non_dict),
                "--output",
                str(isolated_output),
            ]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(result.returncode, 2)
            self.assertIn("Site build failed:", result.stderr)
            self.assertNotIn("Traceback", result.stderr)

            # Out-of-repository output, placed beside the checkout because Gradle puts TMPDIR inside build/.
            # Symlinked output is covered by test_output_rejects_symlinked_build_root_and_nested_aliases.
            outside_output = ROOT.parent / f"{ROOT.name}-outside-repository" / "site"
            stderr = io.StringIO()
            with contextlib.redirect_stderr(stderr):
                code = main(["--release-json", str(ROOT / "site/release.json"), "--output", str(outside_output)])
            self.assertEqual(code, 2)
            self.assertIn("Site build failed:", stderr.getvalue())
            self.assertIn("subdirectory of the repository build directory", stderr.getvalue())
            self.assertNotIn("Traceback", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
