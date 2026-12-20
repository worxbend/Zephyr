#!/usr/bin/env bash
set -Eeuo pipefail

project_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)
fail() { printf 'AppImage: %s\n' "$*" >&2; exit 1; }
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
        appimage_arch=x86_64
        release_arch=amd64
        skiko_arch=x64
        elf_machine='62 0'
        tool_sha256=ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0
        ;;
    aarch64|arm64)
        appimage_arch=aarch64
        release_arch=arm64
        skiko_arch=arm64
        elf_machine='183 0'
        tool_sha256=f0837e7448a0c1e4e650a93bb3e85802546e60654ef287576f46c71c126a9158
        ;;
    *)
        fail "Unsupported AppImage architecture: $(uname -m)"
        ;;
esac

for required_tool in curl dd find install ln mktemp od python3 readlink sha256sum stat; do
    command -v "$required_tool" >/dev/null || fail "Required tool is missing: $required_tool"
done

if [[ ${ZEPHYR_SKIP_GRADLE_BUILD:-0} != 1 ]]; then
    "$project_root/gradlew" -p "$project_root" \
        -PzephyrVersion="$version" \
        :desktopApp:createDistributable \
        --console=plain
fi

# Validate the reused native image before staging or downloading tools.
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

verify_sha256() {
    local file=$1 expected=$2 digest_output actual
    digest_output=$(sha256sum < "$file")
    actual=${digest_output%% *}
    [[ $actual == "$expected" ]]
}

mkdir -p "$project_root/build"
work_dir=$(mktemp -d "$project_root/build/appimage-work.XXXXXX")
tool_tmp=
cleanup() {
    rm -rf -- "$work_dir"
    if [[ -n ${tool_tmp-} ]]; then
        rm -f -- "$tool_tmp"
    fi
}
trap cleanup EXIT

app_dir="$work_dir/Zephyr.AppDir"
mkdir -p \
    "$app_dir/usr/bin" \
    "$app_dir/usr/lib/zephyr" \
    "$app_dir/usr/share/applications" \
    "$app_dir/usr/share/icons/hicolor/scalable/apps" \
    "$app_dir/usr/share/metainfo"

cp -a "$compose_image/." "$app_dir/usr/lib/zephyr/"
install -m 0755 "$project_root/packaging/appimage/AppRun" "$app_dir/AppRun"
install -m 0644 "$project_root/packaging/linux/com.worxbend.zephyr.desktop" \
    "$app_dir/usr/share/applications/com.worxbend.zephyr.desktop"
install -m 0644 "$project_root/packaging/linux/com.worxbend.zephyr.svg" \
    "$app_dir/usr/share/icons/hicolor/scalable/apps/com.worxbend.zephyr.svg"
install -m 0644 "$project_root/packaging/linux/com.worxbend.zephyr.metainfo.xml" \
    "$app_dir/usr/share/metainfo/com.worxbend.zephyr.metainfo.xml"
install -m 0644 "$project_root/packaging/linux/com.worxbend.zephyr.metainfo.xml" \
    "$app_dir/usr/share/metainfo/com.worxbend.zephyr.appdata.xml"
ln -s usr/share/applications/com.worxbend.zephyr.desktop \
    "$app_dir/com.worxbend.zephyr.desktop"
ln -s usr/share/icons/hicolor/scalable/apps/com.worxbend.zephyr.svg \
    "$app_dir/com.worxbend.zephyr.svg"
ln -s com.worxbend.zephyr.svg "$app_dir/.DirIcon"
ln -s ../../AppRun "$app_dir/usr/bin/zephyr"

tool_dir="$project_root/build/appimage-tools"
tool="$tool_dir/appimagetool-$appimage_arch.AppImage"
mkdir -p "$tool_dir"
if [[ ! -f $tool || -L $tool ]] || ! verify_sha256 "$tool" "$tool_sha256"; then
    tool_tmp=$(mktemp "$tool_dir/.appimagetool-$appimage_arch.XXXXXX")
    curl --fail --location --silent --show-error \
        "https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-$appimage_arch.AppImage" \
        --output "$tool_tmp"
    verify_sha256 "$tool_tmp" "$tool_sha256" || fail 'Downloaded appimagetool failed SHA-256 verification.'
    chmod 0755 "$tool_tmp"
    mv -f -- "$tool_tmp" "$tool"
    tool_tmp=
fi
verify_sha256 "$tool" "$tool_sha256" || fail 'Cached appimagetool failed SHA-256 verification.'
chmod 0755 "$tool"

runtime="$work_dir/runtime-$appimage_arch"
# Reuse the type-2 runtime from the checksum-pinned tool itself. Upstream's
# mutable `continuous` runtime release deletes old asset IDs, breaking rebuilds.
runtime_size=$("$tool" --appimage-offset)
[[ $runtime_size =~ ^[1-9][0-9]*$ ]] || fail "Invalid AppImage runtime offset: $runtime_size"
dd if="$tool" of="$runtime" bs=64K count="$runtime_size" iflag=count_bytes status=none
[[ $(stat -c %s "$runtime") -eq "$runtime_size" ]] || fail 'Extracted AppImage runtime size mismatch.'

output_dir="$project_root/dist"
output="$output_dir/Zephyr-$version-linux-$release_arch.AppImage"
staged_output="$work_dir/Zephyr-$version-linux-$release_arch.AppImage"
ARCH="$appimage_arch" "$tool" --appimage-extract-and-run \
    --runtime-file "$runtime" \
    "$app_dir" \
    "$staged_output"
[[ -s $staged_output ]] || fail 'appimagetool did not produce a nonempty AppImage.'
chmod 0755 "$staged_output"
mkdir -p "$output_dir"
mv -f -- "$staged_output" "$output"
printf '%s\n' "$output"
