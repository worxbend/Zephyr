package com.worxbend.zephyr.runtime

import com.worxbend.zephyr.UpdateNotification
import com.worxbend.zephyr.domain.Candidate
import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.settings.UpdateNotificationPolicy
import com.worxbend.zephyr.updateNotification

internal data class UpdateEvidence(
    val candidates: List<Candidate>,
    val catalog: List<CandidateCatalogItem>,
    val loading: Boolean,
    val catalogIsCached: Boolean = false,
    val catalogRefreshGeneration: Long = 0L,
)

/** Deduplicates update notifications across state emissions while honoring policy reset semantics. */
internal class UpdateNotificationTracker {
    private var lastKey: String? = null

    fun observe(
        evidence: UpdateEvidence?,
        policy: UpdateNotificationPolicy,
    ): UpdateNotification? {
        if (policy == UpdateNotificationPolicy.Off) {
            lastKey = null
            return null
        }
        if (evidence == null || evidence.catalogIsCached) return null
        if (evidence.loading) {
            if (policy == UpdateNotificationPolicy.AllChecks) lastKey = null
            return null
        }
        if (evidence.catalog.isEmpty()) return null

        val notification = updateNotification(policy, evidence.candidates, evidence.catalog)
        val key =
            if (policy == UpdateNotificationPolicy.AllChecks) {
                "${policy.name}:${evidence.catalogRefreshGeneration}:${notification?.signature ?: "current"}"
            } else {
                "${policy.name}:${notification?.signature ?: "current"}"
            }
        if (key == lastKey) return null
        lastKey = key
        return notification
    }
}
