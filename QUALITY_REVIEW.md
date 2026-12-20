# Code quality review and improvement plan

Scope: post-`09be7d7` native pure-Kotlin SDKMAN core through the iteration 4
hardening pass (building on `c792691` and the prior `ea513da` baseline).
This is a risk-focused source review with local verification, not a complete
line-by-line audit or a SonarCloud analysis. The contracts in
[ARCHITECTURE.md](ARCHITECTURE.md), [docs/SDKMAN_CORE_SPEC.md](docs/SDKMAN_CORE_SPEC.md),
and the Gradle/Compose pins (Compose Multiplatform 1.11.1, Kotlin 2.4.21,
ktlint 1.8.0, JaCoCo 0.8.15) are retained.
This records local verification; scanner and runtime limits below describe
this pass, not the status of any subsequent release workflow.

## Relevant skills

Use these skills for the concerns actually present in this repository:

- **`worxbend-repository-context`**: preserve the self-contained pure-Kotlin
  SDKMAN core, common/JVM boundaries, packaging contracts, and existing
  verification commands.
- **`code-review-checklist`**: check correctness, edge cases, security,
  maintainability, resource ownership, and test evidence together.
- **`kotlin-coroutines-expert`**: review cancellation, application versus route
  ownership, Flow publication, dispatcher selection, and deterministic race tests.
- **`security-and-hardening`**: review command arguments, untrusted local files,
  destructive paths, proxy credentials, export privacy, and dependency advisories.
- **`sonar-issue-prevention`**: check Python output paths, ASCII versus Unicode
  regex semantics, temporary storage, workflow shell input, and control-flow
  complexity. Its Scala examples are not a reason to change Kotlin architecture.
- **`test-driven-development`**: reproduce defects before fixing them; retain
  existing hermetic fixtures and validate observable results rather than mocks.
- **`andrej-karpathy`**: keep edits small, justified, and verifiable; avoid
  speculative abstractions and cleanup that only changes a score.
- **`documentation-and-adrs`** and **`human-copywrite`**: record decisions,
  operational limits, verification commands, and honest user-facing outcomes.

Additional skills fit later, bounded work:

- **`safe-refactor`** for presenter/use-case extraction with behavior held stable.
- **`github-actions-advanced`** for CI gates and scanner integration.
- **`workstation-installers`** for installer artifact integrity and path ownership.
- **`performance-profiling`** for measured desktop/UI or filesystem bottlenecks.
- **`browser-testing-with-devtools`** for website runtime investigation when that
  connector is available. Existing Playwright tests provide local browser checks.
- **`sonarcloud-triage`** when a server, project, branch, and analyzed revision
  are available. No Sonar project/configuration was found in this checkout.

Backend, database, React, mobile, Mill, and ZIO skills are not defaults for this
Kotlin/Compose Desktop application. Do not introduce those stacks to improve it.

## Fixes in this pass

### Activity history privacy and storage

`JvmActivityStore` used separate, weaker path-redaction regexes. They left
private filename suffixes in some messages and damaged public URLs. It now uses
`SensitiveTextRedactor`, the same policy as task/support exports, before bounding
message length. Tests read the decoded persisted messages, not merely Base64
bytes, and cover quoted paths, spaces, apostrophes, UNC paths, and public URLs.

The store also followed leaf symlinks and read the complete history without a
size limit. It now uses the existing `AtomicDocumentStore`: bounded 8 MiB reads,
no-follow leaf access, forced temporary writes, owner-only permissions where
supported, and atomic replacement without a non-atomic fallback. The ledger
schema and default 100-event retention remain unchanged. Unsupported atomic
replacement now fails instead of silently weakening durability.

This retains the storage utility's documented limits: it is not an adversarial
ancestor-race sandbox or a cross-process locking mechanism.

### Candidate cache resource bounds

`JvmCandidateMetadataCacheStore` read arbitrary-sized files into memory. It now
uses the bounded document reader and rejects encoded writes larger than 8 MiB.
Oversized reads remain cache misses; rejected writes retain previous bytes and
remove temporary files. Existing ancestor-symlink checks and atomic-replacement
failure tests remain in place.

### Website build destination and release validation

`tools/build_site.py` resolved `build/` before checking containment. A symlinked
build root could therefore authorize deleting an external directory. The builder
now normalizes the output without following aliases and rejects symlinks in the
build root, intermediate directories, and output leaf before deletion. Tests
preserve external sentinel bytes and unrelated in-tree artifacts. This is a
pre-operation check, not protection against hostile concurrent filesystem races.

Stable version validation now uses ASCII digits throughout. Previously, Python's
Unicode-aware `\d` accepted tags containing non-ASCII digit suffixes.

### Native pure-Kotlin SDKMAN core and iteration 1–4 hardening (post-`09be7d7`)

Commit `09be7d7` replaced the legacy Bash / `sdkman-init.sh` runner and
`SdkmanListParser.kt` with a self-contained pure-Kotlin SDKMAN API v2 and
`$SDKMAN_DIR` core (`JdkHttpSdkmanApiClient`, `SdkmanApiResponseParser`,
`SdkmanArchiveExtractor`, `SdkmanChecksumVerifier`, `SdkmanHookNormalizer`,
`SdkmanFilesystemManager`, `SdkmanPlatform`, `SdkmanConfigStore`,
`SdkmanStorageAndIntegrity`, `JvmSdkmanRepository`), verified against pinned
upstream oracles in [docs/SDKMAN_CORE_SPEC.md](docs/SDKMAN_CORE_SPEC.md).

Iterations 1–4 hardened that core, the application/ViewModel lifecycle, and
repository verification guards:

- **HTTP transport & proxy isolation (`JdkHttpSdkmanApiClient`):** strict
  two-phase broker redirects, HTTPS enforcement (loopback HTTP only for
  injected test endpoints), bounded metadata/artifact streams, cooperative
  cancellation, no remote `/hooks/` execution, and identity-bound proxy
  credentials.
- **Archive & hook safety (`SdkmanArchiveExtractor`, `SdkmanHookNormalizer`):**
  hardened streaming `.zip` and `.tar.gz`/`.tgz` extraction with zip-slip,
  symlink-escape, entry-count, and uncompressed-size bounds, plus native layout
  normalization for single-root bundles, macOS `.jdk/Contents/Home`, and JMC.
- **Filesystem atomicity & recovery (`SdkmanFilesystemManager`, `SdkmanPlatform`, `JvmSdkmanRepository`):**
  unified per-operation staging under `$SDKMAN_DIR/tmp/stage/op-<uuid>/`
  (`<c>-<v>.bin` and `extract/`), staged uninstalls via `stageUninstallVersion`
  (`tmp/stage/uninstall-<uuid>/` with `current` symlink rollback on move
  failure), intentional `AtomicMoveNotSupportedException` fallback in
  `promoteStagedVersion` and `setDefaultLink`, fail-closed `detect()` checks on
  optional core directories and `bin/sdkman-init.sh`, `linuxarm32sf` and
  `sdkman_rosetta2_compatible=true` precedence on `darwinarm64` `var/platform`
  overrides, and single-owner abandoned-artifact sweeps.
- **Static architecture & packaging guards (`tools/architecture_check.py`, `packaging/`):**
  expanded `SDKMAN_CORE_NATIVE` process-spawning checks (including
  `java.awt.Desktop`, proxy/platform helpers, and adapter factories),
  nonvisual-layer checks (`zephyr.shared.generated.resources`,
  `androidx.lifecycle`, `androidx.savedstate`, `androidx.navigationevent`),
  full `jvmMain` `PACKAGE_DIRECTORY` enforcement, and hardened AppImage,
  Flatpak, Snap, and site-builder validation suites.

### Repeatable verification

Root `check` now includes `siteBuilderTest`, using a task-owned Python scratch
root. The shared JVM test task supplies `TMPDIR` as well as `java.io.tmpdir`;
existing filesystem tests no longer require the caller to configure an ambient
scratch directory. Their failures without `TMPDIR` were reproduced first.

## Verification evidence

Freshly measured in the offline post-iteration-4 pass:

- `env -u TMPDIR ./gradlew check --console=plain`: passed, including
  `kotlinFormatCheck`, `architectureCheck`, `architectureCheckerTest`,
  `siteBuilderTest`, `dependencyAuditTest`, shared JVM and desktop tests, and
  JaCoCo JVM coverage reporting.
- Kotlin JUnit reports: **1,080 tests in 95 suites** (`shared`: **353**
  `commonTest` tests in **48** suites and **710** `jvmTest` tests in **46**
  suites; `desktopApp`: **17** tests in **1** suite); zero failures, errors, or
  skips.
- Architecture scan (`tools/architecture_check.py`): **108** production
  `commonMain` Kotlin files and **14** `jvmMain/sdkman` Kotlin files (with full
  `PACKAGE_DIRECTORY` enforcement across all **42** `jvmMain` Kotlin files),
  **0 violations**; **54** passing synthetic architecture-checker tests.
- Python tools (`tools/`): **87** passing tests (**54** architecture-checker,
  **23** site-builder, **10** dependency-audit).
- Packaging contracts (`packaging/`): **84** passing tests (**19** release,
  **22** AppImage, **23** Flatpak, **20** Snap/store-listing).
- Resolved Gradle dependency inventory (`./gradlew dependencyInventory
  --no-configuration-cache --console=plain`): **889** coordinate/scope entries
  across **160** unique Maven package/version pairs (runtime, tests, tooling,
  and build plugins included); `gradle/verification-metadata.xml` pins **341**
  SHA-256 checksums across **181** components.

Earlier pre-release checks (not re-executed during this offline pass because
they require external network/browser/display tooling):

- Chromium Playwright (`site/`): 13 passing tests on the prior pre-release pass
  against a task-owned loopback server (`SITE_URL`).
- Workflow lint (CI-pinned `actionlint` 1.7.12), `npm --prefix site audit`, and
  live OSV lookup (`tools/audit_dependencies.py`) passed on the prior
  pre-release pass; rerun online before release publication.
- Native application-image smoke: the production launcher opened a visible
  Zephyr window (2560 × 1604 physical client pixels) under an isolated home and
  absent-SDKMAN fixture on the prior pre-release pass.

No real SDKMAN mutation, Secret Service lookup, native package installation,
release publication, live OSV lookup, cloud scanner run, or remote issue
disposition was performed in this offline pass.
The application-image startup smoke is not installed-package, graceful-shutdown,
SDKMAN-operation, or assistive-technology E2E verification.

## Follow-up implementation and disposition

### 1. Document import/export boundaries — fixed

`storage/UserDocumentFiles.kt` now supplies bounded opened-channel reads, strict
UTF-8 decoding, leaf-symlink rejection, and same-directory atomic exports for
snapshot, portable-preferences, and project-toolchain services. The default and
existing project limit are 1 MiB. Overwrite confirmation precedes staging;
cancellation or a detected destination change prevents replacement. Unsupported
atomic moves fail without truncating previous bytes; temporary files are removed.
User-selected parent directories are not created, chmodded, or confined to build
roots. Parent-directory aliases are allowed for these document operations;
project workspace imports retain their stricter existing path validation.

The JVM `DocumentDialogs` seam makes chooser cancellation and overwrite denial
testable without opening Swing dialogs. `UserDocumentFilesTest` and
`JvmDocumentWorkflowsTest` cover oversized/stream-growing inputs, malformed UTF-8,
round trips, symlinks, cancellation, changed destinations, and failed replacement.
This is not a hostile concurrent-filesystem sandbox or cross-process lock.

### 2. Scanner evidence — reviewed; remote rerun still required

GitHub's paginated API reports zero open code-scanning alerts. The latest CodeQL
analysis reports zero results for `refs/heads/main` at
`ea513dab86b92ede524f155523c5f48b2ce67edd` (2026-10-12). It does not cover local edits.
The workflow now includes Java/Kotlin, Python, and JavaScript/TypeScript, plus a
separate resolved-dependency audit. No alert was dismissed or suppressed.

No Sonar server/project/branch was provided or configured. A Sonar analysis or
quality-gate result therefore remains unavailable; none is claimed.

### 3. Formatting and maintainability — enforced

Pinned ktlint 1.8.0 now checks all Kotlin sources and root/module build scripts
through root `check`. `.editorconfig` recognizes `@Composable` function naming
without disabling the standard ruleset. The baseline was formatted; remaining
wildcard imports, wrapping, filename conventions, and redundant `Unit` branches
were corrected. No Detekt blanket baseline or speculative responsibility
extraction was introduced.

Action-ID string values and contract version remain unchanged. Uppercase constant
names are additive: six original public names remain `const` aliases with explicit,
declaration-only naming exceptions for version-1 source compatibility. A regression
compiles and checks every legacy alias. There is no global naming-rule exclusion.
Formatting is substantial checkout churn and should be reviewed separately from
behavioral changes when preparing commits. Publication uses separate formatting,
hardening/tooling, and release-metadata commits.

### 4. Dependency review — advisory fixed and repeatable audit added

The resolved graph initially exposed `GHSA-r937-wjx7-w2jp` in Kotlin Gradle plugin
2.4.0 (unsafe build-cache deserialization). Updating Kotlin and its matching compiler
plugin to patched 2.4.21 removed the finding; Gradle and Compose remain pinned.
Strict checksum verification and warnings-as-errors remain enabled.

`dependencyInventory` records resolved coordinates and their configuration scopes.
`tools/audit_dependencies.py` checks every OSV batch, retains reachability context,
and fails on malformed/incomplete responses, error fields, or unconsumed pagination.
It is an explicit network check, separate from offline root `check`. CI retains its
inventory/audit reports and also audits the website lockfile. A clean advisory
lookup is not a proof that native libraries, the JDK, or operating-system packages
have no vulnerabilities.

```sh
./gradlew dependencyInventory --no-configuration-cache --console=plain
python3 -B tools/audit_dependencies.py > build/reports/dependencies/osv-audit.json
npm --prefix site audit --ignore-scripts
```

### 5. Coverage and regression sensitivity — measured

JaCoCo 0.8.15 emits XML, HTML, and CSV through `:shared:jvmCoverageReport`, included
in shared/root `check`; CI retains coverage and test reports. No source exclusions,
new percentage threshold, deleted assertion, or skipped test was used.

Measured shared JVM coverage from
`shared/build/reports/jacoco/jvmCoverageReport/jvmCoverageReport.xml` is
**92.1% lines** (21,533/23,380) and **74.5% branches** (10,061/13,510),
including Compose/compiler-generated code. Focused evidence:

- `storage` (`com.worxbend.zephyr.storage`): **91.5% lines** (258/282), **80.9% branches** (123/152).
- `settings` (`com.worxbend.zephyr.settings`): **97.5% lines** (1,050/1,077), **76.5% branches** (482/630).
- `application/operation` (operation coordination/execution/recovery): **96.3% lines** (621/645), **87.1% branches** (343/394).
- `sdkman` (native pure-Kotlin SDKMAN core): **90.5% lines** (4,783/5,283), **73.7% branches** (2,633/3,574).
- `OperationRecovery.kt`: **98.2% lines** (112/114), **91.0% branches** (91/100).
- `SdkmanApiResponseParser.kt` (replaces deleted `SdkmanListParser.kt`): **95.8% lines** (253/264), **66.6% branches** (193/290).
- `JdkHttpSdkmanApiClient.kt`: **93.0% lines** (1,020/1,097), **75.9% branches** (506/667).
- `SdkmanArchiveExtractor.kt`: **88.8% lines** (852/960), **72.6% branches** (543/748).
- `SdkmanChecksumVerifier.kt`: **96.9% lines** (93/96), **73.4% branches** (47/64).
- `SdkmanFilesystemManager.kt`: **86.2% lines** (369/428), **75.0% branches** (204/272).
- `SdkmanStorageAndIntegrity.kt`: **93.8% lines** (578/616), **78.7% branches** (255/324).
- `JvmSdkmanRepository.kt`: **87.8% lines** (887/1,010), **72.5% branches** (409/564).

Failing reproductions establish sensitivity to the fixed persistence, path,
size-boundary, protocol/archive security, and heading defects. This is
regression evidence, not an automated mutation score. Broad mutation testing
and an agreed coverage threshold remain future quality-policy decisions, not
findings silently marked as passing.

### 6. Performance and desktop accessibility — baselines and concrete fix

The report-only `:shared:performanceProbe` uses isolated synthetic fixtures,
10 warmups and 20 measured samples. One Linux amd64/JDK 21.0.11 run measured median
latencies of 1.63 ms for filtering/sorting 10,000 versions, 4.75 ms for searching
10,078 entries, 7.34 ms for scanning/rechecking 1,000 files, and 3.28 ms for a bounded
512 KiB document read. These are local baselines, not timing gates, cross-machine
comparisons, recomposition profiles, or proof of an optimization. No optimization
was made from a guess.

A failing accessibility regression exposed missing page/section heading semantics;
those headings now advertise their role. New component tests verify heading versus
subtitle semantics, keyboard-operated radio selection, and a polite error live
region with keyboard dismissal. Existing disabled-control, icon-label, focus-order,
large-text, contrast, and reduced-motion tests remain intact.

The production jpackage application image also opened its native window under an
isolated home and missing-SDKMAN fixture. This extends startup evidence without
changing the developer's SDKMAN or preferences. Actual screen-reader behavior,
installed Deb/Rpm/AppImage smoke, realistic UI recomposition profiling, and Linux
architecture release gates are not replaced by this test.

## Evidence locations and remaining external validation

- `shared/build/test-results/jvmTest/` and `shared/build/reports/tests/jvmTest/`.
- `shared/build/reports/jacoco/jvmCoverageReport/` (XML/HTML/CSV).
- `build/reports/dependencies/inventory.tsv` and `osv-audit.json`.
- `build/reports/quality/performance-baseline.tsv`, `desktop-smoke.json`,
  `desktop-smoke.log`, and CodeQL API evidence.
- Browser reports remain under `build/`; the loopback test server was stopped.

Generated evidence is from the pre-release local pass, not checked-in data.
All concrete source defects
identified in this review have regression-tested fixes. Still unverified are a
Sonar project quality gate, CodeQL on these unpushed edits, automated mutation
scores, real-data recomposition profiling, installed-package/assistive-technology
E2E, and cross-architecture release artifacts. They need their actual scanner,
runtime, or release environment; local passing checks do not establish them.
