# Zephyr Native SDKMAN Core — Compatibility & Protocol Specification

Status: **Authoritative Specification (v1)**  
Date: `2026-12-20`

This document defines the exact remote protocol, native hook normalization,
filesystem layout, and interoperability contracts enforced by Zephyr's pure-Kotlin
SDKMAN core. It replaces Bash / `sdkman-init.sh` subprocess execution with a
self-contained Kotlin implementation while remaining 100% interoperable with
`$SDKMAN_DIR` installations managed by `sdkman-cli` and `sdkman-cli-native`.

---

## 1. Upstream Oracle Provenance

All protocol behaviors, endpoints, headers, hooks, and filesystem invariants
below were verified against the pinned upstream repositories under
`https://github.com/sdkman` and live read-only probes against
`https://api.sdkman.io/2` on `2026-12-20`:

| Repository | Pinned Commit SHA | Role as Oracle |
| --- | --- | --- |
| `sdkman/sdkman-cli` | `d8d9332be7ef63227d6d14c5a8f963859819c08d` | Bash CLI reference (`sdkman-init.sh`, `sdkman-install.sh`, `sdkman-uninstall.sh`, `sdkman-default.sh`, `sdkman-list.sh`, `sdkman-update.sh`, `sdkman-availability.sh`, `sdkman-env.sh`, `sdkman-path-helpers.sh`, `sdkman-utils.sh`) |
| `sdkman/sdkman-cli-native` | `5197f0bdf959975452c5849a53db3af8be4c957d` | Rust native CLI (`lib.rs`, `default.rs`, `uninstall.rs`, `current.rs`, `home.rs`, `version.rs`) |
| `sdkman/sdkman-broker-2` | `928b59b9091e18dfdd36c2f3ea02cdf684d153ec` | Download redirect broker (`DownloadRoutes.kt`, `CandidateDownloadServiceImpl.kt`, `ArchiveType.kt`, `DownloadInfo.kt`) |
| `sdkman/sdkman-candidates` | `d71bf5650ecbf09f2ecb2741719e641d85de8323` | Candidates metadata & list API (`routes`, `CandidatesController`, `CandidatesListController`, `DefaultController`, `ValidationController`, `VersionsController`, `JavaListController`, `HealthController`) |
| `sdkman/sdkman-hooks` | `075e9f52b283b62d55f456d2e33dce5bf3dcd13b` | Exhaustive catalog of pre/post/relocate hooks (`HooksController.scala`, `domain.scala`, `app/views/*.scala.txt`) |
| `sdkman/sdkman-state` | `faca450f7edb58b1488fbfbd3cea216ab053bcaf` | Version grammar rules (`specs/020-semverish_open_ended_core.md`, `specs/022-non_java_version_rules.md`) |

> **Hermetic build guarantee:** Live network endpoints were probed only during
> this specification pass. Automated builds and `./gradlew check` never make
> live network requests; all protocol tests replay captured fixtures against a
> local loopback HTTP server.

---

## 2. Remote API v2 Contract (`https://api.sdkman.io/2`)

Default API base URLs (overridable in tests or explicit configuration):
- `SDKMAN_CANDIDATES_API`: `https://api.sdkman.io/2`
- `SDKMAN_BROKER_API`: `https://api.sdkman.io/2/broker`

### 2.1 Platform Identifier Resolution

Platform IDs follow `sdkman-hooks/app/views/includes/infer_platform.scala.txt`
and `sdkman-hooks/app/domain/domain.scala`:

| OS (`os.name`) | Architecture (`os.arch`) | SDKMAN Platform ID |
| --- | --- | --- |
| Linux | `amd64` / `x86_64` | `linuxx64` |
| Linux | `aarch64` / `arm64` | `linuxarm64` |
| Linux | `i386` / `i686` / `x86` | `linuxx32` |
| Linux | `arm` / `armv6l` / `armv7l` / `armv8l` | `linuxarm32hf` (host JVM default; `linuxarm32sf` is also recognized as a valid platform ID / `var/platform` override for 32-bit ARM soft-float) |
| macOS / Darwin | `amd64` / `x86_64` | `darwinx64` |
| macOS / Darwin | `aarch64` / `arm64` | `darwinarm64` (or `darwinx64` when `sdkman_rosetta2_compatible=true`) |
| Windows | `amd64` / `x86_64` | `windowsx64` |
| Other | Any | `exotic` |

Resolution precedence (`SdkmanPlatform.resolveForHome`):
1. If `$SDKMAN_DIR/var` is a real non-symlink directory and `$SDKMAN_DIR/var/platform`
   exists as a regular non-symlink file (bounded to 128 bytes via
   `AtomicDocumentStore`) containing a valid known platform token (trimmed, ASCII
   lowercase, including `linuxarm32sf` and legacy aliases `linux`/`linux64`,
   `darwin`, and `cygwin*`/`mingw64*`/`msys*`), honor it — **except** that when
   `var/platform` resolves to `darwinarm64` and `etc/config` sets
   `sdkman_rosetta2_compatible=true`, `sdkman_rosetta2_compatible=true` takes
   precedence and resolves the effective platform to `darwinx64`.
2. Otherwise infer from the host JVM `os.name` / `os.arch` and `etc/config`
   `sdkman_rosetta2_compatible`.

### 2.2 Endpoints & Wire Semantics

| Purpose | HTTP Method & Path | Observed Response Contract |
| --- | --- | --- |
| Health / Connectivity | `GET /2/healthcheck` | `200 OK`, plain text non-empty body (currently `000000000000000000000000`). Empty body or response containing HTML (`<html` / `html`, case-insensitive) indicates captive portal / proxy interception or unreachable service (`sdkman-availability.sh`). Note: `/2/alive` returns `404` on the public edge and must not be used. |
| Candidate IDs (CSV) | `GET /2/candidates/all` | `200 OK`, `text/plain; charset=UTF-8`, comma-separated candidate identifiers in State API order (e.g. `activemq,ant,...,java,...,kotlin,...,znai`). Written verbatim to `$SDKMAN_DIR/var/candidates`. Reject empty or HTML responses. |
| Candidate Catalog (Rich) | `GET /2/candidates/list` | `200 OK`, `text/plain; charset=UTF-8`, formatted sections delimited by `---...---`, containing header `<Display Name> (<DefaultVersion>) <WebsiteURL>`, description paragraphs, and `$ sdk install <id>` footer. This is the only public endpoint exposing candidate descriptions and websites. |
| Default Version | `GET /2/candidates/default/{candidate}` | `200 OK`, `text/plain`, single default version identifier (e.g. `25.0.5.1+2-tem` for `java`). `400 Bad Request` if candidate has no default or is unknown. |
| Version Validation | `GET /2/candidates/validate/{candidate}/{version}/{platform}` | `200 OK`, `text/plain`, literal body `valid` or `invalid`. Note: `version` must be URL-path-encoded (especially `+` as `%2B`). |
| Candidate Versions (CSV) | `GET /2/candidates/{candidate}/{platform}/versions/all` | `200 OK`, `text/plain`, comma-separated visible version identifiers (both `UNIVERSAL` and platform-specific). |
| Candidate Versions (Formatted) | `GET /2/candidates/{candidate}/{platform}/versions/list?current={enc}&installed={enc}` | `200 OK`, `text/plain`. For `java`, renders the official `Vendor \| Use \| Version \| Identifier` table (mapping vendor codes like `tem`, `amzn`, `graal`, `zulu`, `librca`, `sapmchn`, `sem`, `ms`, `jbr`, `kona`, `bisheng`, `albba`, `mandrel`, `nik`, `open`, `oracle`, `gln`, `trava` to canonical display labels). Query values MUST encode `+` as `%2B` (otherwise Play query binding folds `+` to space). |
| Artifact Download Broker | `GET /2/broker/download/{candidate}/{version}/{platform}` | **GET only** (`HEAD` returns `404` on `sdkman-broker-2`). Returns `302 Found` with: `Location` (vendor artifact URL), `X-Sdkman-ArchiveType` (`zip`, `tar.gz`, `tar.bz2`, `xz`), and zero or more `X-Sdkman-Checksum-<ALGORITHM>` headers (e.g. `X-Sdkman-Checksum-MD5`, `X-Sdkman-Checksum-SHA-1`, `X-Sdkman-Checksum-SHA-256`, `X-Sdkman-Checksum-SHA-512`). Returns `400`/`404` on invalid platform or missing version. |

### 2.3 Version & Candidate Identifier Grammar

Grounded in `sdkman-state` specs `020` and `022`, `sdkman-candidates/ValidationController`,
and live catalog data (e.g. `25.0.5.1+2-tem`, `26.0.2.0+11.1-amzn`, `11.0.33.0-fx+10-zulu`, `swan-lake-p3`):
- Candidate IDs: `[a-z0-9][a-z0-9-]*`, max 128 chars.
- Version identifiers: `[A-Za-z0-9][A-Za-z0-9._+-]*`, max 256 chars, case-insensitively excluding `"current"`, rejecting any path separator (`/`, `\`), `..` segments, trailing `.` characters, or control characters.
- Note on non-numeric versions: some candidates publish symbolic or alphanumeric version identifiers (e.g. `swan-lake-p3`, `latest`, `head`). Version validation and list parsing must not artificially drop valid upstream identifiers solely for lacking a digit while still rejecting table chrome, separators, and unsafe tokens.
- For `java`, the vendor suffix is the substring after the **last** `-` (e.g. `25.0.5.1+2-tem` → version `25.0.5.1+2`, vendor `tem`). For all other candidates, `-` is part of the version string itself.

### 2.4 HTTP Transport, Proxy, Redirect & Security Contract

1. **Two-phase broker download:** Issue `GET /2/broker/download/{candidate}/{version}/{platform}` with automatic redirects **disabled** so Zephyr captures `Location`, `X-Sdkman-ArchiveType`, and every `X-Sdkman-Checksum-*` header from the broker response before following the vendor redirect URL.
2. **Header persistence:** Persist captured `X-Sdkman-*` headers into `$SDKMAN_DIR/var/metadata/{candidate}-{version}.headers` atomically, matching `sdkman-install.sh`.
3. **Archive type resolution:** Prefer `X-Sdkman-ArchiveType` from the broker response; if absent, infer from the final redirect URL / `Content-Disposition` filename (`.zip` → `zip`, `.tar.gz` / `.tgz` → `tar.gz`). Supported native extraction formats: `zip` and `tar.gz` (`tgz`). Unsupported formats (`tar.bz2`, `xz`, unknown) **fail closed** with an explicit actionable error.
4. **Redirect safety:**
   - Bound redirect hops (max 10).
   - Require `https://` for production endpoints and redirect targets (allow `http://127.0.0.1` / `http://[::1]` / `http://localhost` only when an explicit loopback/test base URL is injected).
   - Never forward sensitive authorization headers across origins; proxy authentication applies only to the configured proxy host via `ProxyEnvironmentProvider`.
5. **Timeouts, retries, and cancellation:**
   - Honor `sdkman_curl_connect_timeout` (default 7s) and `sdkman_curl_max_time` (default 10s for metadata probes; longer bounded streaming timeout for large binary downloads).
   - Check cooperative coroutine cancellation between read chunks; abort streams and delete partial temp files immediately on cancellation.
   - Bound metadata HTTP responses (max 8 MiB) and artifact downloads (configurable safety cap, default 2 GiB).
6. **TLS security:** Never silently disable TLS certificate verification. If `etc/config` sets `sdkman_insecure_ssl=true`, Zephyr refuses insecure TLS downgrade by default and logs a warning (deliberate security hardening over Bash `curl --insecure`).
7. **Redaction:** Proxy credentials, `Proxy-Authorization` headers, user home paths, and query/URL userinfo must never appear in logs, receipts, diagnostics, or exceptions.

---

## 3. Native Hook Normalization Contract (Zero Remote Shell Execution)

Zephyr **never** downloads, sources, or executes remote shell scripts from
`/2/hooks/...`. Instead, every transformation defined in upstream `sdkman-hooks`
(`HooksController.scala`, commit `075e9f52b283b62d55f456d2e33dce5bf3dcd13b`) is
cataloged and implemented natively in Kotlin:

| Upstream Hook Template | Matching Condition | Upstream Shell Action | Native Kotlin Equivalent |
| --- | --- | --- | --- |
| `default_pre` | All `(Pre, *, *, *, *)` | Debug log no-op | No-op |
| `default_post_zip` | Most candidates (`.zip`) | Move `.bin` to `.zip`, then `unzip` and unwrap single top-level directory | Extract `.zip` safely into staging dir; unwrap single top-level directory |
| `default_post_tarball` | `contrib` (non-Win), `flink`, `spark`, `hadoop`, `jextract`, Java 9/10 OpenJDK Win | `tar zxf` into `tmp/out`, re-zip, then `unzip` and unwrap single top-level directory | Extract `.tar.gz` directly into staging dir (skipping redundant re-zip); unwrap single top-level directory |
| `java_post_linux_tarball` | `(Post, java, *, Linux*)` | `tar zxf` into `tmp/out`, re-zip, then `unzip` and unwrap single top-level directory | Extract `.tar.gz` directly into staging dir; unwrap single top-level directory |
| `java_post_osx_tarball` | `(Post, java, *, MacX64 \| MacARM64)` | `tar zxf`; if `*/Contents/Home` exists, promote `Contents/Home` as the candidate root; otherwise promote single top-level directory | Extract `.tar.gz` directly; if extracted root contains `<dir>/Contents/Home` (macOS `.jdk` bundle), promote `Contents/Home` as candidate version root; otherwise unwrap single top-level directory |
| `jmc_post_unix_tarball` / `jmc_post_win_zip` / `jmc_relocate_*` | `(Post \| Relocate, jmc, *, *)` | Extract archive (unwrapping single root for `zulu`, keeping flat root for others), create `bin/jmc` relative symlink pointing to `../<vendor-executable>` (`Azul Mission Control/zmc`, `Azul Mission Control.app/Contents/MacOS/zmc`, `JDK Mission Control/jmc`, etc.) | Extract archive; unwrap single top-level directory if `zulu` (or single-root bundle); create `bin/jmc` relative symlink to the verified existing vendor executable inside the staged tree (validating containment before symlinking) |

> **Fail-closed invariant:** After extraction and normalization, verify that the
> resulting staged candidate directory is non-empty and resides strictly inside
> the staging root before promoting it to `$SDKMAN_DIR/candidates/<candidate>/<version>`.

---

## 4. Filesystem Layer & `$SDKMAN_DIR` Interop Contract

### 4.1 Directory Layout

Zephyr maintains exact parity with the standard `$SDKMAN_DIR` tree (default `$HOME/.sdkman` or configured custom home):

```text
$SDKMAN_DIR/
├── candidates/
│   └── <candidate>/
│       ├── <version>/          # Installed SDK directory (never a symlink for managed installs)
│       └── current -> <version> # Relative symlink to the default version directory name
├── etc/
│   └── config                  # Key=value SDKMAN configuration file
├── ext/                        # User extensions (preserved untouched)
├── tmp/
│   └── stage/
│       ├── op-<uuid>/          # Per-operation isolated download & extraction staging root
│       │   ├── <c>-<v>.bin     # In-flight downloaded archive (deleted in finally)
│       │   └── extract/        # Isolated archive extraction and hook-normalization root
│       └── uninstall-<uuid>/   # Staged version directory moved prior to no-follow deletion
└── var/
    ├── candidates              # Comma-separated candidate IDs from /2/candidates/all
    ├── delay_upgrade           # Marker file preserved for CLI interop
    ├── metadata/
    │   └── <c>-<v>.headers     # Filtered X-Sdkman-* headers from broker download
    ├── platform                # Platform ID (e.g. linuxx64)
    └── version                 # Present if sdkman-cli is also installed (read-only)
```

Transient sibling temp files (`candidates/<candidate>/.current.<uuid>.tmp` and
`.zephyr-sdkman-*.tmp` under `var/`, `var/metadata/`, and `etc/`) and any
abandoned `tmp/stage/op-*` or `tmp/stage/uninstall-*` directories left by a
prior interrupted process are cleaned by `SdkmanFilesystemManager.recoverAbandonedArtifacts`
under single-operation ownership without following symbolic links.

### 4.2 Dual-Mode Interoperability & Standalone Bootstrap

1. **Coexisting CLI mode:** When `$SDKMAN_DIR` already contains an existing
   `sdkman-cli` / `sdkman-cli-native` installation, Zephyr reads and mutates
   `candidates/`, `current` symlinks, `var/candidates`, `var/metadata/`, and
   `etc/config` in full compliance with CLI expectations, leaving `bin/`, `src/`,
   `libexec/`, `contrib/`, and `ext/` completely untouched.
2. **Standalone Zephyr mode & Home Trust Boundary:** Zephyr does **not**
   require `bin/sdkman-init.sh` or Bash `sdkman-cli` to be installed.
   - **`JvmSdkmanRepository` (`locateHome()` / `detect()`):** Canonicalizes the
     configured/ambient `$SDKMAN_DIR` home path once (`fileSystem.canonicalize`),
     allowing a trusted home-level or ancestor symlink alias (for example a
     symlinked user-home ancestor or `~/.sdkman` symlink pointing to a real
     directory) to resolve to its canonical directory. `detect()` fails closed
     (`isInstalled = false` with an explicit missing/unsafe/unreadable reason)
     on dangling or non-directory home symlinks (or any home path whose
     `canonicalize(home) != home`), on any symlink or non-directory **below**
     canonical `$SDKMAN_DIR` (`candidates/` or any present optional core
     directory `etc`, `var`, `tmp`, `bin`, `src`, `var/metadata`, `tmp/stage`),
     on a symlinked or non-regular `bin/sdkman-init.sh` (when present), or on
     inspection I/O errors.
   - **`validateNativeSdkmanHome()` and `SdkmanFilesystemManager`:** Enforce
     direct non-symlink directory checks on the supplied `$SDKMAN_DIR` path
     itself in addition to rejecting symlinks below `$SDKMAN_DIR`:
     - `validateNativeSdkmanHome()` (used when selecting/saving a custom
       SDKMAN home in Settings) requires an absolute, existing, real
       non-symlink directory containing a non-symlink `candidates/` directory,
       real non-symlink directories for every present optional core directory
       (`etc`, `var`, `tmp`, `bin`, `src`, `var/metadata`, `tmp/stage`), and a
       regular non-symlink `bin/sdkman-init.sh` if present.
     - `SdkmanFilesystemManager.bootstrapStandaloneHome()` rejects a symlinked
       or non-directory `$SDKMAN_DIR` before creating `candidates/`, `etc/`,
       `ext/`, `tmp/`, `var/`, `var/metadata/`, and default `etc/config` and
       `var/platform`.
     - `SdkmanFilesystemManager.requireCanonicalHome()` (used by
       `ensureRuntimeLayout()` and mutating filesystem operations after
       `JvmSdkmanRepository` canonicalization) requires a real non-symlink
       directory whose `toRealPath()` matches its normalized path, while
       `ensureRuntimeLayout()` creates missing runtime directories/defaults and
       leaves `ext/`, `bin/`, `src/`, `libexec/`, and `contrib/` untouched.

### 4.3 Atomic Install, Checksum, Extraction & Promotion Pipeline

1. **Pre-flight & Trust Boundary:** Canonicalize `$SDKMAN_DIR` once; verify
   `candidates/` and `candidates/<candidate>` (if present) contain no symlinks
   below `$SDKMAN_DIR`. If `candidates/<candidate>/<version>` already exists as
   a directory, treat install as already-installed (idempotent success, matching
   `sdkman-install.sh`).
2. **Remote Validation:** Query `GET /2/candidates/validate/{candidate}/{version}/{platform}`
   and require exact `valid` response.
3. **Broker Resolution & Download:** Query `GET /2/broker/download/{candidate}/{version}/{platform}`
   (no auto-redirect), capture `Location`, `X-Sdkman-ArchiveType`, and
   `X-Sdkman-Checksum-*`, create the isolated per-operation staging directory
   `$SDKMAN_DIR/tmp/stage/op-<uuid>/`, stream the artifact directly to
   `$SDKMAN_DIR/tmp/stage/op-<uuid>/<c>-<v>.bin`, and flush.
4. **Checksum Verification:** When `sdkman_checksum_enable` is `true` (the
   default) and the broker returned one or more `X-Sdkman-Checksum-*` headers,
   compute the matching cryptographic digest (`SHA-512`, `SHA-256`, `SHA-1`,
   `MD5`) over the downloaded archive bytes. On any mismatch or unrecognized
   checksum algorithm format, delete the staging directory immediately in
   `finally` and fail closed.
   *(Note: Checksums are verified against the downloaded broker archive itself,
   fixing the CLI quirk where re-zipping tarballs mutated bytes before checksums.)*
5. **Hardened Extraction:** Extract `.zip` or `.tar.gz`/`.tgz` into the
   isolated per-operation extraction directory
   `$SDKMAN_DIR/tmp/stage/op-<uuid>/extract`:
   - Reject absolute paths, drive prefixes, `..` traversal segments, NUL bytes,
     or any resolved entry escaping the extraction root (zip-slip).
   - Reject symlink entries whose targets escape the extraction root or point
     to absolute paths; preserve valid internal relative symlinks (common in JDKs
     and native libs) safely.
   - Enforce maximum entry count (default `100_000`) and maximum total
     uncompressed bytes (default `4 GiB`) to defend against zip/gzip bombs.
   - Preserve POSIX file permissions / executable mode bits (`bin/*`, shared
     libraries) from tar headers and zip external file attributes (falling back
     to ensuring files under `bin/` are executable when an archive omits POSIX
     mode bits).
6. **Native Hook Normalization:** Apply Section 3 layout normalization in place
   inside the per-operation extract root `$SDKMAN_DIR/tmp/stage/op-<uuid>/extract`
   (`SdkmanHookNormalizer.normalize`), resolving the normalized candidate root
   directory (unwrapping a single top-level directory, macOS `.jdk/Contents/Home`,
   or JMC layout + `bin/jmc` relative symlink) and verifying strict non-symlink
   path containment, non-emptiness, and full symlink-tree containment within
   that root before promotion.
7. **Atomic Promotion (`promoteStagedVersion`):** Ensure
   `$SDKMAN_DIR/candidates/<candidate>` exists (verified safe directory), verify
   that the normalized source path resides strictly inside canonical
   `$SDKMAN_DIR/tmp/stage` without traversing symlinks, and move the normalized
   directory to `$SDKMAN_DIR/candidates/<candidate>/<version>` via
   `Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)`. If the
   underlying filesystem throws `AtomicMoveNotSupportedException`,
   `promoteStagedVersion` intentionally falls back to `Files.move(source, destination)`
   so installs remain functional on filesystems without atomic directory rename.
   Persist `var/metadata/<c>-<v>.headers` atomically. Clean up the entire
   `$SDKMAN_DIR/tmp/stage/op-<uuid>/` directory (including `<c>-<v>.bin` and
   `extract/`) in `finally` under `NonCancellable` (including on exception or
   coroutine cancellation).
8. **Default Selection (`setDefault` / `setDefaultLink`):** Match
   `sdkman-path-helpers.sh` and `sdkman-cli-native/src/bin/default.rs`:
   - Verify `candidates/<candidate>/<version>` exists as an ordinary non-symlink
     directory and `candidates/<candidate>/current` (if present) is a symlink.
   - Create a sibling temporary relative symlink
     `candidates/<candidate>/.current.<uuid>.tmp -> <version>` and move it onto
     `candidates/<candidate>/current` with
     `Files.move(tempLink, currentLink, ATOMIC_MOVE, REPLACE_EXISTING)`
     (ensuring readers never observe a missing `current` window on atomic-move
     filesystems). If the underlying filesystem throws
     `AtomicMoveNotSupportedException`, `setDefaultLink` intentionally falls
     back to `Files.move(tempLink, currentLink, REPLACE_EXISTING)` and cleans up
     `tempLink` on any failure. The symlink target MUST be the relative version
     name (`<version>`), matching `ln -s "${version}" .../current`.

### 4.4 Safe Uninstall Semantics

1. Reject uninstall of protected versions (revalidating `ProtectedVersionStore`
   at the adapter boundary) and active default versions unless
   `removeCurrentIfPointingToVersion` is explicitly enabled.
2. Verify canonical trust boundary below `$SDKMAN_DIR/candidates/<candidate>`
   and confirm `candidates/<candidate>/<version>` is a non-symlink directory
   (treating an already-absent version as an idempotent no-op).
3. Stage removal atomically via `stageUninstallVersion`:
   - Inspect `candidates/<candidate>/current` (rejecting non-symlink entries)
     and record its raw symlink target if it resolves to `<version>`.
   - Validate/create safe `tmp/` and `tmp/stage/` directories **before**
     unlinking `current`, ensuring staging prerequisites cannot fail after
     mutating `current`.
   - Ensure owner-writable POSIX permissions on `<version>` if needed, then
     unlink `current` (if permitted and pointing to `<version>`, never following
     `current` into `<version>`).
   - Move `candidates/<candidate>/<version>` to
     `$SDKMAN_DIR/tmp/stage/uninstall-<uuid>` (attempting `ATOMIC_MOVE` with the
     same intentional `AtomicMoveNotSupportedException` fallback to `Files.move`).
     If moving the version directory fails after `current` was unlinked, roll
     back by recreating `candidates/<candidate>/current` pointing to its prior
     raw target (attaching any rollback failure as a suppressed exception) and
     rethrow.
4. Recursively delete `$SDKMAN_DIR/tmp/stage/uninstall-<uuid>` using no-follow
   traversal (`deleteDirectoryNoFollow` with `LinkOption.NOFOLLOW_LINKS`,
   restoring owner-writable directory permissions before descending), ensuring
   symlinks inside the version tree are unlinked rather than traversed
   externally. Any interrupted `tmp/stage/uninstall-*` directory is cleaned on
   subsequent `recoverAbandonedArtifacts` sweeps.
5. Note: `cleanLocalOnly` enforces both protected-version and current-default
   guards before removing each version.

### 4.5 `etc/config` & `.sdkmanrc` Contracts

- **`etc/config`:** Simple `key=value` lines; `#` comments and blank lines
  allowed; preserve unknown keys and comments when updating; bounded reads
  (max 1 MiB) and atomic sibling-temp writes. Default keys when bootstrapping
  match `install_stable.scala.txt`:
  `sdkman_auto_answer=false`, `sdkman_auto_complete=true`,
  `sdkman_auto_env=false`, `sdkman_beta_channel=false`,
  `sdkman_checksum_enable=true`, `sdkman_colour_enable=true`,
  `sdkman_curl_connect_timeout=7`, `sdkman_curl_max_time=10`,
  `sdkman_debug_mode=false`, `sdkman_healthcheck_enable=true`,
  `sdkman_insecure_ssl=false`, `sdkman_native_enable=true`,
  `sdkman_selfupdate_feature=true`.
- **`.sdkmanrc`:** Skip blank lines and full-line `#` comments (after trimming
  surrounding whitespace), split `candidate=version` on the first `=` and trim
  surrounding whitespace around each side, and validate both fields against the
  §2.3 identifier grammar (`isValidSdkmanCandidateName` and
  `isValidSdkmanVersion`). Malformed lines (missing `=`), inline `#` comments,
  leading `-` identifiers, `current` (case-insensitive), unsafe/invalid tokens,
  and duplicate candidate keys are excluded and reported with line-specific
  warnings.

### 4.6 Native Terminal Activation (`JvmTerminalLauncher`)

Because `$SDKMAN_DIR/bin/sdkman-init.sh` is no longer required:
- Activated terminals validate `$SDKMAN_DIR` safety via canonical directory
  inspection (no longer requiring `bin/sdkman-init.sh` to exist) and verify
  that each target `candidates/<candidate>/<version>` directory exists.
- The launched shell directly exports `SDKMAN_DIR`, exports
  `<UPPERCASE_CANDIDATE>_HOME=$SDKMAN_DIR/candidates/<candidate>/<version>`,
  and prepends `$SDKMAN_DIR/candidates/<candidate>/<version>/bin` (or the
  version root if no `bin/` exists) to `PATH` — matching
  `sdkman-path-helpers.sh` identically without sourcing `sdkman-init.sh`.

---

## 5. Disposition of `cliVersion`, `selfUpdate`, and `ACTION_CONTRACT.md` v1

Now that Zephyr owns the SDKMAN core natively in Kotlin:

1. **`cliVersion()`:** Never spawns `bash` or `sdk version`. Reads
   `$SDKMAN_DIR/var/version` (bounded, non-symlink) if a coexisting CLI install
   is present and reports e.g. `"Zephyr Native Core (SDKMAN API v2; CLI 5.19.0)"`,
   or `"Zephyr Native Core (SDKMAN API v2)"` in standalone mode.
2. **`selfUpdate()` and `zephyr.review.check-sdkman-updates` (`ACTION_CONTRACT.md` v1):**
   - Retain the stable v1 action ID `zephyr.review.check-sdkman-updates` and its
     review-confirmation gate so existing integrations remain 100% compatible.
   - Instead of invoking `sdk selfupdate` (which downloads and executes remote
     shell scripts), `selfUpdate()` verifies the native `$SDKMAN_DIR` layout,
     probes API connectivity, and refreshes `$SDKMAN_DIR/var/candidates`
     metadata. On success it returns `SdkmanSelfUpdateStatus.UpToDate` with an
     explicit message explaining that Zephyr uses its built-in pure-Kotlin
     SDKMAN core (no external shell CLI self-update required). On network or
     filesystem failure it returns `SdkmanSelfUpdateStatus.Failed` with honest
     diagnostics (resolving the prior `Failed`/`Indeterminate` misclassification
     ambiguity).

---

## 6. Explicit Non-Goals & Deliberate Divergences

| Area | Upstream `sdkman-cli` Behavior | Zephyr Native Core Behavior (Intentional) |
| --- | --- | --- |
| Remote hooks | Downloads and `source`s Bash scripts from `/2/hooks/...` | Replicates all known `sdkman-hooks` transformations natively in Kotlin; never executes remote shell code. |
| `sdkman_insecure_ssl=true` | Passes `--insecure` to `curl` | Refuses insecure TLS downgrade; always verifies TLS certificates in production. |
| Checksum verification | Runs `shasum`/`md5sum` after re-zipping hooks | Verifies broker `X-Sdkman-Checksum-*` digests natively via JCA `MessageDigest` directly on the downloaded artifact bytes before extraction. |
| Archive formats | Shells out to `unzip` / `tar` / `zip` | Pure-JVM/Kotlin hardened streaming extractors for `.zip` and `.tar.gz`/`.tgz` with zip-slip, symlink-escape, and zip-bomb bounds; fails closed on unsupported formats (`tar.bz2`, `xz`). |
| Local custom version symlinks (`sdk install java my-local /path`) | Creates a symlink in `candidates/<c>/<v>` | Read-only recognition of existing directories; managed installs always produce isolated non-symlink directories below canonical `$SDKMAN_DIR/candidates`. |
