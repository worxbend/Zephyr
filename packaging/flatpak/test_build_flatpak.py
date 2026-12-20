#!/usr/bin/env python3
"""Offline argument/preflight tests; fake tools are not bundle build evidence.

Run: python3 -B -m unittest discover -s packaging/flatpak -p 'test_*.py' -v
All temporary files use TMPDIR; no Gradle, remotes or installations are touched.
"""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("build-flatpak.sh")
RUNTIME_REPO = "https://dl.flathub.org/repo/flathub.flatpakrepo"


class FlatpakBuildTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zephyr-flatpak-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "project with spaces"
        self.script = self.root / "packaging/flatpak/build-flatpak.sh"
        self.script.parent.mkdir(parents=True)
        shutil.copy2(SCRIPT, self.script)
        (self.root / "gradle.properties").write_text("zephyrVersion=1.1.0\n")
        self.tools = Path(self.temp.name) / "tools"
        self.tools.mkdir()
        self.log = Path(self.temp.name) / "calls"
        self.env = dict(os.environ, PATH=f"{self.tools}:{os.environ['PATH']}",
                        ZEPHYR_SKIP_GRADLE_BUILD="1", CALLS=str(self.log),
                        TEST_ARCH="x86_64", TEST_OS="Linux")
        self.env.pop("ZEPHYR_VERSION", None)
        self.tool("uname", 'if [[ $1 == -m ]]; then printf "%s\\n" "$TEST_ARCH"; else printf "%s\\n" "$TEST_OS"; fi\n')
        self.tool("flatpak-builder", 'printf "builder %s\\n" "$*" >> "$CALLS"\nexit "${BUILDER_EXIT:-0}"\n')
        self.tool("flatpak", '''printf 'flatpak %s\\n' "$*" >> "$CALLS"
if [[ $1 == build-bundle ]]; then
    [[ ${EMPTY_BUNDLE:-0} != 1 ]] || exit 0
    for arg in "$@"; do
        if [[ $arg == *.flatpak ]]; then printf 'TEST FIXTURE, NOT A REAL BUNDLE\\n' > "$arg"; fi
    done
fi
''')
        self.image = self.root / "desktopApp/build/compose/binaries/main/app/com.worxbend.zephyr"
        self.launcher = self.image / "bin/com.worxbend.zephyr"
        self.jvm = self.image / "lib/runtime/lib/server/libjvm.so"
        self.skiko_x64 = self.image / "lib/app/libskiko-linux-x64.so"
        self.binary(self.launcher, 62)
        self.binary(self.jvm, 62)
        self.binary(self.skiko_x64, 62)
        self.config = self.image / "lib/app/com.worxbend.zephyr.cfg"
        self.config.parent.mkdir(parents=True, exist_ok=True)
        self.config.write_text(
            "[JavaOptions]\n"
            "java-options=-Djpackage.app-version=1.1.0\n"
            "java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
        )
        self.runtime_release = self.image / "lib/runtime/release"
        self.runtime_release.parent.mkdir(parents=True, exist_ok=True)
        self.runtime_release.write_text(
            'JAVA_VERSION="21.0.11"\n'
            'MODULES="java.base java.datatransfer java.xml java.prefs java.desktop java.logging java.net.http jdk.crypto.ec"\n'
        )
        self.metainfo = self.root / "packaging/linux/com.worxbend.zephyr.metainfo.xml"
        self.metainfo.parent.mkdir(parents=True, exist_ok=True)
        self.metainfo.write_text(
            '<component><id>com.worxbend.zephyr</id>'
            '<releases><release version="1.1.0" date="2026-10-07"/></releases>'
            '</component>\n'
        )
        gradle = self.root / "gradlew"
        gradle.write_text('#!/usr/bin/env bash\nprintf "GRADLE SHOULD NOT RUN\\n" >> "$CALLS"\nexit 99\n')
        gradle.chmod(0o755)

    def tool(self, name, body):
        path = self.tools / name
        path.write_text("#!/usr/bin/env bash\nset -euo pipefail\n" + body)
        path.chmod(0o755)

    @staticmethod
    def binary(path, machine):
        path.parent.mkdir(parents=True, exist_ok=True)
        header = bytearray(64)
        header[:6] = b"\x7fELF\x02\x01"
        header[18:20] = machine.to_bytes(2, "little")
        path.write_bytes(header)
        path.chmod(0o755)

    def run_build(self):
        return subprocess.run(["bash", str(self.script)], env=self.env,
                              cwd=self.temp.name, text=True, capture_output=True, check=False)

    def reject(self, expected):
        result = self.run_build()
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(expected, result.stderr)
        self.assertFalse(self.log.exists(), "Preflight failures must not touch Flatpak or Gradle")

    def test_amd64_bundle_contract(self):
        result = self.run_build()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.log.read_text()
        self.assertIn("--arch=x86_64", calls)
        self.assertIn(f"--runtime-repo={RUNTIME_REPO}", calls)
        self.assertIn("--assumeyes", calls)
        self.assertIn("--state-dir=", calls)
        self.assertIn("com.worxbend.zephyr master", calls)
        self.assertNotIn("GRADLE", calls)
        self.assertTrue((self.root / "dist/Zephyr-1.1.0-linux-amd64.flatpak").is_file())

    def test_arm64_bundle_contract(self):
        self.skiko_x64.unlink()
        skiko_arm64 = self.image / "lib/app/libskiko-linux-arm64.so"
        self.binary(self.launcher, 183)
        self.binary(self.jvm, 183)
        self.binary(skiko_arm64, 183)
        for arch in ("aarch64", "arm64"):
            with self.subTest(arch=arch):
                self.env["TEST_ARCH"] = arch
                result = self.run_build()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("--arch=aarch64", self.log.read_text())
                self.assertTrue((self.root / "dist/Zephyr-1.1.0-linux-arm64.flatpak").is_file())

    def test_accepts_files_without_trailing_newlines(self):
        (self.root / "gradle.properties").write_text("zephyrVersion=1.1.0")
        self.config.write_text(
            "[JavaOptions]\n"
            "java-options=-Djpackage.app-version=1.1.0\n"
            "java-options=-Djdk.http.auth.tunneling.disabledSchemes="
        )
        self.runtime_release.write_text(
            'JAVA_VERSION="21.0.11"\n'
            'MODULES="java.base java.prefs java.desktop java.net.http jdk.crypto.ec"'
        )
        result = self.run_build()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_rejects_version_path_leading_zero_and_empty_version(self):
        for version in ("", "../1.1.0", "v1.1.0", "01.1.0", "1.01.0", "1.1.00", "1.1.0-rc1", "1.1.0\n1.2.0"):
            with self.subTest(version=version):
                self.env["ZEPHYR_VERSION"] = version
                self.reject("numeric major.minor.patch")

    def test_rejects_missing_or_duplicate_gradle_version(self):
        (self.root / "gradle.properties").unlink()
        self.reject("gradle.properties is missing")
        for content in ("# no version\n", "zephyrVersion=1.1.0\nzephyrVersion=1.2.0\n"):
            with self.subTest(content=content):
                (self.root / "gradle.properties").write_text(content)
                self.reject("exactly one zephyrVersion")

    def test_rejects_stale_or_duplicate_image_version(self):
        self.env["ZEPHYR_VERSION"] = "1.2.0"
        self.reject("does not match requested")
        self.env.pop("ZEPHYR_VERSION", None)
        self.config.write_text(
            "java-options=-Djpackage.app-version=1.1.0\n"
            "java-options=-Djpackage.app-version=1.1.0\n"
        )
        self.reject("does not match requested")

    def test_rejects_foreign_launcher_jvm_and_skiko(self):
        for name, target in (("launcher", self.launcher), ("jvm", self.jvm), ("skiko", self.skiko_x64)):
            with self.subTest(binary=name):
                self.binary(target, 183)
                self.reject("architecture does not match")
                self.binary(target, 62)

    def test_rejects_missing_or_non_elf_skiko(self):
        self.skiko_x64.unlink()
        self.reject("Compose image is incomplete")
        self.skiko_x64.write_text("not an elf\n")
        self.reject("Not a little-endian ELF64")

    def test_rejects_extra_foreign_skiko_library(self):
        foreign_skiko = self.image / "lib/app/libskiko-linux-arm64.so"
        self.binary(foreign_skiko, 183)
        self.reject("Expected exact native Skiko library")
        foreign_skiko.unlink()

    def test_rejects_missing_invalid_or_mismatched_appstream_metainfo(self):
        self.metainfo.unlink()
        self.reject("AppStream metadata is missing")

        self.metainfo.write_text("<not-closed")
        self.reject("AppStream metadata is invalid")

        self.metainfo.write_text(
            '<component><id>com.example.other</id>'
            '<releases><release version="1.1.0"/></releases></component>\n'
        )
        self.reject("AppStream metadata is invalid")

        self.metainfo.write_text('<component><id>com.worxbend.zephyr</id><releases/></component>\n')
        self.reject("AppStream metadata is invalid")

        self.metainfo.write_text(
            '<component><id>com.worxbend.zephyr</id>'
            '<releases><release version="1.0.9"/><release version="1.1.0"/></releases></component>\n'
        )
        self.reject("AppStream latest release version '1.0.9' does not match requested '1.1.0'")

    def test_rejects_missing_runtime_release_or_required_modules(self):
        self.runtime_release.unlink()
        self.reject("runtime release file is missing")

        all_modules = ("java.net.http", "java.prefs", "java.desktop", "jdk.crypto.ec")
        for missing in all_modules:
            with self.subTest(missing=missing):
                present = " ".join(m for m in ("java.base", *all_modules) if m != missing)
                self.runtime_release.write_text(f'JAVA_VERSION="21.0.11"\nMODULES="{present}"\n')
                self.reject(missing)

        self.runtime_release.write_text('JAVA_VERSION="21.0.11"\n')
        self.reject("Expected one MODULES entry")

        self.runtime_release.write_text(
            'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            'MODULES="java.base"\n'
        )
        self.reject("Expected one MODULES entry")

    def test_rejects_escaping_or_dangling_symlink_and_allows_internal_symlink(self):
        internal_link = self.image / "lib/app/internal-link"
        internal_link.symlink_to("com.worxbend.zephyr.cfg")
        result = self.run_build()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.log.unlink()

        outside = Path(self.temp.name) / "outside-secret"
        outside.write_text("secret")
        escape_link = self.image / "lib/app/escape-link"
        escape_link.symlink_to(outside)
        self.reject("symlink escapes image root")
        escape_link.unlink()

        dangling_link = self.image / "lib/app/dangling-link"
        dangling_link.symlink_to("../../../../../../nonexistent-outside-target")
        self.reject("symlink escapes image root")

    def test_rejects_missing_launcher(self):
        self.launcher.unlink()
        self.reject("missing or not executable")

    def test_rejects_non_elf_image(self):
        self.launcher.write_text("not an executable\n")
        self.reject("Not a little-endian ELF64")

    def test_rejects_missing_configuration(self):
        self.config.unlink()
        self.reject("configuration is missing")

    def test_rejects_missing_tunneling_disabled_schemes_option(self):
        self.config.write_text("[JavaOptions]\njava-options=-Djpackage.app-version=1.1.0\n")
        self.reject("disabledSchemes=")

    def test_rejects_unsupported_host(self):
        self.env["TEST_ARCH"] = "riscv64"
        self.reject("Unsupported Flatpak architecture")

    def test_rejects_non_linux(self):
        self.env["TEST_OS"] = "Darwin"
        self.reject("Native Linux builds are required")

    def test_rejects_invalid_skip_flag(self):
        self.env["ZEPHYR_SKIP_GRADLE_BUILD"] = "yes"
        self.reject("must be 0 or 1")

    def test_builder_failure_does_not_export_bundle(self):
        self.env["BUILDER_EXIT"] = "7"
        result = self.run_build()
        self.assertEqual(result.returncode, 7)
        self.assertNotIn("build-bundle", self.log.read_text())
        self.assertEqual(list((self.root / "dist").glob("*.flatpak")), [])

    def test_missing_bundle_is_failure(self):
        self.env["EMPTY_BUNDLE"] = "1"
        result = self.run_build()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("did not produce a nonempty bundle", result.stderr)
        self.assertEqual(list((self.root / "dist").glob("*.flatpak")), [])

    def test_manifest_does_not_request_flatpak_host_spawn(self):
        manifest = Path(__file__).with_name("com.worxbend.zephyr.yml").read_text()
        self.assertNotIn("org.freedesktop.Flatpak", manifest)
        self.assertIn("--filesystem=home", manifest)
        self.assertIn("--share=network", manifest)

    def test_manifest_exposes_x11_socket_without_fallback_x11_or_wayland(self):
        manifest = Path(__file__).with_name("com.worxbend.zephyr.yml").read_text()
        finish_args = []
        in_finish_args = False
        for line in manifest.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            if line.startswith("finish-args:"):
                in_finish_args = True
                continue
            if in_finish_args:
                if line.startswith(" ") and stripped.startswith("- "):
                    finish_args.append(stripped[2:].strip())
                else:
                    break
        self.assertIn("--socket=x11", finish_args)
        self.assertIn("--share=ipc", finish_args)
        self.assertIn("--device=dri", finish_args)
        self.assertIn("--talk-name=org.freedesktop.secrets", finish_args)
        self.assertNotIn("--socket=fallback-x11", finish_args)
        self.assertNotIn("--socket=wayland", finish_args)

    def test_manifest_bundles_secret_tool_from_freedesktop_sdk(self):
        manifest = Path(__file__).with_name("com.worxbend.zephyr.yml").read_text()
        self.assertIn('runtime: org.freedesktop.Platform', manifest)
        self.assertIn('runtime-version: "25.08"', manifest)
        self.assertIn('sdk: org.freedesktop.Sdk', manifest)
        build_commands = []
        in_build_commands = False
        for line in manifest.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            if stripped == "build-commands:":
                in_build_commands = True
                continue
            if in_build_commands:
                if line.startswith("      - "):
                    build_commands.append(stripped[2:].strip())
                else:
                    break
        self.assertIn("install -m 0755 flatpak-launcher /app/bin/zephyr", build_commands)
        self.assertIn("install -m 0755 /usr/bin/secret-tool /app/bin/secret-tool", build_commands)
        self.assertIn(
            "install -m 0644 com.worxbend.zephyr.png /app/share/icons/hicolor/512x512/apps/com.worxbend.zephyr.png",
            build_commands,
        )


if __name__ == "__main__":
    unittest.main()
