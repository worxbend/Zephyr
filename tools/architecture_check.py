#!/usr/bin/env python3
"""Dependency, package-directory, and native-SDKMAN checks for Kotlin production code; no compiler or third-party deps.

This is a lexical guard, not Kotlin name resolution. See ARCHITECTURE.md for
scope and limitations. Comments/literal text are ignored for code tokens (while
string literal segments are scanned for forbidden remote /hooks/ endpoints in
the native SDKMAN core), template expressions are checked, and diagnostic
offsets refer to the original source.
"""

import argparse
from dataclasses import dataclass
from pathlib import Path
import re
import sys


PACKAGE = "com.worxbend.zephyr"
COMMON = Path("shared/src/commonMain/kotlin")
JVM_MAIN = Path("shared/src/jvmMain/kotlin")
SDKMAN_PACKAGE = PACKAGE + ".sdkman"
SDKMAN_CORE = JVM_MAIN / "com/worxbend/zephyr/sdkman"
STORAGE_PACKAGE = PACKAGE + ".storage"
STORAGE_CORE = JVM_MAIN / "com/worxbend/zephyr/storage"
SDKMAN_NATIVE_FORBIDDEN_NAMES = {"ProcessBuilder", "Process", "ProcessHandle", "Runtime"}
SDKMAN_NATIVE_FORBIDDEN_PREFIXES = ("org.apache.commons.exec", "java.awt.Desktop")
SDKMAN_NATIVE_FORBIDDEN_ADAPTERS = {
    "SecretToolExecutor",
    "SecretToolProxyStore",
    "JvmTerminalLauncher",
    "JvmBrowserLauncher",
    "JvmDesktopNotificationService",
    "JvmProxyConfigurationService",
    "readGsettings",
    "isSystemDarkMode",
    "isSystemReducedMotion",
    "createTerminalLauncher",
    "createBrowserLauncher",
    "createDesktopNotificationService",
    "createProxyConfigurationService",
    "createDesktopProxyConfigurationService",
}
HOOKS_ENDPOINT_PATTERN = re.compile(r"(?:^|/)hooks/", re.IGNORECASE | re.MULTILINE)
# Stable platform factories, supplemented by expect declarations and jvmMain shared-package factories found in source.
FACTORIES = {
    "create" + name
    for name in (
        "ActivityStore", "AppSettingsRepository", "BrowserLauncher",
        "ClipboardService", "DesktopNotificationService",
        "DesktopProxyConfigurationService", "DesktopSdkmanHomeConfigurationService",
        "DiagnosticsExporter", "EnvironmentSnapshotService",
        "OperationJournalExporter", "OperationStore",
        "PortablePreferencesService", "ProjectToolchainService",
        "ProxyConfigurationService", "SdkmanHomeConfigurationService",
        "SdkmanRepository", "TerminalLauncher",
    )
}
PLATFORM_PREFIXES = (
    "java", "javax", "jdk", "sun", "android", "kotlin.jvm",
    "kotlin.concurrent", "kotlin.io.path", "kotlin.system",
    "kotlinx.coroutines.swing", "org.apache.commons.exec", "okio",
)
# Fully qualified code must use a real Java namespace, not a local candidate
# variable such as `java.identifier` or `jdk.installedVersions`.
PLATFORM_CODE_PREFIXES = tuple(
    "java." + namespace for namespace in (
        "awt", "beans", "io", "lang", "math", "net", "nio", "rmi",
        "security", "sql", "text", "time", "util",
    )
) + ("javax", "jdk.internal", "sun.misc", "android", "kotlin.jvm",
     "kotlin.concurrent", "kotlin.io.path", "kotlin.system",
     "kotlinx.coroutines.swing", "org.apache.commons.exec", "okio")
COMPOSE_PREFIXES = ("androidx.compose", "org.jetbrains.compose")
NONVISUAL_FORBIDDEN_PREFIXES = COMPOSE_PREFIXES + (
    "zephyr.shared.generated.resources",
    "androidx.lifecycle",
    "androidx.savedstate",
    "androidx.navigationevent",
    "okio",
)
JVM_NONVISUAL_FORBIDDEN_PREFIXES = tuple(
    prefix for prefix in NONVISUAL_FORBIDDEN_PREFIXES if prefix != "okio"
)
JVM_OUTWARD_PACKAGES = tuple(
    PACKAGE + "." + layer
    for layer in ("features", "viewmodel", "runtime", "application", "actions")
)
JVM_HEADLESS_FORBIDDEN_PREFIXES = ("javax.swing", "java.awt")
CORE_LAYER_ALLOWED = {
    "domain": ("domain",),
    "logging": ("logging",),
    "actions": ("domain", "actions"),
    "settings": ("domain", "settings", "logging"),
    "data": ("domain", "data", "settings"),
    "application": ("domain", "application", "data", "settings", "logging"),
}
NONVISUAL_LAYERS = ("runtime", "viewmodel")
PROCESS_NAMES = {"Process", "ProcessBuilder", "ProcessHandle", "Runtime", "Thread", "GlobalScope"}
SYSTEM_MEMBERS = {
    "getenv", "getProperty", "getProperties", "setProperty", "setProperties",
    "clearProperty", "currentTimeMillis", "nanoTime", "exit", "gc", "load",
    "loadLibrary", "out", "err", "in", "setOut", "setErr", "setIn",
    "arraycopy", "identityHashCode", "lineSeparator",
}
ADAPTER_NAMES = {
    "SdkmanFilesystemInspector", "SdkmanFilesystemManager",
    "JdkHttpSdkmanApiClient", "SdkmanArchiveExtractor",
    "SdkmanHookNormalizer", "SdkmanConfigStore",
    "SdkmanStorageAndIntegrity", "SdkmanChecksumVerifier",
    "SecretToolExecutor", "SecretToolProxyStore",
    "AtomicDocumentStore", "SettingsSnapshotPersistence",
    "DocumentDialogs", "SwingDocumentDialogs", "DocumentExtensionFileFilter",
    "PreferencesSettingsPersistence", "OperationLedgerCodec",
    "DesktopProxyConfigurationService", "ProxyEnvironmentProvider",
    "DesktopSdkmanHomeConfigurationService", "SdkmanHomePathResolver",
    "ProxyCredentialStore", "ProxySecretStore",
    "SensitiveTextRedactor", "configureSensitiveLogPaths",
    "redactSensitiveText", "registerLogSensitivePathsProvider",
    "AppSettingsCodec", "LegacySettingsCodec",
}
MODIFIERS = {"public", "internal", "private", "protected", "suspend", "inline", "expect"}
JVM_FUN_MODIFIERS = MODIFIERS | {"actual", "tailrec", "operator", "infix", "external"}


@dataclass(frozen=True)
class Token:
    text: str
    offset: int


@dataclass(frozen=True)
class StringLiteral:
    text: str
    offset: int
    raw: bool


@dataclass(frozen=True, order=True)
class Violation:
    path: str
    line: int
    rule: str
    detail: str

    def __str__(self):
        return f"{self.path}:{self.line}: {self.rule}: {self.detail}"


def _lex(source):
    """Lex Kotlin code into code tokens and string literal segments, preserving offsets.

    Support nested block comments, raw/escaped strings, nested interpolated
    strings, character literals and escaped identifiers.
    """
    tokens = []
    literals = []
    size = len(source)

    def code(i, template=False):
        braces = 0
        while i < size:
            char = source[i]
            if source.startswith("//", i):
                end = source.find("\n", i + 2)
                i = size if end < 0 else end
            elif source.startswith("/*", i):
                depth = 1
                i += 2
                while i < size and depth:
                    if source.startswith("/*", i):
                        depth += 1
                        i += 2
                    elif source.startswith("*/", i):
                        depth -= 1
                        i += 2
                    else:
                        i += 1
            elif char == '"':
                i = string(i)
            elif char == "'":
                i += 1
                while i < size:
                    if source[i] == "\\":
                        i += 2
                    elif source[i] == "'":
                        i += 1
                        break
                    else:
                        i += 1
            elif char == "`":
                end = source.find("`", i + 1)
                if end < 0:
                    end = size
                tokens.append(Token(source[i + 1:end], i))
                i = end + 1
            elif char.isalpha() or char == "_":
                start = i
                i += 1
                while i < size and (source[i].isalnum() or source[i] == "_"):
                    i += 1
                tokens.append(Token(source[start:i], start))
            elif template and char == "}" and braces == 0:
                return i + 1
            elif char.isspace():
                i += 1
            else:
                if char == "{":
                    braces += 1
                elif char == "}":
                    braces -= 1
                tokens.append(Token(char, i))
                i += 1
        return i

    def string(i):
        delimiter = '"""' if source.startswith('"""', i) else '"'
        raw = len(delimiter) == 3
        i += len(delimiter)
        chunk_start = i
        while i < size:
            if source.startswith(delimiter, i):
                if raw:
                    end = i
                    while end < size and source[end] == '"':
                        end += 1
                    content_end = end - 3
                    if content_end > chunk_start:
                        literals.append(StringLiteral(source[chunk_start:content_end], chunk_start, True))
                    return end
                if i > chunk_start:
                    literals.append(StringLiteral(source[chunk_start:i], chunk_start, False))
                return i + len(delimiter)
            if not raw and source[i] == "\\":
                i += 2
            elif source.startswith("${", i):
                if i > chunk_start:
                    literals.append(StringLiteral(source[chunk_start:i], chunk_start, raw))
                # Separators prevent literal-adjacent tokens forming a fake name.
                tokens.append(Token("{", i))
                i = code(i + 2, template=True)
                tokens.append(Token("}", i - 1))
                chunk_start = i
            elif source[i] == "$" and i + 1 < size and (source[i + 1].isalpha() or source[i + 1] == "_"):
                if i > chunk_start:
                    literals.append(StringLiteral(source[chunk_start:i], chunk_start, raw))
                start = i + 1
                i = start + 1
                while i < size and (source[i].isalnum() or source[i] == "_"):
                    i += 1
                tokens.append(Token(source[start:i], start))
                chunk_start = i
            else:
                i += 1
        if i > chunk_start:
            literals.append(StringLiteral(source[chunk_start:i], chunk_start, raw))
        return i

    code(0)
    return tokens, literals


def tokenize(source):
    """Lex Kotlin code, including code in ${...} and $name string templates.

    Support nested block comments, raw/escaped strings, nested interpolated
    strings, character literals and escaped identifiers. Preserve offsets.
    """
    return _lex(source)[0]


def qualified(tokens, start):
    """Return dotted name and next index (comments/whitespace already removed)."""
    parts = [tokens[start].text]
    end = start + 1
    while end + 1 < len(tokens) and tokens[end].text == ".":
        parts.append(tokens[end + 1].text)
        end += 2
    return ".".join(parts), end


def inside(name, prefix):
    return name == prefix or name.startswith(prefix + ".")


def _skip_annotation_backward(tokens, index):
    """If tokens[:index + 1] ends with @Annotation or @Annotation(...), return the index before '@'."""
    pos = index
    if pos >= 0 and tokens[pos].text == ")":
        paren_depth = 0
        while pos >= 0:
            if tokens[pos].text == ")":
                paren_depth += 1
            elif tokens[pos].text == "(":
                paren_depth -= 1
                if paren_depth == 0:
                    pos -= 1
                    break
            pos -= 1
        if paren_depth != 0:
            return None
    if pos >= 0 and tokens[pos].text == ">":
        angle_depth = 0
        while pos >= 0:
            if tokens[pos].text == ">":
                angle_depth += 1
            elif tokens[pos].text == "<":
                angle_depth -= 1
                if angle_depth == 0:
                    pos -= 1
                    break
            elif tokens[pos].text in {"{", "}", ";"}:
                return None
            pos -= 1
        if angle_depth != 0:
            return None
    if pos < 0 or not _is_identifier(tokens[pos].text):
        return None
    pos -= 1
    while pos >= 1 and tokens[pos].text == "." and _is_identifier(tokens[pos - 1].text):
        pos -= 2
    if pos >= 1 and tokens[pos].text == ":" and _is_identifier(tokens[pos - 1].text):
        pos -= 2
    if pos >= 0 and tokens[pos].text == "@":
        return pos - 1
    return None


def _collect_fun_modifiers(tokens, fun_index, allowed_modifiers):
    """Collect declaration modifiers immediately before `fun`, skipping @Annotation and @Annotation(...)."""
    modifiers = set()
    k = fun_index - 1
    while k >= 0:
        if tokens[k].text in allowed_modifiers:
            modifiers.add(tokens[k].text)
            k -= 1
            continue
        before_annotation = _skip_annotation_backward(tokens, k)
        if before_annotation is not None:
            k = before_annotation
            continue
        break
    return modifiers


def expect_factory(tokens, index):
    fun_idx = index - 1
    if fun_idx >= 0 and tokens[fun_idx].text == ">":
        angle_depth = 0
        while fun_idx >= 0:
            if tokens[fun_idx].text == ">":
                angle_depth += 1
            elif tokens[fun_idx].text == "<":
                angle_depth -= 1
                if angle_depth == 0:
                    fun_idx -= 1
                    break
            elif tokens[fun_idx].text in {"{", "}", ";"}:
                return False
            fun_idx -= 1
        if angle_depth != 0:
            return False
    if fun_idx < 0 or tokens[fun_idx].text != "fun":
        return False
    if fun_idx > 0 and tokens[fun_idx - 1].text in {".", "::"}:
        return False
    return "expect" in _collect_fun_modifiers(tokens, fun_idx, MODIFIERS)


def _is_identifier(text):
    return bool(text) and (text[0].isalpha() or text[0] == "_")


def _is_import_directive(tokens, index, brace_depth):
    if brace_depth != 0 or tokens[index].text != "import":
        return False
    if index + 1 >= len(tokens):
        return False
    if index > 0:
        prev = tokens[index - 1].text
        if prev in {".", "fun", "val", "var", "::", "="}:
            return False
        if index >= 2 and tokens[index - 2].text == ":" and prev == ":":
            return False
    nxt = tokens[index + 1].text
    return nxt not in {"(", "="} and _is_identifier(nxt)


def _extract_package(tokens):
    """Return (package_name, package_token) for the file's package directive."""
    brace_depth = 0
    for i, token in enumerate(tokens[:-1]):
        if token.text == "{":
            brace_depth += 1
            continue
        if token.text == "}":
            brace_depth = max(0, brace_depth - 1)
            continue
        if brace_depth != 0 or token.text != "package":
            continue
        if i > 0:
            prev = tokens[i - 1].text
            if prev in {".", "fun", "val", "var", "="}:
                continue
            if i >= 2 and tokens[i - 2].text == ":" and prev == ":":
                continue
        if not _is_identifier(tokens[i + 1].text):
            continue
        package, _ = qualified(tokens, i + 1)
        return package, token
    # A missing header is Kotlin's default package; report it at the top.
    return "", Token("", 0)


def check_source(path, source, factories=None):
    """Return violations for one commonMain or jvmMain file, using path AND package scopes."""
    path = Path(path)
    if JVM_MAIN in path.parents:
        tokens, literals = _lex(source)
        return _check_jvm_main(path, source, tokens, literals)
    if COMMON not in path.parents:
        return []
    return _check_tokens(path, source, tokenize(source), factories)


def _decode_non_raw_literal(text):
    """Decode Kotlin \\uXXXX escapes in a non-raw string literal with source offsets."""
    out = []
    offsets = []
    i = 0
    size = len(text)
    hex_digits = "0123456789abcdefABCDEF"
    while i < size:
        if text[i] == "\\" and i + 1 < size:
            nxt = text[i + 1]
            if nxt == "u" and i + 6 <= size and all(ch in hex_digits for ch in text[i + 2:i + 6]):
                out.append(chr(int(text[i + 2:i + 6], 16)))
                offsets.append(i)
                i += 6
                continue
            out.append(text[i])
            offsets.append(i)
            out.append(nxt)
            offsets.append(i + 1)
            i += 2
            continue
        out.append(text[i])
        offsets.append(i)
        i += 1
    return "".join(out), offsets


def _discover_jvm_shared_factories(tokens):
    """Discover non-actual, non-private top-level `fun create[A-Z]\\w*` declarations."""
    discovered = set()
    brace_depth = 0
    paren_depth = 0
    size = len(tokens)
    for i, token in enumerate(tokens):
        if token.text == "{":
            brace_depth += 1
            continue
        if token.text == "}":
            brace_depth = max(0, brace_depth - 1)
            continue
        if token.text == "(":
            paren_depth += 1
            continue
        if token.text == ")":
            paren_depth = max(0, paren_depth - 1)
            continue
        if brace_depth != 0 or paren_depth != 0 or token.text != "fun":
            continue
        if i > 0 and tokens[i - 1].text in {".", "::"}:
            continue
        modifiers = _collect_fun_modifiers(tokens, i, JVM_FUN_MODIFIERS)
        if "actual" in modifiers or "private" in modifiers:
            continue
        j = i + 1
        if j < size and tokens[j].text == "<":
            angle_depth = 0
            while j < size:
                if tokens[j].text == "<":
                    angle_depth += 1
                elif tokens[j].text == ">":
                    angle_depth -= 1
                    if angle_depth == 0:
                        j += 1
                        break
                j += 1
        if j + 1 < size and tokens[j + 1].text == "(" and re.fullmatch(r"create[A-Z]\w*", tokens[j].text):
            discovered.add(tokens[j].text)
    return discovered


def _check_jvm_package_directory(path, source, tokens):
    path = Path(path)
    if JVM_MAIN not in path.parents:
        return []
    package, package_token = _extract_package(tokens)
    directory_package = ".".join(path.relative_to(JVM_MAIN).parts[:-1])
    if package == directory_package:
        return []
    return [
        Violation(
            path.as_posix(),
            source.count("\n", 0, package_token.offset) + 1,
            "PACKAGE_DIRECTORY",
            f"package {package or '<default>'} does not match directory; declare {directory_package or '<default>'}",
        )
    ]


def _check_jvm_dependencies(path, source, tokens):
    path = Path(path)
    if JVM_MAIN not in path.parents:
        return []
    package, _ = _extract_package(tokens)
    in_headless_core = (
        SDKMAN_CORE in path.parents
        or STORAGE_CORE in path.parents
        or inside(package, SDKMAN_PACKAGE)
        or inside(package, STORAGE_PACKAGE)
    )
    violations = set()
    imports = set()
    forbidden_aliases = set()

    def report(token, detail):
        violations.add(
            Violation(
                path.as_posix(),
                source.count("\n", 0, token.offset) + 1,
                "JVM_DEPENDENCY",
                detail,
            )
        )

    brace_depth = 0
    for i, token in enumerate(tokens):
        if token.text == "{":
            brace_depth += 1
            continue
        if token.text == "}":
            brace_depth = max(0, brace_depth - 1)
            continue
        if not _is_import_directive(tokens, i, brace_depth):
            continue
        name, end = qualified(tokens, i + 1)
        imports.update(range(i, end))
        imported = name.split(".")[-1]
        alias = None
        if end + 1 < len(tokens) and tokens[end].text == "as":
            alias = tokens[end + 1].text
            imports.update((end, end + 1))
        bound_name = alias or imported
        if any(inside(name, prefix) for prefix in JVM_NONVISUAL_FORBIDDEN_PREFIXES):
            if _is_identifier(bound_name):
                forbidden_aliases.add(bound_name)
            report(token, f"UI/nonvisual-forbidden import {name} is not allowed in jvmMain")
        if any(inside(name, prefix) for prefix in JVM_OUTWARD_PACKAGES):
            if _is_identifier(bound_name):
                forbidden_aliases.add(bound_name)
            report(token, f"outward package import {name} violates jvmMain inward dependency direction")
        if in_headless_core and any(inside(name, prefix) for prefix in JVM_HEADLESS_FORBIDDEN_PREFIXES):
            if _is_identifier(bound_name):
                forbidden_aliases.add(bound_name)
            report(token, f"Swing/AWT import {name} is not allowed in sdkman or storage packages")

    for i, token in enumerate(tokens):
        if i in imports:
            continue
        name = token.text
        full, _ = qualified(tokens, i)
        is_package_decl = i > 0 and tokens[i - 1].text == "package"
        if name in forbidden_aliases:
            report(token, f"forbidden jvmMain dependency reference {name}")
        if any(inside(full, prefix) for prefix in JVM_NONVISUAL_FORBIDDEN_PREFIXES):
            report(token, f"UI/nonvisual-forbidden reference {full} is not allowed in jvmMain")
        if not is_package_decl and any(inside(full, prefix) for prefix in JVM_OUTWARD_PACKAGES):
            report(token, f"outward package reference {full} violates jvmMain inward dependency direction")
        if in_headless_core and any(inside(full, prefix) for prefix in JVM_HEADLESS_FORBIDDEN_PREFIXES):
            report(token, f"Swing/AWT reference {full} is not allowed in sdkman or storage packages")

    return sorted(violations)


def _check_jvm_main(path, source, tokens, literals):
    if JVM_MAIN not in Path(path).parents:
        return []
    violations = set(_check_jvm_package_directory(path, source, tokens))
    violations.update(_check_jvm_dependencies(path, source, tokens))
    violations.update(_check_sdkman_core_native(path, source, tokens, literals))
    return sorted(violations)


def _check_sdkman_core_native(path, source, tokens, literals):
    path = Path(path)
    package, _ = _extract_package(tokens)
    in_sdkman_dir = SDKMAN_CORE in path.parents
    in_sdkman_pkg = inside(package, SDKMAN_PACKAGE)
    if not (in_sdkman_dir or (JVM_MAIN in path.parents and in_sdkman_pkg)):
        return []
    violations = set(_check_jvm_package_directory(path, source, tokens))
    imports = set()
    aliases = set()
    adapter_aliases = set()

    def report(offset, detail, rule="SDKMAN_CORE_NATIVE"):
        violations.add(
            Violation(path.as_posix(), source.count("\n", 0, offset) + 1, rule, detail)
        )

    brace_depth = 0
    for i, token in enumerate(tokens):
        if token.text == "{":
            brace_depth += 1
            continue
        if token.text == "}":
            brace_depth = max(0, brace_depth - 1)
            continue
        if not _is_import_directive(tokens, i, brace_depth):
            continue
        name, end = qualified(tokens, i + 1)
        imports.update(range(i, end))
        segments = name.split(".")
        imported = segments[-1]
        alias = None
        if end + 1 < len(tokens) and tokens[end].text == "as":
            alias = tokens[end + 1].text
            imports.update((end, end + 1))
        bound_name = alias or imported
        if name == "java.awt.*":
            aliases.add("Desktop")
        if any(seg in SDKMAN_NATIVE_FORBIDDEN_NAMES for seg in segments):
            if _is_identifier(bound_name):
                aliases.add(bound_name)
            report(token.offset, f"process/runtime import {name} violates native SDKMAN core")
        if any(inside(name, prefix) for prefix in SDKMAN_NATIVE_FORBIDDEN_PREFIXES):
            if _is_identifier(bound_name):
                aliases.add(bound_name)
            report(token.offset, f"external process library import {name} violates native SDKMAN core")
        if any(seg in SDKMAN_NATIVE_FORBIDDEN_ADAPTERS for seg in segments):
            if _is_identifier(bound_name):
                adapter_aliases.add(bound_name)
            report(token.offset, f"process-spawning adapter import {name} violates native SDKMAN core")

    for i, token in enumerate(tokens):
        if i in imports:
            continue
        name = token.text
        full, _ = qualified(tokens, i)
        if name in SDKMAN_NATIVE_FORBIDDEN_NAMES or name in aliases:
            report(token.offset, f"process/runtime reference {name} violates native SDKMAN core")
        if any(inside(full, prefix) for prefix in SDKMAN_NATIVE_FORBIDDEN_PREFIXES):
            report(token.offset, f"external process library reference {full} violates native SDKMAN core")
        if name in SDKMAN_NATIVE_FORBIDDEN_ADAPTERS or name in adapter_aliases:
            report(token.offset, f"process-spawning adapter reference {name} violates native SDKMAN core")

    for literal in literals:
        if literal.raw:
            decoded = literal.text
            offsets = None
        else:
            decoded, offsets = _decode_non_raw_literal(literal.text)
        for match in HOOKS_ENDPOINT_PATTERN.finditer(decoded):
            rel_offset = match.start() if offsets is None else offsets[match.start()]
            report(literal.offset + rel_offset, "remote /hooks/ endpoint reference violates native SDKMAN core")

    return sorted(violations)


def _check_tokens(path, source, tokens, factories=None):
    path = Path(path)
    if COMMON not in path.parents:
        return []
    package, package_token = _extract_package(tokens)
    relative = path.relative_to(COMMON)
    package_parts = tuple(PACKAGE.split("."))
    dir_parts = relative.parts[:-1]
    if dir_parts[:len(package_parts)] == package_parts:
        layer_root = dir_parts[len(package_parts)] if len(dir_parts) > len(package_parts) else ""
    else:
        layer_root = dir_parts[0] if dir_parts else ""
    matched_layers = [
        layer for layer in CORE_LAYER_ALLOWED
        if layer_root == layer or inside(package, PACKAGE + "." + layer)
    ]
    core = bool(matched_layers)
    in_features = layer_root == "features" or inside(package, PACKAGE + ".features")
    presenter = in_features and path.name.endswith("Presenter.kt")
    feature_nonvisual = in_features and not path.name.endswith(("Screen.kt", "Screens.kt"))
    nonvisual = any(
        layer_root == layer or inside(package, PACKAGE + "." + layer)
        for layer in NONVISUAL_LAYERS
    )
    isolated = core or feature_nonvisual or nonvisual
    allowed_core = (
        tuple(
            PACKAGE + "." + target
            for target in sorted(set.intersection(*(set(CORE_LAYER_ALLOWED[layer]) for layer in matched_layers)))
        )
        if core
        else ()
    )
    contract = inside(package, PACKAGE + ".data") or inside(package, PACKAGE + ".settings")
    factories = set(FACTORIES if factories is None else factories)
    factory_aliases = set()
    adapter_aliases = set()
    lifecycle_aliases = set()
    violations = set()

    def report(token, rule, detail):
        violations.add(Violation(path.as_posix(), source.count("\n", 0, token.offset) + 1, rule, detail))

    # Directory and package must agree exactly, so a file cannot hide in
    # another package's directory or name a package it does not live in.
    directory_package = ".".join(dir_parts)
    if package != directory_package:
        report(
            package_token,
            "PACKAGE_DIRECTORY",
            f"package {package or '<default>'} does not match directory; declare {directory_package or '<default>'}",
        )

    imports = set()
    brace_depth = 0
    for i, token in enumerate(tokens):
        if token.text == "{":
            brace_depth += 1
            continue
        if token.text == "}":
            brace_depth = max(0, brace_depth - 1)
            continue
        if not _is_import_directive(tokens, i, brace_depth):
            continue
        name, end = qualified(tokens, i + 1)
        imports.update(range(i, end))
        segments = name.split(".")
        imported = segments[-1]
        alias = None
        if end + 1 < len(tokens) and tokens[end].text == "as":
            alias = tokens[end + 1].text
            imports.update((end, end + 1))
        bound_name = alias or imported
        if any(seg.startswith("Jvm") or seg in ADAPTER_NAMES for seg in segments) or any(
            inside(name, prefix) for prefix in (PACKAGE + ".sdkman", PACKAGE + ".storage")
        ):
            if _is_identifier(bound_name):
                adapter_aliases.add(bound_name)
            report(token, "COMMON_ADAPTER", f"concrete adapter import {name}; inject its common contract")
        if any(seg in PROCESS_NAMES for seg in segments):
            if _is_identifier(bound_name):
                lifecycle_aliases.add(bound_name)
            report(token, "COMMON_LIFECYCLE", f"{name} bypasses platform/scoped ownership")
        if any(seg in factories for seg in segments):
            if _is_identifier(bound_name):
                factory_aliases.add(bound_name)
            report(token, "COMMON_FACTORY", f"platform factory import {name}; inject a port from desktopApp")
        if any(inside(name, prefix) for prefix in PLATFORM_PREFIXES):
            report(token, "COMMON_PLATFORM", f"platform dependency {name} belongs in jvmMain")
        if isolated:
            if any(inside(name, prefix) for prefix in NONVISUAL_FORBIDDEN_PREFIXES):
                report(token, "CORE_DEPENDENCY", f"non-core dependency {name}")
            if core:
                external = inside(name, "kotlin") or inside(name, "kotlinx.coroutines")
                if not external and not any(inside(name, prefix) for prefix in allowed_core):
                    report(token, "CORE_DEPENDENCY", f"{name} is outside this package's dependency direction")
            if nonvisual and inside(name, PACKAGE + ".features"):
                report(token, "CORE_DEPENDENCY", f"nonvisual layer cannot depend on {name}")
            if presenter and (
                inside(name, PACKAGE + ".sdkman") or inside(name, PACKAGE + ".storage")
            ):
                report(token, "PRESENTER_DEPENDENCY", f"adapter dependency {name}; depend on a common port")

    for i, token in enumerate(tokens):
        if i in imports:
            continue
        name = token.text
        full, _ = qualified(tokens, i)
        if name in factories or name in factory_aliases:
            if not (contract and expect_factory(tokens, i)):
                report(token, "COMMON_FACTORY", f"platform factory reference {name}; construct it in desktopApp")
        if name.startswith("Jvm") or name in ADAPTER_NAMES or name in adapter_aliases or any(
            inside(full, prefix) for prefix in (PACKAGE + ".sdkman", PACKAGE + ".storage")
        ):
            report(token, "COMMON_ADAPTER", f"concrete adapter reference {name}; inject its common contract")
        if name in PROCESS_NAMES or name in lifecycle_aliases:
            report(token, "COMMON_LIFECYCLE", f"{name} bypasses platform/scoped ownership")
        member = full.split(".", 2)[1] if "." in full else ""
        if name == "System" and member in SYSTEM_MEMBERS:
            report(token, "COMMON_PLATFORM", f"JVM System reference {full}; use an injected platform port")
        if any(inside(full, prefix) for prefix in PLATFORM_CODE_PREFIXES):
            report(token, "COMMON_PLATFORM", f"platform reference {full} belongs in jvmMain")
        if isolated and any(inside(full, prefix) for prefix in NONVISUAL_FORBIDDEN_PREFIXES):
            report(token, "CORE_DEPENDENCY", f"non-core reference {full}")
        if core and inside(full, PACKAGE) and not any(
            inside(full, prefix) for prefix in allowed_core
        ):
            # The package statement names this file, not a dependency.
            if not (i > 0 and tokens[i - 1].text == "package"):
                report(token, "CORE_DEPENDENCY", f"{full} is outside this package's dependency direction")
        if nonvisual and inside(full, PACKAGE + ".features"):
            if not (i > 0 and tokens[i - 1].text == "package"):
                report(token, "CORE_DEPENDENCY", f"nonvisual layer cannot reference {full}")
        if presenter and any(inside(full, prefix) for prefix in (PACKAGE + ".sdkman", PACKAGE + ".storage")):
            report(token, "PRESENTER_DEPENDENCY", f"adapter reference {full}; depend on a common port")
    return sorted(violations)


def check_repository(root):
    root = Path(root)
    directory = root / COMMON
    if not directory.is_dir():
        raise ValueError(f"missing production source directory: {directory}")
    tokenized = {
        path.relative_to(root): (source, tokenize(source))
        for path in sorted(directory.rglob("*.kt"))
        for source in (path.read_text(encoding="utf-8"),)
    }
    if not tokenized:
        raise ValueError(f"no Kotlin production files in {directory}")
    sdkman_dir = root / SDKMAN_CORE
    if not sdkman_dir.is_dir():
        raise ValueError(f"missing SDKMAN core source directory: {sdkman_dir}")
    if not any(sdkman_dir.rglob("*.kt")):
        raise ValueError(f"no Kotlin production files in {sdkman_dir}")
    factories = set(FACTORIES)
    for _, tokens in tokenized.values():
        factories.update(token.text for i, token in enumerate(tokens)
                         if re.fullmatch(r"create[A-Z]\w*", token.text) and expect_factory(tokens, i))
    violations = set()
    sdkman_count = 0
    jvm_dir = root / JVM_MAIN
    for path in sorted(jvm_dir.rglob("*.kt")):
        rel = path.relative_to(root)
        source = path.read_text(encoding="utf-8")
        tokens, literals = _lex(source)
        package, _ = _extract_package(tokens)
        violations.update(_check_jvm_main(rel, source, tokens, literals))
        if (
            inside(package, PACKAGE)
            and not inside(package, SDKMAN_PACKAGE)
            and not inside(package, STORAGE_PACKAGE)
        ):
            factories.update(_discover_jvm_shared_factories(tokens))
        if SDKMAN_CORE in rel.parents or inside(package, SDKMAN_PACKAGE):
            sdkman_count += 1
    for path, (source, tokens) in tokenized.items():
        violations.update(_check_tokens(path, source, tokens, factories))
    return sorted(violations), len(tokenized), sdkman_count


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1])
    args = parser.parse_args(argv)
    try:
        violations, common_count, sdkman_count = check_repository(args.root)
    except (OSError, ValueError) as failure:
        print(f"architecture check failed: {failure}", file=sys.stderr)
        return 2
    for violation in violations:
        print(violation)
    print(
        f"Architecture check: {common_count} commonMain Kotlin files, "
        f"{sdkman_count} sdkman Kotlin files, {len(violations)} violations."
    )
    return 1 if violations else 0


if __name__ == "__main__":
    sys.exit(main())
