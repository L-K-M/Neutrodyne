// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.feature.feeds

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import ch.lkmc.neutrodyne.core.common.AppScope
import ch.lkmc.neutrodyne.core.common.Outcome
import ch.lkmc.neutrodyne.core.common.PlatformInfo
import ch.lkmc.neutrodyne.core.common.suspendRunCatching
import ch.lkmc.neutrodyne.core.domain.EpisodeLiveStateSource
import ch.lkmc.neutrodyne.core.domain.EpisodeRepository
import ch.lkmc.neutrodyne.core.domain.FeedRepository
import ch.lkmc.neutrodyne.core.domain.GroupRepository
import ch.lkmc.neutrodyne.core.domain.PodcastRepository
import ch.lkmc.neutrodyne.core.domain.SettingsRepository
import ch.lkmc.neutrodyne.core.model.BasicCredentials
import ch.lkmc.neutrodyne.core.model.ContextType
import ch.lkmc.neutrodyne.core.model.EpisodeRow
import ch.lkmc.neutrodyne.core.model.FeedFilters
import ch.lkmc.neutrodyne.core.model.FeedOrder
import ch.lkmc.neutrodyne.core.model.FeedSource
import ch.lkmc.neutrodyne.core.model.FeedSourceRef
import ch.lkmc.neutrodyne.core.model.Group
import ch.lkmc.neutrodyne.core.model.RowLive
import ch.lkmc.neutrodyne.core.model.settings.AppearanceSettingKeys
import ch.lkmc.neutrodyne.core.model.settings.PlaybackSettingKeys
import ch.lkmc.neutrodyne.core.model.settings.StreamOnMetered
import ch.lkmc.neutrodyne.core.ui.PlaybackActions
import ch.lkmc.neutrodyne.core.ui.UiText
import ch.lkmc.neutrodyne.core.ui.UserMessages
import ch.lkmc.neutrodyne.core.ui.YouTubeLinks
import ch.lkmc.neutrodyne.core.ui.radio.RadioEpisode
import ch.lkmc.neutrodyne.core.ui.radio.RadioPlaylist
import ch.lkmc.neutrodyne.core.ui.radio.RadioState
import ch.lkmc.neutrodyne.core.ui.radio.radioSelectionAfterRemoval
import ch.lkmc.neutrodyne.core.ui.resources.Res
import ch.lkmc.neutrodyne.core.ui.resources.action_copy_link
import ch.lkmc.neutrodyne.core.ui.resources.no_handler
import ch.lkmc.neutrodyne.core.ui.resources.write_failed
import ch.lkmc.neutrodyne.playback.api.NowPlaying
import ch.lkmc.neutrodyne.playback.api.PlayResult
import ch.lkmc.neutrodyne.playback.api.PlaybackController
import ch.lkmc.neutrodyne.playback.api.PlaybackStateSource
import ch.lkmc.neutrodyne.playback.api.PlayerPhase
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Radio selection is distinct from a loaded player: browsing paused must never start audio. */
@ViewModelKey(RadioViewModel::class)
@ContributesIntoMap(AppScope::class)
@Inject
public class RadioViewModel(
    private val groups: GroupRepository,
    private val feeds: FeedRepository,
    private val podcasts: PodcastRepository,
    private val episodes: EpisodeRepository,
    liveSource: EpisodeLiveStateSource,
    private val controller: PlaybackController,
    private val playbackStates: PlaybackStateSource,
    private val settings: SettingsRepository,
    platform: PlatformInfo,
) : ViewModel() {
    private val mutableState = MutableStateFlow(RadioState())
    public val state = mutableState.asStateFlow()
    private val visible = MutableStateFlow<Set<Long>>(emptySet())
    private var knownGroups = emptyList<Group>()
    private var live = emptyMap<Long, RowLive>()
    private var initialized = false
    private var rejectedUuid: String? = null
    private var initialSelectionPending = true
    private var selectionOrigin = SelectionOrigin.BROWSE
    private var undo: Removal? = null
    private var writing = false
    private var deferredRows: Rows? = null
    private var rowsRevision = 0

    /**
     * Per-playlist pager caches; evicting an entry also stops its `cachedIn` collector.
     * Accessed from Main only, like the Compose `pagingFor` call in `RadioRoute`.
     */
    private val pages = linkedMapOf<Long, PageEntry>()

    /** Needle positions chosen for episodes that are not loaded; the radio's own start applies them. */
    private val seeks = mutableMapOf<Long, Long>()

    /** Identifies the attempt that owns the pending switch indication. */
    private var startAttempt: Any? = null
    private var startingDepartureEpisodeId: Long? = null
    private val messages = UserMessages()
    private val credentials = MutableStateFlow<Long?>(null)
    public val pendingCredentials = credentials.asStateFlow()
    private val copyLinks = mutableMapOf<Long, String>()
    public val userMessages = messages.flow
    public val playback =
        PlaybackActions(
            viewModelScope,
            controller,
            playbackStates,
            messages,
            platform.kind,
            allowMeteredStreaming = {
                if (settings.set(PlaybackSettingKeys.STREAM_ON_METERED, StreamOnMetered.ALLOW) is Outcome.Failure) {
                    throw IllegalStateException("Could not save the metered-streaming policy")
                }
            },
            onFailure = { writeFailed() },
        )

    /** Returns the cached pager for [id], or builds one in its own scope. */
    public fun pagingFor(id: Long?): Flow<PagingData<EpisodeRow>> {
        if (id == null) return flowOf(PagingData.empty())
        pages.remove(id)?.let { entry ->
            pages[id] = entry
            return entry.flow
        }
        if (pages.size >= PAGE_CACHE_SIZE) evict(pages.keys.first())
        val scope =
            CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))
        val flow = feeds.pagedFeed(FeedSource.Group(id), FILTERS, FeedOrder.NEWEST_FIRST).cachedIn(scope)
        pages[id] = PageEntry(scope, flow)
        return flow
    }

    private fun evict(id: Long) {
        pages.remove(id)?.scope?.cancel()
    }

    init {
        viewModelScope.launch {
            combine(
                settings.observe(PlaybackSettingKeys.SKIP_BACK_MS),
                settings.observe(PlaybackSettingKeys.SKIP_FORWARD_MS),
            ) { back, forward -> back to forward }
                .collect { (back, forward) ->
                    mutableState.value = state.value.copy(skipBackMs = back, skipForwardMs = forward)
                }
        }
        viewModelScope.launch {
            combine(
                groups.observeGroups(),
                settings.observe(AppearanceSettingKeys.FEEDS_SELECTED_SOURCE),
            ) { all, encoded ->
                all to (FeedSourceRef.decode(encoded) as? FeedSourceRef.Group)?.uuid
            }.collect { (all, uuid) ->
                knownGroups = all
                mutableState.value =
                    state.value.copy(
                        playlists = all.map { RadioPlaylist(it.id, it.name, it.memberCount) },
                        playlistsLoaded = true,
                    )
                val requested = uuid.takeUnless { it == rejectedUuid }
                val id =
                    all.find { it.uuid == requested }?.id
                        ?: state.value.playlistId?.takeIf { id -> all.any { it.id == id } }
                        ?: all.firstOrNull()?.id
                if (uuid != null && all.none { it.uuid == uuid } && rejectedUuid != uuid) {
                    // Reject before the fallback write: Undo must not revive a deleted selection
                    // while that write is pending or if it fails.
                    rejectedUuid = uuid
                    // The existing All-feed browser shares this preference and also falls back to All.
                    persistSelection(null)
                }
                if (id !=
                    state.value.playlistId
                ) {
                    switchTo(id, if (initialized) PlaylistChange.PASSIVE else PlaylistChange.INITIAL)
                }
                initialized = true
            }
        }
        viewModelScope.launch {
            val window =
                combine(visible, state.map { it.selectedId }.distinctUntilChanged()) { ids, selected ->
                    if (ids.isEmpty()) ids else ids + listOfNotNull(selected)
                }.distinctUntilChanged()
            liveSource.observe(window).collect { rows ->
                live = rows
                val current = state.value
                if (rows.containsKey(current.selectedId) &&
                    playbackStates.nowPlaying.value?.episodeId != current.selectedId
                ) {
                    mutableState.value = current.copy(elapsedMs = position(current.selectedId))
                }
            }
        }
        viewModelScope.launch {
            playbackStates.nowPlaying.collect { now ->
                // The outgoing player can still publish while a new episode is being started.
                // Do not let that snapshot replace the listener's pending selection.
                val pending = state.value.startingEpisodeId
                if (pending != null && pending == state.value.selectedId && now != null &&
                    now.episodeId != pending && now.episodeId == startingDepartureEpisodeId
                ) {
                    return@collect
                }
                // Loaded from elsewhere (Up next, a notification, auto-advance): that start chose its
                // own position, and a parked needle seek would hold the dial and resurface later.
                if (now != null && now.episodeId != state.value.startingEpisodeId) seeks.remove(now.episodeId)
                if (selectionOrigin == SelectionOrigin.SWITCHING_PLAYLIST) {
                    if (now?.transportActive == true) return@collect
                    selectionOrigin = SelectionOrigin.BROWSE
                }
                val current = state.value.copy(playWhenReadyEpisodeId = now?.takeIf { it.transportActive }?.episodeId)
                val followingPlayback = selectionOrigin == SelectionOrigin.PLAYBACK
                if (now?.isPlaying == true) {
                    selectionOrigin = SelectionOrigin.PLAYBACK
                    initialSelectionPending = false
                }
                if (now == null) {
                    selectionOrigin = SelectionOrigin.BROWSE
                    val external = followingPlayback && current.episodes.none { it.id == current.selectedId }
                    mutableState.value =
                        if (external) {
                            current.copy(
                                selectedId = null,
                                nowPlayingEpisode = null,
                                elapsedMs = 0,
                                playing = false,
                                hasPlayed = false,
                                phase = null,
                                issue = null,
                            )
                        } else {
                            current.copy(playing = false, phase = null, issue = null)
                        }
                } else if (now.episodeId == current.selectedId) {
                    mutableState.value =
                        current.copy(
                            playing = now.isPlaying,
                            phase = now.phase,
                            issue = now.issue,
                            nowPlayingEpisode =
                                RadioEpisode(
                                    now.episodeId,
                                    now.title,
                                    now.podcastTitle,
                                    now.position.durationMs,
                                ),
                            elapsedMs = now.position.positionMs,
                            hasPlayed =
                                current.hasPlayed || now.isPlaying,
                        )
                } else if (now.isPlaying) {
                    mutableState.value =
                        current.copy(
                            selectedId = now.episodeId,
                            phase = now.phase,
                            issue = now.issue,
                            nowPlayingEpisode =
                                RadioEpisode(
                                    now.episodeId,
                                    now.title,
                                    now.podcastTitle,
                                    now.position.durationMs,
                                ),
                            elapsedMs = now.position.positionMs,
                            playing = true,
                            hasPlayed = true,
                        )
                } else {
                    mutableState.value = current
                }
            }
        }
        viewModelScope.launch {
            playbackStates.positionTicks.collect { tick ->
                if (tick.episodeId == state.value.selectedId && tick.episodeId !in seeks) {
                    mutableState.value = state.value.copy(elapsedMs = tick.positionMs)
                }
            }
        }
    }

    public fun onRows(
        playlistId: Long,
        rows: List<RadioEpisode>,
        complete: Boolean = true,
    ) {
        if (playlistId != state.value.playlistId) return
        if (writing) {
            deferredRows = Rows(playlistId, rows, complete)
            return
        }
        val current = state.value
        val engine = playbackStates.nowPlaying.value
        val active =
            engine?.takeIf {
                it.isPlaying && selectionOrigin == SelectionOrigin.PLAYBACK
            }
        val selected =
            when {
                active != null -> {
                    active.episodeId
                }

                initialSelectionPending -> {
                    rows.firstOrNull()?.id
                }

                else -> {
                    current.selectedId?.takeIf { id ->
                        rows.any { it.id == id } || (engine?.episodeId == id && current.nowPlayingEpisode?.id == id) ||
                            (!complete && current.selected?.id == id)
                    }
                }
            }
        if (rows.isNotEmpty()) initialSelectionPending = false
        mutableState.value =
            current.copy(
                episodes = rows,
                complete = complete,
                episodeCount = if (complete) rows.size else current.episodeCount,
                selectedId = selected,
                nowPlayingEpisode =
                    active?.let { RadioEpisode(it.episodeId, it.title, it.podcastTitle, it.position.durationMs) }
                        ?: rows.find { it.id == selected } ?: current.selected,
                elapsedMs =
                    if (selected ==
                        current.selectedId
                    ) {
                        current.elapsedMs
                    } else {
                        active?.position?.positionMs ?: position(selected)
                    },
                playing = active?.isPlaying ?: (current.playing && selected != null),
                // Keep the transport status with the loaded item the playing flag describes.
                phase = engine?.phase,
                issue = engine?.issue,
            )
        val revision = ++rowsRevision
        if (!complete) {
            viewModelScope.launch {
                suspendRunCatching { feeds.countUnplayed(FeedSource.Group(playlistId), null) }
                    .onSuccess { count ->
                        if (state.value.playlistId == playlistId && rowsRevision == revision) {
                            mutableState.value = state.value.copy(episodeCount = count)
                        }
                    }.onFailure {
                        // A failed count is a read failure: leave the total unknown instead of
                        // reporting a write error the user cannot act on.
                    }
            }
        }
    }

    public fun onVisibleIds(ids: Set<Long>) {
        visible.value = ids
    }

    public fun selectEpisode(id: Long) {
        if (id == state.value.selectedId || state.value.episodes.none { it.id == id }) return
        val playing = state.value.switchOn
        selectionOrigin = SelectionOrigin.BROWSE
        mutableState.value =
            state.value.copy(
                selectedId = id,
                nowPlayingEpisode = state.value.episodes.find { it.id == id },
                elapsedMs = position(id),
                hasPlayed = position(id) > 0,
            )
        if (playing) start(id)
    }

    /**
     * A slip's own play key: plays that episode, or pauses it when it is the one playing. Choosing
     * another slip while the radio plays already starts it, so only a silent radio needs the switch.
     */
    public fun playEpisode(id: Long) {
        if (state.value.episodes.none { it.id == id }) return
        if (id == state.value.selectedId) {
            togglePlay()
            return
        }
        val wasPlaying = state.value.switchOn
        selectEpisode(id)
        if (!wasPlaying) togglePlay()
    }

    public fun togglePlay() {
        val current = state.value
        val id = current.selectedId ?: return
        if (current.switchOn) {
            playback.pause()
            return
        }
        val now = playbackStates.nowPlaying.value
        if (now?.episodeId == id && (
                selectionOrigin == SelectionOrigin.PLAYBACK ||
                    (now.context?.type == ContextType.GROUP && now.context?.id == current.playlistId)
            ) && id !in seeks
        ) {
            play(id, current.playlist?.let { UiText.Raw(it.name) }) { controller.play() }
        } else {
            start(id)
        }
    }

    private fun start(id: Long) {
        val group = knownGroups.find { it.id == state.value.playlistId } ?: return
        play(id, UiText.Raw(group.name)) {
            controller.playFeed(FeedSource.Group(group.id), FILTERS, group.playOrder, id).also {
                if (it == PlayResult.Started) {
                    seeks.remove(id)?.let(controller::seekTo)
                    if (state.value.selectedId == id) mutableState.value = state.value.copy(hasPlayed = true)
                }
            }
        }
    }

    private fun play(
        id: Long,
        context: UiText?,
        attempt: suspend () -> PlayResult,
    ) {
        playback.play(context) {
            // A superseded coroutine can finish after another attempt starts, even for the same episode.
            val token = Any()
            startAttempt = token
            startingDepartureEpisodeId = playbackStates.nowPlaying.value?.episodeId
            mutableState.value = state.value.copy(startingEpisodeId = id)
            try {
                attempt().also {
                    if (it != PlayResult.Started && state.value.selectedId == id) recoverTransportAfterFailedStart()
                }
            } finally {
                if (startAttempt === token) {
                    startAttempt = null
                    startingDepartureEpisodeId = null
                    mutableState.value = state.value.copy(startingEpisodeId = null)
                }
            }
        }
    }

    private fun recoverTransportAfterFailedStart() {
        val active = playbackStates.nowPlaying.value?.takeIf { it.isPlaying }
        if (active == null) {
            selectionOrigin = SelectionOrigin.BROWSE
            mutableState.value = state.value.copy(playing = false)
            return
        }
        selectionOrigin = SelectionOrigin.PLAYBACK
        initialSelectionPending = false
        mutableState.value =
            state.value.copy(
                selectedId = active.episodeId,
                phase = active.phase,
                issue = active.issue,
                nowPlayingEpisode =
                    RadioEpisode(
                        active.episodeId,
                        active.title,
                        active.podcastTitle,
                        active.position.durationMs,
                    ),
                elapsedMs = active.position.positionMs,
                playing = true,
                hasPlayed = true,
            )
    }

    public fun seek(positionMs: Long) {
        val current = state.value
        val selected = current.selected ?: return
        val position = positionMs.coerceIn(0L, current.selectedDurationMs ?: Long.MAX_VALUE)
        if (playbackStates.nowPlaying.value?.episodeId == selected.id) {
            controller.seekTo(position)
        } else {
            seeks[selected.id] = position
        }
        mutableState.value = current.copy(elapsedMs = position)
    }

    /** Moves back by the listener's skip interval; [seek] stops it at the start. */
    public fun skipBack() {
        seek(state.value.elapsedMs - state.value.skipBackMs)
    }

    /** Moves forward by the listener's skip interval; [seek] stops it at the end. */
    public fun skipForward() {
        seek(state.value.elapsedMs + state.value.skipForwardMs)
    }

    public fun selectPlaylist(id: Long) {
        val group = knownGroups.find { it.id == id } ?: return
        if (id == state.value.playlistId) return
        rejectedUuid = null
        switchTo(id)
        persistSelection(group)
    }

    private fun persistSelection(group: Group?) {
        viewModelScope.launch {
            val ref = group?.let { FeedSourceRef.Group(it.uuid) } ?: FeedSourceRef.All
            if (settings.set(
                    AppearanceSettingKeys.FEEDS_SELECTED_SOURCE,
                    ref.encode(),
                ) is Outcome.Failure
            ) {
                writeFailed()
            }
        }
    }

    private fun switchTo(
        id: Long?,
        change: PlaylistChange = PlaylistChange.SWITCH,
    ) {
        val engine = playbackStates.nowPlaying.value
        val pauseRequested = change == PlaylistChange.SWITCH || selectionOrigin == SelectionOrigin.SWITCHING_PLAYLIST
        val loaded = engine?.takeIf { !pauseRequested && it.isPlaying }
        selectionOrigin =
            when {
                loaded != null -> SelectionOrigin.PLAYBACK
                pauseRequested && engine?.transportActive == true -> SelectionOrigin.SWITCHING_PLAYLIST
                else -> SelectionOrigin.BROWSE
            }
        if (change == PlaylistChange.SWITCH) playback.pause()
        initialSelectionPending = loaded == null
        mutableState.value =
            state.value.copy(
                playlistId = id,
                episodes = emptyList(),
                complete = false,
                episodeCount = null,
                selectedId = loaded?.episodeId,
                nowPlayingEpisode =
                    loaded?.let {
                        RadioEpisode(
                            it.episodeId,
                            it.title,
                            it.podcastTitle,
                            it.position.durationMs,
                        )
                    },
                elapsedMs = loaded?.position?.positionMs ?: 0,
                playing = loaded != null,
                playWhenReadyEpisodeId = loaded?.episodeId,
                hasPlayed = loaded != null,
                // A paused switch keeps the loaded transport's phase; a fresh browse has none.
                phase = loaded?.phase,
                issue = loaded?.issue,
                removed =
                    undo
                        ?.takeIf {
                            it.playlistId ==
                                id
                        }?.episode,
            )
    }

    public fun discard(id: Long) {
        if (writing) return
        val before = state.value
        val row = before.episodes.find { it.id == id } ?: return
        val playlistId = before.playlistId ?: return
        writing = true
        viewModelScope.launch {
            suspendRunCatching { episodes.setPlayed(listOf(id), true) }
                .onSuccess {
                    undo = Removal(playlistId, row, before.episodes.indexOf(row))
                    if (state.value.playlistId == playlistId) applyDiscard(row)
                }.onFailure { writeFailed() }
            writing = false
            deferredRows?.let { rows ->
                onRows(rows.playlistId, rows.items.filterNot { it.id == id && undo?.episode?.id == id }, rows.complete)
            }
            deferredRows = null
        }
    }

    private suspend fun applyDiscard(row: RadioEpisode) {
        // Selection and transport remain interactive while the repository write is pending.
        val current = state.value
        val remaining = current.episodes.filterNot { it.id == row.id }
        val removedCount = current.episodes.size - remaining.size
        val updated =
            current.copy(
                episodes = remaining,
                episodeCount = current.episodeCount?.let { (it - removedCount).coerceAtLeast(0) },
                removed = row,
            )
        if (current.selectedId != row.id) {
            mutableState.value = updated
            return
        }
        val selected = radioSelectionAfterRemoval(current.episodes.map { it.id }, current.selectedId, row.id)
        val elapsed = position(selected)
        mutableState.value =
            updated.copy(
                selectedId = selected,
                nowPlayingEpisode = remaining.find { it.id == selected },
                elapsedMs = elapsed,
                playing = current.playing && selected != null,
                hasPlayed = selected != null && elapsed > 0,
            )
        if (selected == null) {
            // A paused or followed session can belong to another screen.
            val loadedId = playbackStates.nowPlaying.value?.episodeId
            if (loadedId == null || loadedId == row.id) controller.dismiss()
        } else if (current.switchOn) {
            start(selected)
        } else {
            controller.pause()
        }
    }

    public fun undoDiscard() {
        val removal = undo ?: return
        if (writing) return
        writing = true
        viewModelScope.launch {
            suspendRunCatching { episodes.setPlayed(listOf(removal.episode.id), false) }
                .onSuccess {
                    undo = null
                    if (state.value.playlistId == removal.playlistId) {
                        mutableState.value =
                            state.value.copy(
                                episodes = restoreRow(state.value.episodes, removal),
                                episodeCount = state.value.episodeCount?.plus(1),
                                removed = null,
                            )
                    }
                }.onFailure { writeFailed() }
            writing = false
            deferredRows?.let { rows ->
                // The page may have arrived while the write was pending; it wins for the slips
                // it carries, but the restored episode is still unplayed and must stay in the feed.
                if (undo == null && rows.playlistId == state.value.playlistId) {
                    onRows(rows.playlistId, restoreRow(rows.items, removal), rows.complete)
                }
            }
            deferredRows = null
        }
    }

    /** Puts the removed slip back at its old index and keeps the feed's newest-first order. */
    private fun restoreRow(
        episodes: List<RadioEpisode>,
        removal: Removal,
    ): List<RadioEpisode> {
        val rows = episodes.toMutableList()
        if (rows.none { it.id == removal.episode.id }) {
            rows.add(removal.index.coerceAtMost(rows.size), removal.episode)
        }
        return if (rows.any { it.sortDate != 0L }) {
            rows.sortedWith(
                compareByDescending<RadioEpisode> { it.sortDate }.thenByDescending { it.id },
            )
        } else {
            rows
        }
    }

    public fun acknowledgeMessage(id: Long) {
        playback.onMessageShown(id)
        copyLinks.remove(id)
        messages.shown(id)
    }

    public fun onEnterPassword(episodeId: Long) {
        viewModelScope.launch {
            suspendRunCatching { episodes.observeEpisode(episodeId).first()?.podcastId }
                .onSuccess { credentials.value = it }
                .onFailure { writeFailed() }
        }
    }

    public fun onCredentials(value: BasicCredentials) {
        val id = credentials.value ?: return
        credentials.value = null
        viewModelScope.launch {
            val result = suspendRunCatching { podcasts.setCredentials(id, value) }.getOrNull()
            if (result == null || result is Outcome.Failure) writeFailed()
        }
    }

    public fun onCredentialsDismissed() {
        credentials.value = null
    }

    public suspend fun youtubeWatchUrl(id: Long): String? =
        suspendRunCatching {
            episodes
                .observeEpisode(
                    id,
                ).first()
                ?.externalMediaId
                ?.let(YouTubeLinks::watch)
        }.getOrNull()

    public fun onNoHandler(url: String) {
        val message = messages.post(UiText.Res(Res.string.no_handler), UiText.Res(Res.string.action_copy_link))
        copyLinks[message.id] = url
    }

    public fun consumeCopyLink(id: Long): String? = copyLinks.remove(id)

    /**
     * A parked seek, else the loaded item's own snapshot, else its stored row. The live-row
     * collector skips the loaded item, so after a relaunch the restored session (paused, not
     * loaded yet) would otherwise read 00:00 whenever the rows arrive before its live row.
     */
    private fun position(id: Long?): Long =
        seeks[id]
            ?: playbackStates.nowPlaying.value
                ?.takeIf { it.episodeId == id }
                ?.position
                ?.positionMs
            ?: live[id]?.positionMs
            ?: 0L

    private fun writeFailed() {
        messages.post(UiText.Res(Res.string.write_failed))
    }

    private data class PageEntry(
        val scope: CoroutineScope,
        val flow: Flow<PagingData<EpisodeRow>>,
    )

    private data class Rows(
        val playlistId: Long,
        val items: List<RadioEpisode>,
        val complete: Boolean,
    )

    private enum class PlaylistChange { INITIAL, PASSIVE, SWITCH }

    private enum class SelectionOrigin { BROWSE, PLAYBACK, SWITCHING_PLAYLIST }

    private data class Removal(
        val playlistId: Long,
        val episode: RadioEpisode,
        val index: Int,
    )

    private companion object {
        /**
         * The tuned playlist plus the last two visited. Assumes at most one pager is actively
         * collected at a time; an evicted pager stops updating when its scope is cancelled.
         */
        const val PAGE_CACHE_SIZE = 3
        val FILTERS = FeedFilters(unplayedOnly = true)
    }
}

private val NowPlaying.transportActive: Boolean
    get() = isPlaying || (playWhenReady && phase != PlayerPhase.ERROR && phase != PlayerPhase.ENDED)
