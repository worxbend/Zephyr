package com.worxbend.zephyr.domain

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class LocalOnlyCandidateScanStatus {
    Pending,
    Active,
    Completed,
    Failed,
}

data class LocalOnlyScanFailure(
    val candidate: String,
    val message: String,
) {
    init {
        require(candidate.isNotBlank()) { "Scan failure candidate must not be blank." }
        require(message.isNotBlank()) { "Scan failure message must not be blank." }
    }
}

data class LocalOnlyCandidateScanProgress(
    val candidate: String,
    val status: LocalOnlyCandidateScanStatus,
    val finding: Candidate? = null,
    val failure: LocalOnlyScanFailure? = null,
) {
    init {
        require(status == LocalOnlyCandidateScanStatus.Completed || finding == null) {
            "Only completed scan items may carry a candidate finding."
        }
        require(finding == null || finding.name == candidate) {
            "Candidate finding must match the scan item candidate."
        }
        require(status == LocalOnlyCandidateScanStatus.Failed || failure == null) {
            "Only failed scan items may carry a scan failure."
        }
        require(failure == null || failure.candidate == candidate) {
            "Scan failure must match the scan item candidate."
        }
    }
}

data class LocalOnlyScanProgress(
    val candidates: List<LocalOnlyCandidateScanProgress>,
    val running: Boolean,
) {
    init {
        require(candidates.distinctBy(LocalOnlyCandidateScanProgress::candidate).size == candidates.size) {
            "Local-only scan progress candidates must be unique."
        }
        require(running || candidates.none { it.status == LocalOnlyCandidateScanStatus.Active }) {
            "Completed local-only scan progress cannot contain active candidates."
        }
    }

    val total: Int get() = candidates.size
    val completed: Int
        get() =
            candidates.count {
                it.status == LocalOnlyCandidateScanStatus.Completed ||
                    it.status == LocalOnlyCandidateScanStatus.Failed
            }
    val activeCandidates: List<String>
        get() = candidates.filter { it.status == LocalOnlyCandidateScanStatus.Active }.map { it.candidate }
    val failures: List<LocalOnlyScanFailure>
        get() =
            candidates.mapNotNull { item ->
                item.failure?.takeIf { item.status == LocalOnlyCandidateScanStatus.Failed }
            }
    val trustedFindings: List<Candidate>
        get() =
            candidates.mapNotNull { item ->
                item.finding?.takeIf {
                    item.status == LocalOnlyCandidateScanStatus.Completed &&
                        it.remoteEvidence == RemoteEvidenceState.LiveComplete
                }
            }
}

class LocalOnlyAudit(
    private val concurrencyLimit: Int = DEFAULT_CONCURRENCY_LIMIT,
) {
    init {
        require(concurrencyLimit > 0) { "Local-only audit concurrency must be positive." }
    }

    suspend fun scan(
        installedSnapshot: List<Candidate>,
        initialProgress: LocalOnlyScanProgress? = null,
        targetCandidates: Set<String> = installedSnapshot.mapTo(linkedSetOf(), Candidate::name),
        readCandidate: suspend (String) -> Candidate?,
        publish: (LocalOnlyScanProgress) -> Unit,
    ): LocalOnlyScanProgress =
        coroutineScope {
            val snapshot = installedSnapshot.toList()
            val snapshotNames = snapshot.mapTo(linkedSetOf(), Candidate::name)
            require(snapshotNames.size == snapshot.size) {
                "Installed candidate snapshot contains duplicate names."
            }
            require(targetCandidates.all { it in snapshotNames }) {
                "Audit targets must belong to the installed snapshot."
            }

            val previousByName = initialProgress?.candidates.orEmpty().associateBy { it.candidate }
            val items =
                snapshot
                    .map { candidate ->
                        previousByName[candidate.name]
                            ?.takeIf {
                                candidate.name !in targetCandidates &&
                                    it.status != LocalOnlyCandidateScanStatus.Active
                            }
                            ?: LocalOnlyCandidateScanProgress(candidate.name, LocalOnlyCandidateScanStatus.Pending)
                    }.toMutableList()

            fun progress(running: Boolean) = LocalOnlyScanProgress(items.toList(), running)
            if (targetCandidates.isEmpty()) {
                val complete = progress(running = false)
                publish(complete)
                return@coroutineScope complete
            }

            val indexByName = snapshotNames.withIndex().associate { it.value to it.index }
            val stateMutex = Mutex()
            publish(progress(running = true))

            val queue = Channel<String>(capacity = targetCandidates.size)
            targetCandidates.forEach { queue.trySend(it).getOrThrow() }
            queue.close()

            val workers =
                List(minOf(concurrencyLimit, targetCandidates.size)) {
                    launch {
                        for (candidateName in queue) {
                            val index = indexByName.getValue(candidateName)
                            stateMutex.withLock {
                                items[index] =
                                    LocalOnlyCandidateScanProgress(
                                        candidateName,
                                        LocalOnlyCandidateScanStatus.Active,
                                    )
                                publish(progress(running = true))
                            }
                            val result =
                                try {
                                    Result.success(readCandidate(candidateName))
                                } catch (exception: CancellationException) {
                                    throw exception
                                } catch (exception: Exception) {
                                    Result.failure(exception)
                                }
                            stateMutex.withLock {
                                items[index] =
                                    result.fold(
                                        onSuccess = { finding ->
                                            when {
                                                finding == null -> {
                                                    failedProgress(candidateName, "Candidate metadata was unavailable.")
                                                }

                                                finding.name != candidateName -> {
                                                    failedProgress(
                                                        candidateName,
                                                        "Candidate metadata returned '${finding.name}' instead of '$candidateName'.",
                                                    )
                                                }

                                                else -> {
                                                    LocalOnlyCandidateScanProgress(
                                                        candidateName,
                                                        LocalOnlyCandidateScanStatus.Completed,
                                                        finding = finding,
                                                    )
                                                }
                                            }
                                        },
                                        onFailure = { failure ->
                                            failedProgress(
                                                candidateName,
                                                failure.message?.takeIf(String::isNotBlank)
                                                    ?: failure::class.simpleName?.takeIf(String::isNotBlank)
                                                    ?: "Candidate read failed.",
                                            )
                                        },
                                    )
                                publish(progress(running = true))
                            }
                        }
                    }
                }
            workers.joinAll()
            val complete = progress(running = false)
            publish(complete)
            complete
        }

    private fun failedProgress(
        candidate: String,
        message: String,
    ) = LocalOnlyCandidateScanProgress(
        candidate = candidate,
        status = LocalOnlyCandidateScanStatus.Failed,
        failure = LocalOnlyScanFailure(candidate, message),
    )

    companion object {
        const val DEFAULT_CONCURRENCY_LIMIT = 3
    }
}
