"""Synthetic dependency regressions; never construct real JVM/application adapters."""

from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import architecture_check
from architecture_check import COMMON, JVM_MAIN, PACKAGE, SDKMAN_CORE, check_repository, check_source, tokenize


LAYOUT = "PACKAGE_DIRECTORY"


class ArchitectureCheckTest(unittest.TestCase):
    @staticmethod
    def write_sdkman_fixture(root, filename="NativeClient.kt", content=None):
        sdkman_dir = root / SDKMAN_CORE
        sdkman_dir.mkdir(parents=True, exist_ok=True)
        path = sdkman_dir / filename
        path.write_text(
            content if content is not None else f"package {PACKAGE}.sdkman\nval ok = 1\n",
            encoding="utf-8",
        )
        return path

    def check(self, source, suffix="domain/Plan.kt", layout=False):
        # Dependency fixtures omit package headers; layout has dedicated tests.
        path = COMMON / "com/worxbend/zephyr" / suffix
        return [item for item in check_source(path, source) if layout or item.rule != LAYOUT]

    def check_sdkman(self, source, path=None, layout=False):
        target = SDKMAN_CORE / "ViolationFixture.kt" if path is None else path
        return [item for item in check_source(target, source) if layout or item.rule != LAYOUT]

    def rules(self, source, suffix="domain/Plan.kt", layout=False):
        return {item.rule for item in self.check(source, suffix, layout)}

    def test_domain_accepts_stdlib_coroutines_and_domain(self):
        self.assertEqual([], self.check(f"""package {PACKAGE}.domain
import kotlin.math.max
import kotlinx.coroutines.flow.StateFlow
import {PACKAGE}.domain.Candidate
fun policy(value: Int) = max(value, 0)
"""))

    def test_domain_cannot_depend_on_application_or_common_ports(self):
        for layer in ("application.Execute", "data.SdkmanRepository", "features.catalog.State"):
            with self.subTest(layer=layer):
                self.assertIn("CORE_DEPENDENCY", self.rules(f"import {PACKAGE}.{layer}"))

    def test_application_accepts_ports_and_coroutines(self):
        self.assertEqual(set(), self.rules(f"""package {PACKAGE}.application
import {PACKAGE}.data.OperationStore
import {PACKAGE}.domain.CommandOutcome
import {PACKAGE}.settings.AppSettings
import kotlinx.coroutines.sync.Mutex
""", "application/OperationCoordinator.kt"))

    def test_application_cannot_import_viewmodel_or_root_ui(self):
        for target in ("viewmodel.ZephyrViewModel", "App", "LocalAppServices", "features.settings.SettingsPresenter"):
            with self.subTest(target=target):
                self.assertIn("CORE_DEPENDENCY", self.rules(f"import {PACKAGE}.{target}", "application/Execute.kt"))

    def test_compose_imports_are_forbidden_in_core_presenters_and_non_screen_feature_helpers(self):
        for suffix in (
            "domain/Plan.kt",
            "application/Execute.kt",
            "actions/Contract.kt",
            "logging/Logger.kt",
            "data/Port.kt",
            "settings/Model.kt",
            "features/settings/SettingsPresenter.kt",
            "features/PresenterWorkRunner.kt",
            "features/maintenance/CleanupPresentation.kt",
            "features/toolchains/SnapshotRestoreRun.kt",
            "features/catalog/CatalogActions.kt",
            "runtime/Policy.kt",
            "viewmodel/Facade.kt",
        ):
            for target in ("androidx.compose.runtime.*", "org.jetbrains.compose.resources.DrawableResource"):
                with self.subTest(suffix=suffix, target=target, form="import"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"import {target}", suffix))
            with self.subTest(suffix=suffix, form="qualified"):
                self.assertIn("CORE_DEPENDENCY", self.rules("@androidx.compose.runtime.Composable fun f() {}", suffix))

    def test_non_screen_feature_helpers_allow_non_compose_feature_imports(self):
        source = f"""package {PACKAGE}.features.maintenance
import {PACKAGE}.domain.Candidate
import {PACKAGE}.features.PresenterWorkRunner
import kotlinx.coroutines.flow.StateFlow
fun helper(c: Candidate) = c
"""
        self.assertEqual([], self.check(source, "features/maintenance/CleanupPresentation.kt", layout=True))

    def test_static_member_imports_with_and_without_alias_cannot_bypass_common_rules(self):
        cases = (
            (
                "lifecycle_runtime_member",
                "import java.lang.Runtime.getRuntime\nval rt = getRuntime()",
                "COMMON_LIFECYCLE",
                [1, 2],
            ),
            (
                "lifecycle_runtime_member_alias",
                "import java.lang.Runtime.getRuntime as rt\nval r = rt()",
                "COMMON_LIFECYCLE",
                [1, 2],
            ),
            (
                "lifecycle_global_scope_member",
                "import kotlinx.coroutines.GlobalScope.coroutineContext\nval ctx = coroutineContext",
                "COMMON_LIFECYCLE",
                [1, 2],
            ),
            (
                "lifecycle_global_scope_member_alias",
                "import kotlinx.coroutines.GlobalScope.coroutineContext as ctx\nval c = ctx",
                "COMMON_LIFECYCLE",
                [1, 2],
            ),
            (
                "adapter_redactor_member",
                f"import {PACKAGE}.logging.SensitiveTextRedactor.redact\nval s = redact(input)",
                "COMMON_ADAPTER",
                [1, 2],
            ),
            (
                "adapter_redactor_member_alias",
                f"import {PACKAGE}.logging.SensitiveTextRedactor.redact as scrub\nval s = scrub(input)",
                "COMMON_ADAPTER",
                [1, 2],
            ),
            (
                "adapter_jvm_member",
                f"import {PACKAGE}.data.JvmClipboardService.Companion\nval c = Companion",
                "COMMON_ADAPTER",
                [1, 2],
            ),
            (
                "adapter_jvm_member_alias",
                f"import {PACKAGE}.data.JvmClipboardService.Companion as Clip\nval c = Clip",
                "COMMON_ADAPTER",
                [1, 2],
            ),
        )
        for label, source, expected_rule, expected_lines in cases:
            with self.subTest(case=label):
                violations = [item for item in self.check(source, "FutureScreen.kt") if item.rule == expected_rule]
                self.assertEqual(expected_lines, [item.line for item in violations])

    def test_wildcard_forbidden_import_does_not_flag_multiplication(self):
        source = "import java.lang.Runtime.*\nval product = a * b\n"
        lifecycle = [item for item in self.check(source, "FutureScreen.kt") if item.rule == "COMMON_LIFECYCLE"]
        self.assertEqual([1], [item.line for item in lifecycle])

    def test_runtime_and_viewmodel_reject_compose_and_features_while_allowing_nonvisual_deps(self):
        for suffix, pkg in (
            ("runtime/AppPolicy.kt", f"{PACKAGE}.runtime"),
            ("viewmodel/Facade.kt", f"{PACKAGE}.viewmodel"),
            ("Elsewhere.kt", f"{PACKAGE}.runtime"),
            ("Elsewhere.kt", f"{PACKAGE}.viewmodel"),
        ):
            with self.subTest(suffix=suffix, pkg=pkg, case="allowed"):
                self.assertEqual(
                    [],
                    self.check(
                        f"package {pkg}\n"
                        f"import {PACKAGE}.domain.Candidate\n"
                        f"import {PACKAGE}.data.SdkmanRepository\n"
                        f"import {PACKAGE}.settings.AppSettings\n"
                        f"import {PACKAGE}.viewmodel.ZephyrUiState\n"
                        f"import kotlinx.coroutines.flow.StateFlow\n",
                        suffix,
                    ),
                )
            for target in (
                "androidx.compose.runtime.Composable",
                "org.jetbrains.compose.resources.Res",
                f"{PACKAGE}.features.settings.SettingsScreen",
                f"{PACKAGE}.features.maintenance.CleanupPresentationKt",
            ):
                with self.subTest(suffix=suffix, pkg=pkg, target=target, form="import"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"package {pkg}\nimport {target}\n", suffix))
                with self.subTest(suffix=suffix, pkg=pkg, target=target, form="qualified"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"package {pkg}\nval leaked = {target}\n", suffix))

    def test_soft_keyword_import_identifiers_do_not_trigger_false_positives(self):
        source = f"""package {PACKAGE}.domain
import kotlin.math.max
fun import(value: Int) = max(value, 0)
val import = 1
var importVar = import
val fn = ::import
class Importer {{
    fun import(input: String) = input
    val next = this.import
}}
fun caller(importer: Importer) = importer.import("ok")
"""
        self.assertEqual([], self.check(source, "domain/Plan.kt"))
        self.assertIn(
            "COMMON_PLATFORM",
            self.rules(f"package {PACKAGE}.domain\nval import = java.nio.file.Files.exists(p)\n", "domain/Plan.kt"),
        )

    def test_actions_logging_data_and_settings_enforce_inward_dependencies(self):
        self.assertEqual([], self.check(f"package {PACKAGE}.actions\nimport {PACKAGE}.domain.Candidate\n", "actions/Contract.kt"))
        self.assertEqual([], self.check(f"package {PACKAGE}.logging\nimport {PACKAGE}.logging.ZephyrLogger\n", "logging/Log.kt"))
        self.assertEqual(
            [],
            self.check(
                f"package {PACKAGE}.data\nimport {PACKAGE}.domain.Candidate\nimport {PACKAGE}.settings.PortablePreferences\n",
                "data/Port.kt",
            ),
        )
        self.assertEqual(
            [],
            self.check(
                f"package {PACKAGE}.settings\nimport {PACKAGE}.domain.InstallTarget\nimport {PACKAGE}.logging.ZephyrLogger\n",
                "settings/Model.kt",
            ),
        )
        forbidden = [
            ("actions/Contract.kt", ("data.SdkmanRepository", "viewmodel.ZephyrViewModel", "features.catalog.Screen", "App")),
            ("logging/Log.kt", ("domain.Candidate", "data.SdkmanRepository", "viewmodel.ZephyrViewModel", "features.catalog.Screen")),
            ("data/Port.kt", ("application.OperationCoordinator", "viewmodel.ZephyrViewModel", "features.settings.SettingsPresenter", "App")),
            ("settings/Model.kt", ("data.SdkmanRepository", "application.OperationCoordinator", "viewmodel.ZephyrViewModel", "features.settings.SettingsScreen")),
        ]
        for suffix, targets in forbidden:
            for target in targets:
                with self.subTest(suffix=suffix, target=target, form="import"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"import {PACKAGE}.{target}", suffix))
                with self.subTest(suffix=suffix, target=target, form="qualified"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"val leaked = {PACKAGE}.{target}()", suffix))

    def test_okio_is_forbidden_anywhere_in_common_main(self):
        for suffix in ("App.kt", "features/settings/SettingsScreen.kt", "data/Port.kt"):
            with self.subTest(suffix=suffix, form="import"):
                self.assertIn("COMMON_PLATFORM", self.rules("import okio.FileSystem", suffix))
            with self.subTest(suffix=suffix, form="qualified"):
                self.assertIn("COMMON_PLATFORM", self.rules("val fs = okio.FileSystem.SYSTEM", suffix))

    def test_compose_screen_can_depend_on_ports_and_compose(self):
        self.assertEqual([], self.check(f"""package {PACKAGE}.features.settings
import androidx.compose.runtime.Composable
import {PACKAGE}.data.ProxyConfigurationService
@Composable fun SettingsScreen(service: ProxyConfigurationService) {{}}
""", "features/settings/SettingsScreen.kt"))

    def test_common_platform_imports_include_aliases_and_wildcards(self):
        for target in ("java.nio.file.*", "javax.swing.JFileChooser as Picker", "kotlin.jvm.JvmStatic", "kotlinx.coroutines.swing.Swing", "org.apache.commons.exec.DefaultExecutor"):
            with self.subTest(target=target):
                self.assertIn("COMMON_PLATFORM", self.rules(f"import {target}", "features/settings/SettingsPresenter.kt"))

    def test_fully_qualified_platform_and_compose_references(self):
        self.assertIn("COMMON_PLATFORM", self.rules("fun read() = java.nio.file.Files.readString(path)"))
        self.assertIn("CORE_DEPENDENCY", self.rules("@androidx.compose.runtime.Composable fun render() {}"))

    def test_implicit_jvm_system_and_platform_kotlin_apis(self):
        for source in ("val home = System.getenv(key)", "val now = System.currentTimeMillis()", "fun exit() = kotlin.system.exitProcess(0)", "import kotlin.concurrent.thread", "import kotlin.io.path.Path"):
            with self.subTest(source=source):
                self.assertIn("COMMON_PLATFORM", self.rules(source, "features/settings/SettingsPresenter.kt"))
        self.assertEqual([], self.check("val theme = ThemePreference.System", "features/settings/SettingsPresenter.kt"))

    def test_fully_qualified_project_references_obey_dependency_direction(self):
        self.assertIn("CORE_DEPENDENCY", self.rules(f"val vm = {PACKAGE}.viewmodel.ZephyrViewModel()", "application/Execute.kt"))
        self.assertIn("CORE_DEPENDENCY", self.rules(f"val port: {PACKAGE}.data.SdkmanRepository", "domain/Plan.kt"))
        self.assertIn("PRESENTER_DEPENDENCY", self.rules(f"val runner: {PACKAGE}.sdkman.Runner", "features/settings/SettingsPresenter.kt"))
        self.assertEqual([], self.check(f"val candidate: {PACKAGE}.domain.Candidate"))

    def test_process_and_unowned_scope_references(self):
        for name in ("ProcessBuilder", "ProcessHandle", "Runtime", "Thread", "GlobalScope"):
            with self.subTest(name=name):
                self.assertIn("COMMON_LIFECYCLE", self.rules(f"fun launch() = {name}()", "features/settings/SettingsPresenter.kt"))

    def test_factories_forbidden_even_without_compose_import(self):
        for suffix in ("App.kt", "viewmodel/ZephyrViewModel.kt", "features/settings/SettingsPresenter.kt", "FutureScreen.kt", "runtime/Policy.kt"):
            with self.subTest(suffix=suffix):
                self.assertIn("COMMON_FACTORY", self.rules("val service = createDiagnosticsExporter()", suffix))

    def test_factory_alias_import_and_call_are_detected(self):
        violations = self.check(f"import {PACKAGE}.data.createClipboardService as clipboard\nval service = clipboard()", "FutureScreen.kt")
        self.assertEqual([1, 2], [item.line for item in violations if item.rule == "COMMON_FACTORY"])

    def test_factory_callable_reference_and_backtick_call(self):
        for source in ("val provider = ::createClipboardService", "val service = `createClipboardService`()"):
            with self.subTest(source=source):
                self.assertIn("COMMON_FACTORY", self.rules(source, "FutureScreen.kt"))

    def test_factory_import_itself_is_forbidden(self):
        self.assertIn("COMMON_FACTORY", self.rules(f"import {PACKAGE}.data.createSdkmanRepository", "App.kt"))

    def test_only_contract_expect_declarations_are_exempt(self):
        self.assertEqual([], self.check(f"package {PACKAGE}.data\npublic expect fun createSdkmanRepository(): SdkmanRepository", "data/SdkmanRepository.kt"))
        self.assertIn("COMMON_FACTORY", self.rules(f"package {PACKAGE}.data\nfun createSdkmanRepository() = realAdapter()", "data/SdkmanRepository.kt"))
        self.assertIn("COMMON_FACTORY", self.rules(f"package {PACKAGE}\nexpect fun createSdkmanRepository(): SdkmanRepository", "App.kt"))
        self.assertIn("COMMON_FACTORY", self.rules(f"package {PACKAGE}.data\nexpect fun createSdkmanRepository(): SdkmanRepository\nval leaked = createSdkmanRepository()", "data/SdkmanRepository.kt"))

    def test_concrete_adapters_are_not_common_dependencies(self):
        for source in (
            "val service = JvmSdkmanRepository()",
            "val client = JdkHttpSdkmanApiClient()",
            "val manager = SdkmanFilesystemManager()",
            "val inspector = SdkmanFilesystemInspector()",
            "val extractor = SdkmanArchiveExtractor()",
            "val normalizer = SdkmanHookNormalizer()",
            "val config = SdkmanConfigStore()",
            "val integrity = SdkmanStorageAndIntegrity()",
            "val verifier = SdkmanChecksumVerifier()",
            "val secrets = SecretToolProxyStore()",
            "val dialogs = DocumentDialogs",
            "val ledger = OperationLedgerCodec",
            "val store = ProxyCredentialStore()",
            "val redactor = SensitiveTextRedactor()",
            "val settingsCodec = AppSettingsCodec",
            "val legacyCodec = LegacySettingsCodec",
            f"import {PACKAGE}.data.SecretToolProxyStore",
            f"import {PACKAGE}.data.DocumentDialogs",
            f"import {PACKAGE}.data.OperationLedgerCodec",
            f"import {PACKAGE}.data.ProxyCredentialStore",
            f"import {PACKAGE}.logging.SensitiveTextRedactor",
            f"import {PACKAGE}.settings.AppSettingsCodec",
            f"import {PACKAGE}.settings.LegacySettingsCodec",
            f"import {PACKAGE}.sdkman.JvmSdkmanRepository as Repo\nval service = Repo()",
            f"import {PACKAGE}.sdkman.*",
            f"val runner = {PACKAGE}.sdkman.JdkHttpSdkmanApiClient()",
        ):
            with self.subTest(source=source):
                self.assertIn("COMMON_ADAPTER", self.rules(source, "FutureScreen.kt"))

    def test_presenter_cannot_import_adapter_package(self):
        self.assertIn("PRESENTER_DEPENDENCY", self.rules(f"import {PACKAGE}.sdkman.CommandRunner", "features/settings/SettingsPresenter.kt"))

    def test_nested_comments_and_literals_are_ignored(self):
        source = '''// createSdkmanRepository()
/* outer /* java.nio.Files and createClipboardService() */ @Composable */
val text = "/* not a comment */ createSdkmanRepository() \\\" end"
val raw = """java.nio.Files // createClipboardService()"""
val quote = '\\''
'''
        self.assertEqual([], self.check(source))

    def test_comments_do_not_hide_real_tokens_or_break_dotted_names(self):
        source = "/* fake */\nval service = createClipboardService /* nested /* */ */ ()\nval file = java /* gap */ . nio . file . Files"
        violations = self.check(source, "FutureScreen.kt")
        self.assertEqual([2], [item.line for item in violations if item.rule == "COMMON_FACTORY"])
        self.assertEqual([3], [item.line for item in violations if item.rule == "COMMON_PLATFORM"])

    def test_comment_delimiters_inside_strings_do_not_swallow_following_code(self):
        violations = self.check('val text = "/*"\nval service = createClipboardService()', "FutureScreen.kt")
        self.assertEqual([2], [item.line for item in violations])

    def test_raw_strings_with_extra_trailing_quotes_do_not_swallow_following_code(self):
        for literal in ('"""hello""""', '""""""', '"""hello"""""'):
            source = f'val text = {literal}\nval service = createClipboardService()\nval file = java.nio.file.Files.readString(path)'
            with self.subTest(literal=literal):
                violations = self.check(source, "FutureScreen.kt")
                self.assertEqual([2], [item.line for item in violations if item.rule == "COMMON_FACTORY"])
                self.assertEqual([3], [item.line for item in violations if item.rule == "COMMON_PLATFORM"])

    def test_executable_templates_are_checked_in_normal_and_raw_strings(self):
        for source in ('val text = "${createClipboardService()}"', 'val text = """${java.nio.file.Files.readString(path)}"""', 'val text = "${run { "${createClipboardService()}" }}"', 'val text = "$GlobalScope"'):
            with self.subTest(source=source):
                self.assertTrue(self.check(source, "FutureScreen.kt"))

    def test_escaped_templates_are_not_code(self):
        self.assertEqual([], self.check(r'val text = "\${createClipboardService()}"'))

    def test_candidate_variables_named_java_and_jdk_are_not_platform_packages(self):
        self.assertEqual([], self.check("val java = candidate\nval jdk = candidate\nval installed = jdk.installedVersions\nval id = java.identifier", "features/catalog/Screen.kt"))

    def test_token_offsets_preserve_multiline_comment_locations(self):
        source = '/* one\n two */\ncreateClipboardService()'
        tokens = tokenize(source)
        self.assertEqual(source.index("createClipboardService"), tokens[0].offset)
        self.assertEqual(3, self.check(source, "App.kt")[0].line)

    def test_package_rename_does_not_bypass_directory_boundary(self):
        rules = self.rules("package migrated\nimport androidx.compose.runtime.Composable", layout=True)
        self.assertEqual({"CORE_DEPENDENCY", LAYOUT}, rules)

    def test_wrong_directory_does_not_bypass_declared_core_package(self):
        rules = self.rules(f"package {PACKAGE}.application\nimport androidx.compose.runtime.Composable", "Elsewhere.kt", layout=True)
        self.assertEqual({"CORE_DEPENDENCY", LAYOUT}, rules)

    def test_package_matching_directory_passes_layout_rule(self):
        for suffix, package in (
            ("App.kt", PACKAGE),
            ("domain/Plan.kt", f"{PACKAGE}.domain"),
            ("application/operation/OperationCoordinator.kt", f"{PACKAGE}.application.operation"),
            ("features/PresenterWorkRunner.kt", f"{PACKAGE}.features"),
            ("features/catalog/BrowseScreens.kt", f"{PACKAGE}.features.catalog"),
            ("features/toolchains/ToolchainProfilesScreen.kt", f"{PACKAGE}.features.toolchains"),
        ):
            with self.subTest(suffix=suffix):
                self.assertEqual([], self.check(f"package {package}\n", suffix, layout=True))
        self.assertEqual([], check_source(COMMON / "Loose.kt", "val loose = 1"))

    def test_package_differing_from_directory_is_reported_at_package_directive(self):
        for suffix, package in (
            ("features/catalog/BrowseScreens.kt", PACKAGE),
            ("features/settings/SettingsScreen.kt", f"{PACKAGE}.features.catalog"),
            ("features/maintenance/CleanupPresentation.kt", f"{PACKAGE}.features"),
            ("application/operation/OperationCoordinator.kt", f"{PACKAGE}.application"),
            ("domain/Plan.kt", f"{PACKAGE}.domain.extra"),
            ("runtime/OperationNotification.kt", PACKAGE),
            ("App.kt", f"{PACKAGE}.features.catalog"),
            ("App.kt", "com.worxbend"),
        ):
            with self.subTest(suffix=suffix, package=package):
                source = f"@file:Suppress(\"unused\")\n\npackage {package}\n\nimport {PACKAGE}.domain.Candidate\n"
                violations = [item for item in self.check(source, suffix, layout=True) if item.rule == LAYOUT]
                self.assertEqual([3], [item.line for item in violations])
                self.assertIn(f"package {package} does not match directory", violations[0].detail)

    def test_missing_package_below_source_root_is_reported_on_first_line(self):
        for suffix in ("App.kt", "features/catalog/BrowseScreens.kt", "runtime/Policy.kt"):
            with self.subTest(suffix=suffix):
                violations = self.check("// no header\nval value = 1", suffix, layout=True)
                self.assertEqual([(1, LAYOUT)], [(item.line, item.rule) for item in violations])
                self.assertIn("package <default> does not match directory", violations[0].detail)

    def test_sdkman_core_native_allows_native_kotlin_and_readonly_init_checks(self):
        source = f"""package {PACKAGE}.sdkman
import java.net.http.HttpClient
import java.nio.file.Files
import okio.FileSystem
// Never invoke ProcessBuilder, Runtime, or remote /hooks/ endpoints.
/* Nested /* ProcessHandle org.apache.commons.exec /hooks/post */ comment */
internal class NativeClient(private val fileSystem: FileSystem) {{
    fun inspect(sdkmanHome: okio.Path): Boolean {{
        var processed = 0
        val initMeta = fileSystem.metadataOrNull(sdkmanHome / "bin" / "sdkman-init.sh")
        val note = "The selected bin/sdkman-init.sh must not be a symbolic link."
        val label = "ProcessBuilder"
        if (initMeta == null) throw RuntimeException(note + label + processed)
        return Files.exists(java.nio.file.Path.of(sdkmanHome.toString()))
    }}
}}
"""
        self.assertEqual([], check_source(SDKMAN_CORE / "NativeClient.kt", source))

    def test_sdkman_core_native_rejects_process_runtime_exec_and_hooks(self):
        cases = (
            ("process_builder_call", 'fun run() = ProcessBuilder("bash")', [1]),
            ("process_type", "fun inspect(proc: Process) = proc", [1]),
            ("process_handle", "fun current() = ProcessHandle.current()", [1]),
            ("runtime_exec", 'fun run() = Runtime.getRuntime().exec("sh")', [1]),
            ("runtime_member_import", 'import java.lang.Runtime.getRuntime\nfun run() = getRuntime().exec("sh")', [1, 2]),
            ("runtime_member_alias", 'import java.lang.Runtime.getRuntime as rt\nfun run() = rt().exec("sh")', [1, 2]),
            ("process_handle_member", "import java.lang.ProcessHandle.current\nfun cur() = current()", [1, 2]),
            ("process_builder_alias", 'import java.lang.ProcessBuilder as PB\nfun run() = PB("sh")', [1, 2]),
            ("commons_exec_import", "import org.apache.commons.exec.DefaultExecutor", [1]),
            ("commons_exec_member", 'import org.apache.commons.exec.CommandLine.parse\nval c = parse("sh")', [1, 2]),
            ("commons_exec_member_alias", 'import org.apache.commons.exec.CommandLine.parse as p\nval c = p("sh")', [1, 2]),
            ("commons_exec_qualified", 'val cmd = org.apache.commons.exec.CommandLine.parse("sh")', [1]),
            ("template_process_builder", 'val text = "${ProcessBuilder("bash")}"', [1]),
            ("hooks_string", 'val url = "https://api.sdkman.io/2/hooks/post/java/21/linuxx64"', [1]),
            ("hooks_interpolated", 'val url = "$apiBase/hooks/pre/$candidate/$version/$platform"', [1]),
            ("hooks_raw_multiline", 'val url = """\nhttps://api.sdkman.io/2/hooks/post/java/21/linuxx64\n"""', [2]),
            ("hooks_uppercase", 'val url = "$apiBase/HOOKS/post/$candidate"', [1]),
        )
        for label, source, expected_lines in cases:
            with self.subTest(case=label):
                violations = self.check_sdkman(source)
                self.assertEqual(expected_lines, [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})

    def test_sdkman_core_enforces_package_directory_and_relocated_sdkman_package(self):
        wrong_pkg = check_source(SDKMAN_CORE / "WrongPkg.kt", f"package {PACKAGE}.data\nval ok = 1\n")
        self.assertEqual([(1, LAYOUT)], [(item.line, item.rule) for item in wrong_pkg])

        missing_pkg = check_source(SDKMAN_CORE / "NoPkg.kt", "val ok = 1\n")
        self.assertEqual([(1, LAYOUT)], [(item.line, item.rule) for item in missing_pkg])

        subpkg_ok = check_source(SDKMAN_CORE / "sub/Helper.kt", f"package {PACKAGE}.sdkman.sub\nval ok = 1\n")
        self.assertEqual([], subpkg_ok)

        for relocated_pkg in (f"{PACKAGE}.sdkman", f"{PACKAGE}.sdkman.internal"):
            with self.subTest(relocated_pkg=relocated_pkg):
                relocated_path = JVM_MAIN / "com/worxbend/zephyr/data/Relocated.kt"
                violations = check_source(
                    relocated_path,
                    f'package {relocated_pkg}\nfun run() = ProcessBuilder("sh")\n',
                )
                self.assertEqual([(1, LAYOUT), (2, "SDKMAN_CORE_NATIVE")], [(item.line, item.rule) for item in violations])

    def test_desktop_factories_and_jvm_shared_adapter_symbols_are_blocked_in_common(self):
        for factory in (
            "createDesktopProxyConfigurationService",
            "createDesktopSdkmanHomeConfigurationService",
        ):
            with self.subTest(factory=factory, form="direct"):
                self.assertIn("COMMON_FACTORY", self.rules(f"val svc = {factory}()", "FutureScreen.kt"))
            with self.subTest(factory=factory, form="import"):
                self.assertIn("COMMON_FACTORY", self.rules(f"import {PACKAGE}.data.{factory}", "FutureScreen.kt"))
            with self.subTest(factory=factory, form="alias"):
                violations = [
                    item for item in self.check(
                        f"import {PACKAGE}.data.{factory} as makeSvc\nval svc = makeSvc()\n",
                        "FutureScreen.kt",
                    )
                    if item.rule == "COMMON_FACTORY"
                ]
                self.assertEqual([1, 2], [item.line for item in violations])

        adapter_cases = (
            ("data", "SwingDocumentDialogs"),
            ("data", "DocumentExtensionFileFilter"),
            ("settings", "PreferencesSettingsPersistence"),
            ("data", "DesktopProxyConfigurationService"),
            ("data", "ProxyEnvironmentProvider"),
            ("data", "DesktopSdkmanHomeConfigurationService"),
            ("data", "SdkmanHomePathResolver"),
            ("data", "ProxySecretStore"),
            ("data", "configureSensitiveLogPaths"),
            ("logging", "redactSensitiveText"),
            ("logging", "registerLogSensitivePathsProvider"),
        )
        for pkg, symbol in adapter_cases:
            with self.subTest(symbol=symbol, form="direct"):
                self.assertIn("COMMON_ADAPTER", self.rules(f"val leaked = {symbol}", "FutureScreen.kt"))
            with self.subTest(symbol=symbol, form="import"):
                self.assertIn("COMMON_ADAPTER", self.rules(f"import {PACKAGE}.{pkg}.{symbol}", "FutureScreen.kt"))
            with self.subTest(symbol=symbol, form="alias"):
                violations = [
                    item for item in self.check(
                        f"import {PACKAGE}.{pkg}.{symbol} as Hidden\nval leaked = Hidden()\n",
                        "FutureScreen.kt",
                    )
                    if item.rule == "COMMON_ADAPTER"
                ]
                self.assertEqual([1, 2], [item.line for item in violations])

    def test_repository_discovers_jvm_shared_package_top_level_factories(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_root = root / COMMON / "com/worxbend/zephyr"
            common_root.mkdir(parents=True)
            (common_root / "Screen.kt").write_text(
                f"package {PACKAGE}\n"
                f"import {PACKAGE}.data.createCustomDesktopBridge as makeBridge\n"
                "val direct = createCustomDesktopAdapter()\n"
                "val aliased = makeBridge()\n"
                "val okPrivate = createPrivateJvmHelper()\n"
                "val okMember = createNestedMemberFactory()\n",
                encoding="utf-8",
            )
            jvm_data = root / JVM_MAIN / "com/worxbend/zephyr/data"
            jvm_data.mkdir(parents=True)
            (jvm_data / "DesktopFactories.kt").write_text(
                f"package {PACKAGE}.data\n"
                "fun createCustomDesktopAdapter(): Any = Any()\n"
                "internal suspend fun <T> createCustomDesktopBridge(): Any = Any()\n"
                "private fun createPrivateJvmHelper(): Any = Any()\n"
                "class Holder {\n"
                "    fun createNestedMemberFactory(): Any = Any()\n"
                "}\n",
                encoding="utf-8",
            )
            self.write_sdkman_fixture(root)
            violations, common_count, sdkman_count = check_repository(root)
            self.assertEqual(1, common_count)
            self.assertEqual(1, sdkman_count)
            self.assertEqual(
                [(2, "COMMON_FACTORY"), (3, "COMMON_FACTORY"), (4, "COMMON_FACTORY")],
                [(item.line, item.rule) for item in violations],
            )

    def test_sdkman_core_native_decodes_unicode_hooks_and_blocks_process_spawning_adapters(self):
        hook_cases = (
            ("leading_hooks", 'val url = "hooks/post/$candidate"', [1]),
            ("unicode_slash_hooks", 'val url = "\\u002fhooks\\u002fpost"', [1]),
            ("unicode_h_hooks", 'val url = "https://api.sdkman.io/2/\\u0068ooks/post"', [1]),
            ("unicode_upper_hooks", 'val url = "\\u0048OOKS\\u002fpre/java"', [1]),
            ("raw_multiline_leading_hooks", 'val url = """\nhooks/post/java/21\n"""', [2]),
        )
        for label, source, expected_lines in hook_cases:
            with self.subTest(case=label):
                violations = self.check_sdkman(source)
                self.assertEqual(expected_lines, [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})

        for benign in (
            'val raw = """\\u0068ooks/post"""',
            'val escaped = "\\\\u0068ooks/post"',
            'val webhook = "https://example.com/webhooks/post"',
        ):
            with self.subTest(benign=benign):
                self.assertEqual([], self.check_sdkman(benign))

        for adapter in (
            "SecretToolExecutor",
            "JvmTerminalLauncher",
            "JvmBrowserLauncher",
            "JvmDesktopNotificationService",
        ):
            with self.subTest(adapter=adapter, form="direct_import_and_call"):
                violations = self.check_sdkman(
                    f"import {PACKAGE}.data.{adapter}\nval runner = {adapter}()\n"
                )
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(adapter=adapter, form="aliased_import_and_call"):
                violations = self.check_sdkman(
                    f"import {PACKAGE}.data.{adapter} as Spawner\nval runner = Spawner()\n"
                )
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(adapter=adapter, form="qualified_reference"):
                violations = self.check_sdkman(f"val runner = {PACKAGE}.data.{adapter}()\n")
                self.assertEqual([1], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})

    def test_cli_checks_sdkman_core_native_rule(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            native_file = self.write_sdkman_fixture(
                root,
                "ApiClient.kt",
                f'package {PACKAGE}.sdkman\nval endpoint = "$base/hooks/post/$candidate"\n',
            )
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn("shared/src/jvmMain/kotlin/com/worxbend/zephyr/sdkman/ApiClient.kt:2: SDKMAN_CORE_NATIVE", result.stdout)
            native_file.write_text(
                f'package {PACKAGE}.sdkman\nval initPath = "bin/sdkman-init.sh"\n',
                encoding="utf-8",
            )
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode, result.stdout)
            self.assertIn("1 commonMain Kotlin files, 1 sdkman Kotlin files, 0 violations", result.stdout)

    def test_repository_scans_relocated_sdkman_package_files_in_jvm_main(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            self.write_sdkman_fixture(root)
            other_dir = root / JVM_MAIN / "com/worxbend/zephyr/other"
            other_dir.mkdir(parents=True)
            (other_dir / "Sneaky.kt").write_text(
                f'package {PACKAGE}.sdkman.sneaky\nimport java.lang.Runtime.getRuntime\nval rt = getRuntime()\n',
                encoding="utf-8",
            )
            violations, common_count, sdkman_count = check_repository(root)
            self.assertEqual(1, common_count)
            self.assertEqual(2, sdkman_count)
            self.assertEqual(
                [(1, LAYOUT), (2, "SDKMAN_CORE_NATIVE"), (3, "SDKMAN_CORE_NATIVE")],
                [(item.line, item.rule) for item in violations],
            )

    def test_jvm_desktop_and_tests_are_outside_scope(self):
        for path in ("shared/src/jvmMain/kotlin/Adapter.kt", "desktopApp/src/main/kotlin/main.kt", "shared/src/commonTest/kotlin/PlanTest.kt"):
            with self.subTest(path=path):
                self.assertEqual([], check_source(Path(path), "import java.nio.file.Files\nval repository = createSdkmanRepository()"))

    def test_repository_discovers_new_factories_without_blanket_create_rule(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            directory = root / COMMON / "com/worxbend/zephyr/data"
            directory.mkdir(parents=True)
            (directory / "NewService.kt").write_text(f"package {PACKAGE}.data\nexpect fun createFutureService(): FutureService", encoding="utf-8")
            (directory.parent / "Screen.kt").write_text(f"package {PACKAGE}\nval service = createFutureService()\nfun createPureModel() = Model()", encoding="utf-8")
            self.write_sdkman_fixture(root)
            with mock.patch.object(architecture_check, "tokenize", wraps=tokenize) as spy:
                violations, common_count, sdkman_count = check_repository(root)
            self.assertEqual(2, common_count)
            self.assertEqual(1, sdkman_count)
            self.assertEqual(2, spy.call_count)
            self.assertEqual(1, len(violations))
            self.assertIn("createFutureService", violations[0].detail)

    def test_missing_and_empty_source_trees_fail_closed(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            with self.assertRaises(ValueError):
                check_repository(root)
            (root / COMMON).mkdir(parents=True)
            with self.assertRaises(ValueError):
                check_repository(root)
            (root / COMMON / "App.kt").write_text("val ok = 1\n", encoding="utf-8")
            # Missing SDKMAN_CORE directory must fail closed.
            with self.assertRaisesRegex(ValueError, "missing SDKMAN core"):
                check_repository(root)
            # Empty SDKMAN_CORE directory must fail closed.
            (root / SDKMAN_CORE).mkdir(parents=True)
            with self.assertRaisesRegex(ValueError, "no Kotlin production files"):
                check_repository(root)
            # CLI returns exit status 2 on missing/empty SDKMAN_CORE.
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(2, result.returncode)
            self.assertIn("no Kotlin production files", result.stderr)

    def test_cli_exit_status_and_relative_diagnostic(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            directory = root / COMMON
            directory.mkdir(parents=True)
            fixture = directory / "Screen.kt"
            fixture.write_text("val service = createClipboardService()", encoding="utf-8")
            self.write_sdkman_fixture(root)
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn("shared/src/commonMain/kotlin/Screen.kt:1: COMMON_FACTORY", result.stdout)
            fixture.write_text("val text = \"createClipboardService()\"", encoding="utf-8")
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode)
            self.assertIn("1 commonMain Kotlin files, 1 sdkman Kotlin files, 0 violations", result.stdout)

    def test_cli_rejects_feature_screen_declaring_root_package(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            directory = root / COMMON / "com/worxbend/zephyr/features/catalog"
            directory.mkdir(parents=True)
            screen = directory / "BrowseScreens.kt"
            screen.write_text(f"package {PACKAGE}\n\ninternal fun BrowseScreen() = Unit\n", encoding="utf-8")
            self.write_sdkman_fixture(root)
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn("com/worxbend/zephyr/features/catalog/BrowseScreens.kt:1: PACKAGE_DIRECTORY", result.stdout)
            screen.write_text(f"package {PACKAGE}.features.catalog\n\ninternal fun BrowseScreen() = Unit\n", encoding="utf-8")
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode, result.stdout)

    def test_sdkman_core_native_blocks_desktop_and_process_spawning_helpers_and_factories(self):
        forbidden_adapters = (
            ("readGsettings", f"{PACKAGE}.readGsettings", "readGsettings(\"schema\", \"key\")"),
            ("isSystemDarkMode", f"{PACKAGE}.isSystemDarkMode", "isSystemDarkMode()"),
            ("isSystemReducedMotion", f"{PACKAGE}.isSystemReducedMotion", "isSystemReducedMotion()"),
            ("SecretToolProxyStore", f"{PACKAGE}.data.SecretToolProxyStore", "SecretToolProxyStore()"),
            ("JvmProxyConfigurationService", f"{PACKAGE}.data.JvmProxyConfigurationService", "JvmProxyConfigurationService()"),
            ("createTerminalLauncher", f"{PACKAGE}.data.createTerminalLauncher", "createTerminalLauncher()"),
            ("createBrowserLauncher", f"{PACKAGE}.data.createBrowserLauncher", "createBrowserLauncher()"),
            ("createDesktopNotificationService", f"{PACKAGE}.data.createDesktopNotificationService", "createDesktopNotificationService()"),
            ("createProxyConfigurationService", f"{PACKAGE}.data.createProxyConfigurationService", "createProxyConfigurationService()"),
            ("createDesktopProxyConfigurationService", f"{PACKAGE}.data.createDesktopProxyConfigurationService", "createDesktopProxyConfigurationService()"),
        )
        for symbol, fqn, call in forbidden_adapters:
            with self.subTest(symbol=symbol, form="direct_import_and_call"):
                violations = self.check_sdkman(f"import {fqn}\nval x = {call}\n")
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(symbol=symbol, form="qualified_reference"):
                violations = self.check_sdkman(f"val x = {fqn}\n")
                self.assertEqual([1], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(symbol=symbol, form="member_import_and_call"):
                violations = self.check_sdkman(f"import {fqn}.Companion\nval x = Companion\n")
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(symbol=symbol, form="aliased_import_and_call"):
                violations = self.check_sdkman(f"import {fqn} as ForbiddenHelper\nval x = ForbiddenHelper\n")
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})
            with self.subTest(symbol=symbol, form="aliased_member_import_and_call"):
                violations = self.check_sdkman(f"import {fqn}.Companion as ForbiddenComp\nval x = ForbiddenComp\n")
                self.assertEqual([1, 2], [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})

        desktop_cases = (
            ("direct_import", "import java.awt.Desktop\nval d = Desktop.getDesktop()\n", [1, 2], [1, 2]),
            ("aliased_import", "import java.awt.Desktop as AwtDesktop\nval d = AwtDesktop.getDesktop()\n", [1, 2], [1, 2]),
            ("member_import", "import java.awt.Desktop.getDesktop\nval d = getDesktop()\n", [1, 2], [1, 2]),
            ("aliased_member_import", "import java.awt.Desktop.getDesktop as desk\nval d = desk()\n", [1, 2], [1, 2]),
            ("qualified_reference", "val d = java.awt.Desktop.getDesktop()\n", [1], [1]),
            ("wildcard_awt_import", "import java.awt.*\nval d = Desktop.getDesktop()\n", [2], [1]),
        )
        for label, source, expected_sdkman_lines, expected_jvm_dep_lines in desktop_cases:
            with self.subTest(desktop_case=label):
                violations = self.check_sdkman(source)
                sdkman_lines = [item.line for item in violations if item.rule == "SDKMAN_CORE_NATIVE"]
                jvm_dep_lines = [item.line for item in violations if item.rule == "JVM_DEPENDENCY"]
                self.assertEqual(expected_sdkman_lines, sdkman_lines)
                self.assertEqual(expected_jvm_dep_lines, jvm_dep_lines)
                self.assertEqual({"SDKMAN_CORE_NATIVE", "JVM_DEPENDENCY"}, {item.rule for item in violations})

        # Passing counterpart: native HTTP/filesystem code without desktop/process helpers.
        self.assertEqual(
            [],
            check_source(
                SDKMAN_CORE / "CleanNative.kt",
                f"package {PACKAGE}.sdkman\nimport java.net.URI\nval uri = URI.create(\"https://api.sdkman.io/2\")\n",
            ),
        )

    def test_nonvisual_and_core_layers_forbid_generated_resources_and_androidx_ui_lifecycle_prefixes(self):
        forbidden_targets = (
            "zephyr.shared.generated.resources.Res",
            "androidx.lifecycle.ViewModel",
            "androidx.savedstate.SavedState",
            "androidx.navigationevent.NavigationEvent",
        )
        isolated_suffixes = (
            "domain/Plan.kt",
            "application/Execute.kt",
            "actions/Contract.kt",
            "logging/Logger.kt",
            "data/Port.kt",
            "settings/Model.kt",
            "features/settings/SettingsPresenter.kt",
            "features/maintenance/CleanupPresentation.kt",
            "runtime/Policy.kt",
            "viewmodel/Facade.kt",
        )
        for suffix in isolated_suffixes:
            for target in forbidden_targets:
                with self.subTest(suffix=suffix, target=target, form="import"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"import {target}\n", suffix))
                with self.subTest(suffix=suffix, target=target, form="qualified"):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"val leaked = {target}\n", suffix))

        # Passing counterparts: Compose screens and root UI files remain allowed to use these prefixes.
        for ui_suffix, pkg in (
            ("ZephyrUiPrimitives.kt", PACKAGE),
            ("features/settings/SettingsScreen.kt", f"{PACKAGE}.features.settings"),
        ):
            with self.subTest(ui_suffix=ui_suffix):
                source = f"package {pkg}\n" + "\n".join(f"import {target}" for target in forbidden_targets) + "\n"
                self.assertEqual([], self.check(source, ui_suffix, layout=True))

    def test_jvm_main_enforces_package_directory_for_all_kotlin_files(self):
        # Single-file check_source enforces PACKAGE_DIRECTORY on non-sdkman jvmMain files.
        for rel_suffix, expected_pkg, wrong_pkg in (
            ("com/worxbend/zephyr/Platform.jvm.kt", PACKAGE, f"{PACKAGE}.data"),
            ("com/worxbend/zephyr/data/JvmAdapter.kt", f"{PACKAGE}.data", f"{PACKAGE}.settings"),
            ("com/worxbend/zephyr/storage/Store.kt", f"{PACKAGE}.storage", PACKAGE),
            ("com/worxbend/zephyr/logging/Redactor.kt", f"{PACKAGE}.logging", f"{PACKAGE}.data"),
            ("com/worxbend/zephyr/settings/Codec.kt", f"{PACKAGE}.settings", f"{PACKAGE}.domain"),
        ):
            target = JVM_MAIN / rel_suffix
            with self.subTest(path=rel_suffix, case="wrong_package"):
                violations = check_source(target, f"package {wrong_pkg}\nval ok = 1\n")
                self.assertEqual([(1, LAYOUT)], [(item.line, item.rule) for item in violations])
                self.assertIn(f"declare {expected_pkg}", violations[0].detail)
            with self.subTest(path=rel_suffix, case="missing_package"):
                violations = check_source(target, "val ok = 1\n")
                self.assertEqual([(1, LAYOUT)], [(item.line, item.rule) for item in violations])
                self.assertIn(f"declare {expected_pkg}", violations[0].detail)
            with self.subTest(path=rel_suffix, case="matching_package"):
                self.assertEqual([], check_source(target, f"package {expected_pkg}\nimport java.nio.file.Files\nval ok = 1\n"))

        # Repository check_repository enforces PACKAGE_DIRECTORY across non-sdkman jvmMain files (failing -> passing).
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            self.write_sdkman_fixture(root)
            jvm_storage = root / JVM_MAIN / "com/worxbend/zephyr/storage"
            jvm_storage.mkdir(parents=True)
            storage_file = jvm_storage / "Store.kt"
            storage_file.write_text(f"package {PACKAGE}.data\nval ok = 1\n", encoding="utf-8")

            violations, _, _ = check_repository(root)
            self.assertEqual(
                [("shared/src/jvmMain/kotlin/com/worxbend/zephyr/storage/Store.kt", 1, LAYOUT)],
                [(item.path, item.line, item.rule) for item in violations],
            )

            storage_file.write_text(f"package {PACKAGE}.storage\nval ok = 1\n", encoding="utf-8")
            violations, _, _ = check_repository(root)
            self.assertEqual([], violations)

    def test_jvm_main_rejects_ui_and_outward_package_dependencies(self):
        forbidden_targets = (
            "androidx.compose.runtime.Composable",
            "org.jetbrains.compose.resources.Res",
            "zephyr.shared.generated.resources.Res",
            "androidx.lifecycle.ViewModel",
            "androidx.savedstate.SavedState",
            "androidx.navigationevent.NavigationEvent",
            f"{PACKAGE}.features.settings.SettingsScreen",
            f"{PACKAGE}.viewmodel.ZephyrViewModel",
            f"{PACKAGE}.runtime.AppPolicyCoordinator",
            f"{PACKAGE}.application.OperationCoordinator",
            f"{PACKAGE}.actions.ZephyrActionRequest",
        )
        jvm_targets = (
            ("com/worxbend/zephyr/Platform.jvm.kt", PACKAGE),
            ("com/worxbend/zephyr/data/JvmAdapter.kt", f"{PACKAGE}.data"),
            ("com/worxbend/zephyr/sdkman/Client.kt", f"{PACKAGE}.sdkman"),
            ("com/worxbend/zephyr/storage/Store.kt", f"{PACKAGE}.storage"),
            ("com/worxbend/zephyr/logging/Redactor.kt", f"{PACKAGE}.logging"),
            ("com/worxbend/zephyr/settings/Codec.kt", f"{PACKAGE}.settings"),
        )
        for rel_suffix, pkg in jvm_targets:
            target_path = JVM_MAIN / rel_suffix
            for dep in forbidden_targets:
                parent_pkg = dep.rsplit(".", 1)[0]
                with self.subTest(path=rel_suffix, dep=dep, form="direct_import"):
                    violations = check_source(target_path, f"package {pkg}\nimport {dep}\n")
                    self.assertEqual([(2, "JVM_DEPENDENCY")], [(v.line, v.rule) for v in violations])
                with self.subTest(path=rel_suffix, dep=dep, form="wildcard_import"):
                    violations = check_source(target_path, f"package {pkg}\nimport {parent_pkg}.*\nval product = a * b\n")
                    self.assertEqual([(2, "JVM_DEPENDENCY")], [(v.line, v.rule) for v in violations])
                with self.subTest(path=rel_suffix, dep=dep, form="aliased_import"):
                    violations = check_source(target_path, f"package {pkg}\nimport {dep} as Leaked\nval x = Leaked\n")
                    self.assertEqual([(2, "JVM_DEPENDENCY"), (3, "JVM_DEPENDENCY")], [(v.line, v.rule) for v in violations])
                with self.subTest(path=rel_suffix, dep=dep, form="qualified_reference"):
                    violations = check_source(target_path, f"package {pkg}\nval x = {dep}\n")
                    self.assertEqual([(2, "JVM_DEPENDENCY")], [(v.line, v.rule) for v in violations])

        # Failing-then-passing repository check across jvmMain (okio and inward common packages remain allowed).
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            self.write_sdkman_fixture(root)
            jvm_data = root / JVM_MAIN / "com/worxbend/zephyr/data"
            jvm_data.mkdir(parents=True)
            adapter_file = jvm_data / "JvmAdapter.kt"
            adapter_file.write_text(
                f"package {PACKAGE}.data\n"
                "import androidx.compose.runtime.Composable\n"
                f"import {PACKAGE}.viewmodel.ZephyrViewModel\n"
                "val ok = 1\n",
                encoding="utf-8",
            )

            violations, _, _ = check_repository(root)
            self.assertEqual(
                [
                    ("shared/src/jvmMain/kotlin/com/worxbend/zephyr/data/JvmAdapter.kt", 2, "JVM_DEPENDENCY"),
                    ("shared/src/jvmMain/kotlin/com/worxbend/zephyr/data/JvmAdapter.kt", 3, "JVM_DEPENDENCY"),
                ],
                [(v.path, v.line, v.rule) for v in violations],
            )

            adapter_file.write_text(
                f"package {PACKAGE}.data\n"
                "import okio.FileSystem\n"
                f"import {PACKAGE}.domain.Candidate\n"
                f"import {PACKAGE}.data.SdkmanRepository\n"
                f"import {PACKAGE}.settings.AppSettings\n"
                f"import {PACKAGE}.logging.ZephyrLogger\n"
                "val fs = FileSystem.SYSTEM\n",
                encoding="utf-8",
            )
            violations, _, _ = check_repository(root)
            self.assertEqual([], violations)

    def test_jvm_sdkman_and_storage_reject_swing_and_awt_while_data_allows_them(self):
        swing_awt_cases = (
            ("swing_import", "import javax.swing.JFileChooser\nval c = JFileChooser()\n", [2, 3]),
            ("swing_wildcard", "import javax.swing.*\nval product = a * b\n", [2]),
            ("swing_alias", "import javax.swing.JOptionPane as Dialog\nval d = Dialog\n", [2, 3]),
            ("swing_qualified", "val d = javax.swing.SwingUtilities.isEventDispatchThread()\n", [2]),
            ("awt_import", "import java.awt.Toolkit\nval t = Toolkit.getDefaultToolkit()\n", [2, 3]),
            ("awt_wildcard", "import java.awt.*\nval product = a * b\n", [2]),
            ("awt_alias", "import java.awt.Toolkit as Tk\nval t = Tk.getDefaultToolkit()\n", [2, 3]),
            ("awt_qualified", "val t = java.awt.Toolkit.getDefaultToolkit()\n", [2]),
        )
        for rel_suffix, pkg in (
            ("com/worxbend/zephyr/sdkman/Client.kt", f"{PACKAGE}.sdkman"),
            ("com/worxbend/zephyr/storage/Store.kt", f"{PACKAGE}.storage"),
        ):
            target_path = JVM_MAIN / rel_suffix
            for label, body, expected_lines in swing_awt_cases:
                with self.subTest(path=rel_suffix, case=label):
                    violations = check_source(target_path, f"package {pkg}\n{body}")
                    self.assertEqual(expected_lines, [v.line for v in violations if v.rule == "JVM_DEPENDENCY"])
                    self.assertEqual({"JVM_DEPENDENCY"}, {v.rule for v in violations})

        # Relocating a storage-package file into data/ must not bypass the Swing/AWT prohibition.
        relocated = check_source(
            JVM_MAIN / "com/worxbend/zephyr/data/Relocated.kt",
            f"package {PACKAGE}.storage\nimport javax.swing.JFileChooser\n",
        )
        self.assertEqual([(1, LAYOUT), (2, "JVM_DEPENDENCY")], [(v.line, v.rule) for v in relocated])

        # Passing counterpart: jvmMain/data desktop adapters may use Swing and AWT.
        data_ok = check_source(
            JVM_MAIN / "com/worxbend/zephyr/data/DocumentDialogs.kt",
            f"package {PACKAGE}.data\n"
            "import java.awt.Toolkit\n"
            "import javax.swing.JFileChooser\n"
            "val c = JFileChooser()\n"
            "val t = Toolkit.getDefaultToolkit()\n",
        )
        self.assertEqual([], data_ok)

        # Failing-then-passing repository check on storage/.
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            self.write_sdkman_fixture(root)
            storage_dir = root / JVM_MAIN / "com/worxbend/zephyr/storage"
            storage_dir.mkdir(parents=True)
            store_file = storage_dir / "Store.kt"
            store_file.write_text(
                f"package {PACKAGE}.storage\nimport javax.swing.JFileChooser\nval c = JFileChooser()\n",
                encoding="utf-8",
            )
            violations, _, _ = check_repository(root)
            self.assertEqual(
                [
                    ("shared/src/jvmMain/kotlin/com/worxbend/zephyr/storage/Store.kt", 2, "JVM_DEPENDENCY"),
                    ("shared/src/jvmMain/kotlin/com/worxbend/zephyr/storage/Store.kt", 3, "JVM_DEPENDENCY"),
                ],
                [(v.path, v.line, v.rule) for v in violations],
            )
            store_file.write_text(
                f"package {PACKAGE}.storage\nimport java.nio.file.Files\nval ok = Files.exists(p)\n",
                encoding="utf-8",
            )
            violations, _, _ = check_repository(root)
            self.assertEqual([], violations)

    def test_annotated_private_and_actual_jvm_helpers_are_not_discovered_as_factories(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_root = root / COMMON / "com/worxbend/zephyr"
            common_root.mkdir(parents=True)
            screen_file = common_root / "Screen.kt"
            screen_file.write_text(
                f"package {PACKAGE}\n"
                "val okPrivate1 = createAnnotatedPrivateHelper()\n"
                "val okPrivate2 = createMultiAnnotatedPrivateHelper()\n"
                "val okPrivate3 = createAnnotatedGenericPrivateHelper()\n"
                "val okActual = createAnnotatedActualHelper()\n"
                "val badInternal = createAnnotatedInternalBridge()\n"
                "val badPublic = createMarkerAnnotatedPublicBridge()\n",
                encoding="utf-8",
            )
            jvm_data = root / JVM_MAIN / "com/worxbend/zephyr/data"
            jvm_data.mkdir(parents=True)
            (jvm_data / "AnnotatedHelpers.kt").write_text(
                f"package {PACKAGE}.data\n"
                'private @Suppress("unused") fun createAnnotatedPrivateHelper(): Any = Any()\n'
                '@Suppress("unused") private @OptIn(ExperimentalApi::class) @Marker fun createMultiAnnotatedPrivateHelper(): Any = Any()\n'
                "private @kotlin.jvm.JvmSynthetic fun <T : Any> createAnnotatedGenericPrivateHelper(): Any = Any()\n"
                'actual @Suppress("unused") fun createAnnotatedActualHelper(): Any = Any()\n'
                'internal @Suppress("unused") fun createAnnotatedInternalBridge(): Any = Any()\n'
                "@Marker fun createMarkerAnnotatedPublicBridge(): Any = Any()\n",
                encoding="utf-8",
            )
            self.write_sdkman_fixture(root)

            violations, _, _ = check_repository(root)
            self.assertEqual(
                [(6, "COMMON_FACTORY"), (7, "COMMON_FACTORY")],
                [(v.line, v.rule) for v in violations],
            )

            # Passing counterpart: calling only the annotated private/actual helpers produces zero violations.
            screen_file.write_text(
                f"package {PACKAGE}\n"
                "val okPrivate1 = createAnnotatedPrivateHelper()\n"
                "val okPrivate2 = createMultiAnnotatedPrivateHelper()\n"
                "val okPrivate3 = createAnnotatedGenericPrivateHelper()\n"
                "val okActual = createAnnotatedActualHelper()\n",
                encoding="utf-8",
            )
            violations, _, _ = check_repository(root)
            self.assertEqual([], violations)

    def test_annotated_and_generic_expect_factory_declarations_are_recognized(self):
        # Single-file contract exemption for annotated and generic expect declarations.
        contract_source = (
            f"package {PACKAGE}.data\n"
            'expect @Suppress("unused") fun createSdkmanRepository(): SdkmanRepository\n'
            'public expect @Marker @OptIn(ExperimentalApi::class) fun createClipboardService(): ClipboardService\n'
            "expect fun <T : Any> createDiagnosticsExporter(): DiagnosticsExporter\n"
            'public expect @Suppress("unused") fun <T : Comparable<T>, U> createOperationStore(): OperationStore\n'
        )
        self.assertEqual([], self.check(contract_source, "data/Contracts.kt", layout=True))

        # Non-expect annotated generic declaration in contract file is still rejected.
        non_expect_source = (
            f"package {PACKAGE}.data\n"
            '@Suppress("unused") fun <T : Any> createSdkmanRepository(): SdkmanRepository = real()\n'
        )
        self.assertIn("COMMON_FACTORY", self.rules(non_expect_source, "data/Contracts.kt", layout=True))

        # Repository-wide auto-discovery recognizes annotated and generic expect factories (failing -> passing).
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            data_dir = root / COMMON / "com/worxbend/zephyr/data"
            data_dir.mkdir(parents=True)
            (data_dir / "FutureServices.kt").write_text(
                f"package {PACKAGE}.data\n"
                'expect @Suppress("unused") fun createAnnotatedFutureService(): Any\n'
                "expect fun <T : Any> createGenericFutureService(): Any\n"
                'public expect @Marker @OptIn(ExperimentalApi::class) fun <T : Comparable<T>, U> createAnnotatedGenericService(): Any\n',
                encoding="utf-8",
            )
            screen_file = root / COMMON / "com/worxbend/zephyr/Screen.kt"
            screen_file.write_text(
                f"package {PACKAGE}\n"
                "val a = createAnnotatedFutureService()\n"
                "val b = createGenericFutureService<String>()\n"
                "val c = createAnnotatedGenericService<Int, String>()\n",
                encoding="utf-8",
            )
            self.write_sdkman_fixture(root)

            violations, _, _ = check_repository(root)
            self.assertEqual(
                [(2, "COMMON_FACTORY"), (3, "COMMON_FACTORY"), (4, "COMMON_FACTORY")],
                [(v.line, v.rule) for v in violations],
            )

            screen_file.write_text(f"package {PACKAGE}\nval ok = 1\n", encoding="utf-8")
            violations, _, _ = check_repository(root)
            self.assertEqual([], violations)


if __name__ == "__main__":
    unittest.main()
