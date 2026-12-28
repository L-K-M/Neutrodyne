// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.sync.impl

import androidx.room3.withWriteTransaction
import ch.lkmc.neutrodyne.core.common.Clock
import ch.lkmc.neutrodyne.core.common.StoragePaths
import ch.lkmc.neutrodyne.core.common.suspendRunCatching
import ch.lkmc.neutrodyne.core.database.EpisodePositionEntity
import ch.lkmc.neutrodyne.core.database.EpisodeStateEntity
import ch.lkmc.neutrodyne.core.database.NeutrodyneDatabase
import ch.lkmc.neutrodyne.core.domain.LibraryMerger
import ch.lkmc.neutrodyne.core.model.MergePolicy
import ch.lkmc.neutrodyne.core.model.RestoreCategory
import ch.lkmc.neutrodyne.core.model.settings.AllSettingKeys
import ch.lkmc.neutrodyne.feeds.backup.BackupCodec
import ch.lkmc.neutrodyne.feeds.backup.EpisodeLineV1
import ch.lkmc.neutrodyne.feeds.backup.EpisodeRefV1
import ch.lkmc.neutrodyne.feeds.backup.LibraryV1
import ch.lkmc.neutrodyne.feeds.backup.MemberV1
import ch.lkmc.neutrodyne.feeds.backup.PodcastV1
import ch.lkmc.neutrodyne.feeds.backup.QueueV1
import ch.lkmc.neutrodyne.feeds.backup.SettingValueV1
import ch.lkmc.neutrodyne.feeds.backup.SettingsV1
import ch.lkmc.neutrodyne.feeds.backup.UpNextRefV1
import ch.lkmc.neutrodyne.feeds.groups.GroupNames
import ch.lkmc.neutrodyne.feeds.identity.UrlNormalizer
import ch.lkmc.neutrodyne.sync.api.FirstLinkChoice
import ch.lkmc.neutrodyne.sync.api.LinkPhase
import ch.lkmc.neutrodyne.sync.api.SyncRoundReason
import ch.lkmc.neutrodyne.sync.protocol.FieldKind
import ch.lkmc.neutrodyne.sync.protocol.FieldState
import ch.lkmc.neutrodyne.sync.protocol.Hlc
import ch.lkmc.neutrodyne.sync.protocol.NodeId
import ch.lkmc.neutrodyne.sync.protocol.ProtocolException
import ch.lkmc.neutrodyne.sync.protocol.ProtocolLimits
import ch.lkmc.neutrodyne.sync.protocol.ProtocolValidation
import ch.lkmc.neutrodyne.sync.protocol.RecordId
import ch.lkmc.neutrodyne.sync.protocol.RecordState
import ch.lkmc.neutrodyne.sync.protocol.SyncCollection
import ch.lkmc.neutrodyne.sync.protocol.SyncErrorCode
import ch.lkmc.neutrodyne.sync.protocol.SyncJson
import ch.lkmc.neutrodyne.sync.protocol.dto.FieldValue
import ch.lkmc.neutrodyne.sync.protocol.dto.RecordDto
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okio.FileHandle
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import okio.utf8Size

/** The outcome of a first-link step (10 First-link choices). */
sealed interface FirstLinkResult {
    data class Completed(
        val applied: Int,
    ) : FirstLinkResult

    data class Failed(
        val error: String,
    ) : FirstLinkResult
}

/** The minimum admitted clock (2020-01-01); earlier row timestamps are raised to it. */
const val SYNC_MIN_CLOCK_MS = 1_577_836_800_000L

/** `Hlc`'s counter bits; a raw wall-clock tick is `millis << 16`. */
private const val HLC_COUNTER_BITS = 16

/**
 * A complete staging file: its record count, where the snapshot ends and its newest clock. The
 * records stay on disk ([FirstLinkMerger.forEachStaged]), because those of a large account do not
 * fit into a phone's heap. Only the `auth` fields are here, by the reference their line carries:
 * the file must not hold them, and the merge reads the records inside its write transaction,
 * where the protected store is out of reach.
 */
private class StagedPull(
    val file: Path,
    val size: Int,
    val auths: Map<String, FieldValue>,
    val cursor: String?,
    val maxClockPacked: Long,
)

/** Cursor progress commits only once every replay row is durable. */
private data class FullResyncPull(
    val report: ch.lkmc.neutrodyne.sync.api.SyncReport,
    val cursor: String?,
    val maxClockPacked: Long,
)

/**
 * 10 Merge / Use the server's library / Use this device's library everywhere. Merge and
 * Use-the-server run 05's `RestoreMerger` through the [LibraryMerger] port: the pull's pages
 * land in a staging file on disk (`sync-link-<deviceId>.jsonl` in the cache directory, so a
 * 50,000-record account never sits in memory), are mapped to the staging directory's four
 * archive-named entries, and merge under the `LINK_*` policies — the one rules table that
 * serves restores and the first link (D92). "Use this device's library everywhere" runs the
 * same port under `LINK_HISTORY` first (step 2: matched podcasts and groups adopt the
 * server's IDs, the episode history merges by time), then uploads this device's library and
 * prunes last.
 *
 * Staging resume (10 Merge step 1): a run interrupted after the pull finds the staging file
 * complete (its end marker carries the cursor) and reuses it instead of pulling again; the
 * merge itself is idempotent (05), so a crash mid-merge restarts from the staged snapshot.
 * The file is deleted once the link completes.
 *
 * After a merge, this class owns 10's bookkeeping: the local rows and the received records
 * seed `sync_clock` (local stamps for local rows, the shared `SyncRecordMerger` deciding the
 * merged state per record, so a local June `playedAt` loses to a server October "unplayed"),
 * the cursor is adopted with capture enabled, and only fields the local side won — or the
 * server lacks — are captured at their own timestamps; server-won fields are never
 * re-stamped. Synced settings arrive as durable effects (`pendingSetting`) that the bound
 * [SyncApplyEffects] drains after the commit, under the same app-scoped per-key write lock
 * a local set/reset and a linked restore take.
 */
class FirstLinkMerger(
    private val db: NeutrodyneDatabase,
    private val client: SyncClient,
    private val applier: SyncApplier,
    private val engine: SyncEngine,
    private val libraryMerger: LibraryMerger,
    storagePaths: StoragePaths,
    private val effects: SyncApplyEffects,
    private val clock: Clock,
    private val activity: SyncActivityState,
    private val secrets: ch.lkmc.neutrodyne.core.domain.SecretStore,
    private val coordinator: ch.lkmc.neutrodyne.core.domain.CredentialCommitCoordinator,
    /**
     * Re-primes the volatile preference cache before any entry point applies or pushes
     * credentials — the persisted share gate, not the restart default, decides what the
     * merge's clock reconstruction and the push's changes do with `auth`. Bound by
     * `SyncBindings`; bare test mergers may omit it.
     */
    private val beforeMerge: suspend () -> Unit = {},
    private val address: ch.lkmc.neutrodyne.core.domain.SyncServerAddress? = null,
) {
    private val fileSystem: FileSystem = FileSystem.SYSTEM
    private val cacheDir: Path = storagePaths.cacheDir.toPath()
    private val clockStore = SyncClockStore(db)

    suspend fun merge(
        choice: FirstLinkChoice,
        onProgress: (LinkPhase, Int, Int) -> Unit = { _, _, _ -> },
    ): FirstLinkResult {
        val roundId = clock.now()
        // The whole merge holds the shared activity flag; nested push rounds share the counter.
        activity.begin()
        try {
            // The merge's apply steps and the upload push read the volatile share gate — the
            // persisted consent, not a restart default, must prime it before any of them.
            beforeMerge()
            return when (choice) {
                FirstLinkChoice.MERGE -> mergeBoth(roundId, onProgress)
                FirstLinkChoice.USE_SERVER -> useServer(roundId, onProgress)
                FirstLinkChoice.USE_DEVICE -> useDeviceEverywhere(roundId, onProgress)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            return FirstLinkResult.Failed(failure.message ?: "merge failed")
        } finally {
            activity.end()
        }
    }

    /**
     * Full resync (10 Cursor semantics and resync): pull every page from the beginning, apply it
     * against `sync_clock` and the outbox, then re-assert every known field with its original
     * literal value and complete clock (counter and origin node included). A newer pending local
     * intent stays untouched.
     */
    suspend fun resync(): FirstLinkResult =
        try {
            val profile = checkNotNull(db.syncStateDao().get()) { "No sync profile" }
            FirstLinkResult.Completed(resyncForRound(profile).applied)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            FirstLinkResult.Failed(failure.message ?: "resync failed")
        }

    /** Called inside the engine's round mutex; does not re-enter a public push round. */
    internal suspend fun resyncForRound(
        profile: ch.lkmc.neutrodyne.core.database.SyncStateEntity,
        scopedClient: SyncClient = client,
    ): ch.lkmc.neutrodyne.sync.api.SyncReport {
        val started = clock.now()
        activity.begin()
        try {
            beforeMerge()
            verifyProfile(profile)
            val result = pullAndApply(started, profile, scopedClient)
            effects.drainSettings()
            effects.drainPasswords()
            verifyProfile(profile)
            reassert(profile)
            db.withWriteTransaction {
                requireSyncProfile(profile, db.syncStateDao().get())
                val current = checkNotNull(db.syncStateDao().get())
                db.syncStateDao().upsert(
                    current.copy(cursor = result.cursor, hlc = maxOf(current.hlc, result.maxClockPacked)),
                )
            }
            return result.report.copy(durationMs = clock.now() - started)
        } finally {
            activity.end()
        }
    }

    private suspend fun verifyProfile(profile: ch.lkmc.neutrodyne.core.database.SyncStateEntity) {
        requireSyncProfile(profile, db.syncStateDao().get())
        if (address != null) check(address.serverUrl() == profile.serverUrl) { "Sync profile changed during recovery" }
    }

    /**
     * 05 Restore while linked, Replace ALL_DEVICES: the restore runner's step 8 runs 10's "Use
     * this device's library everywhere" steps 2 to 5 — stage the snapshot, adopt its IDs and
     * merge its episode history into the replaced library, capture the library with fresh
     * clocks and the restored history winners at the backup's times, push until the outbox
     * drains, prune by the snapshot cursor, `linkedAt`. [restored] names the categories the
     * Replace wrote: without HISTORY the episode rows were not restored and keep the records
     * this device already shares with the server.
     */
    suspend fun restoreEverywhere(restored: Set<RestoreCategory>): FirstLinkResult {
        val roundId = clock.now()
        activity.begin()
        return try {
            beforeMerge()
            // A fresh pull: the prune must bound to a snapshot that covers everything the
            // server holds now, and this run's uploads re-assert every surviving record.
            val pull = pullStaged(roundId, resume = false) { _, _, _ -> }
            // Step 2 on a linked device: the seeds replace the accepted pre-Replace records,
            // so the restored rows decide against the snapshot at the backup's own times.
            val seeds = if (RestoreCategory.HISTORY in restored) reseedRestoredEpisodes() else emptyMap()
            mergeServerHistory(pull) { _, _, _ -> }?.let { return it }
            adoptPulledState(pull.cursor, pull.maxClockPacked)
            captureLocalLibrary()
            captureRestoredWinners(seeds)
            pushOutbox { _, _, _ -> }
            client.reset(DELETE_CONFIRMATION, RESET_MODE_LIBRARY, pull.cursor)
            completeLink()
            // The snapshot is consumed: a later preview must not count a stale file.
            discardStaging()
            FirstLinkResult.Completed(0)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            FirstLinkResult.Failed(failure.message ?: "restore-everywhere failed")
        } finally {
            activity.end()
        }
    }

    /**
     * The ALL_DEVICES preview (05): pull and stage the server library, then count its podcasts
     * and groups the backup lacks — what the other devices will remove when they next sync.
     */
    suspend fun previewAllDevicesReach(
        backupPodcastKeys: Set<String>,
        backupGroupNames: Set<String>,
    ): Pair<Int, Int> {
        val roundId = clock.now()
        activity.begin()
        try {
            return previewAllDevicesReachUnlocked(roundId, backupPodcastKeys, backupGroupNames)
        } finally {
            // A preview is read-only: it leaves no staging file behind, so a later preview
            // (or a merge's resume) never counts or reuses this run's stale snapshot.
            discardStaging()
            activity.end()
        }
    }

    private suspend fun previewAllDevicesReachUnlocked(
        roundId: Long,
        backupPodcastKeys: Set<String>,
        backupGroupNames: Set<String>,
    ): Pair<Int, Int> {
        val pull = pullStaged(roundId, resume = true) { _, _, _ -> }
        return countServerOnly(pull, backupPodcastKeys, backupGroupNames)
    }

    /**
     * 10 "Use this device's library everywhere" step 1 for the link flow: a fresh staging pull,
     * then the second confirmation's counts (the server's live podcasts and groups this device
     * lacks). Nothing is applied or captured. The staging file stays, so the confirmed choice
     * merges, uploads and prunes against exactly the snapshot these counts describe.
     */
    suspend fun stageResetEffect(): Pair<Int, Int> {
        val roundId = clock.now()
        activity.begin()
        try {
            val pull = pullStaged(roundId, resume = false)
            val podcastKeys = db.podcastDao().allForExport().mapTo(HashSet()) { it.feedKey }
            val groupNames = db.groupDao().groupsInOrder().mapTo(HashSet()) { it.name }
            return countServerOnly(pull, podcastKeys, groupNames)
        } finally {
            activity.end()
        }
    }

    /** The staged live podcasts and groups whose key or `nameKey` is not in the given library. */
    private suspend fun countServerOnly(
        pull: StagedPull,
        backupPodcastKeys: Set<String>,
        backupGroupNames: Set<String>,
    ): Pair<Int, Int> {
        val backupNameKeys =
            backupGroupNames.mapNotNull { (GroupNames.validate(it) as? GroupNames.Validation.Valid)?.nameKey }.toSet()
        var podcasts = 0
        var groups = 0
        forEachStaged(pull, only = SyncCollection.PODCAST) { dto, _ ->
            val feedUrl =
                dto.fields["feedUrl"]
                    ?.v
                    ?.jsonPrimitive
                    ?.contentOrNull
            val key = feedUrl?.let(UrlNormalizer::forIdentity)
            val live = (dto.fields["subscribed"]?.v as? JsonPrimitive)?.booleanOrNull != false
            if (live && key != null && key !in backupPodcastKeys) podcasts++
        }
        forEachStaged(pull, only = SyncCollection.GROUP) { dto, _ ->
            val name =
                dto.fields["name"]
                    ?.v
                    ?.jsonPrimitive
                    ?.contentOrNull
            val nameKey = name?.let { (GroupNames.validate(it) as? GroupNames.Validation.Valid)?.nameKey }
            val live = (dto.fields["deleted"]?.v as? JsonPrimitive)?.booleanOrNull != true
            if (live && nameKey != null && nameKey !in backupNameKeys) groups++
        }
        return podcasts to groups
    }

    // --- Merge / Use the server ------------------------------------------------------------------

    private suspend fun mergeBoth(
        roundId: Long,
        onProgress: (LinkPhase, Int, Int) -> Unit,
    ): FirstLinkResult {
        onProgress(LinkPhase.DOWNLOADING, 0, UNKNOWN_TOTAL)
        val pull = pullStaged(roundId, resume = true, onProgress)
        onProgress(LinkPhase.PREPARING, 0, UNKNOWN_TOTAL)
        // A fresh node needs its own rows seeded before the record merge decides winners.
        seedLocalRows()
        mergeStaged(pull, MergePolicy.LINK_MERGE, onProgress)?.let { return it }
        mergeReceivedClocks(pull)
        // Step 4: adopt the cursor and clocks before any bootstrap write, so capture is
        // admitted while the local winners are re-stamped with their own times.
        adoptPulledState(pull.cursor, pull.maxClockPacked)
        captureLocalWinners(onProgress)
        journalPendingSettings(pull)
        effects.drainSettings()
        pushOutbox(onProgress)
        completeLink()
        discardStaging()
        return FirstLinkResult.Completed(pull.size)
    }

    /**
     * Maps the staged records for 05's port and merges them under [policy], parking every episode
     * record this device has no episode for yet. Returns the failure, or null once merged.
     */
    private suspend fun mergeStaged(
        pull: StagedPull,
        policy: MergePolicy,
        onProgress: (LinkPhase, Int, Int) -> Unit,
    ): FirstLinkResult.Failed? {
        val staged = mapToStagingDirectory(pull, policy)
        // A resumed merge re-runs the same unmatched lines: park each record once.
        for (key in db.syncParkedDao().keys()) staged.episodeOffsets.remove(key.podcastSyncId + key.identityKey)
        val outcome =
            fileSystem.openReadOnly(pull.file).use { records ->
                libraryMerger.mergeStaged(
                    stagingDir = staged.dir.toString(),
                    policy = policy,
                    onUnmatched = { podcastSyncId, identityKey ->
                        staged.episodeOffsets.remove(podcastSyncId + identityKey)?.let { offset ->
                            park(podcastSyncId, identityKey, records.stagedRecordAt(offset))
                        }
                    },
                    progress = { done, total -> onProgress(LinkPhase.PREPARING, done, total) },
                )
            }
        if (outcome is ch.lkmc.neutrodyne.core.common.Outcome.Success<*>) return null
        return FirstLinkResult.Failed("mergeStaged failed: $outcome")
    }

    private suspend fun useServer(
        roundId: Long,
        onProgress: (LinkPhase, Int, Int) -> Unit,
    ): FirstLinkResult {
        val pull = pullStaged(roundId, resume = true, onProgress)
        onProgress(LinkPhase.PREPARING, 0, UNKNOWN_TOTAL)
        mergeStaged(pull, MergePolicy.LINK_REPLACE, onProgress)?.let { return it }
        // The server's records are the adopted state: seed verbatim, nothing captured, so
        // later local changes order after them (10 Use the server's library). An `auth` is
        // never seeded — only its protected reference and durable marker (10 Passwords).
        // The same origin-association proof applies as to a live page: only an `auth` whose
        // `credentialOrigin` companion sits at the auth's exact complete clock seeds a
        // reference; an unpaired auth installs nothing.
        val account = db.syncStateDao().get()?.accountId ?: "local"
        forEachStaged(pull) { dto, _ ->
            val coll = runCatching { SyncCollection.fromWire(dto.coll) }.getOrNull() ?: return@forEachStaged
            val rid = runCatching { RecordId.fromWire(coll, dto.id) }.getOrNull()?.rid ?: return@forEachStaged
            val incoming = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return@forEachStaged
            val auth =
                if (coll == SyncCollection.PODCAST) {
                    val field = incoming.fields["auth"]
                    val clock = field?.c
                    val originField = incoming.fields["credentialOrigin"]
                    val origin =
                        (originField?.v as? JsonPrimitive)
                            ?.takeIf { it.isString }
                            ?.contentOrNull
                    if (field != null && clock != null && originField?.c == clock && origin != null) {
                        val key = pendingAuthKey(account, rid, clock.toString())
                        Pair(
                            AuthReference(key, origin, clock.toString()),
                            PendingAuth(key, origin, clock.toString()),
                        )
                    } else {
                        null
                    }
                } else {
                    null
                }
            clockStore.put(
                coll.wire,
                rid,
                RawSyncRecord(
                    state = incoming.withoutField("auth"),
                    by = dto.by,
                    authReference = auth?.first,
                    pendingAuth = auth?.second,
                ).withConfirmed(null.confirm(incoming)),
            )
        }
        adoptPulledState(pull.cursor, pull.maxClockPacked)
        journalPendingSettings(pull)
        effects.drainSettings()
        effects.drainPasswords()
        completeLink()
        discardStaging()
        return FirstLinkResult.Completed(pull.size)
    }

    private suspend fun useDeviceEverywhere(
        roundId: Long,
        onProgress: (LinkPhase, Int, Int) -> Unit,
    ): FirstLinkResult {
        // Upload first: stage the server snapshot, adopt its IDs and merge its episode history
        // into this device's rows (step 2), then capture this device's whole library (step 3).
        val pull = pullStaged(roundId, resume = true, onProgress)
        onProgress(LinkPhase.PREPARING, 0, UNKNOWN_TOTAL)
        // The seeds freeze the pre-merge values and timestamps: after the history merge only
        // the episode fields the local side won still carry this node's stamps.
        seedLocalRows()
        mergeServerHistory(pull, onProgress)?.let { return it }
        adoptPulledState(pull.cursor, pull.maxClockPacked)
        captureLocalLibrary()
        // Episode state the local side won is re-sent at its own frozen timestamp; records the
        // full capture above already queued are skipped, so nothing is captured twice.
        captureLocalWinners(onProgress)
        pushOutbox(onProgress)
        // Prune last: the server drops everything this upload did not re-assert, so no device can
        // observe a half-replaced library.
        client.reset(DELETE_CONFIRMATION, RESET_MODE_LIBRARY, pull.cursor)
        completeLink()
        discardStaging()
        return FirstLinkResult.Completed(0)
    }

    /**
     * "Use this device's library everywhere" step 2 over the staged snapshot, after the caller
     * seeded this device's rows: the port runs under LINK_HISTORY (matched podcasts and groups
     * adopt the server's IDs, the episode history merges by time), then the received episode
     * records fold into `sync_clock`. Returns the failure, or null once the step completed.
     */
    private suspend fun mergeServerHistory(
        pull: StagedPull,
        onProgress: (LinkPhase, Int, Int) -> Unit,
    ): FirstLinkResult.Failed? {
        mergeStaged(pull, MergePolicy.LINK_HISTORY, onProgress)?.let { return it }
        // Only the episode records of podcasts this device has are folded into `sync_clock`:
        // every other server record is not applied (step 2). Its podcast, group, member and
        // Up next records are re-asserted from this device's rows in step 3, and its settings
        // and passwords never stage effects here, so no server value can land on this device.
        val local = db.podcastDao().allForExport().mapTo(HashSet()) { it.syncId }
        mergeReceivedClocks(pull, only = SyncCollection.EPISODE) { id ->
            (id as? RecordId.Episode)?.podcast?.value in local
        }
        return null
    }

    /**
     * Step 2's seed for 05's Replace for all synced devices. The device was linked, so
     * `sync_clock` still holds the server's records as they stood before the Replace, and the
     * first-link seed (written only where no record exists) would leave them deciding. Each
     * restored episode row instead re-seeds its record's fields at the row's own times (the
     * backup's), keeping the server-confirmed record as `accepted`. The Replace discarded the
     * restored podcasts' pending episode rows, so a record that still has some was written
     * after the Replace; it keeps its state and its rows push as they are.
     *
     * Returns the seeded clocks by episode row: the only fields step 3 may send again, since
     * anything else this node once wrote is already an accepted server value.
     */
    private suspend fun reseedRestoredEpisodes(): Map<Long, Map<String, Hlc>> {
        val nodeId = nodeId()
        val coll = SyncCollection.EPISODE
        val seeds = HashMap<Long, Map<String, Hlc>>()
        db.withWriteTransaction {
            val correctedNow = correctedSeedNow()
            db.syncStateDao().withApplying {
                for (podcast in db.podcastDao().allForExport()) {
                    for (episode in db.episodeDao().identities(podcast.id)) {
                        val fields =
                            episodeSeedFields(
                                db.episodeStateDao().byEpisode(episode.id),
                                db.positionDao().byEpisode(episode.id),
                                nodeId,
                            ) { seedTime(it, correctedNow) }
                        if (fields.isEmpty()) continue
                        val rid = podcast.syncId + episode.identityKey
                        if (db.syncOutboxDao().rowsFor(coll.wire, listOf(rid)).isNotEmpty()) continue
                        val stored = clockStore.get(coll.wire, rid)
                        val confirmed = stored?.confirmed() ?: AcceptedSyncRecord(RecordState(coll), 0L)
                        val base = stored ?: RawSyncRecord(RecordState(coll))
                        clockStore.put(
                            coll.wire,
                            rid,
                            base
                                .copy(
                                    state = base.state.copy(fields = base.state.fields + fields),
                                ).withConfirmed(confirmed),
                        )
                        seeds[episode.id] = fields.mapNotNull { (name, field) -> field.c?.let { name to it } }.toMap()
                    }
                }
            }
        }
        return seeds
    }

    /**
     * Step 3 for a restore: sends the restored episode fields that won the field merge, under
     * the rid the row holds after step 2's ID adoption. An LWW winner kept its seeded clock and
     * goes at the backup's time; a maximum is decided by value (see [captureOwnedFields]).
     */
    private suspend fun captureRestoredWinners(seeds: Map<Long, Map<String, Hlc>>) {
        for ((episodeId, clocks) in seeds) {
            val episode = db.episodeDao().byId(episodeId) ?: continue
            val podcast = db.podcastDao().byId(episode.podcastId) ?: continue
            val row =
                db.syncClockDao().get(SyncCollection.EPISODE.wire, podcast.syncId + episode.identityKey) ?: continue
            captureOwnedFields(row, sends = { it in clocks }) { name, stamp -> clocks[name] == stamp }
        }
    }

    // --- The staging pull with resume (10 Merge step 1) --------------------------------------------

    /**
     * `sync-link-<deviceId>.jsonl` in the cache directory (10 Merge step 1) — [SyncApplyEffects]
     * also reads it as a live auth-snapshot consumer.
     */
    private fun stagingFile(deviceId: String): Path = cacheDir / "sync-link-$deviceId.jsonl"

    /** The mapped staging directory, a sibling of the staging file. */
    private fun stagingDirPath(deviceId: String): Path = cacheDir / "sync-link-$deviceId"

    private suspend fun dbDeviceId(): String =
        checkNotNull(db.syncStateDao().get()?.deviceId) { "the link wrote no device ID before the first-link merge" }

    private suspend fun pullStaged(
        roundId: Long,
        resume: Boolean,
        onProgress: (LinkPhase, Int, Int) -> Unit = { _, _, _ -> },
    ): StagedPull {
        val deviceId = dbDeviceId()
        val file = stagingFile(deviceId)
        if (resume) readStagedPull(file)?.let { return it }

        // The cache directory can legitimately not exist yet on a fresh install.
        fileSystem.createDirectories(cacheDir)
        fileSystem.deleteRecursively(stagingDirPath(deviceId), mustExist = false)
        fileSystem.delete(file, mustExist = false)
        var size = 0
        val auths = HashMap<String, FieldValue>()
        var cursor: String? = null
        var maxClock = 0L
        var pages = 0
        var complete = false
        fileSystem.sink(file).buffer().use { sink ->
            while (pages < MAX_PAGES) {
                pages++
                val profile = db.syncStateDao().get()
                val sentAt = clock.now()
                val page = client.changes(cursor, ProtocolLimits.MAX_RECORDS)
                val receivedAt = clock.now()
                engine.observeServerTime(profile, page.serverTime, sentAt, receivedAt)
                // 10 Passwords: each auth is staged in the protected store before its staging
                // line is written; the file carries only the snapshot's reference and clock.
                val stagedAuths = stageAuthCandidates(db, secrets, coordinator, page.records)
                for (dto in page.records) {
                    maxClock = maxOf(maxClock, maxClockOf(dto))
                    size++
                    val auth = stagedAuths[wirePodcastRid(dto)]
                    if (auth != null) dto.fields["auth"]?.let { auths[auth.storeKey] = it }
                    sink
                        .writeUtf8(
                            SyncJson.encodeToString(
                                StagingLine(
                                    // `auth` never persists in a staging line — proved or
                                    // not. An unpaired auth stages no snapshot, so keeping
                                    // the dto here would leak its plaintext to disk; only a
                                    // proved reference reconstructs the field on resume.
                                    record = dto.withoutField("auth"),
                                    authRef = auth?.storeKey,
                                    authClock = auth?.clock,
                                ),
                            ),
                        ).writeByte('\n'.code)
                }
                cursor = page.cursor
                // The server's pages don't announce how many records follow.
                onProgress(LinkPhase.DOWNLOADING, size, UNKNOWN_TOTAL)
                if (!page.hasMore) {
                    complete = true
                    break
                }
            }
            // Only a snapshot that reached the server's last page carries the end marker; a
            // truncated one is never resumable and never reaches the merger (a LINK_REPLACE
            // would clear local state by it).
            if (complete) {
                sink
                    .writeUtf8(
                        SyncJson.encodeToString(
                            StagingLine(
                                end =
                                    StagingEnd(
                                        end = true,
                                        cursor = cursor,
                                        maxClock = maxClock,
                                    ),
                            ),
                        ),
                    ).writeByte('\n'.code)
            }
        }
        if (!complete) {
            fileSystem.delete(file, mustExist = false)
            throw IllegalStateException("the pull exceeded $MAX_PAGES pages before the server's last page")
        }
        return StagedPull(file, size, auths, cursor, maxClock)
    }

    /**
     * A complete staging file (end marker present) is reused; a partial one is re-pulled. Every
     * line is decoded here, so a damaged file is pulled again instead of failing each retry.
     */
    private suspend fun readStagedPull(file: Path): StagedPull? {
        if (!fileSystem.exists(file)) return null
        try {
            var size = 0
            val auths = HashMap<String, FieldValue>()
            var end: StagingEnd? = null
            fileSystem.source(file).buffer().use { source ->
                while (true) {
                    val line = source.readUtf8Line() ?: break
                    if (line.isBlank()) continue
                    val decoded = SyncJson.decodeFromString<StagingLine>(line)
                    if (decoded.end != null) {
                        end = decoded.end
                        break
                    }
                    if (decoded.record == null) continue
                    size++
                    if (decoded.authRef != null) stagedAuth(decoded)?.let { auths[decoded.authRef] = it }
                }
            }
            val marker = end ?: return null
            return StagedPull(file, size, auths, marker.cursor, marker.maxClock)
        } catch (_: Exception) {
            return null
        }
    }

    /**
     * Passes the staged records to [block] in the server's order, each with the byte offset of its
     * line, and holds one at a time. [only] skips the other collections without decoding them.
     */
    private suspend fun forEachStaged(
        pull: StagedPull,
        only: SyncCollection? = null,
        block: suspend (RecordDto, Long) -> Unit,
    ) {
        // The file is this class's own compact JSON, so the text of a wanted line contains this.
        val marker = only?.let { "\"coll\":\"${it.wire}\"" }
        fileSystem.source(pull.file).buffer().use { source ->
            var next = 0L
            while (true) {
                val line = source.readUtf8Line() ?: break
                val offset = next
                next += line.utf8Size() + 1
                if (line.isBlank() || (marker != null && marker !in line)) continue
                val staged = SyncJson.decodeFromString<StagingLine>(line)
                val record = staged.record ?: break
                if (only != null && record.coll != only.wire) continue
                val auth = staged.authRef?.let(pull.auths::get)
                block(if (auth == null) record else record.copy(fields = record.fields + ("auth" to auth)), offset)
            }
        }
    }

    /** The record of the staging line that starts at [offset]. */
    private fun FileHandle.stagedRecordAt(offset: Long): RecordDto {
        val line = source(offset).buffer().use { checkNotNull(it.readUtf8Line()) { "the staging file was cut" } }
        return checkNotNull(SyncJson.decodeFromString<StagingLine>(line).record) { "no record at $offset" }
    }

    /**
     * Rebuilds the `auth` field a staging line carried by reference: the snapshot in the
     * protected store at [StagingLine.authRef] is the durable copy; a lost snapshot drops the
     * field rather than resurrecting nothing — the feed is flagged by the normal projection.
     */
    private suspend fun stagedAuth(line: StagingLine): FieldValue? {
        val ref = line.authRef ?: return null
        val clock = line.authClock ?: return null
        val stored = suspendRunCatching { secrets.get(ref) }.getOrNull() ?: return null
        val value =
            JsonObject(
                buildMap {
                    put("u", JsonPrimitive(stored.username))
                    put("p", JsonPrimitive(stored.secret.concatToString()))
                },
            )
        return FieldValue(value, clock)
    }

    private fun wirePodcastRid(dto: RecordDto): String? {
        if (dto.coll != SyncCollection.PODCAST.wire) return null
        return runCatching { RecordId.fromWire(SyncCollection.PODCAST, dto.id) }.getOrNull()?.rid
    }

    private suspend fun discardStaging() {
        val deviceId = dbDeviceId()
        fileSystem.delete(stagingFile(deviceId), mustExist = false)
        fileSystem.deleteRecursively(stagingDirPath(deviceId), mustExist = false)
    }

    // --- The mapping into the staging directory (10 Merge step 2) ----------------------------------

    private class StagedDirectory(
        val dir: Path,
        /** Where each mapped episode record starts in the staging file, by its `rid`. */
        val episodeOffsets: MutableMap<String, Long>,
    )

    private suspend fun mapToStagingDirectory(
        pull: StagedPull,
        policy: MergePolicy,
    ): StagedDirectory {
        val dir = stagingDirPath(dbDeviceId())
        fileSystem.deleteRecursively(dir, mustExist = false)
        fileSystem.createDirectories(dir)
        val codec = BackupCodec(BackupCodec.Mode.STAGING)
        val podcasts = ArrayList<PodcastV1>()
        val groupsByUuid = LinkedHashMap<String, ch.lkmc.neutrodyne.feeds.backup.GroupV1>()
        val membersByGroup = LinkedHashMap<String, MutableList<MemberV1>>()
        val upNext = ArrayList<UpNextRefV1>()
        val settings = ArrayList<SettingValueV1>()
        val episodeOffsets = HashMap<String, Long>()
        var session: ch.lkmc.neutrodyne.feeds.backup.SessionV1? = null
        // The episodes stream straight into their entry, so a large account never holds
        // its history twice; the library's bounded lists accumulate.
        val episodesSink = fileSystem.sink(dir / BackupCodec.ENTRY_EPISODES).buffer()
        try {
            val keyByPodcastSyncId = HashMap<String, String>()
            // First pass: podcasts. The pull is in server `seq` order, so a member, episode,
            // Up-next or session record can precede its parent podcast; the child mappers
            // resolve the podcast through this map, and a local DB lookup cannot help on a
            // new device (10 Merge step 2).
            forEachStaged(pull, only = SyncCollection.PODCAST) { dto, _ ->
                // "Use the server's library" treats a server tombstone as an item the server
                // lacks: the Replace pre-step's local-only cleanup then removes the local row.
                // Merge keeps the tombstone in the staging library (with its clock) so the
                // First-link column can compare it with the local row's own stamp.
                if (policy == MergePolicy.LINK_REPLACE && tombstoneAt(dto, SyncCollection.PODCAST) != null) {
                    return@forEachStaged
                }
                mapPodcast(dto)?.let {
                    podcasts += it
                    keyByPodcastSyncId[it.syncId.orEmpty()] = it.key
                }
            }
            // Second pass: the remaining collections, now that every podcast identity is known.
            forEachStaged(pull) { dto, offset ->
                val coll = runCatching { SyncCollection.fromWire(dto.coll) }.getOrNull() ?: return@forEachStaged
                if (coll == SyncCollection.PODCAST) return@forEachStaged
                if (policy == MergePolicy.LINK_REPLACE && tombstoneAt(dto, coll) != null) return@forEachStaged
                when (coll) {
                    SyncCollection.GROUP -> {
                        mapGroup(dto)?.let { groupsByUuid[it.uuid] = it }
                    }

                    SyncCollection.MEMBER -> {
                        mapMember(dto, keyByPodcastSyncId)?.let {
                            membersByGroup.getOrPut(it.first) { mutableListOf() } +=
                                it.second
                        }
                    }

                    SyncCollection.EPISODE -> {
                        mapEpisode(dto, keyByPodcastSyncId)?.let { (rid, line) ->
                            episodesSink.writeUtf8(codec.encodeEpisodeLine(line)).writeByte('\n'.code)
                            episodeOffsets[rid] = offset
                        }
                    }

                    SyncCollection.UPNEXT -> {
                        mapUpNext(dto, keyByPodcastSyncId)?.let { upNext += it }
                    }

                    SyncCollection.SESSION -> {
                        session = mapSession(dto, keyByPodcastSyncId)
                    }

                    SyncCollection.SETTING -> {
                        mapSetting(dto)?.let { settings += it }
                    }

                    SyncCollection.PODCAST -> {}
                }
            }
        } finally {
            episodesSink.close()
        }
        // The server's order travels in `ok`; the merger's Replace replays each list in file
        // order and preserves the keys only when they are strictly ascending. The pull is in
        // server `seq` order, so a rename or reorder on another device would otherwise
        // re-sequence the records into last-write order (10 Merge step 2, 05 First-link column).
        val groups =
            groupsByUuid.values
                .map { group ->
                    group.copy(
                        members =
                            membersByGroup[group.uuid]
                                .orEmpty()
                                .sortedWith(
                                    compareBy<MemberV1> { it.orderKey == null }
                                        .thenBy { it.orderKey ?: "" },
                                ),
                    )
                }.sortedWith(
                    compareBy<ch.lkmc.neutrodyne.feeds.backup.GroupV1> { it.orderKey == null }
                        .thenBy { it.orderKey ?: "" },
                )
        // The server's Up-next order travels in `ok` for the same reason.
        val orderedUpNext =
            upNext.sortedWith(compareBy<UpNextRefV1> { it.ok == null }.thenBy { it.ok ?: "" })
        val createdAt = clock.now()
        fileSystem.write(dir / BackupCodec.ENTRY_LIBRARY) {
            writeUtf8(codec.encodeLibrary(LibraryV1(podcasts = podcasts, groups = groups)))
        }
        fileSystem.write(dir / BackupCodec.ENTRY_QUEUE) {
            writeUtf8(codec.encodeQueue(QueueV1(upNext = orderedUpNext, session = session)))
        }
        fileSystem.write(dir / BackupCodec.ENTRY_SETTINGS) {
            writeUtf8(codec.encodeSettings(SettingsV1(values = settings)))
        }
        fileSystem.write(dir / STAGING_META_ENTRY) { writeUtf8("""{"createdAt":$createdAt}""") }
        return StagedDirectory(dir, episodeOffsets)
    }

    private fun mapPodcast(dto: RecordDto): PodcastV1? {
        val rid =
            (
                runCatching {
                    RecordId.fromWire(
                        SyncCollection.PODCAST,
                        dto.id,
                    )
                }.getOrNull() as? RecordId.Podcast
            )?.id?.value
                ?: return null
        val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return null
        val feedUrl = record.stringField("feedUrl") ?: return null
        val key = UrlNormalizer.forIdentity(feedUrl) ?: return null
        val aliases = record.growSets["feedKeys"].orEmpty().filter { it != key }
        return PodcastV1(
            key = key,
            feedUrl = feedUrl,
            source = record.stringField("sourceType") ?: "RSS",
            aliases = aliases,
            podcastGuid = record.stringField("podcastGuid"),
            youtubeChannelId = record.stringField("youtubeChannelId"),
            youtubeVariants = record.intField("youtubeVariants"),
            title = record.stringField("title") ?: feedUrl,
            customTitle = record.stringField("customTitle"),
            artworkUrl = record.stringField("artworkUrl"),
            link = record.stringField("link"),
            subscribedAt = record.longField("subscribedAt") ?: record.fieldMillis("subscribed") ?: clock.now(),
            includeInAll = record.booleanField("includeInAll") ?: true,
            episodeOrder = record.stringField("episodeOrder"),
            syncId = rid,
            settings = record.overrides(),
            removedAt = tombstoneAt(dto, SyncCollection.PODCAST),
        )
    }

    private fun mapGroup(dto: RecordDto): ch.lkmc.neutrodyne.feeds.backup.GroupV1? {
        val rid =
            (runCatching { RecordId.fromWire(SyncCollection.GROUP, dto.id) }.getOrNull() as? RecordId.Group)?.id?.value
                ?: return null
        val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return null
        val name = record.stringField("name") ?: return null
        return ch.lkmc.neutrodyne.feeds.backup.GroupV1(
            uuid = rid,
            name = name,
            sortOrder = 0,
            orderKey = record.stringField("ok"),
            colorArgb = record.intField("colorArgb"),
            iconKey = record.stringField("iconKey"),
            feedOrder = record.stringField("feedOrder") ?: "NEWEST_FIRST",
            playOrder = record.stringField("playOrder") ?: "NEWEST_FIRST",
            filterFlags = record.intField("filterFlags") ?: 0,
            mediaFilter = record.stringField("mediaFilter") ?: "ALL",
            hideOlderThanDays = record.intField("hideOlderThanDays"),
            showAsTab = record.booleanField("showAsTab") ?: true,
            createdAt = record.longField("createdAt"),
            settings = record.overrides(),
            removedAt = tombstoneAt(dto, SyncCollection.GROUP),
        )
    }

    private suspend fun mapMember(
        dto: RecordDto,
        keyByPodcastSyncId: Map<String, String>,
    ): Pair<String, MemberV1>? {
        val id =
            runCatching { RecordId.fromWire(SyncCollection.MEMBER, dto.id) }.getOrNull() as? RecordId.Member
                ?: return null
        val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return null
        val key =
            keyByPodcastSyncId[id.podcast.value] ?: db.podcastDao().bySyncId(id.podcast.value)?.feedKey ?: return null
        return id.group.value to
            MemberV1(
                podcastKey = key,
                addedAt = record.longField("addedAt"),
                orderKey = record.stringField("ok"),
                removedAt = tombstoneAt(dto, SyncCollection.MEMBER),
            )
    }

    private suspend fun mapEpisode(
        dto: RecordDto,
        keyByPodcastSyncId: Map<String, String>,
    ): Pair<String, EpisodeLineV1>? {
        val id =
            runCatching { RecordId.fromWire(SyncCollection.EPISODE, dto.id) }.getOrNull() as? RecordId.Episode
                ?: return null
        val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return null
        val p =
            keyByPodcastSyncId[id.podcast.value] ?: db.podcastDao().bySyncId(id.podcast.value)?.feedKey ?: return null
        val fc = LinkedHashMap<String, Long>()
        for (name in STAGED_STATE_CLOCK_FIELDS) {
            record.fields[name]?.c?.let { fc[name] = it.millis }
        }
        val line =
            EpisodeLineV1(
                p = p,
                k = id.key.value,
                kv = 1,
                g = record.match?.guid,
                t = record.match?.title,
                d =
                    record.match?.date?.let {
                        runCatching {
                            kotlin.time.Instant
                                .parse(it)
                                .toEpochMilliseconds()
                        }.getOrNull()
                    },
                u = record.match?.enc,
                yt = record.match?.ytId,
                l = record.match?.link,
                pl = record.longField("playedAt"),
                pc = record.longField("playCount")?.toInt() ?: 0,
                lp = record.longField("lastPlayedAt"),
                pos = (record.fields["pos"]?.v as? JsonObject)?.get("ms")?.jsonPrimitive?.longOrNull,
                posAt = fc["pos"],
                fav = record.booleanField("fav") ?: false,
                md = record.longField("measuredDurationMs"),
                // The newest state clock excluding the `pos` FIELD itself: a played/fav clock
                // that happens to equal the pos millis still counts (10 Merge step 2).
                ts = fc.filterKeys { it != "pos" }.values.maxOrNull() ?: 0L,
                fc = fc,
            )
        return id.rid to line
    }

    private suspend fun mapUpNext(
        dto: RecordDto,
        keyByPodcastSyncId: Map<String, String>,
    ): UpNextRefV1? {
        val id =
            runCatching { RecordId.fromWire(SyncCollection.UPNEXT, dto.id) }.getOrNull() as? RecordId.Episode
                ?: return null
        val key = keyByPodcastSyncId[id.podcast.value] ?: return null
        // The server's ref key can differ from the local episode's key (a moved feed, a key
        // version): the record's match hints resolve it to the local identity key, so the
        // merger's key step keeps the row the server means (10 Use the server's library).
        val matchedKey =
            dto.match?.let { hints ->
                val podcast = db.podcastDao().bySyncId(id.podcast.value)
                val episodeId =
                    podcast?.let { EpisodeMatcher(db.backupDao()).match(it.id, id.key.value, hints) }
                episodeId?.let { db.episodeDao().byId(it)?.identityKey }
            }
        val orderKey = (dto.fields["ok"]?.v as? JsonPrimitive)?.contentOrNull
        return UpNextRefV1(
            p = key,
            k = matchedKey ?: id.key.value,
            ok = orderKey,
            removedAt = tombstoneAt(dto, SyncCollection.UPNEXT),
        )
    }

    /**
     * The server's removal marker for [coll] (`subscribed = false`, `deleted = true`,
     * `in = false`) as the field clock's millis, or null for a live record. The First-link
     * column compares it with the local row's own stamp to decide the winner.
     */
    private fun tombstoneAt(
        dto: RecordDto,
        coll: SyncCollection,
    ): Long? {
        val name =
            when (coll) {
                SyncCollection.PODCAST -> "subscribed"
                SyncCollection.GROUP -> "deleted"
                SyncCollection.MEMBER, SyncCollection.UPNEXT -> "in"
                else -> return null
            }
        val field = dto.fields[name] ?: return null
        val value = (field.v as? JsonPrimitive)?.booleanOrNull ?: return null
        val dead =
            when (coll) {
                SyncCollection.PODCAST -> !value
                SyncCollection.GROUP -> value
                SyncCollection.MEMBER, SyncCollection.UPNEXT -> !value
                else -> return null
            }
        if (!dead) return null
        return field.c?.let { runCatching { Hlc.parse(it).millis }.getOrNull() }
    }

    /**
     * The server's session record in the wire shape: an `episode` ref and a `context` object.
     * The refs' podcast ids resolve to feed keys through [keyByPodcastSyncId]; the context's
     * group uuid passes through for the merger's `groupIdByUuid` (05 Play session).
     */
    private fun mapSession(
        dto: RecordDto,
        keyByPodcastSyncId: Map<String, String>,
    ): ch.lkmc.neutrodyne.feeds.backup.SessionV1? {
        val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return null
        val context = record.fields["context"]?.v as? JsonObject
        val filters = context?.get("filters") as? JsonObject
        return ch.lkmc.neutrodyne.feeds.backup.SessionV1(
            current = episodeRef(record.fields["episode"]?.v, keyByPodcastSyncId),
            anchor = episodeRef(context?.get("anchor"), keyByPodcastSyncId),
            contextType = context?.get("type")?.jsonPrimitive?.contentOrNull,
            contextGroupUuid = context?.get("group")?.jsonPrimitive?.contentOrNull,
            contextPodcastKey =
                context
                    ?.get("podcast")
                    ?.jsonPrimitive
                    ?.contentOrNull
                    ?.let { keyByPodcastSyncId[it] },
            order = context?.get("order")?.jsonPrimitive?.contentOrNull ?: "NEWEST_FIRST",
            filterFlags = filters?.get("flags")?.jsonPrimitive?.intOrNull ?: 0,
            mediaFilter = filters?.get("media")?.jsonPrimitive?.contentOrNull ?: "ALL",
            minSortDate = context?.get("minSortDate")?.jsonPrimitive?.longOrNull,
            anchorSortDate = context?.get("anchorSortDate")?.jsonPrimitive?.longOrNull,
        )
    }

    /** An `EPISODE_REF` wire object → a staging [EpisodeRefV1], its podcast rid resolved to a key. */
    private fun episodeRef(
        value: JsonElement?,
        keyByPodcastSyncId: Map<String, String>,
    ): EpisodeRefV1? {
        val obj = value as? JsonObject ?: return null
        val podcast = (obj["p"] as? JsonPrimitive)?.contentOrNull ?: return null
        val key = (obj["k"] as? JsonPrimitive)?.contentOrNull ?: return null
        val feedKey = keyByPodcastSyncId[podcast] ?: return null
        return EpisodeRefV1(p = feedKey, k = key)
    }

    private fun mapSetting(dto: RecordDto): SettingValueV1? {
        val key =
            AllSettingKeys.list.firstOrNull { it.name == (dto.id as? JsonPrimitive)?.contentOrNull } ?: return null
        val value = dto.fields["v"]?.v as? JsonPrimitive ?: return null
        return SettingValueV1(
            key = key.name,
            type = settingWireType(key),
            value = value,
        )
    }

    // --- Seeding and captures (10 Merge steps 4–5) --------------------------------------------------

    /**
     * Stamps current rows at their historical times, capped at corrected now (counter 0,
     * this node), so an unaccepted local seed cannot poison the accepted-clock frontier.
     * The record merge decides each field by clock and the capture pass knows
     * which fields the local side owns. Groups, members and Up next are seeded too: the
     * design's capture list covers the whole library, not only podcasts and episodes.
     */
    private suspend fun seedLocalRows() {
        val nodeId = nodeId()
        db.withWriteTransaction {
            val correctedNow = correctedSeedNow()

            fun localTime(at: Long): Long = seedTime(at, correctedNow)

            db.syncStateDao().withApplying {
                for (podcast in db.podcastDao().allForExport()) {
                    val at = localTime(podcast.subscribedAt)
                    val fields =
                        mapOf(
                            "feedUrl" to fieldString(podcast.feedUrl, at, nodeId),
                            "subscribed" to fieldBool(true, at, nodeId),
                            "title" to fieldString(podcast.title, at, nodeId),
                        )
                    writeSeed(SyncCollection.PODCAST, podcast.syncId, fields)
                }
                for (group in db.groupDao().groupsInOrder()) {
                    val at = localTime(group.updatedAt)
                    val fields =
                        mapOf(
                            "name" to fieldString(group.name, at, nodeId),
                            "deleted" to fieldBool(false, at, nodeId),
                        )
                    writeSeed(SyncCollection.GROUP, group.uuid, fields)
                    for (member in db.groupDao().membersOf(group.id)) {
                        val podcast = db.podcastDao().byId(member.podcastId) ?: continue
                        val at = localTime(member.addedAt)
                        writeSeed(
                            SyncCollection.MEMBER,
                            group.uuid + podcast.syncId,
                            mapOf("in" to fieldBool(true, at, nodeId)),
                        )
                    }
                }
                for (entry in db.queueDao().entries()) {
                    val episode = db.episodeDao().byId(entry.episodeId) ?: continue
                    val podcast = db.podcastDao().byId(episode.podcastId) ?: continue
                    writeSeed(
                        SyncCollection.UPNEXT,
                        podcast.syncId + episode.identityKey,
                        mapOf("in" to fieldBool(true, localTime(entry.addedAt), nodeId)),
                    )
                }
                for (podcast in db.podcastDao().allForExport()) {
                    for (episode in db.episodeDao().identities(podcast.id)) {
                        val fields =
                            episodeSeedFields(
                                db.episodeStateDao().byEpisode(episode.id),
                                db.positionDao().byEpisode(episode.id),
                                nodeId,
                            ) { localTime(it) }
                        if (fields.isNotEmpty()) {
                            writeSeed(SyncCollection.EPISODE, podcast.syncId + episode.identityKey, fields)
                        }
                    }
                }
            }
        }
    }

    /** Corrected device time, the cap for every local seed stamp (an uncorrectable clock fails). */
    private suspend fun correctedSeedNow(): Long {
        val offset = checkNotNull(db.syncStateDao().get()).clockOffsetMs
        return adjustedSyncWallMs(clock.now(), offset)
            ?: throw ProtocolException(SyncErrorCode.CLOCK_SKEW, "Corrected device time cannot seed local sync clocks")
    }

    /** A row timestamp clamped to the admitted clock range, never past corrected now. */
    private fun seedTime(
        at: Long,
        correctedNow: Long,
    ): Long = at.coerceIn(SYNC_MIN_CLOCK_MS, maxOf(SYNC_MIN_CLOCK_MS, correctedNow))

    /**
     * One episode row's seed, stamped at the local times 10 Merge step 3 decides each field by,
     * as the row merge does: the played pair at `playedAt` (else `episode_state.updatedAt`), the
     * other state fields at `updatedAt` and the position at its own `updatedAt`. A seed that
     * took a later time than the row merge would push a winner this device's row never kept.
     */
    private fun episodeSeedFields(
        state: EpisodeStateEntity?,
        position: EpisodePositionEntity?,
        nodeId: NodeId,
        localTime: (Long) -> Long,
    ): Map<String, FieldState> {
        val fields = LinkedHashMap<String, FieldState>()
        if (state != null) {
            val at = localTime(state.updatedAt)
            val playedClock = stamp(localTime(state.playedAt ?: state.updatedAt), nodeId)
            fields["played"] = FieldState(JsonPrimitive(state.playedAt != null), playedClock)
            fields["playedAt"] = FieldState(state.playedAt?.let(::JsonPrimitive) ?: JsonNull, playedClock)
            fields["fav"] = fieldBool(state.isFavorite, at, nodeId)
            if (state.playCount > 0) fields["playCount"] = fieldLong(state.playCount.toLong(), at, nodeId)
            state.lastPlayedAt?.let { fields["lastPlayedAt"] = fieldLong(it, at, nodeId) }
        }
        if (position != null && position.positionMs > 0) {
            fields["pos"] =
                FieldState(
                    JsonObject(buildMap { put("ms", JsonPrimitive(position.positionMs)) }),
                    stamp(localTime(position.updatedAt), nodeId),
                )
        }
        return fields
    }

    /**
     * Merges every received record into `sync_clock` through the shared field merge: the
     * local seed stands in for the stored state, so server-won fields keep their received
     * clocks and local-won fields keep the frozen local stamps (10 Merge step 4). [only] and
     * [takes] limit the pass to one collection and to the records it accepts.
     */
    private suspend fun mergeReceivedClocks(
        pull: StagedPull,
        only: SyncCollection? = null,
        takes: (RecordId) -> Boolean = { true },
    ) {
        val account = db.syncStateDao().get()?.accountId ?: "local"
        db.withWriteTransaction {
            db.syncStateDao().withApplying {
                forEachStaged(pull, only) { dto, _ ->
                    val coll = runCatching { SyncCollection.fromWire(dto.coll) }.getOrNull() ?: return@forEachStaged
                    val id = runCatching { RecordId.fromWire(coll, dto.id) }.getOrNull() ?: return@forEachStaged
                    if (!takes(id)) return@forEachStaged
                    val rid = id.rid
                    val incoming = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return@forEachStaged
                    val stored = clockStore.get(coll.wire, rid)
                    val merged = SyncRecordMerger.merge(stored?.state, null, incoming.withoutField("auth"))
                    // 10 Passwords: the staged snapshot is decided like a page's — the merge
                    // carries no plaintext and a winning auth journals its durable marker.
                    val auth =
                        if (coll == SyncCollection.PODCAST) {
                            // The staging pull already proved the pair before snapshotting:
                            // an `auth` whose `credentialOrigin` sits at its own complete
                            // clock. Reconstruct only that proved staging — an unpaired or
                            // mixed auth can never install here either.
                            val staged =
                                dto.fields["auth"]
                                    ?.c
                                    ?.let {
                                        runCatching { Hlc.parse(it) }.getOrNull()
                                    }?.let { clock ->
                                        val origin =
                                            incoming.fields["credentialOrigin"]
                                                ?.takeIf { it.c == clock }
                                                ?.v
                                                ?.let {
                                                    (it as? JsonPrimitive)
                                                        ?.takeIf { p -> p.isString }
                                                        ?.contentOrNull
                                                }
                                        origin?.let {
                                            StagedAuth(
                                                pendingAuthKey(account, rid, clock.toString()),
                                                clock.toString(),
                                                it,
                                            )
                                        }
                                    }
                            decideAuth(stored, null, merged.record, incoming.fields["auth"], staged)
                        } else {
                            null
                        }
                    val state = merged.record.withoutField("auth")
                    clockStore.put(
                        coll.wire,
                        rid,
                        (stored ?: RawSyncRecord(state))
                            .copy(
                                state = state,
                                by = dto.by ?: stored?.by,
                                authReference = auth?.reference ?: stored?.authReference,
                                pendingAuth = auth?.pending ?: stored?.pendingAuth,
                            ).withConfirmed(stored.confirm(incoming)),
                    )
                }
            }
        }
    }

    /**
     * The capture pass (10 Merge step 5): every field whose clock carries this node — the
     * local-won fields and every field of a record the server lacks — is captured at its own
     * timestamp, the played pair as one literal. Fields the server won carry the server's
     * origin node and are never re-stamped; a minimum or maximum is decided by value instead.
     * Fields with pending outbox rows are left alone.
     */
    private suspend fun captureLocalWinners(onProgress: (LinkPhase, Int, Int) -> Unit) {
        val nodeId = nodeId().value
        val total = db.syncClockDao().count()
        var done = 0
        var after =
            ch.lkmc.neutrodyne.core.database
                .SyncClockKey("", "")
        while (true) {
            val rows = db.syncClockDao().rowsAfter(after.coll, after.rid, CLOCK_ROWS_PER_PAGE)
            if (rows.isEmpty()) return
            for (row in rows) {
                if (done++ % PREPARING_STEP == 0) onProgress(LinkPhase.PREPARING, done - 1, total)
                captureOwnedFields(row) { _, stamp -> stamp.nodeId.value == nodeId }
            }
            after =
                ch.lkmc.neutrodyne.core.database
                    .SyncClockKey(rows.last().coll, rows.last().rid)
        }
    }

    /**
     * Captures the fields of one `sync_clock` record that the local side won, each at its merged
     * clock's time with its literal value, the played pair as one literal. [ownsClock] decides an
     * LWW field by its merged clock. A minimum or maximum keeps the newer clock whichever value
     * wins, so a local winner there is a value the server has not confirmed. [sends] limits both
     * to the fields this pass may send. A field with a pending outbox row is left to that row.
     */
    private suspend fun captureOwnedFields(
        row: ch.lkmc.neutrodyne.core.database.SyncClockEntity,
        sends: (String) -> Boolean = { true },
        ownsClock: (String, Hlc) -> Boolean,
    ) {
        val raw = runCatching { SyncJson.decodeFromString<RawSyncRecord>(row.clocks) }.getOrNull() ?: return
        val pending = pendingFields(row.coll, row.rid)
        if (WHOLE_RECORD in pending) return
        val confirmed by lazy { raw.confirmed().state.fields }
        val specs = raw.state.coll.fields
        db.withWriteTransaction {
            db.syncStateDao().withApplying {
                val played = raw.state.fields["played"]
                val playedAt = raw.state.fields["playedAt"]
                for ((name, field) in raw.state.fields) {
                    val stampClock = field.c ?: continue
                    if (name in pending || !sends(name)) continue
                    val won =
                        when (specs[name]?.kind) {
                            FieldKind.MIN_FIELD, FieldKind.MAX_FIELD -> field.v != confirmed[name]?.v
                            else -> ownsClock(name, stampClock)
                        }
                    if (!won) continue
                    val at = stampClock.millis
                    if (name == "playedAt") continue
                    if (name == "played") {
                        val literal =
                            JsonObject(
                                buildMap {
                                    put("played", played?.v ?: JsonNull)
                                    put("playedAt", playedAt?.v ?: JsonNull)
                                },
                            ).toString()
                        db.syncOutboxDao().captureAt(row.coll, row.rid, "played", at, literal)
                        continue
                    }
                    db.syncOutboxDao().captureAt(row.coll, row.rid, name, at, field.v.toString())
                }
            }
        }
    }

    /** Journals each synced setting the server has as a durable effect (10 Durable apply effects). */
    private suspend fun journalPendingSettings(pull: StagedPull) {
        db.withWriteTransaction {
            db.syncStateDao().withApplying {
                forEachStaged(pull, only = SyncCollection.SETTING) { dto, _ ->
                    val key =
                        AllSettingKeys.list.firstOrNull { it.name == (dto.id as? JsonPrimitive)?.contentOrNull }
                            ?: return@forEachStaged
                    val value = dto.fields["v"]?.v ?: return@forEachStaged
                    val record = runCatching { ProtocolValidation.record(dto) }.getOrNull() ?: return@forEachStaged
                    val stored = clockStore.get(SyncCollection.SETTING.wire, key.name)
                    clockStore.put(
                        SyncCollection.SETTING.wire,
                        key.name,
                        (stored ?: RawSyncRecord(record))
                            .copy(
                                state = record,
                                pendingSetting = PendingSetting(value.toString(), record.maxClock?.toString() ?: ""),
                            ).withConfirmed(stored.confirm(record)),
                    )
                    if (stored?.pendingSetting != null && stored.pendingSetting?.value != value.toString()) {
                        // keep the newer pending marker: the fresh write above is authoritative
                    }
                }
            }
        }
    }

    /** Parks an unmatched episode record for the next ingest (10 Parked state and stubs). */
    private suspend fun park(
        podcastSyncId: String,
        identityKey: String,
        record: RecordDto,
    ) {
        db
            .syncParkedDao()
            .park(
                ch.lkmc.neutrodyne.core.database.SyncParkedEntity(
                    podcastSyncId = podcastSyncId,
                    identityKey = identityKey,
                    guid = record.match?.guid,
                    enclosureKey = record.match?.enc?.let(UrlNormalizer::forIdentity),
                    record = SyncJson.encodeToString(RecordDto.serializer(), record),
                    receivedAt = clock.now(),
                ),
            )
    }

    // --- Shared steps ------------------------------------------------------------------------------

    private suspend fun reassert(profile: ch.lkmc.neutrodyne.core.database.SyncStateEntity) {
        var after =
            ch.lkmc.neutrodyne.core.database
                .SyncClockKey("", "")
        while (true) {
            verifyProfile(profile)
            val keys = db.syncClockDao().keysAfter(after.coll, after.rid, REASSERT_KEYS_PER_PAGE)
            if (keys.isEmpty()) return
            for (key in keys) {
                val row = db.syncClockDao().get(key.coll, key.rid) ?: continue
                val raw = runCatching { SyncJson.decodeFromString<RawSyncRecord>(row.clocks) }.getOrNull() ?: continue
                val confirmed = raw.confirmed().state
                db.withWriteTransaction {
                    requireSyncProfile(profile, db.syncStateDao().get())
                    db.syncStateDao().withApplying {
                        val pending = db.syncOutboxDao().rowsFor(row.coll, listOf(row.rid))
                        // A local whole-record capture already covers every field. A local played
                        // capture carries both played and playedAt, so an older separate replay
                        // must not overwrite its paired timestamp during change construction.
                        if (pending.any { it.field == "*" }) return@withApplying
                        for ((name, field) in confirmed.fields) {
                            val stampClock = field.c ?: continue
                            if (name == "playedAt" &&
                                pending.any {
                                    it.field == "played" &&
                                        it.captureKind == ch.lkmc.neutrodyne.core.database.SyncCaptureKind.LOCAL &&
                                        outboxClock(it)?.let { pendingClock -> pendingClock >= stampClock } == true
                                }
                            ) {
                                continue
                            }
                            db
                                .syncOutboxDao()
                                .captureStored(
                                    row.coll,
                                    row.rid,
                                    name,
                                    stampClock.packed,
                                    stampClock.nodeId.value,
                                    field.v.toString(),
                                )
                        }
                        confirmed.growSets.forEach { (name, values) ->
                            val stampClock = confirmed.maxClock ?: return@forEach
                            db
                                .syncOutboxDao()
                                .captureStored(
                                    row.coll,
                                    row.rid,
                                    name,
                                    stampClock.packed,
                                    stampClock.nodeId.value,
                                    kotlinx.serialization.json
                                        .JsonArray(values.sorted().map(::JsonPrimitive))
                                        .toString(),
                                )
                        }
                        // 10 Passwords: the winning auth re-asserts as a replay row at its
                        // reference clock; the literal is a placeholder — the push hydrates the
                        // protected snapshot, so no plaintext touches the outbox either.
                        raw.authReference?.let { ref ->
                            val stamp = runCatching { Hlc.parse(ref.clock) }.getOrNull() ?: return@let
                            db
                                .syncOutboxDao()
                                .captureStored(row.coll, row.rid, "auth", stamp.packed, stamp.nodeId.value, "{}")
                        }
                    }
                }
            }
            // Advance by the key page, even if its final payload was malformed or removed.
            after = keys.last()
        }
    }

    /** Captures every local record of the library with a fresh clock (10 step 3). */
    private suspend fun captureLocalLibrary() {
        db.withWriteTransaction {
            db.syncStateDao().withApplying {
                for (podcast in db.podcastDao().allForExport()) {
                    db.syncOutboxDao().captureAll(SyncCollection.PODCAST.wire, podcast.syncId)
                }
                for (group in db.groupDao().groupsInOrder()) {
                    db.syncOutboxDao().captureAll(SyncCollection.GROUP.wire, group.uuid)
                    for (member in db.groupDao().membersOf(group.id)) {
                        val podcast = db.podcastDao().byId(member.podcastId) ?: continue
                        db.syncOutboxDao().captureAll(SyncCollection.MEMBER.wire, group.uuid + podcast.syncId)
                    }
                }
                for (entry in db.queueDao().entries()) {
                    val episode = db.episodeDao().byId(entry.episodeId) ?: continue
                    val podcast = db.podcastDao().byId(episode.podcastId) ?: continue
                    db.syncOutboxDao().captureAll(SyncCollection.UPNEXT.wire, podcast.syncId + episode.identityKey)
                }
                db.syncOutboxDao().captureAll(SyncCollection.SESSION.wire, "current")
            }
        }
    }

    /** Pushes until the outbox drains; the server's field merge keeps whichever side is newer. */
    private suspend fun pushOutbox(onProgress: (LinkPhase, Int, Int) -> Unit) {
        val total = db.syncOutboxDao().count()
        if (total == 0) return
        var uploaded = 0
        onProgress(LinkPhase.UPLOADING, uploaded, total)
        var rounds = 0
        while (db.syncOutboxDao().count() > 0 && rounds < MAX_PUSH_ROUNDS) {
            rounds++
            val report =
                engine.round(SyncRoundReason.FIRST_LINK) {
                    // An edit made during the upload grows the outbox; the bar never runs backwards.
                    uploaded = maxOf(uploaded, total - db.syncOutboxDao().count())
                    onProgress(LinkPhase.UPLOADING, uploaded, total)
                }
            val error = db.syncStateDao().get()?.lastError
            if (error == SYNC_ERROR_CLOCK_BLOCKED) {
                throw ProtocolException(SyncErrorCode.CLOCK_SKEW, "The server rejected the corrected device clock")
            }
            if (report.rejected > 0 && error != SYNC_ERROR_CLOCK_RETRY) {
                throw ProtocolException(SyncErrorCode.INVALID, "The server rejected first-link writes")
            }
        }
        if (db.syncOutboxDao().count() > 0) {
            throw ProtocolException(SyncErrorCode.INVALID, "First-link writes did not finish uploading")
        }
        onProgress(LinkPhase.UPLOADING, total, total)
    }

    /** Writes the negotiated cursor and raises the clock past everything seen and now. */
    private suspend fun adoptPulledState(
        cursor: String?,
        maxClockPacked: Long,
    ) {
        db.withWriteTransaction {
            db.syncStateDao().get()?.let { state ->
                val corrected =
                    adjustedSyncWallMs(clock.now(), state.clockOffsetMs)
                        ?: throw ProtocolException(SyncErrorCode.CLOCK_SKEW, "Corrected device time cannot fit an HLC")
                db.syncStateDao().upsert(
                    state.copy(
                        enabled = true,
                        cursor = cursor,
                        hlc = maxOf(state.hlc, maxClockPacked, corrected shl HLC_COUNTER_BITS),
                    ),
                )
            }
        }
    }

    private suspend fun completeLink() {
        db.withWriteTransaction {
            db.syncStateDao().get()?.let {
                db.syncStateDao().upsert(it.copy(enabled = true, linkedAt = clock.now()))
            }
        }
        // Adopting the server's library runs no round that would ask for its feeds.
        engine.requestPendingFirstFetch()
    }

    private suspend fun nodeId(): NodeId =
        NodeId(
            checkNotNull(db.syncStateDao().get()?.nodeId) {
                "the link wrote no node ID before the first-link merge"
            },
        )

    private suspend fun pullAndApply(
        roundId: Long,
        profile: ch.lkmc.neutrodyne.core.database.SyncStateEntity,
        scopedClient: SyncClient,
    ): FullResyncPull {
        val localPodcasts = db.podcastDao().allForExport().size
        var applied = 0
        var stale = 0
        var sessionApplied = false
        val feedsNeedingCredentials = linkedSetOf<Long>()
        var cursor: String? = null
        var pages = 0
        var maxClock = 0L
        while (true) {
            check(pages++ < MAX_PAGES) { "Full sync exceeded its page limit" }
            verifyProfile(profile)
            val sentAt = clock.now()
            val page = scopedClient.changes(cursor, ProtocolLimits.MAX_RECORDS)
            val receivedAt = clock.now()
            verifyProfile(profile)
            check(!page.hasMore || page.cursor != cursor) { "Full sync cursor did not advance" }
            val result = applier.applyPage(page.records, roundId, expectedProfile = profile)
            applied += page.records.size
            stale += result.stale
            sessionApplied = sessionApplied || result.sessionApplied
            feedsNeedingCredentials += result.feedsNeedingCredentials
            maxClock = maxOf(maxClock, page.records.maxOfOrNull(::maxClockOf) ?: 0)
            effects.drainSettings()
            effects.drainPasswords()
            engine.observeServerTime(profile, page.serverTime, sentAt, receivedAt)
            cursor = page.cursor
            if (!page.hasMore) break
        }
        val held = engine.completePull(roundId, localPodcasts, sessionApplied, feedsNeedingCredentials, profile)
        verifyProfile(profile)
        return FullResyncPull(
            ch.lkmc.neutrodyne.sync.api
                .SyncReport(0, applied, stale, 0, applied, held, 0),
            cursor,
            maxClock,
        )
    }

    /**
     * Seeds the record of one local row. Fields the server has confirmed keep their accepted
     * clocks: a row's time can be newer than the write it holds, so seeding them again would send
     * an old value over another device's. Everything else in a stored record was seeded by a link
     * that stopped before its upload. It is seeded anew, because it carries that link's node, which
     * the capture pass does not take for this device's, and because the row may have changed since.
     */
    private suspend fun writeSeed(
        coll: SyncCollection,
        rid: String,
        fields: Map<String, FieldState>,
    ) {
        val stored = clockStore.get(coll.wire, rid)
        val raw =
            stored ?: RawSyncRecord(RecordState(coll), accepted = AcceptedSyncRecord(RecordState(coll), 0L))
        val pending = if (stored == null) emptySet() else pendingFields(coll.wire, rid)
        if (WHOLE_RECORD in pending) return

        val confirmed = raw.confirmed()
        val neverConfirmed = confirmed.state.fields.isEmpty()

        fun unsent(name: String): Boolean {
            val field = raw.state.fields[name]
            return field != null && field != confirmed.state.fields[name]
        }
        val seeded = fields.filterKeys { it !in pending && (neverConfirmed || unsent(it)) }
        if (seeded.isEmpty()) return

        // A field with a pending row stays as it is: that row sends it at its own clock.
        val local = raw.state.copy(fields = raw.state.fields.filterKeys { it in pending } + seeded)
        val merged = SyncRecordMerger.merge(local, null, confirmed.state).record
        clockStore.put(coll.wire, rid, raw.copy(state = merged).withConfirmed(confirmed))
    }

    /** The record's fields with an outbox row; the played row carries `playedAt` too. */
    private suspend fun pendingFields(
        coll: String,
        rid: String,
    ): Set<String> {
        val names = db.syncOutboxDao().rowsFor(coll, listOf(rid)).mapTo(HashSet()) { it.field }
        if ("played" in names) names += "playedAt"
        // A re-key moves the record itself, so its fields wait like those of a full capture.
        if ("~rekey" in names) names += WHOLE_RECORD
        return names
    }

    private fun stamp(
        atMs: Long,
        nodeId: NodeId,
    ): Hlc = Hlc.of(atMs.coerceAtLeast(SYNC_MIN_CLOCK_MS), 0, nodeId)

    private fun fieldString(
        value: String,
        atMs: Long,
        nodeId: NodeId,
    ): FieldState = FieldState(JsonPrimitive(value), stamp(atMs, nodeId))

    private fun fieldLong(
        value: Long,
        atMs: Long,
        nodeId: NodeId,
    ): FieldState = FieldState(JsonPrimitive(value), stamp(atMs, nodeId))

    private fun fieldBool(
        value: Boolean,
        atMs: Long,
        nodeId: NodeId,
    ): FieldState = FieldState(JsonPrimitive(value), stamp(atMs, nodeId))

    private fun maxClockOf(record: RecordDto): Long =
        record.fields.values
            .mapNotNull { it.c }
            .plus(record.matchClocks.values)
            .maxOfOrNull { runCatching { Hlc.parse(it).packed }.getOrDefault(0L) } ?: 0L

    private companion object {
        /** `link-meta.json` — the pull time; 05's "no manifest" bars validation, not metadata. */
        const val STAGING_META_ENTRY = "link-meta.json"

        const val MAX_PAGES = 10_000
        const val REASSERT_KEYS_PER_PAGE = 128
        const val CLOCK_ROWS_PER_PAGE = 500
        const val MAX_PUSH_ROUNDS = 100
        const val UNKNOWN_TOTAL = 0
        const val PREPARING_STEP = 100

        /** The outbox field of a full capture, which sends every field of its record. */
        const val WHOLE_RECORD = "*"
        const val DELETE_CONFIRMATION = "DELETE"
        const val RESET_MODE_LIBRARY = "library"

        /** The state fields whose clocks ride into the staging `fc` (05 Archive). */
        val STAGED_STATE_CLOCK_FIELDS =
            listOf("played", "fav", "playCount", "lastPlayedAt", "measuredDurationMs", "pos")
    }
}

/** The staging file's line shapes: one record per line, one end marker at the tail. */
@Serializable
private data class StagingLine(
    val record: RecordDto? = null,
    val end: StagingEnd? = null,
    /** The protected snapshot's `SecretStore` key when the record carried an `auth` (10 Passwords). */
    val authRef: String? = null,
    /** The auth field's complete clock string, kept beside its stripped field. */
    val authClock: String? = null,
)

@Serializable
private data class StagingEnd(
    val end: Boolean = true,
    val cursor: String? = null,
    val maxClock: Long = 0L,
)

/** The record minus one field — `auth` never persists in raw state or a staging line. */
private fun RecordState.withoutField(name: String): RecordState = copy(fields = fields - name)

private fun RecordDto.withoutField(name: String): RecordDto = copy(fields = fields - name)

private fun RecordState.stringField(name: String): String? =
    (fields[name]?.v as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun RecordState.booleanField(name: String): Boolean? = (fields[name]?.v as? JsonPrimitive)?.booleanOrNull

private fun RecordState.longField(name: String): Long? = (fields[name]?.v as? JsonPrimitive)?.longOrNull

private fun RecordState.intField(name: String): Int? = (fields[name]?.v as? JsonPrimitive)?.longOrNull?.toInt()

private fun RecordState.fieldMillis(name: String): Long? = fields[name]?.c?.millis

private fun RecordState.overrides(): ch.lkmc.neutrodyne.feeds.backup.OverridesV1? {
    val overrides =
        ch.lkmc.neutrodyne.feeds.backup.OverridesV1(
            playbackSpeed = stringField("s.playbackSpeed")?.toFloatOrNull(),
            skipSilence = booleanField("s.skipSilence"),
            boostDb = stringField("s.boostDb")?.toFloatOrNull(),
            introSkipMs = longField("s.introSkipMs"),
            outroSkipMs = longField("s.outroSkipMs"),
        )
    return if (
        overrides.playbackSpeed == null &&
        overrides.skipSilence == null &&
        overrides.boostDb == null &&
        overrides.introSkipMs == null &&
        overrides.outroSkipMs == null
    ) {
        null
    } else {
        overrides
    }
}

private fun settingWireType(key: ch.lkmc.neutrodyne.core.model.settings.SettingKey<*>): String =
    when (key) {
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Bool -> "Bool"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Int32 -> "Int32"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Int64 -> "Int64"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Float32 -> "Float32"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Text -> "Text"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.TextSet -> "TextSet"
        is ch.lkmc.neutrodyne.core.model.settings.SettingKey.Choice<*> -> "Choice"
        else -> "Text"
    }
