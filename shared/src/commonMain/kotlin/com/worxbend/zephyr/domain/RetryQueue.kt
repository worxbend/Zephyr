package com.worxbend.zephyr.domain

enum class RetryableReadOperation(
    val label: String,
) {
    InstalledCandidates("installed toolchains"),
    CandidateCatalog("candidate catalog"),
    CandidateDetail("candidate versions"),
    IntegrityChecks("integrity checks"),
}

data class ReadRetryStatus(
    val operation: RetryableReadOperation,
    val nextAttempt: Int,
    val maximumAttempts: Int,
) {
    init {
        require(maximumAttempts > 0) { "Maximum retry attempts must be positive." }
        require(nextAttempt in 1..maximumAttempts) {
            "Next retry attempt must be within 1..$maximumAttempts."
        }
    }
}
