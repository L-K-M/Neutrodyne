// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne.playback.impl

import android.os.Bundle
import androidx.media3.session.MediaController
import ch.lkmc.neutrodyne.core.common.AppScope
import ch.lkmc.neutrodyne.core.common.ApplicationScope
import ch.lkmc.neutrodyne.core.common.Clock
import ch.lkmc.neutrodyne.core.common.Dispatcher
import ch.lkmc.neutrodyne.core.common.NeutrodyneDispatchers
import ch.lkmc.neutrodyne.core.database.DatabaseOpener
import ch.lkmc.neutrodyne.core.domain.PlaySessionStore
import ch.lkmc.neutrodyne.core.domain.QueueRepository
import ch.lkmc.neutrodyne.core.model.AddResult
import ch.lkmc.neutrodyne.core.model.FeedFilters
import ch.lkmc.neutrodyne.core.model.FeedOrder
import ch.lkmc.neutrodyne.core.model.FeedSource
import ch.lkmc.neutrodyne.core.model.SettingScope
import ch.lkmc.neutrodyne.core.model.SleepTimerMode
import ch.lkmc.neutrodyne.playback.api.PlayOrigin
import ch.lkmc.neutrodyne.playback.api.PlayResult
import ch.lkmc.neutrodyne.playback.api.PlaybackController
import ch.lkmc.neutrodyne.playback.api.PlaybackEvent
import ch.lkmc.neutrodyne.playback.api.PlaybackSessionCommands
import ch.lkmc.neutrodyne.playback.api.ScopeWriteResult
import ch.lkmc.neutrodyne.playback.core.PlayStarter
import ch.lkmc.neutrodyne.playback.core.StartRequest
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.Provider
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@SingleIn(AppScope::class)
@Inject
internal class PlaybackControllerImpl(
    private val connection: PlayerConnection,
    private val hub: PlaybackStateHub,
    private val gate: MeteredStreamingGate,
    private val opener: DatabaseOpener,
    private val queues: Provider<QueueRepository>,
    private val sessions: Provider<PlaySessionStore>,
    private val starter: Provider<PlayStarter>,
    private val clock: Clock,
    @ApplicationScope private val scope: CoroutineScope,
    @Dispatcher(NeutrodyneDispatchers.IO) private val io: CoroutineDispatcher,
) : PlaybackController {
    override suspend fun playEpisode(episodeId: Long): PlayResult = start(StartRequest.Episode(episodeId))

    override suspend fun playEpisodeAt(
        episodeId: Long,
        positionMs: Long,
    ): PlayResult =
        if (positionMs < 0) PlayResult.ServiceUnavailable else start(StartRequest.Episode(episodeId, positionMs))

    override suspend fun playDownloads(startEpisodeId: Long?): PlayResult =
        start(StartRequest.Downloads(startEpisodeId))

    override suspend fun playFeed(
        source: FeedSource,
        filters: FeedFilters,
        order: FeedOrder,
        startEpisodeId: Long?,
    ): PlayResult = start(StartRequest.Feed(source, filters, order, startEpisodeId))

    override suspend fun play(origin: PlayOrigin): PlayResult = start(StartRequest.Resume, origin)

    private suspend fun start(
        request: StartRequest,
        origin: PlayOrigin = PlayOrigin.UI,
    ): PlayResult {
        val intent = hub.newPlaybackIntent()
        return withContext(Dispatchers.Main.immediate) {
            requireCurrentIntent(intent)
            val controller = connection.awaitController()
            requireCurrentIntent(intent)
            if (controller == null) return@withContext PlayResult.ServiceUnavailable
            if (origin == PlayOrigin.UI) {
                // MS3 pull before play (10): the newest synced position lands before PLAY_CONTEXT
                // reads it. The pull is caller-cancellable; other failures never block the start.
                try {
                    starter().beforeUiStart()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // A pull failure is not a playback failure.
                }
                requireCurrentIntent(intent)
            }
            val response = command(CustomCommands.PLAY_CONTEXT, CustomCommands.encode(request))
            requireCurrentIntent(intent)
            val result = response?.let(CustomCommands::playResult) ?: PlayResult.ServiceUnavailable
            if (result == PlayResult.Started) controller.play()
            result
        }
    }

    private fun requireCurrentIntent(intent: Long) {
        if (!hub.isCurrentPlaybackIntent(intent)) throw CancellationException("Playback intent superseded")
    }

    override fun pause() {
        hub.newPlaybackIntent()

        // Accessibility actions may arrive on a binder thread. All bridge and MediaController
        // access stays on the player thread, including the no-binding Restore-Replace path.
        scope.launch(Dispatchers.Main.immediate) {
            hub.bridge?.pause() ?: connection.controller?.pause()
        }
    }

    override fun togglePlayPause(origin: PlayOrigin) {
        if (hub.bridge?.isPlaying == true) {
            pause()
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            val result = play(origin)
            if (result != PlayResult.Started) hub.event(PlaybackEvent.StartRefused(result))
        }
    }

    override fun seekTo(positionMs: Long) {
        // The position belongs to this episode, and a rebinding can outlast it: A ends, B arrives.
        val episodeId = hub.nowPlaying.value?.episodeId
        transport { controller ->
            if (episodeId != null && controller.episodeIdOrNull() != episodeId) return@transport
            val duration = controller.duration.takeIf { it > 0 }
            controller.seekTo(duration?.let { positionMs.coerceIn(0, it) } ?: positionMs.coerceAtLeast(0))
        }
    }

    override fun skipBack() = transport(MediaController::seekBack)

    override fun skipForward() = transport(MediaController::seekForward)

    override fun skipToNext() = transport(MediaController::seekToNextMediaItem)

    override fun skipToPrevious() = transport(MediaController::seekToPreviousMediaItem)

    /**
     * Process stop releases the binding, so the first transport after return must rebind it. A live
     * binding runs in place and keeps tap order; backgrounded callers get no binding and do nothing.
     */
    private fun transport(command: (MediaController) -> Unit) {
        scope.launch(Dispatchers.Main.immediate) { connection.awaitController()?.let(command) }
    }

    override fun setSleepTimer(mode: SleepTimerMode) {
        if (mode is SleepTimerMode.Minutes && !SleepTimerMode.isValidMinutes(mode.minutes)) return
        scope.launch(Dispatchers.Main.immediate) {
            connection.awaitController() ?: return@launch
            command(PlaybackSessionCommands.SLEEP_SET, SleepTimerCommands.encode(mode))
        }
    }

    override fun extendSleepTimer(minutes: Int) {
        if (!SleepTimerMode.isValidMinutes(minutes)) return
        scope.launch(Dispatchers.Main.immediate) {
            connection.awaitController() ?: return@launch
            command(
                PlaybackSessionCommands.SLEEP_EXTEND,
                Bundle().apply { putInt(PlaybackSessionCommands.MINUTES, minutes) },
            )
        }
    }

    override fun nextChapter() {
        scope.launch(Dispatchers.Main.immediate) {
            connection.awaitController() ?: return@launch
            command(PlaybackSessionCommands.CHAPTER_NEXT)
        }
    }

    override fun previousChapter() {
        scope.launch(Dispatchers.Main.immediate) {
            connection.awaitController() ?: return@launch
            command(PlaybackSessionCommands.CHAPTER_PREV)
        }
    }

    override suspend fun setSpeed(
        speed: Float,
        scope: SettingScope,
    ): ScopeWriteResult {
        if (!speed.isFinite() || speed <= 0f) return ScopeWriteResult.FAILED
        return scopeCommand(
            CustomCommands.SPEED_SET_SCOPE,
            Bundle().apply {
                putFloat("speed", speed)
                putString("scope", scope.name)
            },
        )
    }

    override suspend fun setSkipSilence(
        enabled: Boolean,
        scope: SettingScope,
    ): ScopeWriteResult =
        scopeCommand(
            CustomCommands.SKIP_SILENCE,
            Bundle().apply {
                putBoolean("enabled", enabled)
                putString("scope", scope.name)
            },
        )

    private suspend fun scopeCommand(
        name: String,
        args: Bundle,
    ): ScopeWriteResult =
        withContext(Dispatchers.Main.immediate) {
            connection.awaitController() ?: return@withContext ScopeWriteResult.FAILED
            val result = command(name, args)?.extras?.getString(CustomCommands.RESULT)
            ScopeWriteResult.entries.firstOrNull { it.name == result } ?: ScopeWriteResult.FAILED
        }

    private suspend fun command(
        name: String,
        args: Bundle = Bundle.EMPTY,
    ): androidx.media3.session.SessionResult? =
        try {
            val controller = connection.controller
            if (controller == null) {
                null
            } else {
                withTimeout(COMMAND_TIMEOUT_MS) {
                    controller.sendCustomCommand(CustomCommands.command(name), args).await()
                }
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

    override suspend fun playNext(episodeIds: List<Long>): AddResult =
        withContext(io) {
            opener.awaitOpen()
            queues().addNext(episodeIds)
        }

    override suspend fun playLast(episodeIds: List<Long>): AddResult =
        withContext(io) {
            opener.awaitOpen()
            queues().addLast(episodeIds)
        }

    override fun grantMeteredStreaming() {
        gate.grant()
    }

    override suspend fun dismiss() {
        val intent = hub.newPlaybackIntent()
        withContext(Dispatchers.Main.immediate) {
            requireCurrentIntent(intent)
            if (connection.controller != null) {
                val result = command(CustomCommands.DISMISS)
                if (result?.resultCode == androidx.media3.session.SessionResult.RESULT_SUCCESS) {
                    return@withContext
                }
                // Fall through to the bridge: a timeout or failed command must not crash the caller.
            }
            requireCurrentIntent(intent)
            val bridge = hub.bridge
            if (bridge != null) {
                bridge.dismiss()
                return@withContext
            }
            // Dismiss persisted state without a service bind when there is no active player.
            withContext(io) {
                opener.awaitOpen()
                // The store checks again after acquiring its writer, not before suspended IO.
                sessions().clearCurrent(null, clock.now()) { hub.isCurrentPlaybackIntent(intent) }
            }
        }
    }

    private companion object {
        const val COMMAND_TIMEOUT_MS = 10_000L
    }
}
