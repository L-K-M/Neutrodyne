// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne.playback.impl

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import ch.lkmc.neutrodyne.core.common.Clock
import ch.lkmc.neutrodyne.core.domain.PlaySessionStore
import ch.lkmc.neutrodyne.core.domain.PlaybackMediaLookup
import ch.lkmc.neutrodyne.core.domain.PositionStore
import ch.lkmc.neutrodyne.core.domain.QueueRepository
import ch.lkmc.neutrodyne.core.domain.SessionRevision
import ch.lkmc.neutrodyne.core.model.ContextType
import ch.lkmc.neutrodyne.core.model.PlaybackMediaInfo
import ch.lkmc.neutrodyne.core.model.QueueItem
import ch.lkmc.neutrodyne.core.model.QueueOrigin
import ch.lkmc.neutrodyne.core.model.VirtualQueue
import ch.lkmc.neutrodyne.download.api.LocalMediaChanges
import ch.lkmc.neutrodyne.playback.api.PlayResult
import ch.lkmc.neutrodyne.playback.api.UnplayableReason
import ch.lkmc.neutrodyne.playback.core.CurrentAction
import ch.lkmc.neutrodyne.playback.core.PlaybackExit
import ch.lkmc.neutrodyne.playback.core.PlaybackHistory
import ch.lkmc.neutrodyne.playback.core.PlayerWindow
import ch.lkmc.neutrodyne.playback.core.PositionCapture
import ch.lkmc.neutrodyne.playback.core.QueueWindowPlanner
import ch.lkmc.neutrodyne.playback.core.RemotePlayedGuard
import ch.lkmc.neutrodyne.playback.core.SmartResumePolicy
import ch.lkmc.neutrodyne.playback.core.StartOutcome
import ch.lkmc.neutrodyne.playback.core.StartPositionRule
import ch.lkmc.neutrodyne.playback.core.WindowEntry
import ch.lkmc.neutrodyne.playback.core.WindowOp
import ch.lkmc.neutrodyne.playback.core.WindowPlayback
import ch.lkmc.neutrodyne.playback.core.refusal
import ch.lkmc.neutrodyne.youtube.api.PrewarmReason
import ch.lkmc.neutrodyne.youtube.api.YouTubeCapabilitiesSource
import ch.lkmc.neutrodyne.youtube.api.YouTubeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * W8 constructs this with the SAME tracker/applier it attaches, after awaiting database open on IO.
 * Attach tracker first, then this projector, then state/session listeners. Calls and playerScope run
 * on the player's application thread. Detach before releasing the player. This class never plays.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal class QueueProjector(
    private val planner: QueueWindowPlanner,
    private val sessions: PlaySessionStore,
    private val queue: QueueRepository,
    private val lookup: PlaybackMediaLookup,
    private val positions: PositionStore,
    private val capabilities: YouTubeCapabilitiesSource,
    private val engine: YouTubeEngine,
    private val index: EpisodeSourceIndex,
    private val resolver: EpisodeResolver,
    private val items: MediaItemFactory,
    private val tracker: PositionTracker,
    private val applier: EffectivePlaybackApplier,
    private val history: PlaybackHistory,
    private val remoteGuard: RemotePlayedGuard,
    private val clock: Clock,
    private val playerScope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val beforeAdvance: (MediaItem) -> Boolean,
    private val reportFailure: (Exception) -> Unit = { android.util.Log.w(TAG, "Queue projection failed") },
    private val resumePolicy: () -> SmartResumePolicy = { SmartResumePolicy.DISABLED },
    private val pauseAtBoundary: () -> Boolean = { false },
    private val boundaryCompleted: (Long) -> Unit = {},
    /** Runs after a transition's session transaction commits (10's Transition boundary). */
    private val afterTransition: (Long) -> Unit = {},
    /** Runs after the end-of-session transaction commits (10's Stopped boundary). */
    private val afterSessionEnd: () -> Unit = {},
    /**
     * Runs once per window install or external-start commit — the [NowPlaying.loadId] boundary
     * (08 Sync notices): every committed (re)load is a new occurrence, pause/play is not.
     */
    private val onLoadBoundary: () -> Unit = {},
    private val localChanges: LocalMediaChanges? = null,
) : Player.Listener {
    private var player: Player? = null
    private var observing: Job? = null
    private var observingLocal: Job? = null
    private val writes = mutableSetOf<Job>()
    private val mutex = Mutex()
    private val eventWrites = Mutex()
    private var eventEpoch = 0L
    private var committedRevision = SessionRevision(null, 0)
    private var entries = emptyList<WindowEntry>()
    private var remoteOccurrences = emptyMap<Long, PreResolveTarget>()
    private var warmedNext: PreResolveTarget? = null
    private var applying = false
    private var revision = 0L
    private var skipExit: PlaybackExit? = null
    private var blockedAdvance: BlockedAdvance? = null
    private var ending: EndMarker? = null
    private var completedBoundary: BoundaryCompletion? = null
    private var external: ExternalApply? = null
    private var externalTimeout: Job? = null
    private var latest: Input? = null

    // Admission sees source changes even while the buffered projector waits for IO.
    private var observedRevision: SessionRevision? = null
    private var observedMedia = emptyMap<Long, PlaybackMediaInfo>()
    private var knownGeneration = 0L
    private var failedArrival: FailedArrival? = null

    private data class BlockedAdvance(
        val departureId: Long,
        val playedAt: Long,
        val pinStartedAt: Long,
        val epoch: Long,
        val sessionRevision: SessionRevision,
    )

    private data class AdvanceRead(
        val playedAt: Long?,
        val next: PlaybackMediaInfo?,
        val sessionRevision: SessionRevision,
    )

    private data class BoundaryCompletion(
        val epoch: Long,
        val episodeId: Long,
        val pinStartedAt: Long,
    )

    private data class EndMarker(
        val epoch: Long,
        val episodeId: Long?,
    )

    private data class FailedArrival(
        val episodeId: Long,
        val generation: Long,
    )

    private data class Input(
        val queue: VirtualQueue,
        val media: Map<Long, PlaybackMediaInfo>,
        val groupId: Long?,
        val readRevision: Long? = null,
        // Identity only: an upstream emission can supersede a refresh without a bracket.
        val readEmission: Input? = null,
    )

    private data class ExternalApply(
        val revision: SessionRevision,
        val mediaIds: List<String>,
        val entries: List<WindowEntry>,
    )

    fun attach(player: Player) {
        check(this.player == null)
        checkPlayerThread(player)
        this.player = player
        player.addListener(this)
        observingLocal =
            playerScope.launch {
                localChanges?.changes?.collect { changed ->
                    if (entries.any { it.item.episodeId in changed && it.item.episodeId != player.episodeIdOrNull() }) {
                        if (latest != null) refresh()
                    }
                }
            }
        observing =
            playerScope.launch {
                try {
                    combine(
                        planner.snapshots(),
                        queue.observeSession(),
                        capabilities.capabilities.map { it.inAppPlayback }.distinctUntilChanged(),
                    ) { snapshot, session, _ ->
                        observedRevision = snapshot.sessionRevision()
                        snapshot to session
                    }.flatMapLatest { (snapshot, session) ->
                        val ids =
                            (listOfNotNull(snapshot.current) + snapshot.upNext + snapshot.contextTail)
                                .map { it.episodeId }
                                .toSet()
                        lookup.observe(ids).map { media ->
                            observedMedia = media
                            Input(snapshot, media, session?.context?.takeIf { it.type == ContextType.GROUP }?.id)
                                .also { latest = it }
                        }
                    }.conflate()
                        .collect { input ->
                            try {
                                reconcile(input)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                reportFailure(failure)
                            }
                        }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure(failure)
                }
            }
    }

    /** Bracket the durable command BEFORE invoking PlayStarter or an external set/add write. */
    fun beginOwnWrite() {
        checkNotNull(player).let(::checkPlayerThread)
        revision++
        planner.beginOwnWrite()
    }

    fun endOwnWrite(generation: Long?) {
        if (generation != null) knownGeneration = maxOf(knownGeneration, generation)
        revision++
        if (planner.endOwnWrite(generation) != null) refresh()
    }

    /** Use inside the command's begin/end bracket. Preparing does not grant autoplay. */
    suspend fun applyStart(outcome: StartOutcome.Committed) =
        mutex.withLock {
            val live = checkNotNull(player)
            checkPlayerThread(live)
            val input = input(outcome.queue)
            val desired = planner.window(input.queue, input.media)
            val built = build(desired)
            applier.prepareWindow(desired.mapNotNull { it.media }, input.groupId)
            bindSession(outcome.queue.sessionRevision())
            val previousCurrent = entries.firstOrNull()?.item?.episodeId
            install(desired, built, outcome.startPositionMs, WindowPlayback.KEEP)
            planner.appliedOwnGeneration(outcome.queue.generation)
            knownGeneration = maxOf(knownGeneration, outcome.queue.generation)
            failedArrival = null
            // The start transaction committed before install; a changed current is a transition.
            val current = desired.firstOrNull()?.item?.episodeId
            if (current != null && current != previousCurrent) afterTransition(current)
        }

    /**
     * DB-first external set/resumption path. The caller has begun a write and returns these items
     * to Media3, rather than also setting them on the player. Completion closes that SAME bracket.
     */
    suspend fun prepareExternalStart(outcome: StartOutcome.Committed): List<MediaItem> =
        prepareExternalWindow(outcome.queue)

    /** Return the complete expected window; the add callback returns only its newly added items. */
    suspend fun prepareExternalEdit(snapshot: VirtualQueue): List<MediaItem> = prepareExternalWindow(snapshot)

    private suspend fun prepareExternalWindow(snapshot: VirtualQueue): List<MediaItem> =
        mutex.withLock {
            check(external == null) { "External playlist apply already pending" }
            val input = input(snapshot)
            val desired = planner.window(input.queue, input.media)
            val built = build(desired)
            applier.prepareWindow(desired.mapNotNull { it.media }, input.groupId)
            index.putAll(desired.mapNotNull { it.media })
            applier.refreshFor(desired.firstOrNull()?.item?.episodeId)
            onLoadBoundary()
            expectExternalApply(snapshot.sessionRevision(), built.map { it.mediaId }, desired)
            built
        }

    /** Also supports external add callbacks: pass the COMPLETE expected timeline, not just adds. */
    private fun expectExternalApply(
        revision: SessionRevision,
        mediaIds: List<String>,
        window: List<WindowEntry>,
    ) {
        check(external == null)
        external = ExternalApply(revision, mediaIds.toList(), window.toList())
        externalTimeout =
            playerScope.launch {
                delay(EXTERNAL_APPLY_TIMEOUT_MS)
                finishExternalApply(matched = false)
            }
        if (player?.mediaIds() == mediaIds) finishExternalApply(matched = true)
    }

    override fun onTimelineChanged(
        timeline: androidx.media3.common.Timeline,
        reason: Int,
    ) {
        if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
        val pending = external
        if (pending != null && player?.mediaIds() == pending.mediaIds) {
            launchWrite { if (external === pending) finishExternalApply(matched = true) }
        } else if (!applying && pending == null && latest != null) {
            refresh()
        }
    }

    private fun finishExternalApply(matched: Boolean) {
        val pending = external ?: return
        external = null
        externalTimeout?.cancel()
        externalTimeout = null
        if (matched) {
            bindSession(pending.revision)
            val currentChanged =
                entries.firstOrNull()?.item?.episodeId !=
                    pending.entries
                        .firstOrNull()
                        ?.item
                        ?.episodeId
            commitWindow(pending.entries)
            if (currentChanged) {
                pending.entries.firstOrNull()?.let {
                    tracker.load(
                        it.item.episodeId,
                        it.media?.playedAt != null,
                        it.media?.measuredDurationMs ?: it.media?.durationMs,
                        allowed = saverAllowed(it.item.episodeId),
                    )
                }
            }
            if (currentChanged) tracker.startPositionApplied(player?.currentPosition?.coerceAtLeast(0) ?: 0)
            planner.appliedOwnGeneration(pending.revision.generation)
            // The external set's session write committed when Media3 installed this timeline.
            if (currentChanged) {
                pending.entries.firstOrNull()?.let { afterTransition(it.item.episodeId) }
            }
        }
        endOwnWrite(if (matched) pending.revision.generation else null)
        if (!matched && latest != null) refresh()
    }

    private suspend fun input(snapshot: VirtualQueue): Input {
        val ids =
            (
                listOfNotNull(
                    snapshot.current,
                ) + snapshot.upNext + snapshot.contextTail
            ).map { it.episodeId }.toSet()
        val media = withContext(io) { lookup.getAll(ids) }
        val session = queue.observeSession().first()
        return Input(snapshot, media, session?.context?.takeIf { it.type == ContextType.GROUP }?.id)
    }

    private suspend fun project(input: Input) =
        mutex.withLock {
            val live = player ?: return@withLock
            val before = input.readRevision ?: revision
            if (before != revision || (input.readRevision != null && input.readEmission !== latest)) {
                // A newer own write or collected emission superseded the read.
                // Re-read durable state; never replay the captured emission's content.
                if (latest != null) refresh()
                return@withLock
            }
            var snapshot = input.queue
            var media = input.media
            failedArrival?.let { failed ->
                if (live.episodeIdOrNull() != failed.episodeId || snapshot.generation > failed.generation) {
                    failedArrival = null
                } else {
                    // A failed transaction must not reload its durable predecessor. Keep projecting
                    // the live arrival until a later transition or foreign generation supersedes it.
                    val row = media[failed.episodeId] ?: withContext(io) { lookup.get(failed.episodeId) }
                    if (row == null) {
                        failedArrival = null
                    } else {
                        snapshot = snapshot.copy(current = QueueItem(failed.episodeId, QueueOrigin.CURRENT))
                        media = media + (failed.episodeId to row)
                    }
                }
            }
            // Unsubscribe can invalidate media before the coherent empty-session emission.
            if (snapshot.current?.episodeId?.let { it !in media } == true) return@withLock
            val beforeIds = live.mediaIds()
            val beforeIndex = live.currentMediaItemIndex.coerceAtLeast(0)
            val window = playerWindow(live)
            val plan =
                planner.plan(
                    snapshot,
                    media,
                    window,
                    resumePolicy = resumePolicy(),
                    frozen = { isCompletedBoundary(it) || remoteGuard.isFrozen(it) },
                ) ?: return@withLock
            // Stop a foreign episode switch before IO yields. A same-episode reload
            // was planned while paused, but Play can arrive during the position
            // read or media preparation. In that case keep the active source and
            // reconcile the queue again without installing the stale paused load.
            val oldId =
                window.items
                    .getOrNull(window.currentIndex)
                    ?.item
                    ?.episodeId
            val loadPaused = plan.playback == WindowPlayback.LOAD_PAUSED
            val pausedReload = loadPaused && oldId != null && oldId == snapshot.current?.episodeId
            if (loadPaused && !pausedReload && before == revision) live.pause()
            val built = build(plan.entries)
            applier.prepareWindow(plan.entries.mapNotNull { it.media }, input.groupId)
            if (player !== live || before != revision ||
                (pausedReload && live.playWhenReady) ||
                live.mediaIds() != beforeIds ||
                live.currentMediaItemIndex.coerceAtLeast(0) != beforeIndex
            ) {
                if (latest != null) refresh()
                return@withLock
            }
            // Failed-arrival projection can replace current visually, not durably.
            bindSession(input.queue.sessionRevision())
            index.putAll(plan.entries.mapNotNull { it.media })
            val byId = built.associateBy { it.mediaId }
            applying = true
            try {
                for (operation in plan.operations) {
                    when (operation) {
                        is WindowOp.SetAll -> {
                            install(plan.entries, built, operation.startPositionMs, plan.playback)
                        }

                        WindowOp.Clear -> {
                            live.stop()
                            live.clearMediaItems()
                            tracker.clear()
                            applier.applyFor(null)
                        }

                        is WindowOp.Remove -> {
                            live.removeMediaItem(operation.index)
                        }

                        is WindowOp.Move -> {
                            live.moveMediaItem(operation.fromIndex, operation.toIndex)
                        }

                        is WindowOp.Add -> {
                            live.addMediaItem(operation.index, byId.getValue("episode:${operation.item.episodeId}"))
                        }

                        is WindowOp.ReplaceTail -> {
                            live.removeMediaItems(1, live.mediaItemCount)
                            entries.drop(1).forEach { resolver.unpin(it.item.episodeId) }
                            live.addMediaItems(built.drop(1))
                        }

                        is WindowOp.UpdateMetadata -> {
                            // Keep LocalConfiguration exactly, even when current's enclosure changes.
                            val old = live.getMediaItemAt(operation.index)
                            val metadata = byId.getValue("episode:${operation.item.episodeId}").mediaMetadata
                            live.replaceMediaItem(operation.index, old.buildUpon().setMediaMetadata(metadata).build())
                        }

                        is WindowOp.Reload -> {
                            live.removeMediaItem(operation.index)
                            resolver.unpin(operation.item.episodeId)
                            live.addMediaItem(operation.index, byId.getValue("episode:${operation.item.episodeId}"))
                        }
                    }
                }
            } finally {
                applying = false
            }
            commitWindow(plan.entries)
            knownGeneration = maxOf(knownGeneration, plan.generation)
            if (plan.operations.none { it is WindowOp.SetAll }) applier.refreshFor(live.episodeIdOrNull())
            when (plan.currentAction) {
                CurrentAction.KEEP -> Unit
                CurrentAction.ADVANCE -> advance(PlaybackExit.MARKED_PLAYED)
                CurrentAction.END -> end(tracker.capture(PlaybackExit.MARKED_PLAYED))
            }
        }

    private suspend fun build(window: List<WindowEntry>): List<MediaItem> =
        withContext(io) {
            window.map { entry -> items.build(requireNotNull(entry.media) { "Current episode metadata is missing" }) }
        }

    private fun install(
        window: List<WindowEntry>,
        built: List<MediaItem>,
        startMs: Long,
        playback: WindowPlayback,
    ) {
        val live = checkNotNull(player)
        val wasApplying = applying
        applying = true
        try {
            if (playback == WindowPlayback.LOAD_PAUSED) live.pause()
            index.putAll(window.mapNotNull { it.media })
            onLoadBoundary()
            tracker.coreSeek { live.setMediaItems(built, 0, startMs) }
            window.firstOrNull()?.let {
                tracker.load(
                    it.item.episodeId,
                    it.media?.playedAt != null,
                    it.media?.measuredDurationMs ?: it.media?.durationMs,
                    allowed = saverAllowed(it.item.episodeId),
                )
                tracker.startPositionApplied(startMs)
                applier.applyFor(it.item.episodeId)
            }
            if (playback != WindowPlayback.LOAD_PAUSED) live.prepare()
            commitWindow(window)
        } finally {
            applying = wasApplying
        }
    }

    private fun playerWindow(live: Player): PlayerWindow {
        val known = entries.associateBy { it.item.episodeId }
        val actual = live.mediaIds().mapNotNull { id -> known[id.removePrefix("episode:").toLongOrNull()] }
        // Trusted raw playlist edits are overwritten from durable state; unknown IDs need SetAll.
        if (actual.size != live.mediaItemCount) return PlayerWindow()
        return PlayerWindow(
            actual,
            live.currentMediaItemIndex.coerceAtLeast(0),
            tracker.currentSinceMs,
            live.currentPosition.coerceAtLeast(0),
            live.isPlaying,
            playWhenReady = live.playWhenReady,
        )
    }

    /** Called only after the window is installed, including own and external commits. */
    private fun commitWindow(window: List<WindowEntry>) {
        releaseDeparted(entries, window)
        entries = window
        val previous = remoteOccurrences
        remoteOccurrences =
            window
                .mapNotNull { entry ->
                    val id = entry.item.episodeId
                    val video = resolver.remoteYouTubeVideoId(id) ?: return@mapNotNull null
                    id to (previous[id]?.takeIf { it.videoId == video } ?: PreResolveTarget(id, video))
                }.toMap()
        val next =
            window
                .getOrNull(1)
                ?.item
                ?.episodeId
                ?.let(remoteOccurrences::get)
        if (remoteOccurrences.any { (id, target) -> previous[id] !== target } ||
            (next != null && next !== warmedNext)
        ) {
            engine.prewarm(PrewarmReason.PROJECTION)
        }
        warmedNext = next
    }

    /** Immutable snapshot from the actual installed timeline; no IO and no pin acquisition. */
    fun preResolveWindow(currentId: Long): PreResolveWindow? {
        val live = player ?: return null
        if (applying || external != null || live.episodeIdOrNull() != currentId) return null
        val nextIndex = live.currentMediaItemIndex + 1
        val nextId =
            if (nextIndex < live.mediaItemCount) {
                live
                    .getMediaItemAt(nextIndex)
                    .mediaId
                    .removePrefix("episode:")
                    .toLongOrNull()
            } else {
                null
            }
        val next =
            nextId?.let(remoteOccurrences::get)?.takeIf {
                resolver.remoteYouTubeVideoId(it.episodeId) == it.videoId
            }
        return PreResolveWindow(next, remoteOccurrences.values.toSet())
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        val outgoing = tracker.takeOutgoing()
        val changed = oldPosition.mediaItem?.mediaId != newPosition.mediaItem?.mediaId
        if (changed) {
            // Own replacements also end the old pin, even when the item stays in Up next.
            val departedId =
                oldPosition.mediaItem
                    ?.mediaId
                    ?.removePrefix("episode:")
                    ?.toLongOrNull()
            departedId?.let(resolver::unpin)
        }
        if (!changed && reason == Player.DISCONTINUITY_REASON_SEEK) replayCompletedBoundary()
        if (applying || external != null || !changed) return
        // A real current-item transition inside the window: new occurrence, stamped before the
        // bridge's onEvents publishes it (08 Sync notices). Installs and external commits mint
        // separately above.
        onLoadBoundary()
        val live = player ?: return
        val arrivalId = live.episodeIdOrNull() ?: return
        val arrival = entries.firstOrNull { it.item.episodeId == arrivalId } ?: return
        // An own start (or a foreign write) already made this arrival the durable current: the
        // item-change callback is a late echo of that installation, not a transition. Media3 can
        // deliver it after the own-write bracket closed, and committing it again would bump the
        // generation twice and re-seek the arrival to its start rule, overriding an explicit
        // start position.
        if (committedRevision.currentEpisodeId == arrivalId) return
        val departed = entries.firstOrNull { "episode:${it.item.episodeId}" == oldPosition.mediaItem?.mediaId }
        val exit = skipExit
        skipExit = null
        val capture = if (exit != null) outgoing?.departure?.copy(markPlayed = false) else outgoing?.departure
        tracker.load(
            arrivalId,
            arrival.media?.playedAt != null,
            arrival.media?.measuredDurationMs ?: arrival.media?.durationMs,
            allowed = saverAllowed(arrivalId),
        )
        beginOwnWrite()
        val since = tracker.currentSinceMs
        val epoch = eventEpoch
        launchWrite {
            var generation: Long? = null
            try {
                eventWrites.withLock {
                    if (epoch != eventEpoch) return@launchWrite
                    val expected = committedRevision
                    val result =
                        retryTransition {
                            sessions.onTransition(
                                capture,
                                arrivalId,
                                arrival.item.origin,
                                expected,
                                clock.now(),
                            )
                        }
                    generation = result.getOrNull()
                    if (epoch != eventEpoch || (result.isSuccess && generation == null)) return@launchWrite
                    generation?.let {
                        committedRevision = SessionRevision(arrivalId, it)
                        failedArrival = null
                        departed?.let { old -> history.record(old.item) }
                        // The transition transaction committed: sync may push the outgoing
                        // position now (06 Sync interplay's Transition boundary).
                        afterTransition(arrivalId)
                    }
                    if (result.isFailure && player === live && live.episodeIdOrNull() == arrivalId) {
                        failedArrival = FailedArrival(arrivalId, knownGeneration)
                    }
                }
                if (!isCurrentArrival(live, arrivalId, since, epoch)) return@launchWrite
                val stored = positions.observe(arrivalId).first()
                if (!isCurrentArrival(live, arrivalId, since, epoch)) return@launchWrite
                val row = arrival.media
                val startMs =
                    StartPositionRule().startPositionMs(
                        stored?.positionMs,
                        stored?.updatedAt,
                        row?.measuredDurationMs ?: row?.durationMs,
                        row?.playedAt != null || stored?.playedAt != null,
                        clock.now(),
                        smartResume = resumePolicy() == SmartResumePolicy.ENABLED,
                    )
                tracker.coreSeek { live.seekTo(startMs) }
                tracker.startPositionApplied(startMs)
                applier.applyFor(arrivalId)
                if (live.playerError != null || live.playbackState == Player.STATE_IDLE) live.prepare()
            } finally {
                endOwnWrite(generation)
            }
        }
    }

    private fun isCurrentArrival(
        live: Player,
        episodeId: Long,
        since: Long,
        epoch: Long,
    ): Boolean =
        epoch == eventEpoch && player === live && live.episodeIdOrNull() == episodeId && tracker.currentSinceMs == since

    /** Error skips must not finish an item even if it failed near its end. */
    fun advance(exit: PlaybackExit = PlaybackExit.ERROR_SKIP) {
        val live = player ?: return
        if (!live.hasNextMediaItem()) return
        if (!beforeAdvance(live.getMediaItemAt(live.nextMediaItemIndex))) {
            // Retain user-mark intent, not error-recovery skips.
            if (exit == PlaybackExit.MARKED_PLAYED) {
                val id = live.episodeIdOrNull()
                val playedAt = entries.firstOrNull { it.item.episodeId == id }?.media?.playedAt
                if (player === live && id != null && playedAt != null) {
                    blockedAdvance = BlockedAdvance(id, playedAt, tracker.currentSinceMs, eventEpoch, committedRevision)
                }
            }
            return
        }
        blockedAdvance = null
        skipExit = exit
        live.seekToNextMediaItem()
    }

    fun cancelBlockedAdvance() {
        blockedAdvance = null
    }

    /** Resume the live next item without re-gating or reinstalling the marked departure. */
    suspend fun tryResumeBlockedAdvance(check: (Long) -> PlayResult?): PlayResult? {
        val pending = blockedAdvance ?: return null
        if (applying || external != null) return PlayResult.ServiceUnavailable
        val live = player
        if (live == null || !isCurrentBlockedAdvance(pending, live)) {
            blockedAdvance = null
            return null
        }
        val nextMediaId = live.getMediaItemAt(live.nextMediaItemIndex).mediaId
        val nextId = nextMediaId.removePrefix(EPISODE_ID_PREFIX).toLongOrNull() ?: return PlayResult.ServiceUnavailable
        val read =
            try {
                withContext(io) {
                    AdvanceRead(
                        lookup.get(pending.departureId)?.playedAt,
                        lookup.get(nextId),
                        sessions.virtualQueue(QueueWindowPlanner.CONTEXT_SIZE).sessionRevision(),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                reportFailure(failure)
                return PlayResult.ServiceUnavailable
            }
        // Own-write brackets can defer a foreign projection; inspect its durable revision too.
        if (!isCurrentBlockedAdvance(pending, live) || read.sessionRevision != pending.sessionRevision ||
            live.getMediaItemAt(live.nextMediaItemIndex).mediaId != nextMediaId
        ) {
            if (blockedAdvance === pending) blockedAdvance = null
            return PlayResult.ServiceUnavailable
        }
        val observedMark = observedMedia[pending.departureId]?.playedAt
        if (read.playedAt == null || observedMark == null) {
            blockedAdvance = null
            return null
        }
        if (read.playedAt != pending.playedAt || observedMark != pending.playedAt) {
            blockedAdvance = null
            return PlayResult.ServiceUnavailable
        }
        val next = read.next
        val observedNext = observedMedia[nextId]
        if (next == null || observedNext == null) return PlayResult.NotPlayable(nextId, UnplayableReason.NoMedia)
        val currentCapabilities = capabilities.capabilities.value
        (next.refusal(currentCapabilities) ?: observedNext.refusal(currentCapabilities))?.let {
            return PlayResult.NotPlayable(nextId, it)
        }
        check(nextId)?.let { return it }

        blockedAdvance = null
        skipExit = PlaybackExit.MARKED_PLAYED
        live.seekToNextMediaItem()
        return PlayResult.Started
    }

    private fun isCurrentBlockedAdvance(
        pending: BlockedAdvance,
        live: Player,
    ): Boolean =
        blockedAdvance === pending && !applying && external == null &&
            pending.sessionRevision == committedRevision &&
            observedRevision == pending.sessionRevision &&
            live.hasNextMediaItem() && isCurrentArrival(live, pending.departureId, pending.pinStartedAt, pending.epoch)

    /** Breaker skips leave durable Up next rows intact; arrival still follows the normal writer. */
    fun advancePastRemoteYouTube(allowSkip: (Long) -> Boolean) {
        val live = player ?: return
        var next = live.currentMediaItemIndex + 1
        while (next < live.mediaItemCount) {
            val id =
                live
                    .getMediaItemAt(next)
                    .mediaId
                    .removePrefix("episode:")
                    .toLongOrNull() ?: break
            if (!resolver.needsYouTube(id)) break
            if (!allowSkip(id)) return
            next++
        }
        if (next >= live.mediaItemCount) {
            live.stop()
            return
        }
        skipExit = PlaybackExit.ERROR_SKIP
        live.seekTo(next, androidx.media3.common.C.TIME_UNSET)
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState != Player.STATE_ENDED || applying || external != null) return
        val id = player?.episodeIdOrNull()
        if (pauseAtBoundary() || (id != null && isCompletedBoundary(id))) {
            completeBoundary()
        } else {
            end(tracker.capture(PlaybackExit.END))
        }
    }

    override fun onPlayWhenReadyChanged(
        playWhenReady: Boolean,
        reason: Int,
    ) {
        if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) completeBoundary()
    }

    private fun isCompletedBoundary(episodeId: Long): Boolean =
        completedBoundary == BoundaryCompletion(eventEpoch, episodeId, tracker.currentSinceMs)

    /** The position-write gate a remote played mark freezes; re-read inside each save. */
    private fun saverAllowed(episodeId: Long): () -> Boolean = { remoteGuard.allowsSaves(episodeId) }

    /**
     * The sync bridge asks for a re-projection after installing or lifting a freeze: the frozen
     * predicate is re-read on the next plan, keeping or releasing the current item.
     */
    fun requestReproject() {
        player?.let(::checkPlayerThread) ?: return
        refresh()
    }

    /** Seeking a retained completed item starts a replay; otherwise its saves stay rejected as played. */
    private fun replayCompletedBoundary() {
        val live = player ?: return
        val id = live.episodeIdOrNull() ?: return
        if (!isCompletedBoundary(id)) return
        completedBoundary = null
        tracker.load(id, replay = true, durationMs = live.knownDuration(), allowed = saverAllowed(id))
        tracker.startPositionApplied(0)
    }

    /** A boundary pause completes this item, not the session or the next queued item. */
    private fun completeBoundary() {
        if (applying || external != null) return
        val capture = tracker.capture(PlaybackExit.END)?.departure ?: return
        if (!capture.writePosition || !capture.markPlayed || isCompletedBoundary(capture.episodeId)) return
        val marker = BoundaryCompletion(eventEpoch, capture.episodeId, tracker.currentSinceMs)
        completedBoundary = marker
        beginOwnWrite()
        launchWrite {
            try {
                eventWrites.withLock {
                    if (marker.epoch != eventEpoch) return@withLock
                    // The epoch cannot see a session committed behind a deferred projection.
                    val marked = sessions.markBoundaryPlayed(capture.episodeId, committedRevision, clock.now())
                    if (marked) {
                        boundaryCompleted(capture.episodeId)
                    } else if (completedBoundary == marker) {
                        completedBoundary = null
                    }
                }
            } catch (failure: Exception) {
                if (completedBoundary == marker) completedBoundary = null
                throw failure
            } finally {
                endOwnWrite(null)
                refresh()
            }
        }
    }

    private fun end(capture: PositionCapture?) {
        // An older pending end must not suppress the next pin's end.
        val marker = EndMarker(eventEpoch, player?.episodeIdOrNull())
        if (ending == marker) return
        ending = marker
        beginOwnWrite()
        launchWrite {
            var generation: Long? = null
            try {
                eventWrites.withLock {
                    if (marker.epoch != eventEpoch) return@withLock
                    val expected = committedRevision
                    generation =
                        retryTransition {
                            sessions.endSession(capture?.departure, expected, clock.now())
                        }.getOrNull()
                    generation?.let {
                        if (marker.epoch == eventEpoch) committedRevision = SessionRevision(null, it)
                        // The end-of-session transaction committed (06's Stopped boundary).
                        afterSessionEnd()
                    }
                }
            } finally {
                if (ending === marker) ending = null
                endOwnWrite(generation)
            }
        }
    }

    // Preserve consecutive native transitions, but invalidate frames from replaced windows.
    private fun bindSession(next: SessionRevision) {
        if (committedRevision == next) return
        blockedAdvance = null
        completedBoundary = null
        committedRevision = next
        eventEpoch++
    }

    private suspend fun retryTransition(write: suspend () -> Long?): Result<Long?> {
        repeat(WRITE_ATTEMPTS) { attempt ->
            try {
                return Result.success(write())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (attempt == WRITE_ATTEMPTS - 1) {
                    reportFailure(failure)
                    return Result.failure(failure)
                }
                yield()
            }
        }
        error("No transition write attempted")
    }

    /**
     * Re-project the freshest durable queue. A skipped emission is only a signal:
     * its captured snapshot can be older than the write that just closed, so it is
     * never replayed. The revision captured before the read is carried into the
     * project's serialized fence, so a bracket spanning the read, the input
     * resolution or the mutex wait discards and re-arms instead of applying or
     * dropping the reconciliation.
     */
    private fun refresh() {
        launchWrite { reconcile() }
    }

    private suspend fun reconcile(signal: Input? = null) {
        val before = revision
        val emission = signal ?: latest
        val snapshot = withContext(io) { sessions.virtualQueue(QueueWindowPlanner.CONTEXT_SIZE) }
        // Verify queue state, but reuse matching streamed metadata to avoid N+1 reads.
        val resolved = signal?.takeIf { it.queue == snapshot } ?: input(snapshot)
        project(resolved.copy(readRevision = before, readEmission = emission))
    }

    private fun launchWrite(block: suspend () -> Unit) {
        val job =
            playerScope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    reportFailure(failure)
                }
            }
        writes += job
        job.invokeOnCompletion { writes.remove(job) }
    }

    private fun releaseDeparted(
        before: List<WindowEntry>,
        after: List<WindowEntry>,
    ) {
        val retained = after.map { it.item.episodeId }.toSet()
        before.filter { it.item.episodeId !in retained }.forEach {
            resolver.unpin(it.item.episodeId)
            index.remove(it.item.episodeId)
        }
    }

    fun detach() {
        player?.let {
            checkPlayerThread(it)
            it.removeListener(this)
        }
        player = null
        blockedAdvance = null
        observedRevision = null
        observedMedia = emptyMap()
        observing?.cancel()
        observing = null
        observingLocal?.cancel()
        observingLocal = null
        externalTimeout?.cancel()
        externalTimeout = null
        external = null
        writes.toList().forEach { it.cancel() }
        writes.clear()
        entries.forEach { index.remove(it.item.episodeId) }
        entries = emptyList()
        remoteOccurrences = emptyMap()
        warmedNext = null
        resolver.clearPins()
    }

    private companion object {
        const val EXTERNAL_APPLY_TIMEOUT_MS = 2_000L
        const val WRITE_ATTEMPTS = 2
        const val TAG = "QueueProjector"
        const val EPISODE_ID_PREFIX = "episode:"
    }
}

private fun Player.mediaIds(): List<String> = (0 until mediaItemCount).map { getMediaItemAt(it).mediaId }

private fun VirtualQueue.sessionRevision(): SessionRevision = SessionRevision(current?.episodeId, generation)
