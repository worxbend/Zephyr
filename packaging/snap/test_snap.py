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
            for text in ("", "zephyrVersion=../escape\n", "zephyrVersion=1.1.0\nzephyrVersion=1.2.0\n"):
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
        for relative, content in (
            ("usr/share/applications/com.worxbend.zephyr.desktop", "[Desktop Entry]\nName=Zephyr\n"),
            ("usr/share/icons/hicolor/scalable/apps/com.worxbend.zephyr.svg", "<svg/>"),
            ("usr/share/metainfo/com.worxbend.zephyr.metainfo.xml", "<component/>"),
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

            def wrong_skiko(unpacked: Path) -> None:
                self._write_elf(unpacked / "usr/lib/zephyr/lib/app/libskiko-linux-x64.so", 183)
            with self.assertRaisesRegex(ValueError, "architecture mismatch"):
                run_with_mutation(wrong_skiko)


if __name__ == "__main__":
    unittest.main()
