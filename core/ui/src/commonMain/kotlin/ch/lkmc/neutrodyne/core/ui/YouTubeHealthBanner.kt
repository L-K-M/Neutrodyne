// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ch.lkmc.neutrodyne.core.ui.resources.Res
import ch.lkmc.neutrodyne.core.ui.resources.youtube_breaker_banner
import ch.lkmc.neutrodyne.core.ui.resources.youtube_try_now
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import org.jetbrains.compose.resources.stringResource

private const val MINUTE_MS = 60_000L

/** Round up until the gate actually reopens. Re-read wall time after sleep or backgrounding. */
@Composable
public fun youtubeWaitMinutes(untilMs: Long?): Long {
    if (untilMs == null || untilMs <= 0) return 0
    val clock = LocalUiClock.current

    fun remaining() = (untilMs - clock.now()).coerceAtLeast(0)

    fun minutes(ms: Long) = if (ms == 0L) 0L else 1 + (ms - 1) / MINUTE_MS

    return key(clock, untilMs) {
        val countdown =
            remember {
                flow {
                    while (true) {
                        val ms = remaining()
                        emit(minutes(ms))
                        if (ms == 0L) break
                        delay((ms - 1) % MINUTE_MS + 1)
                    }
                }
            }
        countdown.collectAsStateWithLifecycle(minutes(remaining())).value
    }
}

/** M9a has no runtime updater. The health owner handles the single half-open trial. */
@Composable
fun YouTubeHealthBanner(
    isOpen: Boolean,
    retry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!isOpen) return
    Column(modifier) {
        Text(stringResource(Res.string.youtube_breaker_banner))
        TextButton(onClick = retry) { Text(stringResource(Res.string.youtube_try_now)) }
    }
}
