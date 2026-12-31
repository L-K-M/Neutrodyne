// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.benchmark

import android.util.Log
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.util.regex.Pattern

internal const val PACKAGE = "ch.lkmc.neutrodyne"
private const val WAIT_MS = 60_000L
private const val GRID_FLINGS = 3
private const val PLAYLIST_SWITCHES = 10
private const val PLAYER_CYCLES = 5
private const val COLD_START_ITERATIONS = 15
private const val FRAME_ITERATIONS = 5
private val SLIP_PLAY = Pattern.compile("radio_slip_play_\\d+")

/** The destination a frame journey opens before its measured action. */
enum class Destination(
    val menuText: String?,
) {
    RADIO_HOME(null),
    LIBRARY("Library"),
}

/**
 * The UI-driving part of the performance journeys, shared by the Macrobenchmark classes and
 * [BaselineProfileGenerator] so a journey is defined once.
 */
object JourneyActions {
    /**
     * Cold start to the first Feeds page; the setup block seeds and presses Home.
     *
     * StartupTimingMetric's TTFD leg needs a terminated RenderThread DrawFrame after
     * the reportFullyDrawn frame, and the Perfetto trace stops when this block
     * returns. The pager's accessibility node exists while skeleton rows still show,
     * so the wait ends on settled content instead: the seeded fixture guarantees a
     * non-empty All feed and the journey never moves the Feeds selection off the
     * default All page. Cached rows can also survive a loading refresh, so wait
     * for the explicit settled marker aligned with ReportDrawnWhen. Accessibility
     * idle is awaited afterward; it cannot establish paging or rendering readiness.
     */
    fun MacrobenchmarkScope.coldStart() {
        startActivityAndWait()
        openDestination(Destination.RADIO_HOME)
        check(device.wait(Until.hasObject(By.res("radio_episodes")), WAIT_MS)) { "Radio feed did not open" }
        check(device.wait(Until.hasObject(By.res(SLIP_PLAY)), WAIT_MS)) { "Radio feed did not settle" }
        device.waitForIdle()
    }

    /** Three flings over the Library cover grid. */
    fun MacrobenchmarkScope.flingCoverGrid() {
        val grid = checkNotNull(device.findObject(By.res("library_grid")))
        grid.setGestureMargin(device.displayWidth / 5)
        repeat(GRID_FLINGS) {
            grid.fling(Direction.DOWN)
            device.waitForIdle()
        }
    }

    /** Three flings through the tuned Radio Home feed. */
    fun MacrobenchmarkScope.flingRadioFeed() {
        val feed = checkNotNull(device.findObject(By.res("radio_episodes")))
        feed.setGestureMargin(device.displayWidth / 5)
        repeat(GRID_FLINGS) {
            feed.fling(Direction.DOWN)
            device.waitForIdle()
        }
    }

    /** Ten switches between seeded groups through the Radio Home playlist chooser. */
    fun MacrobenchmarkScope.switchPlaylist() {
        repeat(PLAYLIST_SWITCHES) {
            checkNotNull(device.wait(Until.findObject(By.res("radio_playlist")), WAIT_MS)).click()
            val label = if (it % 2 == 0) "Seed group 2" else "Seed group 1"
            val target =
                checkNotNull(device.wait(Until.findObject(By.text(label)), WAIT_MS)) {
                    "Playlist chooser did not open"
                }
            target.click()
            check(device.wait(Until.hasObject(By.res("radio_playlist")), WAIT_MS)) { "Playlist chooser did not close" }
            check(device.wait(Until.gone(By.res("radio_loading")), WAIT_MS)) { "Radio feed did not settle" }
            device.waitForIdle()
        }
    }

    /**
     * Five play/pause cycles on the Radio Home transport.
     */
    fun MacrobenchmarkScope.toggleRadioPlayback() {
        repeat(PLAYER_CYCLES) {
            val play = checkNotNull(device.wait(Until.findObject(By.res("radio_play")), WAIT_MS))
            val playing = play.isChecked
            play.click()
            check(device.wait(Until.hasObject(By.res("radio_play").checked(!playing)), WAIT_MS)) {
                "Radio transport did not toggle"
            }
        }
    }

    /** Library tile to podcast screen content. */
    fun MacrobenchmarkScope.openPodcast() {
        val grid = checkNotNull(device.findObject(By.res("library_grid")))
        val tile = checkNotNull(grid.children.firstOrNull()) { "Library grid has no tiles" }
        tile.click()
        check(device.wait(Until.hasObject(By.res("podcast_list")), WAIT_MS)) { "Podcast did not open" }
    }

    /** Fills the database through the benchmark-only seed receiver. */
    fun MacrobenchmarkScope.seed() {
        val result =
            device.executeShellCommand(
                "am broadcast -a ch.lkmc.neutrodyne.BENCHMARK_SEED " +
                    "-n $PACKAGE/.benchmark.BenchmarkSeedReceiver",
            )
        check(result.contains("result=0")) { "Benchmark seed failed: $result" }
        check(result.contains("benchmark-seeded-v1")) { "Seed marker is missing: $result" }
    }

    /**
     * Seeds, cold-starts and opens [destination], runs [prepare], then waits for [contentTag].
     * A setup failure dumps the visible hierarchy into the always-uploaded per-test logcat —
     * Macrobenchmark kills the target afterwards, so the state is captured first.
     */
    fun MacrobenchmarkScope.prepareJourney(
        destination: Destination,
        contentTag: String,
        prepare: MacrobenchmarkScope.() -> Unit = {},
    ) {
        seed()
        killProcess()
        startActivityAndWait()
        try {
            openDestination(destination)
            prepare()
            check(device.wait(Until.hasObject(By.res(contentTag)), WAIT_MS)) { "Missing $contentTag" }
        } catch (error: Exception) {
            runCatching {
                val hierarchy =
                    ByteArrayOutputStream().use { output ->
                        device.dumpWindowHierarchy(output)
                        output.toString(Charsets.UTF_8.name()).take(200_000)
                    }
                hierarchy.chunked(3000).forEachIndexed { index, chunk ->
                    Log.e("M10Journey", "$contentTag hierarchy[$index]: $chunk")
                }
            }.onFailure { Log.e("M10Journey", "Could not capture $contentTag hierarchy", it) }
            throw error
        }
    }

    /** Radio Home is the root screen; the other destinations live in its Menu. */
    private fun MacrobenchmarkScope.openDestination(destination: Destination) {
        checkNotNull(device.wait(Until.findObject(By.res("radio_home")), WAIT_MS))
        val label = destination.menuText ?: return
        checkNotNull(device.wait(Until.findObject(By.res("radio_menu")), WAIT_MS)).click()
        checkNotNull(device.wait(Until.findObject(By.text(label)), WAIT_MS)).click()
    }

    /** The gated compilation mode: the committed baseline profile, as ProfileInstaller applies it. */
    fun compilationMode(): CompilationMode = CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require)
}

/** Measures a frame journey after [JourneyActions.prepareJourney]. */
fun MacrobenchmarkRule.measureFrames(
    destination: Destination,
    contentTag: String,
    iterations: Int = FRAME_ITERATIONS,
    prepare: MacrobenchmarkScope.() -> Unit = {},
    measure: MacrobenchmarkScope.() -> Unit,
) = measureRepeated(
    packageName = PACKAGE,
    metrics = listOf(FrameTimingMetric()),
    iterations = iterations,
    compilationMode = JourneyActions.compilationMode(),
    setupBlock = {
        with(JourneyActions) { prepareJourney(destination, contentTag, prepare) }
    },
    measureBlock = measure,
)

/** Measures a cold start after seeding and pressing Home. */
fun MacrobenchmarkRule.measureColdStart(
    iterations: Int = COLD_START_ITERATIONS,
    measure: MacrobenchmarkScope.() -> Unit,
) = measureRepeated(
    packageName = PACKAGE,
    metrics = listOf(StartupTimingMetric()),
    iterations = iterations,
    startupMode = StartupMode.COLD,
    compilationMode = JourneyActions.compilationMode(),
    setupBlock = {
        with(JourneyActions) { seed() }
        pressHome()
        // Seeding starts the app and its background schedulers. Finish that fixture
        // process before Macrobenchmark performs its own cold reset and live-process
        // check; a seed-time JobService raced the first force-stop on API 34.
        killProcess()
    },
    measureBlock = measure,
)
