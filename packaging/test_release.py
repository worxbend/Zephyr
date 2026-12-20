"""Unit fixtures exercise rejection paths; real packages are inspected in CI."""
import contextlib
import hashlib
from http.client import RemoteDisconnected
import io
from pathlib import Path
import struct
import sys
import tempfile
import unittest
from unittest.mock import patch

import release
import verify_snap_store
from verify_snap_store import guard_no_downgrade, stable_revision


PNG_FIXTURE = b"\x89PNG\r\n\x1a\nfixture"


class ReleaseContractsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def source(self):
        (self.root / "gradle.properties").write_text("zephyrVersion=1.2.3\n")
        kotlin_version = self.root / release.KOTLIN_VERSION_FILE
        kotlin_version.parent.mkdir(parents=True, exist_ok=True)
        kotlin_version.write_text('package com.worxbend.zephyr.domain\n\nconst val ZEPHYR_VERSION = "1.2.3"\n')
        (self.root / "snap").mkdir()
        (self.root / "snap/snapcraft.yaml").write_text("adopt-info: zephyr\n")
        path = self.root / f"packaging/linux/{release.APP_ID}.metainfo.xml"
        path.parent.mkdir(parents=True)
        path.write_text(
            '<component>'
            f'<id>{release.APP_ID}</id>'
            '<url type="homepage">https://github.com/worxbend/Zephyr</url>'
            '<url type="bugtracker">https://github.com/worxbend/Zephyr/issues</url>'
            '<screenshots><screenshot><image>https://raw.githubusercontent.com/worxbend/Zephyr/main/Screenshot-1.png</image></screenshot></screenshots>'
            '<releases><release version="1.2.3"/></releases>'
            '</component>'
        )
        return path

    def matrix(self):
        for arch in release.ARCHES:
            for kind in release.FORMATS:
                (self.root / f"Zephyr-1.2.3-linux-{arch}.{kind}").write_bytes(b"test fixture, not a real package")

    def test_tag_and_source_version_agree(self):
        self.source()
        self.assertEqual(release.source_version(self.root, "v1.2.3"), "1.2.3")
        for tag in ("v1.2.4", "1.2.3", "v1.2.3\n", "v1.2.3-rc1"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                release.source_version(self.root, tag)

    def test_latest_appstream_version_must_agree(self):
        path = self.source()
        path.write_text(
            '<component>'
            f'<id>{release.APP_ID}</id>'
            '<url type="homepage">https://github.com/worxbend/Zephyr</url>'
            '<releases><release version="1.2.2"/></releases>'
            '</component>'
        )
        with self.assertRaises(ValueError):
            release.source_version(self.root)

    def test_kotlin_version_and_metainfo_urls_must_match_canonical_source(self):
        path = self.source()
        kotlin_version = self.root / release.KOTLIN_VERSION_FILE
        kotlin_version.write_text('package com.worxbend.zephyr.domain\n\nconst val ZEPHYR_VERSION = "1.2.2"\n')
        with self.assertRaisesRegex(ValueError, "ZephyrVersion.kt"):
            release.source_version(self.root)
        kotlin_version.write_text('package com.worxbend.zephyr.domain\n\nconst val ZEPHYR_VERSION = "1.2.3"\n')

        valid_id = f"<id>{release.APP_ID}</id>"
        valid_url = '<url type="homepage">https://github.com/worxbend/Zephyr</url>'
        valid_releases = '<releases><release version="1.2.3"/></releases>'
        for bad_xml in (
            f'<component>{valid_url}{valid_releases}</component>',
            f'<component><id>com.example.other</id>{valid_url}{valid_releases}</component>',
            f'<component>{valid_id}{valid_releases}</component>',
            f'<component>{valid_id}<url type="homepage">https://github.com/w0rxbend/Zephyr</url>{valid_releases}</component>',
            f'<component>{valid_id}<url type="homepage">http://github.com/worxbend/Zephyr</url>{valid_releases}</component>',
            f'<component>{valid_id}<url type="homepage">https://evil.example/worxbend/Zephyr</url>{valid_releases}</component>',
            f'<component>{valid_id}<url type="homepage">https://github.com/worxbend/Zephyr.evil.example</url>{valid_releases}</component>',
            f'<component>{valid_id}{valid_url}<screenshots><screenshot><image>https://raw.githubusercontent.com/w0rxbend/Zephyr/main/Screenshot-1.png</image></screenshot></screenshots>{valid_releases}</component>',
            f'<component>{valid_id}{valid_url}<screenshots><screenshot><image>https://evil.example/raw.githubusercontent.com/worxbend/Zephyr/main/Screenshot-1.png</image></screenshot></screenshots>{valid_releases}</component>',
            f'<component>{valid_id}{valid_url}<screenshots><screenshot><image>https://raw.githubusercontent.com/worxbend/Zephyr/</image></screenshot></screenshots>{valid_releases}</component>',
            f'<component>{valid_id}{valid_url}<screenshots><screenshot><image></image></screenshot></screenshots>{valid_releases}</component>',
        ):
            with self.subTest(bad_xml=bad_xml):
                path.write_text(bad_xml)
                with self.assertRaises(ValueError):
                    release.source_version(self.root)

    def test_repository_source_metadata_validates_cleanly(self):
        repo_root = Path(__file__).resolve().parents[1]
        version = release.source_version(repo_root)
        self.assertRegex(version, r"^(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)$")

    def test_rejects_malformed_versions(self):
        for value in ("", "1.2", "01.2.3", "1.2.3-rc1", "1.2.3\n", "1.2.3;echo hacked", "../1.2.3"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                release.version_value(value)

    def test_matrix_requires_exactly_six_linux_packages(self):
        self.matrix()
        self.assertEqual(len(release.release_files(self.root, "1.2.3")), 6)
        (self.root / "Zephyr-1.2.3-linux-arm64.snap").unlink()
        with self.assertRaisesRegex(ValueError, "Incomplete release"):
            release.release_files(self.root, "1.2.3")

    def test_matrix_rejects_extra_artifact_or_wrong_version(self):
        self.matrix()
        for name in ("Zephyr-1.2.3.dmg", "Zephyr-1.2.2-linux-amd64.snap"):
            path = self.root / name
            path.write_bytes(b"fixture")
            with self.assertRaisesRegex(ValueError, "Unexpected release files"):
                release.release_files(self.root, "1.2.3")
            path.unlink()

    def test_matrix_rejects_empty_and_symlinked_packages(self):
        self.matrix()
        path = self.root / "Zephyr-1.2.3-linux-amd64.snap"
        path.write_bytes(b"")
        with self.assertRaises(ValueError):
            release.release_files(self.root, "1.2.3")
        path.unlink()
        path.symlink_to(self.root / "Zephyr-1.2.3-linux-arm64.snap")
        with self.assertRaises(ValueError):
            release.release_files(self.root, "1.2.3")

    def test_actual_elf_architecture_not_just_filename(self):
        for arch, (machine, _) in release.ARCHES.items():
            header = bytearray(64)
            header[:6] = b"\x7fELF\x02\x01"
            struct.pack_into("<H", header, 18, machine)
            release.elf_arch(header, arch)
            other = "arm64" if arch == "amd64" else "amd64"
            with self.assertRaises(ValueError):
                release.elf_arch(header, other)
        with self.assertRaises(ValueError):
            release.elf_arch(b"not an ELF executable", "amd64")

    def test_checksums_reject_missing_duplicate_or_changed_bytes(self):
        path = self.root / "example.snap"
        path.write_bytes(b"test fixture")
        sums = self.root / "SHA256SUMS"
        line = f"{release.checksum(path)}  example.snap\n"
        sums.write_text(line)
        release.verify_checksum(path, sums)
        for contents in ("", line + line, "bad  example.snap\n"):
            sums.write_text(contents)
            with self.assertRaises(ValueError):
                release.verify_checksum(path, sums)
        sums.write_text(line)
        path.write_bytes(b"changed fixture")
        with self.assertRaises(ValueError):
            release.verify_checksum(path, sums)

    @staticmethod
    def elf_header(machine, *, appimage_offset=None):
        header = bytearray(64)
        header[:6] = b"\x7fELF\x02\x01"
        struct.pack_into("<H", header, 18, machine)
        if appimage_offset is not None:
            header[8:11] = b"AI\x02"
            struct.pack_into("<Q", header, 40, appimage_offset - 64)
            struct.pack_into("<HH", header, 58, 64, 1)
        return bytes(header)

    def test_bundled_jvm_and_application_version_must_match(self):
        amd64_elf = self.elf_header(62)
        arm64_elf = self.elf_header(183)
        files = {
            "app/bin/com.worxbend.zephyr": amd64_elf,
            "app/lib/runtime/lib/server/libjvm.so": amd64_elf,
            "app/lib/app/libskiko-linux-x64.so": amd64_elf,
            "app/lib/runtime/release": (
                b'JAVA_VERSION="21.0.11"\n'
                b'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            ),
            "app/lib/app/com.worxbend.zephyr.cfg": (
                b"java-options=-Djpackage.app-version=1.2.3\n"
                b"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            ),
        }
        release.application_image(files.__getitem__, "app", "1.2.3", "amd64")
        with self.assertRaisesRegex(ValueError, "version mismatch"):
            release.application_image(files.__getitem__, "app", "1.2.4", "amd64")
        missing_tunneling = dict(files)
        missing_tunneling["app/lib/app/com.worxbend.zephyr.cfg"] = b"java-options=-Djpackage.app-version=1.2.3\n"
        with self.assertRaisesRegex(ValueError, "disabledSchemes="):
            release.application_image(missing_tunneling.__getitem__, "app", "1.2.3", "amd64")
        bad_jvm = dict(files)
        bad_jvm["app/lib/runtime/lib/server/libjvm.so"] = arm64_elf
        with self.assertRaisesRegex(ValueError, "ELF architecture"):
            release.application_image(bad_jvm.__getitem__, "app", "1.2.3", "amd64")
        bad_skiko = dict(files)
        bad_skiko["app/lib/app/libskiko-linux-x64.so"] = arm64_elf
        with self.assertRaisesRegex(ValueError, "ELF architecture"):
            release.application_image(bad_skiko.__getitem__, "app", "1.2.3", "amd64")

    def test_bundled_runtime_release_requires_http_and_core_modules(self):
        amd64_elf = self.elf_header(62)
        base_files = {
            "app/bin/com.worxbend.zephyr": amd64_elf,
            "app/lib/runtime/lib/server/libjvm.so": amd64_elf,
            "app/lib/app/libskiko-linux-x64.so": amd64_elf,
            "app/lib/app/com.worxbend.zephyr.cfg": (
                b"java-options=-Djpackage.app-version=1.2.3\n"
                b"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            ),
        }
        for missing_module in sorted(release.REQUIRED_RUNTIME_MODULES):
            present = sorted(release.REQUIRED_RUNTIME_MODULES - {missing_module})
            files = dict(base_files)
            files["app/lib/runtime/release"] = f'MODULES="java.base {" ".join(present)}"\n'.encode()
            with self.subTest(missing_module=missing_module):
                with self.assertRaisesRegex(ValueError, missing_module):
                    release.application_image(files.__getitem__, "app", "1.2.3", "amd64")
        for malformed in (b'JAVA_VERSION="21"\n', b'MODULES="java.net.http"\nMODULES="java.prefs"\n'):
            files = dict(base_files)
            files["app/lib/runtime/release"] = malformed
            with self.subTest(malformed=malformed):
                with self.assertRaisesRegex(ValueError, "Expected one MODULES entry"):
                    release.application_image(files.__getitem__, "app", "1.2.3", "amd64")

    def test_validate_appimage_checks_desktop_entry_and_skiko_arch(self):
        amd64_elf = self.elf_header(62)
        arm64_elf = self.elf_header(183)
        offset = 128
        appimage = self.root / "Zephyr-1.2.3-linux-amd64.AppImage"
        payload = bytearray(offset + 16)
        payload[:64] = self.elf_header(62, appimage_offset=offset)
        payload[offset:offset + 4] = b"hsqs"
        appimage.write_bytes(payload)

        icon_svg = f"usr/share/icons/hicolor/scalable/apps/{release.APP_ID}.svg"
        files = {
            "AppRun": b"#!/bin/sh\nexec app\n",
            "usr/lib/zephyr/bin/com.worxbend.zephyr": amd64_elf,
            "usr/lib/zephyr/lib/runtime/lib/server/libjvm.so": amd64_elf,
            "usr/lib/zephyr/lib/app/libskiko-linux-x64.so": amd64_elf,
            "usr/lib/zephyr/lib/runtime/release": (
                b'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            ),
            "usr/lib/zephyr/lib/app/com.worxbend.zephyr.cfg": (
                b"java-options=-Djpackage.app-version=1.2.3\n"
                b"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            ),
            f"usr/share/applications/{release.APP_ID}.desktop": b"[Desktop Entry]\nName=Zephyr\n",
            icon_svg: b"<svg xmlns='http://www.w3.org/2000/svg'/>",
            f"usr/share/metainfo/{release.APP_ID}.metainfo.xml": (
                f'<component><id>{release.APP_ID}</id><releases><release version="1.2.3"/></releases></component>'.encode()
            ),
        }
        listed_entries = [
            "AppRun",
            f"{release.APP_ID}.desktop",
            f"{release.APP_ID}.svg",
            ".DirIcon",
            "usr/bin/zephyr",
            *files.keys(),
        ]

        def fake_output(*args):
            if args[:4] == ("unsquashfs", "-offset", str(offset), "-cat"):
                return files[args[5]]
            if args[:5] == ("unsquashfs", "-offset", str(offset), "-q", "-l"):
                return ("\n".join(f"squashfs-root/{entry}" for entry in listed_entries) + "\n").encode()
            raise AssertionError(f"Unexpected command: {args}")

        with patch.object(release, "output", side_effect=fake_output):
            release.validate_appimage(appimage, "1.2.3", "amd64")

        for missing_entry, expected_error in (
            (f"{release.APP_ID}.desktop", "root desktop entry"),
            (".DirIcon", r"\.DirIcon"),
            ("usr/bin/zephyr", "usr/bin/zephyr"),
        ):
            with self.subTest(missing_entry=missing_entry):
                listed_entries.remove(missing_entry)
                with patch.object(release, "output", side_effect=fake_output):
                    with self.assertRaisesRegex(ValueError, expected_error):
                        release.validate_appimage(appimage, "1.2.3", "amd64")
                listed_entries.append(missing_entry)

        files[icon_svg] = b"not an svg"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing or invalid AppImage icon"):
                release.validate_appimage(appimage, "1.2.3", "amd64")
        files[icon_svg] = b"<svg xmlns='http://www.w3.org/2000/svg'/>"

        listed_entries.append("usr/lib/zephyr/lib/app/libskiko-linux-arm64.so")
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Expected exact native Skiko library"):
                release.validate_appimage(appimage, "1.2.3", "amd64")
        listed_entries.remove("usr/lib/zephyr/lib/app/libskiko-linux-arm64.so")

        files[f"usr/share/applications/{release.APP_ID}.desktop"] = b"not a desktop file\n"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing AppImage desktop entry"):
                release.validate_appimage(appimage, "1.2.3", "amd64")

        files[f"usr/share/applications/{release.APP_ID}.desktop"] = b"[Desktop Entry]\nName=Zephyr\n"
        files["usr/lib/zephyr/lib/app/libskiko-linux-x64.so"] = arm64_elf
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "ELF architecture"):
                release.validate_appimage(appimage, "1.2.3", "amd64")

    def test_validate_snap_checks_architectures_metadata_desktop_and_appstream(self):
        amd64_elf = self.elf_header(62)
        arm64_elf = self.elf_header(183)
        base_metadata = (
            "name: zephyr\n"
            "version: '1.2.3'\n"
            "base: core24\n"
            "confinement: classic\n"
            "grade: stable\n"
            "architectures:\n"
            "- amd64\n"
            "apps:\n"
            "  zephyr:\n"
            f"    command: usr/lib/zephyr/bin/{release.APP_ID}\n"
            f"    common-id: {release.APP_ID}\n"
        )
        icon_svg = f"usr/share/icons/hicolor/scalable/apps/{release.APP_ID}.svg"
        files = {
            "meta/snap.yaml": base_metadata.encode(),
            f"usr/lib/zephyr/bin/{release.APP_ID}": amd64_elf,
            "usr/lib/zephyr/lib/runtime/lib/server/libjvm.so": amd64_elf,
            "usr/lib/zephyr/lib/app/libskiko-linux-x64.so": amd64_elf,
            "usr/lib/zephyr/lib/runtime/release": (
                b'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            ),
            f"usr/lib/zephyr/lib/app/{release.APP_ID}.cfg": (
                b"java-options=-Djpackage.app-version=1.2.3\n"
                b"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            ),
            "meta/gui/zephyr.desktop": b"[Desktop Entry]\nName=Zephyr\n",
            "meta/gui/icon.png": PNG_FIXTURE,
            f"usr/share/applications/{release.APP_ID}.desktop": b"[Desktop Entry]\nName=Zephyr\n",
            icon_svg: b"<svg xmlns='http://www.w3.org/2000/svg'/>",
            f"usr/share/metainfo/{release.APP_ID}.metainfo.xml": (
                f'<component><id>{release.APP_ID}</id><releases><release version="1.2.3"/></releases></component>'.encode()
            ),
        }
        app_entries = [
            "usr/lib/zephyr/lib/app/libskiko-linux-x64.so",
            f"usr/lib/zephyr/lib/app/{release.APP_ID}.cfg",
        ]

        def fake_output(*args):
            if args[:2] == ("unsquashfs", "-cat"):
                return files[args[3]]
            if args[:3] == ("unsquashfs", "-q", "-l"):
                self.assertEqual(args[4], "usr/lib/zephyr/lib/app")
                return ("\n".join(f"squashfs-root/{entry}" for entry in app_entries) + "\n").encode()
            raise AssertionError(f"Unexpected command: {args}")

        with patch.object(release, "output", side_effect=fake_output):
            release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        for bad_arches in (
            "architectures:\n- amd64\n- s390x\n",
            "architectures:\n- amd64\n- arm64\n",
            "architectures:\n- s390x\n",
            "architectures:\n- all\n",
            "architectures:\n- arm64\n",
        ):
            with self.subTest(bad_arches=bad_arches):
                files["meta/snap.yaml"] = base_metadata.replace("architectures:\n- amd64\n", bad_arches).encode()
                with patch.object(release, "output", side_effect=fake_output):
                    with self.assertRaisesRegex(ValueError, "Snap architecture metadata mismatch"):
                        release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        files["meta/snap.yaml"] = base_metadata.replace("base: core24", "base: core22").encode()
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Unexpected Snap base"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        files["meta/snap.yaml"] = base_metadata.replace(f"common-id: {release.APP_ID}", "common-id: com.example.other").encode()
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Snap common-id mismatch"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        files["meta/snap.yaml"] = base_metadata.replace("confinement: classic", "confinement: strict").encode()
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Unexpected Snap confinement"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        files["meta/snap.yaml"] = base_metadata.encode()
        files["meta/gui/icon.png"] = b"not a png"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "meta/gui/icon.png"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")
        files["meta/gui/icon.png"] = PNG_FIXTURE

        files[icon_svg] = b"not an svg"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing or invalid Snap icon"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")
        files[icon_svg] = b"<svg xmlns='http://www.w3.org/2000/svg'/>"

        app_entries.append("usr/lib/zephyr/lib/app/libskiko-linux-arm64.so")
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Expected exact native Skiko library"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")
        app_entries.remove("usr/lib/zephyr/lib/app/libskiko-linux-arm64.so")

        files["meta/gui/zephyr.desktop"] = b"not a desktop file\n"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing Snap desktop entry"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

        files["meta/gui/zephyr.desktop"] = b"[Desktop Entry]\nName=Zephyr\n"
        files["usr/lib/zephyr/lib/app/libskiko-linux-x64.so"] = arm64_elf
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "ELF architecture"):
                release.validate_snap(self.root / "fixture.snap", "1.2.3", "amd64")

    def test_validate_flatpak_checks_desktop_entry_and_skiko_arch(self):
        arm64_elf = self.elf_header(183)
        amd64_elf = self.elf_header(62)
        ref = f"app/{release.APP_ID}/aarch64/master"
        icon_png = f"/files/share/icons/hicolor/512x512/apps/{release.APP_ID}.png"
        files = {
            "/metadata": (
                f"[Application]\nname={release.APP_ID}\ncommand=zephyr\nruntime=org.freedesktop.Platform/aarch64/25.08\n"
                "[Context]\nshared=network;ipc;\nsockets=x11;\ndevices=dri;\nfilesystems=home;\n"
                "[Session Bus Policy]\norg.freedesktop.Notifications=talk\norg.freedesktop.secrets=talk\n"
            ).encode(),
            "/files/bin/zephyr": b"#!/bin/sh\nexec /app/lib/zephyr/bin/com.worxbend.zephyr \"$@\"\n",
            "/files/bin/secret-tool": arm64_elf,
            "/files/lib/zephyr/bin/com.worxbend.zephyr": arm64_elf,
            "/files/lib/zephyr/lib/runtime/lib/server/libjvm.so": arm64_elf,
            "/files/lib/zephyr/lib/app/libskiko-linux-arm64.so": arm64_elf,
            "/files/lib/zephyr/lib/runtime/release": (
                b'MODULES="java.base java.desktop java.net.http java.prefs jdk.crypto.ec"\n'
            ),
            "/files/lib/zephyr/lib/app/com.worxbend.zephyr.cfg": (
                b"java-options=-Djpackage.app-version=1.2.3\n"
                b"java-options=-Djdk.http.auth.tunneling.disabledSchemes=\n"
            ),
            f"/files/share/applications/{release.APP_ID}.desktop": b"[Desktop Entry]\nName=Zephyr\n",
            icon_png: PNG_FIXTURE,
            f"/files/share/metainfo/{release.APP_ID}.metainfo.xml": (
                f'<component><id>{release.APP_ID}</id><releases><release version="1.2.3"/></releases></component>'.encode()
            ),
        }
        app_entries = [
            "/files/lib/zephyr/lib/app",
            "/files/lib/zephyr/lib/app/libskiko-linux-arm64.so",
            f"/files/lib/zephyr/lib/app/{release.APP_ID}.cfg",
        ]

        def fake_output(*args):
            if args[0] == "ostree" and args[2] == "init":
                return b""
            if args[:2] == ("flatpak", "build-import-bundle"):
                return b""
            if args[0] == "ostree" and args[2] == "refs":
                return f"{ref}\n".encode()
            if args[0] == "ostree" and args[2] == "cat":
                self.assertEqual(args[3], ref)
                return files[args[4]]
            if args[0] == "ostree" and args[2:4] == ("ls", "--nul-filenames-only"):
                self.assertEqual(args[4], ref)
                self.assertEqual(args[5], "/files/lib/zephyr/lib/app")
                return ("\0".join(app_entries) + "\0").encode()
            raise AssertionError(f"Unexpected command: {args}")

        with patch.object(release, "output", side_effect=fake_output):
            release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

        good_metadata = files["/metadata"]
        files["/metadata"] = f"[Application]\nname={release.APP_ID}\ncommand=other\nruntime=org.freedesktop.Platform/aarch64/25.08\n".encode()
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "command mismatch"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

        files["/metadata"] = (
            f"[Application]\nname={release.APP_ID}\ncommand=zephyr\nruntime=org.freedesktop.Platform/aarch64/25.08\n"
            "[Context]\nshared=network;ipc;\nsockets=x11;\ndevices=dri;\nfilesystems=home;\n"
            "[Session Bus Policy]\norg.freedesktop.Flatpak=talk\n"
        ).encode()
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "org.freedesktop.Flatpak"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

        for label, bad_context, expected_error in (
            ("missing_context", "", r"missing \[Context\]"),
            ("missing_sockets", "[Context]\nshared=network;ipc;\ndevices=dri;\nfilesystems=home;\n", "must include x11"),
            ("wayland_only", "[Context]\nshared=network;ipc;\nsockets=wayland;\ndevices=dri;\nfilesystems=home;\n", "must include x11"),
            ("fallback_x11_and_wayland", "[Context]\nshared=network;ipc;\nsockets=fallback-x11;wayland;\ndevices=dri;\nfilesystems=home;\n", "must include x11"),
            ("x11_and_fallback_x11", "[Context]\nshared=network;ipc;\nsockets=x11;fallback-x11;\ndevices=dri;\nfilesystems=home;\n", "must not use fallback-x11"),
            ("x11_and_wayland", "[Context]\nshared=network;ipc;\nsockets=x11;wayland;\ndevices=dri;\nfilesystems=home;\n", "must not include wayland"),
            ("missing_network", "[Context]\nshared=ipc;\nsockets=x11;\ndevices=dri;\nfilesystems=home;\n", "shared must include network and ipc"),
            ("missing_ipc", "[Context]\nshared=network;\nsockets=x11;\ndevices=dri;\nfilesystems=home;\n", "shared must include network and ipc"),
            ("missing_dri", "[Context]\nshared=network;ipc;\nsockets=x11;\nfilesystems=home;\n", "devices must include dri"),
            ("missing_home", "[Context]\nshared=network;ipc;\nsockets=x11;\ndevices=dri;\n", "filesystems must include home"),
        ):
            with self.subTest(case=label):
                files["/metadata"] = (
                    f"[Application]\nname={release.APP_ID}\ncommand=zephyr\nruntime=org.freedesktop.Platform/aarch64/25.08\n"
                    f"{bad_context}"
                ).encode()
                with patch.object(release, "output", side_effect=fake_output):
                    with self.assertRaisesRegex(ValueError, expected_error):
                        release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

        files["/metadata"] = good_metadata

        files["/files/bin/zephyr"] = b"not a launcher script\n"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "launcher script"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")
        files["/files/bin/zephyr"] = b"#!/bin/sh\nexec /app/lib/zephyr/bin/com.worxbend.zephyr \"$@\"\n"

        files["/files/bin/secret-tool"] = amd64_elf
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "ELF architecture"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")
        files["/files/bin/secret-tool"] = b"not an elf"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "ELF64"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")
        files["/files/bin/secret-tool"] = arm64_elf

        app_entries.append("/files/lib/zephyr/lib/app/libskiko-linux-x64.so")
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Expected exact native Skiko library"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")
        app_entries.remove("/files/lib/zephyr/lib/app/libskiko-linux-x64.so")

        files[icon_png] = b"not a png"
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing or invalid Flatpak icon"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")
        files[icon_png] = PNG_FIXTURE

        files[f"/files/share/applications/{release.APP_ID}.desktop"] = b""
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "Missing Flatpak desktop entry"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

        files[f"/files/share/applications/{release.APP_ID}.desktop"] = b"[Desktop Entry]\nName=Zephyr\n"
        files["/files/lib/zephyr/lib/app/libskiko-linux-arm64.so"] = amd64_elf
        with patch.object(release, "output", side_effect=fake_output):
            with self.assertRaisesRegex(ValueError, "ELF architecture"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "arm64")

    def test_manifest_is_not_written_when_deep_validation_fails(self):
        self.matrix()
        with patch.object(release, "validate_artifact", side_effect=ValueError("invalid package")):
            with self.assertRaises(ValueError):
                release.write_manifest(self.root, "1.2.3")
        self.assertFalse((self.root / "SHA256SUMS").exists())

    def test_flatpak_repository_is_initialized_before_import(self):
        with patch.object(release, "output", side_effect=[b"", ValueError("stop at import")]) as command:
            with self.assertRaisesRegex(ValueError, "stop at import"):
                release.validate_flatpak(self.root / "fixture.flatpak", "1.2.3", "amd64")
        init, bundle_import = [call.args for call in command.call_args_list]
        self.assertEqual(init[0], "ostree")
        self.assertEqual(init[2:], ("init", "--mode=archive-z2"))
        self.assertEqual(bundle_import[:2], ("flatpak", "build-import-bundle"))
        self.assertEqual(init[1], f"--repo={bundle_import[2]}")

    def test_store_readback_requires_exact_channel_arch_version_and_bytes(self):
        entry = {"version": "1.2.3", "revision": 42, "download": {"sha3-384": "fixture-digest"},
                 "channel": {"architecture": "arm64", "track": "latest", "risk": "stable"}}
        data = {"channel-map": [entry]}
        self.assertEqual(stable_revision(data, "1.2.3", "arm64", "fixture-digest"), 42)
        for version, arch, digest in (("1.2.2", "arm64", "fixture-digest"), ("1.2.3", "amd64", "fixture-digest"), ("1.2.3", "arm64", "different")):
            self.assertIsNone(stable_revision(data, version, arch, digest))
        entry["channel"]["risk"] = "edge"
        self.assertIsNone(stable_revision(data, "1.2.3", "arm64", "fixture-digest"))

    def test_store_downgrade_guard_checks_both_architectures_numerically(self):
        data = {"channel-map": [
            {"version": "1.9.0", "channel": {"architecture": "amd64", "track": "latest", "risk": "stable"}},
            {"version": "1.10.0", "channel": {"architecture": "arm64", "track": "latest", "risk": "stable"}},
        ]}
        guard_no_downgrade(data, "1.10.0")
        guard_no_downgrade(data, "2.0.0")
        with self.assertRaisesRegex(ValueError, "downgrade"):
            guard_no_downgrade(data, "1.9.0")
        data["channel-map"][1]["version"] = "invalid"
        with self.assertRaises(ValueError):
            guard_no_downgrade(data, "2.0.0")
        guard_no_downgrade({"channel-map": []}, "1.0.0")

    def test_store_helpers_reject_unexpected_json_shapes_with_value_error(self):
        malformed_payloads = (
            None,
            [],
            "not-an-object",
            {},
            {"channel-map": None},
            {"channel-map": {}},
            {"channel-map": ["not-a-dict"]},
            {"channel-map": [{"channel": None}]},
            {"channel-map": [{"channel": []}]},
        )
        for payload in malformed_payloads:
            with self.subTest(payload=payload):
                with self.assertRaises(ValueError):
                    stable_revision(payload, "1.2.3", "amd64", "digest")
                with self.assertRaises(ValueError):
                    guard_no_downgrade(payload, "1.2.3")

        with self.assertRaises(ValueError):
            stable_revision(
                {
                    "channel-map": [
                        {
                            "version": "1.2.3",
                            "revision": 42,
                            "download": None,
                            "channel": {"architecture": "amd64", "track": "latest", "risk": "stable"},
                        }
                    ]
                },
                "1.2.3",
                "amd64",
                "digest",
            )
        with self.assertRaises(ValueError):
            stable_revision(
                {
                    "channel-map": [
                        {
                            "version": "1.2.3",
                            "revision": "not-an-int",
                            "download": {"sha3-384": "digest"},
                            "channel": {"architecture": "amd64", "track": "latest", "risk": "stable"},
                        }
                    ]
                },
                "1.2.3",
                "amd64",
                "digest",
            )
        with self.assertRaises(ValueError):
            guard_no_downgrade(
                {
                    "channel-map": [
                        {
                            "version": 123,
                            "channel": {"architecture": "amd64", "track": "latest", "risk": "stable"},
                        }
                    ]
                },
                "1.2.3",
            )

    def test_verify_snap_store_main_handles_http_os_and_shape_errors_offline(self):
        snap_file = self.root / "Zephyr-1.2.3-linux-amd64.snap"
        snap_file.write_bytes(b"offline snap fixture")
        digest = hashlib.sha3_384(b"offline snap fixture").hexdigest()

        for failure in (
            RemoteDisconnected("remote closed connection"),
            OSError("network unreachable"),
            ValueError("unexpected json"),
        ):
            with self.subTest(before_publish_failure=type(failure).__name__):
                stderr = io.StringIO()
                with patch.object(
                    sys,
                    "argv",
                    [
                        "verify_snap_store.py",
                        "--before-publish",
                        "--version",
                        "1.2.3",
                        "--arch",
                        "amd64",
                        "--snap-path",
                        str(snap_file),
                    ],
                ), patch.object(verify_snap_store, "channel_map", side_effect=failure), contextlib.redirect_stderr(stderr):
                    with self.assertRaises(SystemExit) as exited:
                        verify_snap_store.main()
                self.assertEqual(exited.exception.code, 1)
                self.assertIn("Cannot safely publish:", stderr.getvalue())

        # Post-publish retry recovers after transient HTTPException, OSError, and malformed JSON.
        valid_response = {
            "channel-map": [
                {
                    "version": "1.2.3",
                    "revision": 7,
                    "download": {"sha3-384": digest},
                    "channel": {"architecture": "amd64", "track": "latest", "risk": "stable"},
                }
            ]
        }
        stdout = io.StringIO()
        with patch.object(
            sys,
            "argv",
            [
                "verify_snap_store.py",
                "--version",
                "1.2.3",
                "--arch",
                "amd64",
                "--snap-path",
                str(snap_file),
            ],
        ), patch.object(
            verify_snap_store,
            "channel_map",
            side_effect=[
                RemoteDisconnected("truncated response"),
                OSError("connection reset"),
                {"channel-map": "malformed"},
                valid_response,
            ],
        ), patch.object(verify_snap_store.time, "sleep") as sleep_mock, contextlib.redirect_stdout(stdout):
            verify_snap_store.main()
        self.assertEqual(sleep_mock.call_count, 3)
        self.assertIn("Verified zephyr 1.2.3 amd64: latest/stable revision 7", stdout.getvalue())

        # Post-publish retry exits 1 cleanly when every attempt hits HTTP/OS/shape errors.
        stderr = io.StringIO()
        with patch.object(
            sys,
            "argv",
            [
                "verify_snap_store.py",
                "--version",
                "1.2.3",
                "--arch",
                "amd64",
                "--snap-path",
                str(snap_file),
            ],
        ), patch.object(
            verify_snap_store,
            "channel_map",
            side_effect=RemoteDisconnected("still disconnected"),
        ), patch.object(verify_snap_store.time, "sleep") as sleep_mock, contextlib.redirect_stdout(
            io.StringIO()
        ), contextlib.redirect_stderr(stderr):
            with self.assertRaises(SystemExit) as exited:
                verify_snap_store.main()
        self.assertEqual(exited.exception.code, 1)
        self.assertEqual(sleep_mock.call_count, 5)
        self.assertIn("Published bytes not visible in latest/stable", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
