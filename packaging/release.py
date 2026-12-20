#!/usr/bin/env python3
"""Fail-closed validation for Zephyr's native Linux release artifacts (stdlib only)."""
import argparse
import configparser
import fnmatch
import hashlib
from pathlib import Path, PurePosixPath
import re
import struct
import subprocess
import tempfile
import xml.etree.ElementTree as ET

APP_ID = "com.worxbend.zephyr"
ARCHES = {"amd64": (62, "x86_64"), "arm64": (183, "aarch64")}
SKIKO_ARCHES = {"amd64": "x64", "arm64": "arm64"}
FORMATS = ("AppImage", "flatpak", "snap")
REQUIRED_RUNTIME_MODULES = frozenset({"java.net.http", "java.prefs", "java.desktop", "jdk.crypto.ec"})
REQUIRED_TUNNELING_OPTION = "java-options=-Djdk.http.auth.tunneling.disabledSchemes="
CANONICAL_REPO_URL = "https://github.com/worxbend/Zephyr"
CANONICAL_RAW_PREFIX = "https://raw.githubusercontent.com/worxbend/Zephyr/"
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
KOTLIN_VERSION_FILE = Path("shared/src/commonMain/kotlin/com/worxbend/zephyr/domain/ZephyrVersion.kt")
VERSION = re.compile(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def version_value(value):
    require(VERSION.fullmatch(value) is not None, f"Expected a stable numeric version, got {value!r}")
    return value


def scalar(text, key):
    """Read a unique plain/quoted top-level scalar from generated Snap metadata."""
    values = re.findall(rf"^{re.escape(key)}: *([^\n]+)$", text, re.MULTILINE)
    require(len(values) == 1, f"Expected exactly one {key} field")
    return values[0].strip().strip("\"'")


def source_version(root, tag=None):
    values = re.findall(r"^zephyrVersion=(.+)$", (root / "gradle.properties").read_text(), re.MULTILINE)
    require(len(values) == 1, "Expected one zephyrVersion")
    version = version_value(values[0])
    kotlin_versions = re.findall(
        r'^const val ZEPHYR_VERSION = "([^"]+)"$',
        (root / KOTLIN_VERSION_FILE).read_text(),
        re.MULTILINE,
    )
    require(kotlin_versions == [version], "ZephyrVersion.kt version differs from Gradle")
    snap = (root / "snap/snapcraft.yaml").read_text()
    require(scalar(snap, "adopt-info") == "zephyr", "Snap must adopt the Gradle version from the zephyr part")
    metainfo = ET.parse(root / f"packaging/linux/{APP_ID}.metainfo.xml").getroot()
    require(metainfo.findtext("id") == APP_ID, "AppStream application ID mismatch")
    releases = metainfo.findall("releases/release")
    require(bool(releases) and releases[0].get("version") == version, "Latest AppStream release differs from Gradle")
    urls = [(node.text or "").strip() for node in metainfo.findall("url")]
    require(bool(urls), "AppStream metadata must declare project URLs")
    for url in urls:
        require(
            url == CANONICAL_REPO_URL or url.startswith(f"{CANONICAL_REPO_URL}/"),
            f"AppStream URL must start with {CANONICAL_REPO_URL}: {url!r}",
        )
    for image in metainfo.findall("screenshots/screenshot/image"):
        image_url = (image.text or "").strip()
        require(
            image_url.startswith(CANONICAL_RAW_PREFIX) and len(image_url) > len(CANONICAL_RAW_PREFIX),
            f"AppStream screenshot URL must start with {CANONICAL_RAW_PREFIX}: {image_url!r}",
        )
    if tag is not None:
        require(tag == f"v{version}", f"Tag {tag!r} must match v{version}")
    return version


def elf_arch(header, arch):
    require(arch in ARCHES, f"Unsupported architecture: {arch}")
    require(len(header) >= 64 and header[:6] == b"\x7fELF\x02\x01", "Expected a little-endian ELF64 executable")
    require(struct.unpack_from("<H", header, 18)[0] == ARCHES[arch][0], f"ELF architecture is not {arch}")


def output(*args):
    return subprocess.check_output(args, stderr=subprocess.PIPE)


def appstream_version(data, version):
    component = ET.fromstring(data)
    require(component.findtext("id") == APP_ID, "AppStream application ID mismatch")
    release = component.find("releases/release")
    require(release is not None and release.get("version") == version, "Packaged AppStream version mismatch")


def runtime_modules(text):
    matches = re.findall(r'^MODULES="([^"\n]*)"$', text, re.MULTILINE)
    require(len(matches) == 1, "Expected one MODULES entry in lib/runtime/release")
    modules = set(matches[0].split())
    missing = sorted(REQUIRED_RUNTIME_MODULES - modules)
    require(not missing, f"Bundled runtime is missing required modules: {', '.join(missing)}")
    return modules


def check_skiko_entries(entries, arch):
    expected_name = f"libskiko-linux-{SKIKO_ARCHES[arch]}.so"
    skiko = sorted(
        PurePosixPath(entry).name
        for entry in entries
        if fnmatch.fnmatchcase(PurePosixPath(entry).name, "libskiko-linux-*.so")
    )
    require(
        skiko == [expected_name],
        f"Expected exact native Skiko library {expected_name}, found {skiko}",
    )


def squashfs_paths(path, *members, offset=None):
    cmd = ["unsquashfs"]
    if offset is not None:
        cmd.extend(["-offset", str(offset)])
    cmd.extend(["-q", "-l", str(path), *members])
    entries = set()
    for line in output(*cmd).decode("utf-8", errors="surrogateescape").splitlines():
        if line.startswith("squashfs-root/"):
            entries.add(line.removeprefix("squashfs-root/"))
    return entries


def context_values(metadata, key):
    raw = metadata.get("Context", key, fallback="")
    return {item.strip() for item in raw.split(";") if item.strip()}


def application_image(cat, prefix, version, arch, list_app_files=None):
    elf_arch(cat(f"{prefix}/bin/{APP_ID}"), arch)
    elf_arch(cat(f"{prefix}/lib/runtime/lib/server/libjvm.so"), arch)
    elf_arch(cat(f"{prefix}/lib/app/libskiko-linux-{SKIKO_ARCHES[arch]}.so"), arch)
    if list_app_files is not None:
        check_skiko_entries(list_app_files(f"{prefix}/lib/app"), arch)
    runtime_modules(cat(f"{prefix}/lib/runtime/release").decode())
    config = cat(f"{prefix}/lib/app/{APP_ID}.cfg").decode()
    versions = re.findall(r"^java-options=-Djpackage\.app-version=(.+)$", config, re.MULTILINE)
    require(versions == [version], "Bundled application version mismatch")
    require(
        REQUIRED_TUNNELING_OPTION in config.splitlines(),
        f"Bundled application configuration is missing {REQUIRED_TUNNELING_OPTION}",
    )


def validate_snap(path, version, arch):
    def cat(name):
        return output("unsquashfs", "-cat", str(path), name)

    metadata = cat("meta/snap.yaml").decode()
    for key, expected in {
        "name": "zephyr",
        "version": version,
        "base": "core24",
        "confinement": "classic",
        "grade": "stable",
    }.items():
        require(scalar(metadata, key) == expected, f"Unexpected Snap {key}")
    lines = metadata.splitlines()
    require(lines.count("architectures:") == 1, "Expected one Snap architectures list")
    declared = []
    for line in lines[lines.index("architectures:") + 1:]:
        match = re.fullmatch(r"\s*-\s*(.+?)\s*", line)
        if not match:
            break
        declared.append(match[1].strip("\"'"))
    require(declared == [arch], "Snap architecture metadata mismatch")
    require(re.search(r"^\s+command: usr/lib/zephyr/bin/com\.worxbend\.zephyr\s*$", metadata, re.MULTILINE), "Snap command mismatch")
    require(
        re.search(rf'^\s+common-id:\s*["\']?{re.escape(APP_ID)}["\']?\s*$', metadata, re.MULTILINE),
        "Snap common-id mismatch",
    )
    application_image(
        cat,
        "usr/lib/zephyr",
        version,
        arch,
        list_app_files=lambda directory: squashfs_paths(path, directory),
    )
    for desktop in ("meta/gui/zephyr.desktop", f"usr/share/applications/{APP_ID}.desktop"):
        require(b"[Desktop Entry]" in cat(desktop), f"Missing Snap desktop entry {desktop}")
    require(cat("meta/gui/icon.png").startswith(PNG_MAGIC), "Missing or invalid Snap icon meta/gui/icon.png")
    icon_svg = f"usr/share/icons/hicolor/scalable/apps/{APP_ID}.svg"
    require(b"<svg" in cat(icon_svg), f"Missing or invalid Snap icon {icon_svg}")
    appstream_version(cat(f"usr/share/metainfo/{APP_ID}.metainfo.xml"), version)


def validate_appimage(path, version, arch):
    with path.open("rb") as stream:
        header = stream.read(64)
        elf_arch(header, arch)
        require(header[8:11] == b"AI\x02", "Expected a type-2 AppImage")
        section_offset = struct.unpack_from("<Q", header, 40)[0]
        section_size, section_count = struct.unpack_from("<HH", header, 58)
        require(section_count > 0 and section_size > 0, "Missing AppImage ELF sections")
        offset = section_offset + section_size * section_count
        require(64 < offset < path.stat().st_size, "Invalid AppImage filesystem offset")
        stream.seek(offset)
        require(stream.read(4) == b"hsqs", "Missing AppImage SquashFS payload")
    def cat(name):
        return output("unsquashfs", "-offset", str(offset), "-cat", str(path), name)
    require(cat("AppRun").startswith(b"#!/"), "Missing AppRun launcher")
    entries = squashfs_paths(path, offset=offset)
    require(f"{APP_ID}.desktop" in entries, f"Missing AppImage root desktop entry {APP_ID}.desktop")
    require(".DirIcon" in entries, "Missing AppImage root icon .DirIcon")
    require("usr/bin/zephyr" in entries, "Missing AppImage launcher link usr/bin/zephyr")
    icon_svg = f"usr/share/icons/hicolor/scalable/apps/{APP_ID}.svg"
    require(b"<svg" in cat(icon_svg), f"Missing or invalid AppImage icon {icon_svg}")
    application_image(
        cat,
        "usr/lib/zephyr",
        version,
        arch,
        list_app_files=lambda directory: [entry for entry in entries if entry.startswith(f"{directory}/")],
    )
    desktop = f"usr/share/applications/{APP_ID}.desktop"
    require(b"[Desktop Entry]" in cat(desktop), f"Missing AppImage desktop entry {desktop}")
    appstream_version(cat(f"usr/share/metainfo/{APP_ID}.metainfo.xml"), version)


def validate_flatpak(path, version, arch):
    with tempfile.TemporaryDirectory(prefix="zephyr-flatpak-check-") as scratch:
        repo = Path(scratch) / "repo"
        output("ostree", f"--repo={repo}", "init", "--mode=archive-z2")
        output("flatpak", "build-import-bundle", str(repo), str(path))
        ref = f"app/{APP_ID}/{ARCHES[arch][1]}/master"
        refs = output("ostree", f"--repo={repo}", "refs").decode().splitlines()
        require(refs == [ref], f"Unexpected Flatpak refs: {refs}")
        def cat(name):
            return output("ostree", f"--repo={repo}", "cat", ref, name)
        def list_app_files(directory):
            raw = output("ostree", f"--repo={repo}", "ls", "--nul-filenames-only", ref, directory)
            return [entry for entry in raw.decode("utf-8", errors="surrogateescape").split("\0") if entry]
        metadata = configparser.ConfigParser(interpolation=None)
        metadata.read_string(cat("/metadata").decode())
        require(metadata.get("Application", "name") == APP_ID, "Flatpak application ID mismatch")
        require(metadata.get("Application", "command") == "zephyr", "Flatpak application command mismatch")
        require(metadata.get("Application", "runtime").split("/")[1] == ARCHES[arch][1], "Flatpak runtime architecture mismatch")
        require(metadata.has_section("Context"), "Flatpak metadata is missing [Context] section")
        sockets = context_values(metadata, "sockets")
        require("x11" in sockets, f"Flatpak metadata [Context] sockets must include x11: {sorted(sockets)}")
        require("fallback-x11" not in sockets, f"Flatpak metadata [Context] sockets must not use fallback-x11: {sorted(sockets)}")
        require("wayland" not in sockets, f"Flatpak metadata [Context] sockets must not include wayland: {sorted(sockets)}")
        shared = context_values(metadata, "shared")
        require({"network", "ipc"} <= shared, f"Flatpak metadata [Context] shared must include network and ipc: {sorted(shared)}")
        devices = context_values(metadata, "devices")
        require("dri" in devices, f"Flatpak metadata [Context] devices must include dri: {sorted(devices)}")
        filesystems = context_values(metadata, "filesystems")
        require("home" in filesystems, f"Flatpak metadata [Context] filesystems must include home: {sorted(filesystems)}")
        if metadata.has_section("Session Bus Policy"):
            forbidden_bus = [
                bus for bus in metadata.options("Session Bus Policy")
                if bus.lower() == "org.freedesktop.flatpak" or bus.lower().startswith("org.freedesktop.flatpak.")
            ]
            require(not forbidden_bus, f"Flatpak must not request org.freedesktop.Flatpak host-spawn bus access: {forbidden_bus}")
        require(cat("/files/bin/zephyr").startswith(b"#!/"), "Missing Flatpak launcher script /files/bin/zephyr")
        elf_arch(cat("/files/bin/secret-tool"), arch)
        application_image(cat, "/files/lib/zephyr", version, arch, list_app_files=list_app_files)
        desktop = f"/files/share/applications/{APP_ID}.desktop"
        require(b"[Desktop Entry]" in cat(desktop), f"Missing Flatpak desktop entry {desktop}")
        icon = f"/files/share/icons/hicolor/512x512/apps/{APP_ID}.png"
        require(cat(icon).startswith(PNG_MAGIC), f"Missing or invalid Flatpak icon {icon}")
        appstream_version(cat(f"/files/share/metainfo/{APP_ID}.metainfo.xml"), version)


def validate_artifact(path, version, arch, kind):
    version_value(version)
    require(arch in ARCHES and kind in FORMATS, "Unsupported release target")
    require(path.is_file() and not path.is_symlink() and path.stat().st_size > 0, f"Missing/empty/linked artifact: {path}")
    require(path.name == f"Zephyr-{version}-linux-{arch}.{kind}", f"Unexpected artifact name: {path.name}")
    {"AppImage": validate_appimage, "snap": validate_snap, "flatpak": validate_flatpak}[kind](path.resolve(), version, arch)


def release_files(directory, version):
    version_value(version)
    expected = {f"Zephyr-{version}-linux-{arch}.{kind}" for arch in ARCHES for kind in FORMATS}
    actual = {p.name for p in directory.iterdir()} if directory.is_dir() else set()
    require(expected <= actual, f"Incomplete release, missing: {sorted(expected - actual)}")
    require(actual <= expected | {"SHA256SUMS", "BUILD-MANIFEST.txt"}, f"Unexpected release files: {sorted(actual - expected)}")
    paths = [directory / name for name in sorted(expected)]
    require(all(p.is_file() and not p.is_symlink() and p.stat().st_size > 0 for p in paths), "Release contains empty, non-file, or linked packages")
    return paths


def checksum(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_manifest(directory, version):
    files = release_files(directory, version)
    for arch in ARCHES:
        for kind in FORMATS:
            validate_artifact(directory / f"Zephyr-{version}-linux-{arch}.{kind}", version, arch, kind)
    (directory / "BUILD-MANIFEST.txt").write_text("".join(f"{p.name}\n" for p in files))
    (directory / "SHA256SUMS").write_text("".join(f"{checksum(p)}  {p.name}\n" for p in files))


def verify_checksum(path, sums):
    matches = [line.split() for line in sums.read_text().splitlines() if line.split() and line.split()[-1] == path.name]
    require(len(matches) == 1 and len(matches[0]) == 2 and re.fullmatch(r"[0-9a-f]{64}", matches[0][0]), "Missing or duplicate checksum")
    require(matches[0][0] == checksum(path), "Artifact checksum mismatch")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    source = commands.add_parser("source")
    source.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    source.add_argument("--tag")
    artifact = commands.add_parser("artifact")
    artifact.add_argument("path", type=Path)
    artifact.add_argument("--version", required=True)
    artifact.add_argument("--arch", required=True, choices=ARCHES)
    artifact.add_argument("--format", required=True, choices=FORMATS)
    artifact.add_argument("--checksums", type=Path)
    manifest = commands.add_parser("manifest")
    manifest.add_argument("directory", type=Path)
    manifest.add_argument("--version", required=True)
    args = parser.parse_args()
    try:
        if args.command == "source":
            print(source_version(args.root, args.tag))
        elif args.command == "artifact":
            if args.checksums:
                verify_checksum(args.path, args.checksums)
            validate_artifact(args.path, args.version, args.arch, args.format)
            print(f"Validated {args.path}")
        else:
            write_manifest(args.directory, args.version)
            print("Validated all six Linux packages and wrote checksums")
    except (ValueError, OSError, ET.ParseError, configparser.Error, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Release validation failed: {error}\n")


if __name__ == "__main__":
    main()
