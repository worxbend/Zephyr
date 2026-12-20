#!/usr/bin/env python3
"""Offline argument/preflight/staging tests; fake tools are not package build evidence.

Run: python3 -B -m unittest discover -s packaging/appimage -p 'test_*.py' -v
All temporary files use TMPDIR; no Gradle, network, or host installations are touched.
"""

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("build-appimage.sh")
APP_RUN = Path(__file__).with_name("AppRun")
LINUX_ASSETS = Path(__file__).resolve().parents[1] / "linux"
AMD64_TOOL_SHA256 = "ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0"
ARM64_TOOL_SHA256 = "f0837e7448a0c1e4e650a93bb3e85802546e60654ef287576f46c71c126a9158"


class AppImageBuildTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="zephyr-appimage-test-")
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "project with spaces"
        self.script = self.root / "packaging/appimage/build-appimage.sh"
        self.script.parent.mkdir(parents=True)
        shutil.copy2(SCRIPT, self.script)
        shutil.copy2(APP_RUN, self.root / "packaging/appimage/AppRun")
        shutil.copytree(LINUX_ASSETS, self.root / "packaging/linux")
        self.metainfo = self.root / "packaging/linux/com.worxbend.zephyr.metainfo.xml"
        self.metainfo.write_text(
            '<component><id>com.worxbend.zephyr</id>'
            '<releases><release version="1.1.0" date="2026-10-07"/></releases>'
            '</component>\n'
        )
        (self.root / "gradle.properties").write_text("zephyrVersion=1.1.0\n")

        self.tools = Path(self.temp.name) / "tools"
        self.tools.mkdir()
        self.log = Path(self.temp.name) / "calls"
        self.env = dict(
            os.environ,
            PATH=f"{self.tools}:{os.environ['PATH']}",
            ZEPHYR_SKIP_GRADLE_BUILD="1",
            CALLS=str(self.log),
            TEST_ARCH="x86_64",
            TEST_OS="Linux",
            FAKE_TOOL_SHA256=AMD64_TOOL_SHA256,
        )
        self.env.pop("ZEPHYR_VERSION", None)

        self.tool(
            "uname",
            'if [[ $1 == -m ]]; then printf "%s\\n" "$TEST_ARCH"; else printf "%s\\n" "$TEST_OS"; fi\n',
        )
        self.tool(
            "sha256sum",
            '''if [[ ${USE_REAL_SHA256SUM:-0} == 1 ]]; then
    exec /usr/bin/sha256sum "$@"
fi
printf '%s  -\\n' "$FAKE_TOOL_SHA256"
''',
        )
        self.tool(
            "curl",
            '''printf 'curl %s\\n' "$*" >> "$CALLS"
out=
while [[ $# -gt 0 ]]; do
    if [[ $1 == --output ]]; then
        out=$2
        shift 2
    else
        shift
    fi
done
cat > "$out" <<'FAKE_TOOL'
#!/usr/bin/env bash
set -euo pipefail
# Padding comment to keep the fake tool comfortably larger than the 64-byte runtime offset.
if [[ ${1:-} == --appimage-offset ]]; then
    printf '%s\n' "${FAKE_OFFSET:-64}"
    exit 0
fi
printf 'appimagetool ARCH=%s %s\n' "${ARCH:-}" "$*" >> "$CALLS"
out="${*: -1}"
if [[ ${TOOL_EXIT:-0} != 0 ]]; then
    printf 'partial data\n' > "$out"
    exit "$TOOL_EXIT"
fi
if [[ ${EMPTY_OUTPUT:-0} == 1 ]]; then
    : > "$out"
    exit 0
fi
printf 'TEST FIXTURE, NOT A REAL APPIMAGE\n' > "$out"
FAKE_TOOL
''',
        )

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

    def run_build(self, *args):
        return subprocess.run(
            ["bash", str(self.script), *args],
            env=self.env,
            cwd=self.temp.name,
            text=True,
            capture_output=True,
            check=False,
        )

    def reject(self, expected, *args):
        result = self.run_build(*args)
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertIn(expected, result.stderr)
        self.assertFalse(self.log.exists(), "Preflight failures must not touch curl, appimagetool, or Gradle")

    def test_amd64_appimage_contract_and_cached_tool_reuse(self):
        result = self.run_build()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = self.log.read_text()
        self.assertIn("curl ", calls)
        self.assertIn("appimagetool ARCH=x86_64", calls)
        self.assertNotIn("GRADLE", calls)
        # Staged inside work_dir, not directly into dist/
        appimagetool_line = [line for line in calls.splitlines() if line.startswith("appimagetool ")][0]
        self.assertIn("/build/appimage-work.", appimagetool_line)
        self.assertNotIn("/dist/Zephyr-", appimagetool_line)

        output = self.root / "dist/Zephyr-1.1.0-linux-amd64.AppImage"
        self.assertTrue(output.is_file())
        self.assertTrue(os.access(output, os.X_OK))
        self.assertEqual(result.stdout.strip(), str(output))
        # Cleanup verified: no work dir or temporary tool files left behind
        self.assertEqual(list((self.root / "build").glob("appimage-work.*")), [])
        self.assertEqual(list((self.root / "build/appimage-tools").glob(".appimagetool-*")), [])
        self.assertTrue((self.root / "build/appimage-tools/appimagetool-x86_64.AppImage").is_file())

        # Second run reuses verified cached tool without invoking curl again.
        self.log.unlink()
        second = self.run_build()
        self.assertEqual(second.returncode, 0, second.stderr)
        second_calls = self.log.read_text()
        self.assertNotIn("curl ", second_calls)
        self.assertIn("appimagetool ARCH=x86_64", second_calls)

    def test_arm64_appimage_contract(self):
        self.skiko_x64.unlink()
        skiko_arm64 = self.image / "lib/app/libskiko-linux-arm64.so"
        self.binary(self.launcher, 183)
        self.binary(self.jvm, 183)
        self.binary(skiko_arm64, 183)
        self.env["FAKE_TOOL_SHA256"] = ARM64_TOOL_SHA256
        for arch in ("aarch64", "arm64"):
            with self.subTest(arch=arch):
                self.env["TEST_ARCH"] = arch
                result = self.run_build()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("appimagetool ARCH=aarch64", self.log.read_text())
                self.assertTrue((self.root / "dist/Zephyr-1.1.0-linux-arm64.AppImage").is_file())

    def test_rejects_unexpected_cli_arguments(self):
        self.reject("No arguments expected", "--help")

    def test_rejects_non_linux(self):
        self.env["TEST_OS"] = "Darwin"
        self.reject("Native Linux builds are required")

    def test_rejects_unsupported_host(self):
        self.env["TEST_ARCH"] = "riscv64"
        self.reject("Unsupported AppImage architecture")

    def test_rejects_invalid_version_and_path_traversal(self):
        for version in ("", "../1.1.0", "v1.1.0", "01.1.0", "1.1.0-rc1", "1.1.0\n1.2.0"):
            with self.subTest(version=version):
                self.env["ZEPHYR_VERSION"] = version
                self.reject("numeric major.minor.patch")

    def test_rejects_missing_or_duplicate_gradle_version(self):
        for content in ("# no version\n", "zephyrVersion=1.1.0\nzephyrVersion=1.2.0\n"):
            with self.subTest(content=content):
                (self.root / "gradle.properties").write_text(content)
                self.reject("exactly one zephyrVersion")

    def test_rejects_invalid_skip_flag(self):
        self.env["ZEPHYR_SKIP_GRADLE_BUILD"] = "yes"
        self.reject("must be 0 or 1")

    def test_rejects_stale_or_duplicate_image_version(self):
        self.env["ZEPHYR_VERSION"] = "1.2.0"
        self.reject("does not match requested")
        self.env.pop("ZEPHYR_VERSION", None)
        self.config.write_text(
            "java-options=-Djpackage.app-version=1.1.0\n"
            "java-options=-Djpackage.app-version=1.1.0\n"
        )
        self.reject("does not match requested")

    def test_rejects_missing_launcher(self):
        self.launcher.unlink()
        self.reject("missing or not executable")

    def test_rejects_non_elf_image(self):
        self.launcher.write_text("not an executable\n")
        self.reject("Not a little-endian ELF64")

    def test_rejects_foreign_launcher_jvm_and_skiko(self):
        for name, target in (("launcher", self.launcher), ("jvm", self.jvm), ("skiko", self.skiko_x64)):
            with self.subTest(binary=name):
                self.binary(target, 183)
                self.reject("architecture does not match")
                self.binary(target, 62)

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

    def test_rejects_missing_configuration(self):
        self.config.unlink()
        self.reject("configuration is missing")

    def test_rejects_missing_tunneling_disabled_schemes_option(self):
        self.config.write_text("[JavaOptions]\njava-options=-Djpackage.app-version=1.1.0\n")
        self.reject("disabledSchemes=")

    def test_rejects_missing_runtime_release_or_http_module(self):
        self.runtime_release.unlink()
        self.reject("runtime release file is missing")

        self.runtime_release.write_text(
            'JAVA_VERSION="21.0.11"\n'
            'MODULES="java.base java.desktop java.prefs jdk.crypto.ec"\n'
        )
        self.reject("java.net.http")

        self.runtime_release.write_text(
            'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            'MODULES="java.base"\n'
        )
        self.reject("Expected one MODULES entry")

    def test_rejects_escaping_symlink_and_allows_internal_symlink(self):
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

    def test_rejects_bad_tool_checksum_without_installing_tool(self):
        self.env["USE_REAL_SHA256SUM"] = "1"
        result = self.run_build()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("failed SHA-256 verification", result.stderr)
        tool = self.root / "build/appimage-tools/appimagetool-x86_64.AppImage"
        self.assertFalse(tool.exists(), "Unverified download must never be renamed to tool path")
        self.assertEqual(list((self.root / "build/appimage-tools").glob(".appimagetool-*")), [])
        self.assertFalse((self.root / "dist").exists())

    def test_tool_failure_does_not_export_appimage(self):
        self.env["TOOL_EXIT"] = "7"
        result = self.run_build()
        self.assertEqual(result.returncode, 7)
        self.assertFalse((self.root / "dist").exists())
        self.assertEqual(list((self.root / "build").glob("appimage-work.*")), [])

    def test_empty_staged_appimage_is_failure(self):
        self.env["EMPTY_OUTPUT"] = "1"
        result = self.run_build()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("did not produce a nonempty AppImage", result.stderr)
        self.assertFalse((self.root / "dist").exists())

    def test_apprun_resolves_direct_and_symlinked_invocations(self):
        app_dir = self.root / "Zephyr.AppDir"
        launcher = app_dir / "usr/lib/zephyr/bin/com.worxbend.zephyr"
        launcher.parent.mkdir(parents=True, exist_ok=True)
        launcher.write_text('#!/bin/sh\nprintf "%s\\n" "$0"\nfor arg in "$@"; do printf "ARG:%s\\n" "$arg"; done\n')
        launcher.chmod(0o755)

        app_run = app_dir / "AppRun"
        shutil.copy2(APP_RUN, app_run)
        app_run.chmod(0o755)

        usr_bin = app_dir / "usr/bin"
        usr_bin.mkdir(parents=True, exist_ok=True)
        usr_bin_zephyr = usr_bin / "zephyr"
        usr_bin_zephyr.symlink_to("../../AppRun")

        external_link = Path(self.temp.name) / "zephyr-external-link"
        external_link.symlink_to(usr_bin_zephyr)

        expected_launcher = str(launcher.resolve())
        base_env = {k: v for k, v in os.environ.items() if k != "APPDIR"}

        cases = (
            ("direct_apprun", [str(app_run), "--flag", "value with spaces"], self.temp.name, base_env),
            ("symlink_usr_bin_abs", [str(usr_bin_zephyr), "--flag", "value with spaces"], self.temp.name, base_env),
            ("symlink_usr_bin_rel", ["./usr/bin/zephyr", "--flag", "value with spaces"], str(app_dir), base_env),
            ("chained_external_symlink", [str(external_link), "--flag", "value with spaces"], self.temp.name, base_env),
            (
                "path_lookup_symlink",
                ["zephyr", "--flag", "value with spaces"],
                self.temp.name,
                dict(base_env, PATH=f"{usr_bin}:{base_env['PATH']}"),
            ),
        )
        for label, cmd, cwd, env in cases:
            with self.subTest(case=label):
                result = subprocess.run(cmd, cwd=cwd, env=env, text=True, capture_output=True, check=False)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(
                    result.stdout.splitlines(),
                    [expected_launcher, "ARG:--flag", "ARG:value with spaces"],
                )


if __name__ == "__main__":
    unittest.main()
