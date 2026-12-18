// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.core.ui.radio

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ch.lkmc.neutrodyne.core.designsystem.icons.NdIcons
import ch.lkmc.neutrodyne.core.designsystem.radio.BatToggle
import ch.lkmc.neutrodyne.core.designsystem.radio.Brass
import ch.lkmc.neutrodyne.core.designsystem.radio.Cream
import ch.lkmc.neutrodyne.core.designsystem.radio.DialOpening
import ch.lkmc.neutrodyne.core.designsystem.radio.Faceplate
import ch.lkmc.neutrodyne.core.designsystem.radio.IvoryKeyCap
import ch.lkmc.neutrodyne.core.designsystem.radio.MaterialPlate
import ch.lkmc.neutrodyne.core.designsystem.radio.RadioMaterial
import ch.lkmc.neutrodyne.core.designsystem.radio.RadioSound
import ch.lkmc.neutrodyne.core.designsystem.radio.SwitchPlate
import ch.lkmc.neutrodyne.core.designsystem.radio.barlow
import ch.lkmc.neutrodyne.core.designsystem.radio.dialPaper
import ch.lkmc.neutrodyne.core.designsystem.radio.dosis
import ch.lkmc.neutrodyne.core.designsystem.radio.radioGlass
import ch.lkmc.neutrodyne.core.designsystem.radio.recess
import ch.lkmc.neutrodyne.core.designsystem.radio.rememberClickSound
import ch.lkmc.neutrodyne.core.designsystem.theme.LocalReducedMotion
import ch.lkmc.neutrodyne.core.ui.resources.Res
import ch.lkmc.neutrodyne.core.ui.resources.chapter_seek
import ch.lkmc.neutrodyne.core.ui.resources.group_unplayed_fmt
import ch.lkmc.neutrodyne.core.ui.resources.radio_buffering
import ch.lkmc.neutrodyne.core.ui.resources.radio_choose_other
import ch.lkmc.neutrodyne.core.ui.resources.radio_cleared
import ch.lkmc.neutrodyne.core.ui.resources.radio_duration_unknown
import ch.lkmc.neutrodyne.core.ui.resources.radio_elapsed
import ch.lkmc.neutrodyne.core.ui.resources.radio_elapsed_full
import ch.lkmc.neutrodyne.core.ui.resources.radio_ended
import ch.lkmc.neutrodyne.core.ui.resources.radio_error
import ch.lkmc.neutrodyne.core.ui.resources.radio_first_hint
import ch.lkmc.neutrodyne.core.ui.resources.radio_nothing
import ch.lkmc.neutrodyne.core.ui.resources.radio_paused
import ch.lkmc.neutrodyne.core.ui.resources.radio_play
import ch.lkmc.neutrodyne.core.ui.resources.radio_playing
import ch.lkmc.neutrodyne.core.ui.resources.radio_ready
import ch.lkmc.neutrodyne.core.ui.resources.radio_skip_back
import ch.lkmc.neutrodyne.core.ui.resources.radio_skip_back_value
import ch.lkmc.neutrodyne.core.ui.resources.radio_skip_forward
import ch.lkmc.neutrodyne.core.ui.resources.radio_skip_forward_value
import ch.lkmc.neutrodyne.core.ui.resources.radio_starting
import ch.lkmc.neutrodyne.core.ui.resources.radio_switch_off
import ch.lkmc.neutrodyne.core.ui.resources.radio_switch_on
import ch.lkmc.neutrodyne.core.ui.resources.radio_untuned
import ch.lkmc.neutrodyne.core.ui.resources.radio_youtube_limit
import ch.lkmc.neutrodyne.core.ui.resources.radio_youtube_retry
import ch.lkmc.neutrodyne.core.ui.resources.radio_youtube_wait
import ch.lkmc.neutrodyne.core.ui.root.spokenPosition
import ch.lkmc.neutrodyne.core.ui.youtubeWaitMinutes
import ch.lkmc.neutrodyne.playback.api.PlaybackIssue
import ch.lkmc.neutrodyne.playback.api.PlayerPhase
import org.jetbrains.compose.resources.stringResource
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun RadioPlayer(
    state: RadioState,
    actions: RadioActions,
    compact: Boolean,
    short: Boolean,
    modifier: Modifier = Modifier,
) {
    val selected = remember(state.selectedId, state.nowPlayingEpisode, state.episodes) { state.selected }
    // Retain the reference cap through 1.3x text; larger type needs a larger physical key.
    val capScale = (LocalDensity.current.fontScale / FIXED_CAP_FONT_SCALE).coerceAtLeast(1f)
    val duration = remember(state.selectedId, state.nowPlayingEpisode, state.episodes) { state.selectedDurationMs }
    // Match the needle's gesture keys so a stale drag cannot update a new episode's preview.
    var previewMs by remember(selected?.id, duration) { mutableStateOf<Long?>(null) }
    val displayedMs = previewMs ?: state.elapsedMs
    val status =
        when {
            // Playback started elsewhere keeps its own status while no playlist exists. Until the
            // groups are read, nothing has been cleared either.
            selected == null && (state.untuned || !state.playlistsLoaded) -> Res.string.radio_untuned

            selected == null -> Res.string.radio_cleared

            state.starting && !state.playing -> Res.string.radio_starting

            state.phase == PlayerPhase.BUFFERING -> Res.string.radio_buffering

            state.phase == PlayerPhase.ENDED -> Res.string.radio_ended

            state.phase == PlayerPhase.ERROR -> Res.string.radio_error

            state.playing -> Res.string.radio_playing

            state.hasPlayed || state.elapsedMs > 0 -> Res.string.radio_paused

            else -> Res.string.radio_ready
        }
    val limited = status == Res.string.radio_error && state.issue == PlaybackIssue.YOUTUBE_RATE_LIMITED
    val statusText =
        if (limited) {
            val minutes = youtubeWaitMinutes(state.youtubeRateLimitedUntil)
            when {
                minutes > 0 -> stringResource(Res.string.radio_youtube_wait, minutes)
                state.youtubeRateLimitedUntil == null -> stringResource(Res.string.radio_youtube_limit)
                else -> stringResource(Res.string.radio_youtube_retry)
            }
        } else {
            stringResource(status)
        }
    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF29190E),
                            Color(0xFFB18A53),
                        ),
                    ),
                    DialOpening,
                ).padding(if (compact) 5.dp else 7.dp),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .recess(DialOpening)
                    .radioGlass()
                    .dialPaper()
                    .padding(if (compact) 9.dp else 12.dp),
            ) {
                if (!short || limited) {
                    Row(
                        Modifier.fillMaxWidth().padding(top = if (limited && compact) 4.dp else 0.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val lamp =
                            when {
                                state.phase == PlayerPhase.ERROR || state.issue != null -> LampRed
                                state.starting || state.phase == PlayerPhase.BUFFERING -> LampAmber
                                state.playing -> LampLit
                                else -> LampDim
                            }
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(Brush.radialGradient(lamp), CircleShape)
                                .border(0.5.dp, Color(0xFF654A24), CircleShape),
                        )
                        RadioText(statusText, 11, mono = false, modifier = Modifier.weight(1f))
                        val index =
                            remember(state.episodes, state.selectedId, state.complete) {
                                if (state.complete) state.episodes.indexOfFirst { it.id == state.selectedId } else -1
                            }
                        if (index >= 0) {
                            val queuePosition = "${(index + 1).toString().padStart(
                                2,
                                '0',
                            )} / ${state.episodes.size.toString().padStart(2, '0')}"
                            RadioText(queuePosition, 11)
                        } else if (!state.complete && state.episodeCount != null) {
                            // While paging streams in, the repository's unplayed count is the
                            // honest total; the loaded window's ordinal is not known yet.
                            RadioText(stringResource(Res.string.group_unplayed_fmt, state.episodeCount), 11)
                        }
                    }
                }
                RadioText(
                    selected?.title ?: stringResource(Res.string.radio_nothing),
                    if (short) {
                        15
                    } else if (compact) {
                        16
                    } else {
                        17
                    },
                    bold = true,
                    maxLines = 2,
                    modifier =
                        Modifier.padding(
                            top = 5.dp,
                            bottom = 3.dp,
                        ),
                )
                RadioText(
                    // Like the dial, the hint claims nothing before the groups are read: a blank
                    // line, not a first listener's hint or a cleared playlist's.
                    selected?.podcast
                        ?: when {
                            !state.playlistsLoaded -> ""
                            state.untuned -> stringResource(Res.string.radio_first_hint)
                            else -> stringResource(Res.string.radio_choose_other)
                        },
                    11,
                    mono = false,
                    maxLines = 1,
                )
                if (duration != null) {
                    Needle(
                        selected?.id,
                        displayedMs,
                        duration,
                        onPreview = { previewMs = it },
                        onSeek = actions.seek,
                    )
                    if (!compact) RadioText(radioTimeline(duration), 11, modifier = Modifier.align(Alignment.End))
                } else if (selected != null) {
                    RadioText(
                        stringResource(Res.string.radio_duration_unknown),
                        11,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        Faceplate(Modifier.padding(top = if (compact) 6.dp else 8.dp).fillMaxWidth()) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // The skip keys flank the counter while the counter keeps room for legible tubes;
                // the needle still seeks when very large text leaves no room for them.
                val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
                val skipKeys = maxWidth >= SKIP_ROW_RESERVE * capScale + NIXIE_MIN_WIDTH * fontScale
                // Clear of the faceplate's corner screws.
                Row(
                    Modifier.fillMaxWidth().padding(
                        vertical = 10.dp,
                        horizontal = 12.dp,
                    ),
                    horizontalArrangement = Arrangement.SpaceAround,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // The keys line up with the counter's glass, not with the glass and its caption.
                    val keyDrop = (nixieGlassHeight(compact, fontScale) - SKIP_TARGET * capScale) / 2
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.Top,
                    ) {
                        if (skipKeys) {
                            SkipKey(
                                legend =
                                    stringResource(
                                        Res.string.radio_skip_back_value,
                                        state.skipBackMs / MILLIS_PER_SECOND,
                                    ),
                                description =
                                    stringResource(
                                        Res.string.radio_skip_back,
                                        state.skipBackMs / MILLIS_PER_SECOND,
                                    ),
                                enabled = selected != null,
                                scale = capScale,
                                arrow = NdIcons.ArrowBack,
                                tag = "radio_skip_back",
                                modifier = Modifier.offset(y = keyDrop),
                                onClick = actions.skipBack,
                            )
                        }
                        Nixie(
                            displayedMs,
                            selected != null,
                            compact,
                            Modifier.weight(1f, fill = false),
                        )
                        if (skipKeys) {
                            SkipKey(
                                legend =
                                    stringResource(
                                        Res.string.radio_skip_forward_value,
                                        state.skipForwardMs / MILLIS_PER_SECOND,
                                    ),
                                description =
                                    stringResource(
                                        Res.string.radio_skip_forward,
                                        state.skipForwardMs / MILLIS_PER_SECOND,
                                    ),
                                enabled = selected != null,
                                scale = capScale,
                                arrow = NdIcons.ArrowForward,
                                tag = "radio_skip_forward",
                                modifier = Modifier.offset(y = keyDrop),
                                onClick = actions.skipForward,
                            )
                        }
                    }
                    PlaySwitch(
                        on = state.switchOn,
                        enabled = selected != null,
                        description = "${stringResource(Res.string.radio_play)} ${selected?.title.orEmpty()}".trim(),
                        status = statusText,
                        compact = compact,
                        scale = capScale,
                        onToggle = actions.togglePlay,
                    )
                }
            }
        }
    }
}

/** A round ivory key beside the counter, engraved with an [arrow] over the seconds it skips. */
@Composable
private fun SkipKey(
    legend: String,
    description: String,
    enabled: Boolean,
    scale: Float,
    arrow: ImageVector,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .size(SKIP_TARGET * scale)
            .clip(CircleShape)
            .semantics { contentDescription = description }
            .clickable(
                enabled = enabled,
                role = Role.Button,
                onClick = rememberClickSound(RadioSound.KEY_PRESS, onClick),
            ).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        IvoryKeyCap(legend, enabled = enabled, size = SKIP_CAP * scale, icon = arrow)
    }
}

/**
 * Play/pause is a panel toggle switch: a chrome bat lever through a hex nut on a plate
 * printed ON (red) and OFF (black). The lever engages as soon as playback is requested. Tap, or flick the lever toward
 * the other label.
 */
@Composable
private fun PlaySwitch(
    on: Boolean,
    enabled: Boolean,
    description: String,
    status: String,
    compact: Boolean,
    scale: Float,
    onToggle: () -> Unit,
) {
    // The switch keeps the footprint of the key it replaced, so the radio's layout budget is unchanged.
    val width = (if (compact) 54.dp else 58.dp) * scale
    val height = (if (compact) 64.dp else 70.dp) * scale
    BatToggle(
        on = on,
        onToggle = onToggle,
        onLabel = stringResource(Res.string.radio_switch_on),
        offLabel = stringResource(Res.string.radio_switch_off),
        modifier =
            Modifier
                .size(width, height)
                .semantics {
                    contentDescription = description
                    stateDescription = status
                }.testTag("radio_play"),
        enabled = enabled,
        plate = SwitchPlate.NICKEL,
    )
}

@Composable
private fun Needle(
    episodeId: Long?,
    displayedMs: Long,
    durationMs: Long,
    onPreview: (Long?) -> Unit,
    onSeek: (Long) -> Unit,
) {
    val seek by rememberUpdatedState(onSeek)
    val enabled = durationMs > 0
    val progress = if (enabled) (displayedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val seekLabel = stringResource(Res.string.chapter_seek, radioTimeline(displayedMs))

    fun positionAt(
        x: Float,
        width: Int,
    ): Long = (x / width.coerceAtLeast(1) * durationMs).toLong().coerceIn(0, durationMs)

    Column(Modifier.padding(top = 8.dp)) {
        // The canvas and pointer both measure time from the physical left edge.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Absolute.SpaceBetween) {
            for (index in 0..4) RadioText(radioTimeline(durationMs * index / 4), 10)
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(38.dp)
                .testTag("radio_seek")
                .semantics {
                    contentDescription = seekLabel
                    progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
                    setProgress {
                        onSeek((it.coerceIn(0f, 1f) * durationMs).toLong())
                        true
                    }
                }.pointerInput(episodeId, durationMs) {
                    if (enabled) {
                        detectTapGestures {
                            // An unmeasured needle has no width to place a tap on.
                            if (size.width == 0) return@detectTapGestures
                            seek(positionAt(it.x, size.width))
                        }
                    }
                }.pointerInput(episodeId, durationMs) {
                    if (!enabled) return@pointerInput
                    var target: Long? = null

                    fun resetPreview() {
                        target = null
                        onPreview(null)
                    }
                    // Engine seeks and position writes belong to the commit, not pointer movement.
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (size.width > 0) target?.let(seek)
                            resetPreview()
                        },
                        onDragCancel = ::resetPreview,
                    ) { change, _ ->
                        if (size.width <= 0) return@detectHorizontalDragGestures
                        val position = positionAt(change.position.x, size.width)
                        target = position
                        onPreview(position)
                    }
                },
        ) {
            val baseline = size.height - 3.dp.toPx()
            for (tick in 0..40) {
                val x = size.width * tick / 40
                drawLine(
                    Color(0xFF72512B),
                    Offset(
                        x,
                        baseline,
                    ),
                    Offset(
                        x,
                        baseline - (if (tick % 10 == 0) 22.dp else 12.dp).toPx(),
                    ),
                    1.dp.toPx(),
                )
            }
            drawLine(Color(0xFF78592F), Offset(0f, baseline), Offset(size.width, baseline), 1.dp.toPx())
            drawLine(
                Color(0xFFAA3D28),
                Offset(
                    size.width * progress,
                    0f,
                ),
                Offset(
                    size.width * progress,
                    baseline,
                ),
                3.dp.toPx(),
            )
        }
    }
}

@Composable
private fun Nixie(
    elapsedMs: Long,
    active: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
    val glowBlur = with(LocalDensity.current) { 4.dp.toPx() }
    val elapsed = elapsedMs.coerceAtLeast(0) / 1000
    // Spoken in full and in plural forms ("1 hour 1 minute"), beyond the four tubes' cap.
    val accessible = stringResource(Res.string.radio_elapsed_full, spokenPosition(elapsed * 1000))
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = (if (compact) 134.dp else 150.dp) * scale).fillMaxWidth().clearAndSetSemantics {
                contentDescription =
                    accessible
            },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(nixieGlassHeight(compact, scale))
                    .background(Color(0xFF171A13))
                    .recess()
                    .radioGlass()
                    .padding(
                        horizontal = 6.dp,
                        vertical = 2.dp,
                    ),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                radioElapsed(elapsedMs).forEach { digit ->
                    if (digit == ':') {
                        Text(
                            digit.toString(),
                            color = if (active) Color(0xFFFFA054) else Color(0xFF61452D),
                            fontFamily = dosis(),
                            fontSize = 24.sp,
                        )
                    } else {
                        Box(
                            Modifier.weight(1f).fillMaxHeight().border(
                                0.5.dp,
                                Color(0x33756546),
                                RoundedCornerShape(
                                    topStart = 8.dp,
                                    topEnd = 8.dp,
                                ),
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.matchParentSize()) {
                                var y = 2.dp.toPx()
                                while (y < size.height) {
                                    drawLine(Color(0x228D774B), Offset(0f, y), Offset(size.width, y), 0.5.dp.toPx())
                                    y += 4.dp.toPx()
                                }
                            }
                            Text(
                                CATHODE_GHOST.toString(),
                                color = Color(0x338D774B),
                                fontFamily = dosis(),
                                fontSize = 30.sp,
                            )
                            Text(
                                digit.toString(),
                                color = if (active) Color(0xFFFFAE68) else Color(0xFF61452D),
                                fontFamily = dosis(),
                                fontSize = 30.sp,
                                style =
                                    TextStyle(
                                        shadow =
                                            Shadow(
                                                if (active) Color(0xFFE85B14) else Color.Transparent,
                                                blurRadius = glowBlur,
                                            ),
                                    ),
                            )
                        }
                    }
                }
            }
            RadioText(
                stringResource(Res.string.radio_elapsed).uppercase(),
                10,
                color = Cream,
                modifier = Modifier.padding(top = 4.dp),
                mono = false,
            )
        }
    }
}

/** The counter's glass grows with the text so its tubes keep their digits. */
private fun nixieGlassHeight(
    compact: Boolean,
    fontScale: Float,
): Dp = (if (compact) 44.dp else 48.dp) * fontScale

// Unlit wire behind each digit, a material glyph rather than localized copy.
private const val CATHODE_GHOST = '8'

private const val FIXED_CAP_FONT_SCALE = 1.3f
private const val MILLIS_PER_SECOND = 1_000L
private val SKIP_TARGET = 52.dp
private val SKIP_CAP = 52.dp

// Room the row needs besides the counter when the skip keys show: its padding, the play
// switch and two key targets (all scaled with the cap), then the narrowest counter whose
// tubes still hold their digits (scaled with the text).
private val SKIP_ROW_RESERVE = 24.dp + 58.dp + SKIP_TARGET * 2
private val NIXIE_MIN_WIDTH = 112.dp

// The pilot lamp: warm while playing, amber while the stream loads, red on a problem.
private val LampLit = listOf(Color(0xFFFFE9AD), Color(0xFF995017))
private val LampDim = listOf(Color(0xFFBDA177), Color(0xFF664422))
private val LampAmber = listOf(Color(0xFFFFE9AD), Color(0xFFB25B12))
private val LampRed = listOf(Color(0xFFFFB4A9), Color(0xFFB3261E))
