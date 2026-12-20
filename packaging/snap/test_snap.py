"""Offline regression tests; run with /usr/bin/python3 -m unittest discover -s packaging/snap."""
import importlib.util
from pathlib import Path
import tempfile
import unittest


class SnapInputsTest(unittest.TestCase):
    def test_version_comes_from_gradle_properties(self):
        helper = Path(__file__).with_name("snap_support.py")
        self.assertTrue(helper.is_file(), "Snap input validation is not implemented")
        spec = importlib.util.spec_from_file_location("snap_support", helper)
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "gradle.properties").write_text("# Release\nzephyrVersion=1.1.0\n")
            self.assertEqual(module.release_version(root), "1.1.0")

    def test_preparation_rejects_missing_prebuilt_image(self):
        import snap_support
        self.assertTrue(hasattr(snap_support, "prepare"), "prebuilt-image preparation missing")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "gradle.properties").write_text("zephyrVersion=1.1.0\n")
            with self.assertRaisesRegex(ValueError, "createDistributable"):
                snap_support.prepare(root, root / "stage", "amd64")

    def test_build_entrypoint_documents_prerequisites(self):
        import subprocess
        script = Path(__file__).with_name("build-snap.sh")
        result = subprocess.run(["bash", str(script), "--help"], capture_output=True, text=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("Corretto 21", result.stdout)
        self.assertIn("Docker", result.stdout)

    def test_metadata_rejects_wrong_identity(self):
        import snap_support
        self.assertTrue(hasattr(snap_support, "check_metadata"), "artifact metadata validation missing")
        with self.assertRaisesRegex(ValueError, "name"):
            snap_support.check_metadata({"name": "other"}, "1.1.0", "amd64")

    def test_registered_snap_name_and_desktop_command(self):
        import yaml
        recipe = yaml.safe_load((Path(__file__).resolve().parents[2] / "snap/snapcraft.yaml").read_text())
        self.assertEqual(recipe["name"], "zephyr")
        self.assertIn("zephyr", recipe["apps"])
        self.assertIn("Exec=zephyr/", recipe["parts"]["desktop-integration"]["override-build"])

    def test_dump_keeps_jpackage_directory_layout(self):
        import yaml
        recipe = yaml.safe_load((Path(__file__).resolve().parents[2] / "snap/snapcraft.yaml").read_text())
        self.assertEqual(recipe["parts"]["zephyr"]["organize"], {
            "bin": "usr/lib/zephyr/bin", "lib": "usr/lib/zephyr/lib"
        })

    def test_mesa_llvm_indirect_dependencies_are_patched(self):
        import yaml
        recipe = yaml.safe_load((Path(__file__).resolve().parents[2] / "snap/snapcraft.yaml").read_text())
        self.assertIn("libedit2", recipe["parts"]["runtime-dependencies"]["stage-packages"])

    def test_fontconfig_includes_bundled_fonts(self):
        import yaml
        recipe = yaml.safe_load((Path(__file__).resolve().parents[2] / "snap/snapcraft.yaml").read_text())
        self.assertIn('prefix="relative">../../usr/share/fonts',
                      recipe["parts"]["runtime-dependencies"].get("override-build", ""))

    def test_versions_reject_duplicate_or_unsafe_values(self):
        import snap_support
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for text in (
                "",
                "zephyrVersion=../escape\n",
                "zephyrVersion=01.1.0\n",
                "zephyrVersion=1.01.0\n",
                "zephyrVersion=1.1.00\n",
                "zephyrVersion=1.1.0\nzephyrVersion=1.2.0\n",
            ):
                with self.subTest(text=text):
                    (root / "gradle.properties").write_text(text)
                    with self.assertRaises(ValueError):
                        snap_support.release_version(root)

    def test_elf_machine_validation_for_both_native_architectures(self):
        import snap_support
        import struct
        with tempfile.TemporaryDirectory() as directory:
            binary = Path(directory) / "test-elf-header"
            for arch, machine in (("amd64", 62), ("arm64", 183)):
                with self.subTest(arch=arch):
                    header = bytearray(20)
                    header[:6] = b"\x7fELF\x02\x01"
                    struct.pack_into("<H", header, 18, machine)
                    binary.write_bytes(header)
                    snap_support.check_elf(binary, arch)
                    other = "arm64" if arch == "amd64" else "amd64"
                    with self.assertRaisesRegex(ValueError, "architecture mismatch"):
                        snap_support.check_elf(binary, other)
            binary.write_text("not an ELF")
            with self.assertRaisesRegex(ValueError, "ELF"):
                snap_support.check_elf(binary, "amd64")

    def test_metadata_validates_all_release_contract_fields(self):
        import snap_support
        for arch in ("amd64", "arm64"):
            metadata = {"name": "zephyr", "version": "1.1.0", "base": "core24",
                        "grade": "stable", "confinement": "classic", "architectures": [arch],
                        "apps": {"zephyr": {"command": "usr/lib/zephyr/bin/com.worxbend.zephyr",
                                             "common-id": "com.worxbend.zephyr"}}}
            snap_support.check_metadata(metadata, "1.1.0", arch)
            for key in metadata:
                with self.subTest(arch=arch, key=key):
                    bad = dict(metadata)
                    bad.pop(key)
                    with self.assertRaises(ValueError):
                        snap_support.check_metadata(bad, "1.1.0", arch)

    @staticmethod
    def _write_elf(path: Path, machine: int, executable: bool = False) -> None:
        import struct
        path.parent.mkdir(parents=True, exist_ok=True)
        header = bytearray(64)
        header[:6] = b"\x7fELF\x02\x01"
        struct.pack_into("<H", header, 18, machine)
        path.write_bytes(header)
        if executable:
            path.chmod(0o755)

    def _populate_unpacked_snap(self, root: Path, version: str = "1.2.4", arch: str = "amd64") -> None:
        import yaml
        machine = 62 if arch == "amd64" else 183
        skiko_arch = "x64" if arch == "amd64" else "arm64"
        (root / "meta").mkdir(parents=True, exist_ok=True)
        metadata = {
            "name": "zephyr",
            "version": version,
            "base": "core24",
            "grade": "stable",
            "confinement": "classic",
            "architectures": [arch],
            "apps": {
                "zephyr": {
                    "command": f"usr/lib/zephyr/bin/{ 'com.worxbend.zephyr' }",
                    "common-id": "com.worxbend.zephyr",
                }
            },
        }
        (root / "meta/snap.yaml").write_text(yaml.safe_dump(metadata))
        image = root / "usr/lib/zephyr"
        self._write_elf(image / "bin/com.worxbend.zephyr", machine, executable=True)
        self._write_elf(image / "lib/runtime/lib/server/libjvm.so", machine)
        self._write_elf(image / "lib/runtime/lib/libawt_xawt.so", machine)
        (image / "lib/runtime/release").write_text(
            'JAVA_VERSION="21.0.11"\n'
            'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
        )
        (image / "lib/app").mkdir(parents=True, exist_ok=True)
        (image / "lib/app/desktopApp-1.jar").write_bytes(b"jar")
        self._write_elf(image / f"lib/app/libskiko-linux-{skiko_arch}.so", machine)
        (image / "lib/app/com.worxbend.zephyr.cfg").write_text(
            f"[JavaOptions]\n"
            f"java-options=-Djpackage.app-version={version}\n"
            f"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
        )
        for relative, content in (
            ("meta/gui/zephyr.desktop", "[Desktop Entry]\nName=Zephyr\n"),
            ("usr/share/applications/com.worxbend.zephyr.desktop", "[Desktop Entry]\nName=Zephyr\n"),
            ("usr/share/icons/hicolor/scalable/apps/com.worxbend.zephyr.svg", "<svg/>"),
            (
                "usr/share/metainfo/com.worxbend.zephyr.metainfo.xml",
                f'<component><id>com.worxbend.zephyr</id><releases><release version="{version}"/></releases></component>',
            ),
            ("meta/gui/icon.png", "png"),
            ("snap/snapcraft.yaml", "name: zephyr\n"),
            ("etc/fonts/fonts.conf", '<fontconfig><dir prefix="relative">../../usr/share/fonts</dir></fontconfig>'),
            ("usr/share/fonts/DejaVuSans.ttf", "ttf"),
        ):
            target = root / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content)
        manifest = {"parts": {"runtime-dependencies": {"stage-packages": ["libx11-6=2:1.8.7-1build1"]}}}
        (root / "snap/manifest.yaml").write_text(yaml.safe_dump(manifest))
        for library in ("libasound.so.2", "libfontconfig.so.1", "libfreetype.so.6", "libGL.so.1", "libX11.so.6"):
            lib_path = root / "usr/lib/x86_64-linux-gnu" / library
            lib_path.parent.mkdir(parents=True, exist_ok=True)
            lib_path.write_bytes(b"so")

    def _populate_prebuilt_project(self, root: Path, version: str = "1.2.4", arch: str = "amd64") -> Path:
        import snap_support
        machine = 62 if arch == "amd64" else 183
        skiko_arch = "x64" if arch == "amd64" else "arm64"
        root.mkdir(parents=True, exist_ok=True)
        (root / "gradle.properties").write_text(f"zephyrVersion={version}\n")
        (root / "snap").mkdir(parents=True, exist_ok=True)
        (root / "snap/snapcraft.yaml").write_text("name: zephyr\n")
        (root / "packaging/linux").mkdir(parents=True, exist_ok=True)
        (root / "packaging/linux/com.worxbend.zephyr.desktop").write_text("[Desktop Entry]\nName=Zephyr\n")
        (root / "packaging/linux/com.worxbend.zephyr.metainfo.xml").write_text(
            f'<component><id>com.worxbend.zephyr</id><releases><release version="{version}"/></releases></component>'
        )
        image = root / snap_support.APP_PATH
        self._write_elf(image / "bin/com.worxbend.zephyr", machine, executable=True)
        self._write_elf(image / "lib/runtime/lib/server/libjvm.so", machine)
        (image / "lib/runtime/release").write_text(
            'JAVA_VERSION="21.0.11"\n'
            'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
        )
        self._write_elf(image / f"lib/app/libskiko-linux-{skiko_arch}.so", machine)
        (image / "lib/app/com.worxbend.zephyr.cfg").write_text(
            f"[JavaOptions]\n"
            f"java-options=-Djpackage.app-version={version}\n"
            f"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
        )
        (image / "lib/app/.jpackage.xml").write_text(
            f'<jpackage-state platform="linux"><app-version>{version}</app-version></jpackage-state>'
        )
        return image

    def test_prepare_enforces_launcher_exec_exact_skiko_and_app_cfg(self):
        import snap_support

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "repo"
            image = self._populate_prebuilt_project(root, "1.2.4", "amd64")
            self.assertEqual(snap_support.prepare(root, Path(directory) / "stage-ok", "amd64"), "1.2.4")

            # Non-executable launcher must fail.
            launcher = image / "bin/com.worxbend.zephyr"
            launcher.chmod(0o644)
            with self.assertRaisesRegex(ValueError, "not executable"):
                snap_support.prepare(root, Path(directory) / "stage-noexec", "amd64")
            launcher.chmod(0o755)

            # Wrong Skiko filename even with matching ELF arch must fail.
            skiko_x64 = image / "lib/app/libskiko-linux-x64.so"
            skiko_arm64 = image / "lib/app/libskiko-linux-arm64.so"
            skiko_x64.rename(skiko_arm64)
            with self.assertRaisesRegex(ValueError, "libskiko-linux-x64.so"):
                snap_support.prepare(root, Path(directory) / "stage-skiko-name", "amd64")
            skiko_arm64.rename(skiko_x64)

            # Wrong Skiko ELF arch must fail.
            self._write_elf(skiko_x64, 183)
            with self.assertRaisesRegex(ValueError, "architecture mismatch"):
                snap_support.prepare(root, Path(directory) / "stage-skiko-elf", "amd64")
            self._write_elf(skiko_x64, 62)

            # Missing disabledSchemes= JVM option must fail.
            cfg = image / "lib/app/com.worxbend.zephyr.cfg"
            cfg.write_text("[JavaOptions]\njava-options=-Djpackage.app-version=1.2.4\n")
            with self.assertRaisesRegex(ValueError, "disabledSchemes="):
                snap_support.prepare(root, Path(directory) / "stage-cfg-opt", "amd64")

            # Wrong version in cfg must fail.
            cfg.write_text(
                "[JavaOptions]\n"
                "java-options=-Djpackage.app-version=1.2.5\n"
                "java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            )
            with self.assertRaisesRegex(ValueError, "version mismatch"):
                snap_support.prepare(root, Path(directory) / "stage-cfg-ver", "amd64")

    def test_prepare_rejects_missing_or_mismatched_appstream_before_staging(self):
        import snap_support

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "repo"
            self._populate_prebuilt_project(root, "1.2.4", "amd64")
            metainfo = root / "packaging/linux/com.worxbend.zephyr.metainfo.xml"

            stage_missing = Path(directory) / "stage-missing-appstream"
            metainfo.unlink()
            with self.assertRaisesRegex(ValueError, "Snap content missing"):
                snap_support.prepare(root, stage_missing, "amd64")
            self.assertFalse(stage_missing.exists(), "Failed prepare must not stage files")

            stage_bad_ver = Path(directory) / "stage-bad-appstream-ver"
            metainfo.write_text(
                '<component><id>com.worxbend.zephyr</id><releases><release version="1.2.3"/></releases></component>'
            )
            with self.assertRaisesRegex(ValueError, "AppStream release version mismatch"):
                snap_support.prepare(root, stage_bad_ver, "amd64")
            self.assertFalse(stage_bad_ver.exists(), "Failed prepare must not stage files")

            stage_bad_id = Path(directory) / "stage-bad-appstream-id"
            metainfo.write_text(
                '<component><id>com.example.other</id><releases><release version="1.2.4"/></releases></component>'
            )
            with self.assertRaisesRegex(ValueError, "AppStream application ID mismatch"):
                snap_support.prepare(root, stage_bad_id, "amd64")
            self.assertFalse(stage_bad_id.exists(), "Failed prepare must not stage files")

    def test_validate_rejects_missing_http_module_missing_desktop_and_wrong_skiko_arch(self):
        import os
        from unittest.mock import patch
        import snap_support

        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            artifact = tmp / "Zephyr-1.2.4-linux-amd64.snap"
            artifact.write_bytes(b"fixture")

            def run_with_mutation(mutate):
                def fake_unsquashfs(cmd, check=True):
                    self.assertEqual(cmd[0], "unsquashfs")
                    unpacked = Path(cmd[cmd.index("-d") + 1])
                    self._populate_unpacked_snap(unpacked, "1.2.4", "amd64")
                    if mutate is not None:
                        mutate(unpacked)
                with patch.dict(os.environ, {"TMPDIR": str(tmp)}), \
                        patch.object(snap_support.subprocess, "run", side_effect=fake_unsquashfs):
                    snap_support.validate(artifact, "1.2.4", "amd64")

            run_with_mutation(None)

            def drop_http(unpacked: Path) -> None:
                (unpacked / "usr/lib/zephyr/lib/runtime/release").write_text(
                    'JAVA_VERSION="21.0.11"\n'
                    'MODULES="java.base java.desktop java.prefs jdk.crypto.ec"\n'
                )
            with self.assertRaisesRegex(ValueError, "java.net.http"):
                run_with_mutation(drop_http)

            def drop_desktop(unpacked: Path) -> None:
                (unpacked / "usr/share/applications/com.worxbend.zephyr.desktop").unlink()
            with self.assertRaisesRegex(ValueError, "com.worxbend.zephyr.desktop"):
                run_with_mutation(drop_desktop)

            def drop_meta_gui_desktop(unpacked: Path) -> None:
                (unpacked / "meta/gui/zephyr.desktop").unlink()
            with self.assertRaisesRegex(ValueError, "meta/gui/zephyr.desktop"):
                run_with_mutation(drop_meta_gui_desktop)

            def corrupt_meta_gui_desktop(unpacked: Path) -> None:
                (unpacked / "meta/gui/zephyr.desktop").write_text("not a desktop entry\n")
            with self.assertRaisesRegex(ValueError, "desktop entry is invalid"):
                run_with_mutation(corrupt_meta_gui_desktop)

            def wrong_skiko(unpacked: Path) -> None:
                self._write_elf(unpacked / "usr/lib/zephyr/lib/app/libskiko-linux-x64.so", 183)
            with self.assertRaisesRegex(ValueError, "architecture mismatch"):
                run_with_mutation(wrong_skiko)

            def wrong_skiko_name(unpacked: Path) -> None:
                (unpacked / "usr/lib/zephyr/lib/app/libskiko-linux-x64.so").rename(
                    unpacked / "usr/lib/zephyr/lib/app/libskiko-linux-arm64.so"
                )
            with self.assertRaisesRegex(ValueError, "libskiko-linux-x64.so"):
                run_with_mutation(wrong_skiko_name)

            def drop_cfg_tunneling(unpacked: Path) -> None:
                (unpacked / "usr/lib/zephyr/lib/app/com.worxbend.zephyr.cfg").write_text(
                    "[JavaOptions]\njava-options=-Djpackage.app-version=1.2.4\n"
                )
            with self.assertRaisesRegex(ValueError, "disabledSchemes="):
                run_with_mutation(drop_cfg_tunneling)

            def wrong_cfg_version(unpacked: Path) -> None:
                (unpacked / "usr/lib/zephyr/lib/app/com.worxbend.zephyr.cfg").write_text(
                    "[JavaOptions]\n"
                    "java-options=-Djpackage.app-version=1.2.3\n"
                    "java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
                )
            with self.assertRaisesRegex(ValueError, "version mismatch"):
                run_with_mutation(wrong_cfg_version)

            def wrong_appstream_id(unpacked: Path) -> None:
                (unpacked / "usr/share/metainfo/com.worxbend.zephyr.metainfo.xml").write_text(
                    '<component><id>com.example.other</id><releases><release version="1.2.4"/></releases></component>'
                )
            with self.assertRaisesRegex(ValueError, "AppStream application ID mismatch"):
                run_with_mutation(wrong_appstream_id)

            def wrong_appstream_version(unpacked: Path) -> None:
                (unpacked / "usr/share/metainfo/com.worxbend.zephyr.metainfo.xml").write_text(
                    '<component><id>com.worxbend.zephyr</id><releases><release version="1.2.3"/></releases></component>'
                )
            with self.assertRaisesRegex(ValueError, "AppStream release version mismatch"):
                run_with_mutation(wrong_appstream_version)

            outside_lib = tmp / "host-libX11.so.6"
            outside_lib.write_bytes(b"host so")

            def escaping_bundled_library_symlink(unpacked: Path) -> None:
                lib = unpacked / "usr/lib/x86_64-linux-gnu/libX11.so.6"
                lib.unlink()
                lib.symlink_to(outside_lib)
            with self.assertRaisesRegex(ValueError, "Required bundled dependency is missing: libX11.so.6"):
                run_with_mutation(escaping_bundled_library_symlink)

            def symlink_loop_bundled_library(unpacked: Path) -> None:
                lib = unpacked / "usr/lib/x86_64-linux-gnu/libX11.so.6"
                lib.unlink()
                lib.symlink_to("libX11.so.6")
            with self.assertRaisesRegex(ValueError, "Required bundled dependency is missing: libX11.so.6"):
                run_with_mutation(symlink_loop_bundled_library)

            def internal_symlink_bundled_library(unpacked: Path) -> None:
                lib = unpacked / "usr/lib/x86_64-linux-gnu/libX11.so.6"
                target = unpacked / "usr/lib/x86_64-linux-gnu/libX11.so.6.4.0"
                lib.rename(target)
                lib.symlink_to("libX11.so.6.4.0")
            run_with_mutation(internal_symlink_bundled_library)

    def test_prepare_rejects_escaping_symlinks_loops_and_jpackage_mismatches(self):
        import snap_support

        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            outside = tmp / "outside-secret"
            outside.write_text("secret")
            root = tmp / "repo"
            image = self._populate_prebuilt_project(root, "1.2.4", "amd64")

            # Escaping symlink in application image must fail before staging.
            app_escape = image / "lib/app/escape-link"
            app_escape.symlink_to(outside)
            stage = tmp / "stage-app-escape"
            with self.assertRaisesRegex(ValueError, "symlink escapes root"):
                snap_support.prepare(root, stage, "amd64")
            self.assertFalse(stage.exists())
            app_escape.unlink()

            # Symlink loop in application image must raise ValueError (not RuntimeError).
            app_loop = image / "lib/app/loop-link"
            app_loop.symlink_to("loop-link")
            stage = tmp / "stage-app-loop"
            with self.assertRaisesRegex(ValueError, "symlink cannot be resolved"):
                snap_support.prepare(root, stage, "amd64")
            self.assertFalse(stage.exists())
            app_loop.unlink()

            # Escaping symlink in packaging/linux must fail before staging.
            pkg_escape = root / "packaging/linux/escape-asset"
            pkg_escape.symlink_to(outside)
            stage = tmp / "stage-pkg-escape"
            with self.assertRaisesRegex(ValueError, "symlink escapes root"):
                snap_support.prepare(root, stage, "amd64")
            self.assertFalse(stage.exists())
            pkg_escape.unlink()

            # Symlink loop in packaging/linux must raise ValueError before staging.
            pkg_loop = root / "packaging/linux/loop-asset"
            pkg_loop.symlink_to("loop-asset")
            stage = tmp / "stage-pkg-loop"
            with self.assertRaisesRegex(ValueError, "symlink cannot be resolved"):
                snap_support.prepare(root, stage, "amd64")
            self.assertFalse(stage.exists())
            pkg_loop.unlink()

            # .jpackage.xml platform and version mismatches and missing file must fail.
            jpackage_xml = image / "lib/app/.jpackage.xml"
            jpackage_xml.write_text(
                '<jpackage-state platform="mac"><app-version>1.2.4</app-version></jpackage-state>'
            )
            with self.assertRaisesRegex(ValueError, "version/platform does not match"):
                snap_support.prepare(root, tmp / "stage-bad-platform", "amd64")

            jpackage_xml.write_text(
                '<jpackage-state platform="linux"><app-version>1.2.3</app-version></jpackage-state>'
            )
            with self.assertRaisesRegex(ValueError, "version/platform does not match"):
                snap_support.prepare(root, tmp / "stage-bad-version", "amd64")

            jpackage_xml.unlink()
            with self.assertRaisesRegex(ValueError, "Prebuilt application state is missing"):
                snap_support.prepare(root, tmp / "stage-missing-jpackage", "amd64")

    def test_validate_ignores_empty_tmpdir_and_never_unpacks_into_cwd(self):
        import os
        from unittest.mock import patch
        import snap_support

        with tempfile.TemporaryDirectory() as directory:
            tmp = Path(directory)
            artifact = tmp / "Zephyr-1.2.4-linux-amd64.snap"
            artifact.write_bytes(b"fixture")
            xdg_cache = tmp / "xdg-cache"
            fake_home = tmp / "fake-home"
            fake_home.mkdir()

            observed_dirs = []

            def fake_unsquashfs(cmd, check=True):
                unpacked = Path(cmd[cmd.index("-d") + 1])
                observed_dirs.append(unpacked)
                self._populate_unpacked_snap(unpacked, "1.2.4", "amd64")

            # Empty TMPDIR="" falls back to XDG_CACHE_HOME/zephyr rather than CWD.
            with patch.dict(os.environ, {"TMPDIR": "", "XDG_CACHE_HOME": str(xdg_cache)}), \
                    patch.object(snap_support.subprocess, "run", side_effect=fake_unsquashfs):
                snap_support.validate(artifact, "1.2.4", "amd64")
            self.assertEqual(len(observed_dirs), 1)
            self.assertTrue(observed_dirs[0].resolve().is_relative_to((xdg_cache / "zephyr").resolve()))
            self.assertFalse(observed_dirs[0].resolve().is_relative_to(Path.cwd().resolve()))

            # Empty TMPDIR="" and empty XDG_CACHE_HOME="" falls back to HOME/.cache/zephyr.
            observed_dirs.clear()
            with patch.dict(os.environ, {"TMPDIR": "", "XDG_CACHE_HOME": ""}), \
                    patch.object(Path, "home", return_value=fake_home), \
                    patch.object(snap_support.subprocess, "run", side_effect=fake_unsquashfs):
                snap_support.validate(artifact, "1.2.4", "amd64")
            self.assertEqual(len(observed_dirs), 1)
            self.assertTrue(observed_dirs[0].resolve().is_relative_to((fake_home / ".cache/zephyr").resolve()))
            self.assertFalse(observed_dirs[0].resolve().is_relative_to(Path.cwd().resolve()))

    def test_main_catches_yaml_error_and_runtime_error_cleanly(self):
        import contextlib
        import io
        import sys
        from unittest.mock import patch
        import yaml
        import snap_support

        for exc in (yaml.YAMLError("malformed yaml"), RuntimeError("unexpected failure")):
            with self.subTest(exc=type(exc).__name__):
                stderr = io.StringIO()
                with patch.object(sys, "argv", ["snap_support.py", "validate", "fake.snap", "1.2.4", "amd64"]), \
                        patch.object(snap_support, "validate", side_effect=exc), \
                        contextlib.redirect_stderr(stderr):
                    with self.assertRaises(SystemExit) as exited:
                        snap_support.main()
                self.assertEqual(exited.exception.code, 1)
                self.assertIn("Snap validation failed:", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
