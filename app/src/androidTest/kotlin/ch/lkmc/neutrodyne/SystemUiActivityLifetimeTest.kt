// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne

import android.os.StrictMode
import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.WeakReference

/** System contrast observation must not keep destroyed activities alive across recreation. */
@RunWith(AndroidJUnit4::class)
class SystemUiActivityLifetimeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var vmPolicy: StrictMode.VmPolicy

    @Before
    fun allowActivityRecreation() {
        vmPolicy = StrictMode.getVmPolicy()
        // This test deliberately keeps destroyed activities alive long enough to prove the
        // system-UI observers release them. StrictMode's activity-leak death would kill the
        // process at the first recreation, before the reachability assertion can run.
        StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)
    }

    @After
    fun restoreVmPolicy() {
        StrictMode.setVmPolicy(vmPolicy)
    }

    @Test fun systemUiObserversReleaseRecreatedActivities() {
        val destroyed = captureRecreatedActivities()
        // Closing a scenario cancels composition effects on the test dispatcher. Drain
        // those continuations before testing reachability instead of retaining them here.
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            Runtime.getRuntime().gc()
            System.runFinalization()
            if (allReleased(destroyed)) return
            SystemClock.sleep(100)
        }
        assertTrue("Destroyed activities remain reachable after their scenarios close", allReleased(destroyed))
    }

    // Keep temporary strong references returned by get() off the frame that runs GC.
    private fun allReleased(activities: List<WeakReference<MainActivity>>): Boolean =
        activities.all { it.get() == null }

    private fun captureRecreatedActivities(): List<WeakReference<MainActivity>> {
        val destroyed = mutableListOf<WeakReference<MainActivity>>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            repeat(3) {
                compose.waitUntil(10_000) {
                    compose
                        .onAllNodes(hasTestTag("radio_home"))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false)
                        .isNotEmpty()
                }
                scenario.onActivity { destroyed.add(WeakReference(it)) }
                // The debug initializer can finish after @Before and install its fatal VM
                // policy. Re-assert the test policy immediately before each recreation.
                StrictMode.setVmPolicy(StrictMode.VmPolicy.LAX)
                scenario.recreate()
            }
        }
        return destroyed
    }
}
