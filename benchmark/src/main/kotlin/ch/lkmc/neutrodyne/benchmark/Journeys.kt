// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.benchmark

import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The remaining frame journeys (PB4, PB5, PB9) on `benchmarkRelease`. */
@RunWith(AndroidJUnit4::class)
class Journeys {
    @get:Rule val benchmark = MacrobenchmarkRule()

    @Test
    fun radioFeedFling() =
        benchmark.measureFrames(
            Destination.RADIO_HOME,
            "radio_episodes",
        ) {
            with(JourneyActions) { flingRadioFeed() }
        }

    @Test
    fun playlistSwitch() =
        benchmark.measureFrames(Destination.RADIO_HOME, "radio_playlist") {
            with(JourneyActions) { switchPlaylist() }
        }

    @Test
    fun radioTransportControls() =
        benchmark.measureFrames(Destination.RADIO_HOME, "radio_play") {
            with(JourneyActions) { toggleRadioPlayback() }
        }

    @Test
    fun podcastOpen() =
        benchmark.measureFrames(Destination.LIBRARY, "library_grid") {
            with(JourneyActions) { openPodcast() }
        }
}
