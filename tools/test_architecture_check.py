"""Synthetic dependency regressions; never construct real JVM/application adapters."""

from pathlib import Path
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import architecture_check
from architecture_check import COMMON, PACKAGE, SDKMAN_CORE, check_repository, check_source, tokenize


LAYOUT = "PACKAGE_DIRECTORY"


class ArchitectureCheckTest(unittest.TestCase):
    def check(self, source, suffix="domain/Plan.kt", layout=False):
        # Dependency fixtures omit package headers; layout has dedicated tests.
        path = COMMON / "com/worxbend/zephyr" / suffix
        return [item for item in check_source(path, source) if layout or item.rule != LAYOUT]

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

    def test_compose_imports_are_forbidden_in_core_and_presenters(self):
        for suffix in (
            "domain/Plan.kt",
            "application/Execute.kt",
            "actions/Contract.kt",
            "logging/Logger.kt",
            "data/Port.kt",
            "settings/Model.kt",
            "features/settings/SettingsPresenter.kt",
            "runtime/Policy.kt",
            "viewmodel/Facade.kt",
        ):
            for target in ("androidx.compose.runtime.*", "org.jetbrains.compose.resources.DrawableResource"):
                with self.subTest(suffix=suffix, target=target):
                    self.assertIn("CORE_DEPENDENCY", self.rules(f"import {target}", suffix))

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
            ("process_builder_alias", 'import java.lang.ProcessBuilder as PB\nfun run() = PB("sh")', [1, 2]),
            ("commons_exec_import", "import org.apache.commons.exec.DefaultExecutor", [1]),
            ("commons_exec_qualified", 'val cmd = org.apache.commons.exec.CommandLine.parse("sh")', [1]),
            ("template_process_builder", 'val text = "${ProcessBuilder("bash")}"', [1]),
            ("hooks_string", 'val url = "https://api.sdkman.io/2/hooks/post/java/21/linuxx64"', [1]),
            ("hooks_interpolated", 'val url = "$apiBase/hooks/pre/$candidate/$version/$platform"', [1]),
            ("hooks_raw_multiline", 'val url = """\nhttps://api.sdkman.io/2/hooks/post/java/21/linuxx64\n"""', [2]),
            ("hooks_uppercase", 'val url = "$apiBase/HOOKS/post/$candidate"', [1]),
        )
        for label, source, expected_lines in cases:
            with self.subTest(case=label):
                violations = check_source(SDKMAN_CORE / "ViolationFixture.kt", source)
                self.assertEqual(expected_lines, [item.line for item in violations])
                self.assertEqual({"SDKMAN_CORE_NATIVE"}, {item.rule for item in violations})

    def test_cli_checks_sdkman_core_native_rule(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            common_dir = root / COMMON / "com/worxbend/zephyr/domain"
            common_dir.mkdir(parents=True)
            (common_dir / "Plan.kt").write_text(f"package {PACKAGE}.domain\nval ok = 1\n", encoding="utf-8")
            sdkman_dir = root / SDKMAN_CORE
            sdkman_dir.mkdir(parents=True)
            native_file = sdkman_dir / "ApiClient.kt"
            native_file.write_text(
                f'package {PACKAGE}.sdkman\nval endpoint = "$base/hooks/post/$candidate"\n',
                encoding="utf-8",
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
            with mock.patch.object(architecture_check, "tokenize", wraps=tokenize) as spy:
                violations, count = check_repository(root)
            self.assertEqual(2, count)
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

    def test_cli_exit_status_and_relative_diagnostic(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            directory = root / COMMON
            directory.mkdir(parents=True)
            fixture = directory / "Screen.kt"
            fixture.write_text("val service = createClipboardService()", encoding="utf-8")
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn("shared/src/commonMain/kotlin/Screen.kt:1: COMMON_FACTORY", result.stdout)
            fixture.write_text("val text = \"createClipboardService()\"", encoding="utf-8")
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode)
            self.assertIn("1 commonMain Kotlin files, 0 violations", result.stdout)

    def test_cli_rejects_feature_screen_declaring_root_package(self):
        with tempfile.TemporaryDirectory(dir=os.environ.get("TMPDIR")) as temporary:
            root = Path(temporary)
            directory = root / COMMON / "com/worxbend/zephyr/features/catalog"
            directory.mkdir(parents=True)
            screen = directory / "BrowseScreens.kt"
            screen.write_text(f"package {PACKAGE}\n\ninternal fun BrowseScreen() = Unit\n", encoding="utf-8")
            command = [sys.executable, str(Path(__file__).with_name("architecture_check.py")), "--root", str(root)]
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(1, result.returncode)
            self.assertIn("com/worxbend/zephyr/features/catalog/BrowseScreens.kt:1: PACKAGE_DIRECTORY", result.stdout)
            screen.write_text(f"package {PACKAGE}.features.catalog\n\ninternal fun BrowseScreen() = Unit\n", encoding="utf-8")
            result = subprocess.run(command, capture_output=True, text=True, check=False)
            self.assertEqual(0, result.returncode, result.stdout)


if __name__ == "__main__":
    unittest.main()
