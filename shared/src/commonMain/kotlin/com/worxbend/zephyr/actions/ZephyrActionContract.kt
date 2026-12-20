package com.worxbend.zephyr.actions

import com.worxbend.zephyr.domain.containsControlCharacters

const val ZEPHYR_ACTION_CONTRACT_VERSION = 1
internal const val MAX_ACTION_ID_LENGTH = 128
internal const val MAX_ACTION_PARAMETER_VALUE_LENGTH = 512
private val ACTION_SEGMENT_PATTERN = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")

object ZephyrActionIds {
    const val REFRESH_INSTALLED = "zephyr.read.refresh-installed"
    const val SCAN_LOCAL_ONLY = "zephyr.read.scan-local-only"
    const val REFRESH_CONNECTIVITY = "zephyr.read.refresh-connectivity"
    const val RUN_DIAGNOSTICS = "zephyr.read.run-connection-diagnostics"
    const val REFRESH_METADATA = "zephyr.review.refresh-metadata"
    const val CHECK_SDKMAN_UPDATES = "zephyr.review.check-sdkman-updates"

    // Keep the original version-1 public constant names source-compatible.
    @Suppress("ktlint:standard:property-naming")
    const val RefreshInstalled = REFRESH_INSTALLED

    @Suppress("ktlint:standard:property-naming")
    const val ScanLocalOnly = SCAN_LOCAL_ONLY

    @Suppress("ktlint:standard:property-naming")
    const val RefreshConnectivity = REFRESH_CONNECTIVITY

    @Suppress("ktlint:standard:property-naming")
    const val RunDiagnostics = RUN_DIAGNOSTICS

    @Suppress("ktlint:standard:property-naming")
    const val RefreshMetadata = REFRESH_METADATA

    @Suppress("ktlint:standard:property-naming")
    const val CheckSdkmanUpdates = CHECK_SDKMAN_UPDATES
}

enum class ZephyrAction(
    val id: String,
) {
    RefreshInstalled(ZephyrActionIds.REFRESH_INSTALLED),
    ScanLocalOnly(ZephyrActionIds.SCAN_LOCAL_ONLY),
    RefreshConnectivity(ZephyrActionIds.REFRESH_CONNECTIVITY),
    RunDiagnostics(ZephyrActionIds.RUN_DIAGNOSTICS),
    RefreshMetadata(ZephyrActionIds.REFRESH_METADATA),
    CheckSdkmanUpdates(ZephyrActionIds.CHECK_SDKMAN_UPDATES),
    ;

    companion object {
        private val byId: Map<String, ZephyrAction> = entries.associateBy(ZephyrAction::id)

        fun fromId(id: String): ZephyrAction? = byId[id]
    }
}

data class ZephyrActionRequest(
    val id: String,
    val contractVersion: Int = ZEPHYR_ACTION_CONTRACT_VERSION,
    val parameters: Map<String, String> = emptyMap(),
)

data class ZephyrActionDescriptor(
    val id: String,
    val title: String,
    val description: String,
    val requiresReview: Boolean,
    val allowedParameters: Set<String> = emptySet(),
) {
    init {
        require(id.isNotBlank() && id.length <= MAX_ACTION_ID_LENGTH && !id.containsControlCharacters()) {
            "Action descriptor ID must be non-blank, bounded, and free of control characters."
        }
        require(title.isNotBlank() && !title.containsControlCharacters()) {
            "Action descriptor title must be non-blank and free of control characters."
        }
        require(description.isNotBlank() && !description.containsControlCharacters()) {
            "Action descriptor description must be non-blank and free of control characters."
        }
        when {
            id.startsWith("zephyr.review.") -> {
                require(ACTION_SEGMENT_PATTERN.matches(id.removePrefix("zephyr.review."))) {
                    "Review action descriptor must include a valid kebab-case action name: $id"
                }
                require(requiresReview) { "Review action descriptor must require review: $id" }
            }

            id.startsWith("zephyr.read.") -> {
                require(ACTION_SEGMENT_PATTERN.matches(id.removePrefix("zephyr.read."))) {
                    "Read action descriptor must include a valid kebab-case action name: $id"
                }
                require(!requiresReview) { "Read action descriptor must not require review: $id" }
            }

            else -> {
                throw IllegalArgumentException(
                    "Action descriptor '$id' must enforce the v1 read/review prefix contract.",
                )
            }
        }
        require(
            allowedParameters.all {
                it.length <= MAX_ACTION_ID_LENGTH &&
                    !it.containsControlCharacters() &&
                    ACTION_SEGMENT_PATTERN.matches(it)
            },
        ) {
            "Allowed action parameter names must be bounded kebab-case identifiers."
        }
    }
}

private val ZEPHYR_ACTION_DESCRIPTORS: Map<ZephyrAction, ZephyrActionDescriptor> =
    ZephyrAction.entries.associateWith { action ->
        val descriptor =
            when (action) {
                ZephyrAction.RefreshInstalled -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.REFRESH_INSTALLED,
                        "Refresh installed state",
                        "Reload local SDKMAN candidates.",
                        false,
                    )
                }

                ZephyrAction.ScanLocalOnly -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.SCAN_LOCAL_ONLY,
                        "Scan local-only versions",
                        "Compare local versions with SDKMAN metadata.",
                        false,
                    )
                }

                ZephyrAction.RefreshConnectivity -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.REFRESH_CONNECTIVITY,
                        "Check connectivity",
                        "Refresh SDKMAN service reachability.",
                        false,
                    )
                }

                ZephyrAction.RunDiagnostics -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.RUN_DIAGNOSTICS,
                        "Run connection diagnostics",
                        "Run a read-only route-aware SDKMAN connection diagnostic.",
                        false,
                    )
                }

                ZephyrAction.RefreshMetadata -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.REFRESH_METADATA,
                        "Refresh metadata",
                        "Open review for an SDKMAN metadata update.",
                        true,
                    )
                }

                ZephyrAction.CheckSdkmanUpdates -> {
                    ZephyrActionDescriptor(
                        ZephyrActionIds.CHECK_SDKMAN_UPDATES,
                        "Check SDKMAN updates",
                        "Open review to verify \$SDKMAN_DIR and refresh SDKMAN API v2 metadata with Zephyr's built-in " +
                            "pure-Kotlin core without modifying external CLI files or executing remote shell scripts.",
                        true,
                    )
                }
            }
        require(descriptor.id == action.id) {
            "Action descriptor ID '${descriptor.id}' does not match '${action.id}'."
        }
        descriptor
    }

val ZEPHYR_ACTIONS: List<ZephyrActionDescriptor> =
    ZephyrAction.entries.map(ZEPHYR_ACTION_DESCRIPTORS::getValue)

internal fun isValidActionParameterValue(value: String): Boolean =
    value.length <= MAX_ACTION_PARAMETER_VALUE_LENGTH && !value.containsControlCharacters()

fun ZephyrActionRequest.validationError(): String? {
    if (contractVersion != ZEPHYR_ACTION_CONTRACT_VERSION) return "Unsupported action contract version."
    if (id.length > MAX_ACTION_ID_LENGTH || id.containsControlCharacters()) return "Invalid action ID."
    val action = ZephyrAction.fromId(id) ?: return "Unknown action ID."
    val descriptor = ZEPHYR_ACTION_DESCRIPTORS.getValue(action)
    if (!parameters.keys.all { it in descriptor.allowedParameters }) return "Action contains unsupported parameters."
    if (parameters.values.any { value -> !isValidActionParameterValue(value) }) {
        return "Action parameter contains invalid content."
    }
    return null
}

fun ZephyrActionRequest.resolveAction(): ZephyrAction? = if (validationError() != null) null else ZephyrAction.fromId(id)

fun interface ZephyrActionHandler {
    fun handle(request: ZephyrActionRequest): Boolean
}
