// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.sync.impl

import ch.lkmc.neutrodyne.core.database.BackupDao
import ch.lkmc.neutrodyne.core.database.RestoreEpisodeCandidate
import ch.lkmc.neutrodyne.feeds.identity.EpisodeKeys
import ch.lkmc.neutrodyne.feeds.identity.KeyInput
import ch.lkmc.neutrodyne.feeds.identity.UrlNormalizer
import ch.lkmc.neutrodyne.sync.protocol.dto.MatchHints

/**
 * The restore matching ladder of 02 Reuse by sync, used by the applier and the parked-state
 * applier: identity key (version-tolerant), then normalised enclosure URL, then guid. A match whose
 * local key differs from the record's `k` is an alias the caller records in `sync_clock`.
 */
class EpisodeMatcher(
    private val backupDao: BackupDao,
) {
    /** The matched local episode id, or `null` when the record must be stubbed or parked. */
    suspend fun match(
        podcastId: Long,
        key: String,
        hints: MatchHints?,
    ): Long? = batch().match(podcastId, key, hints)

    /** The same ladder for many records of one transaction. */
    fun batch(): Batch = Batch(backupDao)

    /**
     * Keeps the last podcast's candidates: the records this device has no episode for all fall
     * through to them. Only valid inside one write transaction, and only until [forget].
     */
    class Batch internal constructor(
        private val backupDao: BackupDao,
    ) {
        private var podcastId: Long? = null
        private var candidates = EpisodeCandidates(emptyList())

        /** Reads the candidates again: the caller inserted an episode. */
        fun forget() {
            podcastId = null
        }

        /** The matched local episode id, or `null` when the record must be stubbed or parked. */
        suspend fun match(
            podcastId: Long,
            key: String,
            hints: MatchHints?,
        ): Long? {
            val kv = hints?.kv ?: EpisodeKeys.VERSION
            // The current version's key is unique per podcast, so a hit is one indexed lookup.
            // The full candidate list below is read only on a miss or another key version.
            if (kv == EpisodeKeys.VERSION) {
                backupDao.restoreEpisodeCandidate(podcastId, key)?.let { return it.id }
            }

            if (podcastId != this.podcastId) {
                candidates = EpisodeCandidates(backupDao.restoreEpisodeCandidates(podcastId))
                this.podcastId = podcastId
            }

            // A newer key version skips key matching only (02): the app cannot compute it, but the
            // enclosure and guid rungs below still apply. An older version recomputes each stored
            // key at that version.
            if (kv < EpisodeKeys.VERSION) candidates.byVersionedKey(key, kv)?.let { return it }
            hints
                ?.enc
                ?.let(UrlNormalizer::forIdentity)
                ?.let(candidates::byEnclosureKey)
                ?.let { return it }
            return hints?.guid?.takeIf { it.isNotEmpty() }?.let(candidates::byGuid)
        }
    }
}

/** One podcast's episodes as the ladder looks them up. The first of several equal ones wins. */
private class EpisodeCandidates(
    private val rows: List<RestoreEpisodeCandidate>,
) {
    private val idByEnclosureKey by lazy { idsBy { it.enclosureUrl?.let(UrlNormalizer::forIdentity) } }
    private val idByGuid by lazy { idsBy { it.guid } }

    fun byVersionedKey(
        key: String,
        version: Int,
    ): Long? = rows.firstOrNull { EpisodeKeys.keyFor(it.toKeyInput(), version) == key }?.id

    fun byEnclosureKey(key: String): Long? = idByEnclosureKey[key]

    fun byGuid(guid: String): Long? = idByGuid[guid]

    private fun idsBy(key: (RestoreEpisodeCandidate) -> String?): Map<String, Long> =
        buildMap {
            for (row in rows) key(row)?.let { if (it !in this) put(it, row.id) }
        }
}

private fun RestoreEpisodeCandidate.toKeyInput(): KeyInput =
    KeyInput(
        guid = guid,
        enclosureUrl = enclosureUrl,
        title = title,
        pubDate = pubDate,
        link = link,
    )
