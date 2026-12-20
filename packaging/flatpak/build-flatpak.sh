#!/usr/bin/env bash
set -Eeuo pipefail

project_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
fail() { printf 'Flatpak: %s\n' "$*" >&2; exit 1; }
[[ $# == 0 ]] || fail 'No arguments expected; set ZEPHYR_VERSION and ZEPHYR_SKIP_GRADLE_BUILD instead.'
[[ $(uname -s) == Linux ]] || fail 'Native Linux builds are required.'
version=${ZEPHYR_VERSION-}
if [[ ! ${ZEPHYR_VERSION+x} ]]; then
    [[ -f $project_root/gradle.properties ]] || fail "gradle.properties is missing: $project_root/gradle.properties"
    version_count=0
    while IFS='=' read -r key value || [[ -n $key ]]; do
        if [[ $key == zephyrVersion ]]; then
            version=$value
            version_count=$((version_count + 1))
        fi
    done < "$project_root/gradle.properties"
    [[ $version_count == 1 ]] || fail "gradle.properties must contain exactly one zephyrVersion entry (found $version_count)."
fi
[[ $version =~ ^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || \
    fail "Expected a numeric major.minor.patch version, got: $version"
case ${ZEPHYR_SKIP_GRADLE_BUILD:-0} in
    0|1) ;;
    *) fail 'ZEPHYR_SKIP_GRADLE_BUILD must be 0 or 1.' ;;
esac

case "$(uname -m)" in
    x86_64)
        flatpak_arch=x86_64
        release_arch=amd64
        skiko_arch=x64
        elf_machine='62 0'
        ;;
    aarch64|arm64)
        flatpak_arch=aarch64
        release_arch=arm64
        skiko_arch=arm64
        elf_machine='183 0'
        ;;
    *)
        fail "Unsupported Flatpak architecture: $(uname -m)"
        ;;
esac

for tool in find flatpak flatpak-builder od python3 readlink; do
    command -v "$tool" >/dev/null || fail "Required tool is missing: $tool"
done

if [[ ${ZEPHYR_SKIP_GRADLE_BUILD:-0} != 1 ]]; then
    "$project_root/gradlew" -p "$project_root" \
        -PzephyrVersion="$version" \
        :desktopApp:createDistributable \
        --console=plain
fi

# Validate the reused native image before touching Flatpak remotes.
compose_image="$project_root/desktopApp/build/compose/binaries/main/app/com.worxbend.zephyr"
launcher="$compose_image/bin/com.worxbend.zephyr"
[[ -x $launcher ]] || fail "Compose application image is missing or not executable: $launcher"
for binary in \
    "$launcher" \
    "$compose_image/lib/runtime/lib/server/libjvm.so" \
    "$compose_image/lib/app/libskiko-linux-$skiko_arch.so"
do
    [[ -s $binary ]] || fail "Compose image is incomplete: $binary"
    read -r -a header <<< "$(od -An -v -tu1 -N6 "$binary")"
    [[ ${header[*]} == '127 69 76 70 2 1' ]] || fail "Not a little-endian ELF64 binary: $binary"
    read -r -a machine <<< "$(od -An -v -tu1 -j18 -N2 "$binary")"
    [[ ${machine[*]} == "$elf_machine" ]] || fail "Image architecture does not match native $release_arch: $binary"
done

expected_skiko="$compose_image/lib/app/libskiko-linux-$skiko_arch.so"
skiko_libs=()
while IFS= read -r -d '' skiko_path; do
    skiko_libs+=("$skiko_path")
done < <(find "$compose_image/lib/app" -name 'libskiko-linux-*.so' -print0)
[[ ${#skiko_libs[@]} == 1 && ${skiko_libs[0]} == "$expected_skiko" ]] || \
    fail "Expected exact native Skiko library $expected_skiko (found ${#skiko_libs[@]} matching libskiko-linux-*.so)."

config="$compose_image/lib/app/com.worxbend.zephyr.cfg"
[[ -f $config ]] || fail "Compose application configuration is missing: $config"
image_version=
version_matches=0
tunneling_option_found=0
while IFS= read -r line || [[ -n $line ]]; do
    case $line in
        java-options=-Djpackage.app-version=*)
            image_version=${line#java-options=-Djpackage.app-version=}
            version_matches=$((version_matches + 1))
            ;;
        'java-options=-Djdk.http.auth.tunneling.disabledSchemes=')
            tunneling_option_found=1
            ;;
    esac
done < "$config"
[[ $version_matches == 1 && $image_version == "$version" ]] || \
    fail "Compose image version '$image_version' does not match requested '$version'."
[[ $tunneling_option_found == 1 ]] || \
    fail "Compose application configuration is missing java-options=-Djdk.http.auth.tunneling.disabledSchemes=: $config"

runtime_release="$compose_image/lib/runtime/release"
[[ -f $runtime_release ]] || fail "Bundled runtime release file is missing: $runtime_release"
runtime_modules=
modules_matches=0
while IFS= read -r line || [[ -n $line ]]; do
    if [[ $line =~ ^MODULES=\"([^\"]*)\"$ ]]; then
        runtime_modules=${BASH_REMATCH[1]}
        modules_matches=$((modules_matches + 1))
    fi
done < "$runtime_release"
[[ $modules_matches == 1 ]] || fail "Expected one MODULES entry in bundled runtime release: $runtime_release"
for required_module in java.net.http java.prefs java.desktop jdk.crypto.ec; do
    case " $runtime_modules " in
        *" $required_module "*) ;;
        *) fail "Bundled runtime is missing required module '$required_module': $runtime_release" ;;
    esac
done

resolved_image=$(readlink -f -- "$compose_image")
while IFS= read -r -d '' symlink; do
    target=$(readlink -f -- "$symlink" || true)
    [[ -n $target && ( $target == "$resolved_image" || $target == "$resolved_image/"* ) ]] || \
        fail "Compose image symlink escapes image root: $symlink"
done < <(find "$compose_image" -type l -print0)

metainfo="$project_root/packaging/linux/com.worxbend.zephyr.metainfo.xml"
[[ -f $metainfo ]] || fail "AppStream metadata is missing: $metainfo"
metainfo_version=$(python3 - "$metainfo" <<'PY'
import sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except ET.ParseError:
    sys.exit(2)
if root.findtext("id") != "com.worxbend.zephyr":
    sys.exit(3)
release = root.find("releases/release")
if release is None or not release.get("version"):
    sys.exit(4)
print(release.get("version"))
PY
) || fail "AppStream metadata is invalid or missing a release entry: $metainfo"
[[ $metainfo_version == "$version" ]] || \
    fail "AppStream latest release version '$metainfo_version' does not match requested '$version': $metainfo"

runtime_repo=https://dl.flathub.org/repo/flathub.flatpakrepo
flatpak remote-add --user --if-not-exists flathub "$runtime_repo"

build_root="$project_root/build/flatpak/$flatpak_arch"
build_dir="$build_root/build-dir"
repo_dir="$build_root/repo"
rm -rf -- "$build_dir" "$repo_dir"
mkdir -p "$build_root" "$project_root/dist"

flatpak-builder \
    --arch="$flatpak_arch" \
    --force-clean \
    --user \
    --assumeyes \
    --state-dir="$build_root/state" \
    --install-deps-from=flathub \
    --repo="$repo_dir" \
    "$build_dir" \
    "$project_root/packaging/flatpak/com.worxbend.zephyr.yml"

output="$project_root/dist/Zephyr-$version-linux-$release_arch.flatpak"
bundle="$build_root/Zephyr-$version-linux-$release_arch.flatpak"
rm -f -- "$bundle"
flatpak build-bundle \
    --arch="$flatpak_arch" \
    --runtime-repo="$runtime_repo" \
    "$repo_dir" \
    "$bundle" \
    com.worxbend.zephyr master
[[ -s $bundle ]] || fail 'flatpak build-bundle did not produce a nonempty bundle.'
mv -f -- "$bundle" "$output"
printf '%s\n' "$output"
