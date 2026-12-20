"""Input and artifact checks for the native, prebuilt-image Snap pipeline."""
from pathlib import Path
import re
import shutil
import struct
import argparse
import os
import subprocess
import tempfile
import xml.etree.ElementTree as ET

import yaml

APP_ID = "com.worxbend.zephyr"
APP_PATH = Path("desktopApp/build/compose/binaries/main/app") / APP_ID
ELF_MACHINES = {"amd64": 62, "arm64": 183}
SKIKO_ARCHES = {"amd64": "x64", "arm64": "arm64"}
REQUIRED_RUNTIME_MODULES = frozenset({"java.net.http", "java.prefs", "java.desktop", "jdk.crypto.ec"})
SEMVER_PATTERN = re.compile(r"(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)\.(?:0|[1-9][0-9]*)")
REQUIRED_TUNNELING_OPTION = "java-options=-Djdk.http.auth.tunneling.disabledSchemes="


def check_runtime_modules(path: Path) -> None:
    if not path.is_file():
        raise ValueError(f"Bundled runtime release file is missing: {path}")
    matches = re.findall(r'^MODULES="([^"\n]*)"$', path.read_text(), re.MULTILINE)
    if len(matches) != 1:
        raise ValueError(f"Expected one MODULES entry in {path}")
    modules = set(matches[0].split())
    missing = sorted(REQUIRED_RUNTIME_MODULES - modules)
    if missing:
        raise ValueError(f"Bundled runtime is missing required modules: {', '.join(missing)}")


def check_elf(path: Path, arch: str) -> None:
    with path.open("rb") as stream:
        header = stream.read(20)
    if len(header) < 20 or header[:6] != b"\x7fELF\x02\x01":
        raise ValueError(f"Expected a 64-bit little-endian ELF file: {path}")
    machine = struct.unpack_from("<H", header, 18)[0]
    if machine != ELF_MACHINES[arch]:
        raise ValueError(f"ELF architecture mismatch: {path} has machine {machine}, expected {arch}")


def check_skiko(image: Path, arch: str) -> None:
    expected_name = f"libskiko-linux-{SKIKO_ARCHES[arch]}.so"
    skiko = sorted((image / "lib/app").glob("libskiko-linux-*.so"))
    if [path.name for path in skiko] != [expected_name]:
        raise ValueError(f"Expected exact native Skiko library {expected_name}, found {[p.name for p in skiko]}")
    check_elf(skiko[0], arch)


def check_app_config(image: Path, version: str) -> None:
    config_path = image / "lib/app" / f"{APP_ID}.cfg"
    if not config_path.is_file():
        raise ValueError(f"Application configuration is missing: {config_path}")
    config = config_path.read_text()
    versions = re.findall(r"^java-options=-Djpackage\.app-version=(.+)$", config, re.MULTILINE)
    if versions != [version]:
        raise ValueError(f"Bundled application version mismatch in {config_path}: expected {version!r}, got {versions!r}")
    if REQUIRED_TUNNELING_OPTION not in config.splitlines():
        raise ValueError(f"Bundled application configuration is missing {REQUIRED_TUNNELING_OPTION}")


def check_appstream(path: Path, version: str) -> None:
    if not path.is_file():
        raise ValueError(f"Snap content missing: {path}")
    component = ET.parse(path).getroot()
    if component.findtext("id") != APP_ID:
        raise ValueError(f"Packaged AppStream application ID mismatch: expected {APP_ID!r}, got {component.findtext('id')!r}")
    release = component.find("releases/release")
    if release is None or release.get("version") != version:
        raise ValueError("Packaged AppStream release version mismatch")


def check_no_escaping_symlinks(directory: Path, label: str) -> None:
    try:
        resolved_root = directory.resolve(strict=True)
    except (RuntimeError, OSError) as error:
        raise ValueError(f"Unable to resolve {label} directory {directory}: {error}") from error
    for path in directory.rglob("*"):
        if path.is_symlink():
            try:
                resolved = path.resolve(strict=True)
            except (RuntimeError, OSError) as error:
                raise ValueError(f"{label} symlink cannot be resolved: {path}") from error
            if not resolved.is_relative_to(resolved_root):
                raise ValueError(f"{label} symlink escapes root: {path}")


def prepare(root: Path, destination: Path, arch: str) -> str:
    version = release_version(root)
    image = root / APP_PATH
    launcher = image / "bin" / APP_ID
    if not launcher.is_file():
        raise ValueError("Build :desktopApp:createDistributable first using Corretto 21 on the native Linux architecture")
    if not os.access(launcher, os.X_OK):
        raise ValueError(f"Prebuilt launcher is not executable: {launcher}")
    check_elf(launcher, arch)
    check_elf(image / "lib/runtime/lib/server/libjvm.so", arch)
    check_skiko(image, arch)
    check_runtime_modules(image / "lib/runtime/release")
    check_app_config(image, version)
    packaging_linux = root / "packaging/linux"
    if packaging_linux.is_symlink():
        raise ValueError(f"Packaging metadata directory must not be a symlink: {packaging_linux}")
    check_no_escaping_symlinks(packaging_linux, "Packaging metadata")
    check_appstream(packaging_linux / f"{APP_ID}.metainfo.xml", version)
    jpackage_xml = image / "lib/app/.jpackage.xml"
    if not jpackage_xml.is_file():
        raise ValueError(f"Prebuilt application state is missing: {jpackage_xml}")
    state = ET.parse(jpackage_xml).getroot()
    if state.attrib.get("platform") != "linux" or state.findtext("app-version") != version:
        raise ValueError("Prebuilt application version/platform does not match gradle.properties/Linux")
    check_no_escaping_symlinks(image, "Application")
    shutil.copytree(image, destination / APP_PATH, symlinks=True)
    for relative in (Path("snap/snapcraft.yaml"), Path("gradle.properties")):
        (destination / relative).parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(root / relative, destination / relative)
    shutil.copytree(packaging_linux, destination / "packaging/linux")
    return version


def release_version(root: Path) -> str:
    values = re.findall(r"^zephyrVersion=(.+)$", (root / "gradle.properties").read_text(), re.M)
    if len(values) != 1 or not SEMVER_PATTERN.fullmatch(values[0]):
        raise ValueError("gradle.properties must contain one numeric zephyrVersion=X.Y.Z without leading zeros")
    return values[0]


def check_metadata(metadata: dict, version: str, arch: str) -> None:
    if not isinstance(metadata, dict):
        raise ValueError("Snap metadata must be a YAML mapping")
    expected = {"name": "zephyr", "version": version, "base": "core24",
                "grade": "stable", "confinement": "classic", "architectures": [arch]}
    for key, value in expected.items():
        if metadata.get(key) != value:
            raise ValueError(f"Snap metadata {key}: expected {value!r}, got {metadata.get(key)!r}")
    app = metadata.get("apps", {}).get("zephyr", {})
    if app.get("command") != f"usr/lib/zephyr/bin/{APP_ID}" or app.get("common-id") != APP_ID:
        raise ValueError("Snap application command/common-id mismatch")


def validate(artifact: Path, version: str, arch: str) -> None:
    if not SEMVER_PATTERN.fullmatch(version):
        raise ValueError(f"Expected a numeric version without leading zeros, got {version!r}")
    scratch = Path(
        os.environ.get("TMPDIR")
        or str(Path(os.environ.get("XDG_CACHE_HOME") or (Path.home() / ".cache")) / "zephyr")
    )
    scratch.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="zephyr-snap-check.", dir=scratch) as directory:
        root = Path(directory) / "unpacked"
        subprocess.run(["unsquashfs", "-quiet", "-no-progress", "-d", str(root), str(artifact)], check=True)
        check_metadata(yaml.safe_load((root / "meta/snap.yaml").read_text()), version, arch)
        image = root / "usr/lib/zephyr"
        for relative in (f"bin/{APP_ID}", "lib/runtime/lib/server/libjvm.so", "lib/runtime/lib/libawt_xawt.so"):
            check_elf(image / relative, arch)
        check_runtime_modules(image / "lib/runtime/release")
        if not os.access(image / "bin" / APP_ID, os.X_OK):
            raise ValueError("Snap launcher is not executable")
        if not list((image / "lib/app").glob("desktopApp-*.jar")):
            raise ValueError("Application jar is missing")
        check_skiko(image, arch)
        check_app_config(image, version)
        for relative in ("meta/gui/zephyr.desktop",
                         f"usr/share/applications/{APP_ID}.desktop",
                         f"usr/share/icons/hicolor/scalable/apps/{APP_ID}.svg",
                         f"usr/share/metainfo/{APP_ID}.metainfo.xml", "meta/gui/icon.png",
                         "snap/manifest.yaml", "snap/snapcraft.yaml"):
            if not (root / relative).is_file():
                raise ValueError(f"Snap content missing: {relative}")
        for desktop_rel in ("meta/gui/zephyr.desktop", f"usr/share/applications/{APP_ID}.desktop"):
            if "[Desktop Entry]" not in (root / desktop_rel).read_text():
                raise ValueError(f"Snap desktop entry is invalid: {desktop_rel}")
        check_appstream(root / f"usr/share/metainfo/{APP_ID}.metainfo.xml", version)
        font_config = ET.parse(root / "etc/fonts/fonts.conf").getroot()
        if not any(node.get("prefix") == "relative" and node.text == "../../usr/share/fonts"
                   for node in font_config.findall("dir")):
            raise ValueError("Fontconfig does not include the bundled fallback fonts")
        if not list((root / "usr/share/fonts").rglob("*.ttf")):
            raise ValueError("Bundled fallback fonts are missing")
        manifest = yaml.safe_load((root / "snap/manifest.yaml").read_text())
        if not isinstance(manifest, dict):
            raise ValueError("Snap build manifest must be a YAML mapping")
        packages = manifest.get("parts", {}).get("runtime-dependencies", {}).get("stage-packages", [])
        if not packages or not any(str(package).startswith("libx11-6=") for package in packages):
            raise ValueError("Snap build metadata is missing versioned stage-package dependencies")
        resolved_root = root.resolve()

        def is_bundled_file(path: Path) -> bool:
            try:
                resolved = path.resolve()
            except (RuntimeError, OSError):
                return False
            return resolved.is_relative_to(resolved_root) and resolved.is_file()

        for library in ("libasound.so.2", "libfontconfig.so.1", "libfreetype.so.6", "libGL.so.1", "libX11.so.6"):
            # Only bundled libraries count, not the host's /usr/lib.
            if not any(is_bundled_file(path) for path in (root / "usr/lib").rglob(library)):
                raise ValueError(f"Required bundled dependency is missing: {library}")
    print(f"Validated zephyr {version} {arch}: classic/stable, runtime, native code, desktop assets, dependency manifest")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare_parser = commands.add_parser("prepare")
    prepare_parser.add_argument("root", type=Path)
    prepare_parser.add_argument("destination", type=Path)
    prepare_parser.add_argument("arch", choices=ELF_MACHINES)
    validate_parser = commands.add_parser("validate")
    validate_parser.add_argument("artifact", type=Path)
    validate_parser.add_argument("version")
    validate_parser.add_argument("arch", choices=ELF_MACHINES)
    args = parser.parse_args()
    try:
        if args.command == "prepare":
            print(prepare(args.root, args.destination, args.arch))
        else:
            validate(args.artifact, args.version, args.arch)
    except (ValueError, OSError, ET.ParseError, subprocess.CalledProcessError, yaml.YAMLError, RuntimeError) as error:
        parser.exit(1, f"Snap validation failed: {error}\n")


if __name__ == "__main__":
    main()
