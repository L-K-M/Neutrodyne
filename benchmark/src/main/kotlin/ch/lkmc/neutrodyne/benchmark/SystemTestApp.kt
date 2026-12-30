// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne.benchmark

import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Base64
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Shell commands run outside the target process. */
internal class SystemTestApp {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    val device: UiDevice = UiDevice.getInstance(instrumentation)

    fun shell(command: String): String =
        ParcelFileDescriptor
            .AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command),
            ).bufferedReader()
            .use { it.readText().trim() }

    fun reset() {
        val info = instrumentation.context.packageManager.getApplicationInfo(PACKAGE, 0)
        assertEquals(
            "target must be minified non-debuggable fallback",
            0,
            info.flags and ApplicationInfo.FLAG_DEBUGGABLE,
        )
        if (Build.VERSION.SDK_INT >= 29) assertTrue("target must be profileable fallback", info.isProfileableByShell)
        assertTrue("clear target data", shell("pm clear $PACKAGE").contains("Success"))
        shell("pm grant $PACKAGE android.permission.POST_NOTIFICATIONS")
        // Stable English selectors; the target's saved per-app language was cleared above.
        shell("cmd locale set-app-locales $PACKAGE --user 0 --locales en-US")
        launch()
    }

    fun launch() {
        val output = shell("am start -W -n $PACKAGE/ch.lkmc.neutrodyne.MainActivity")
        assertTrue(output, output.contains("Status: ok"))
        await("fixture receiver ready") { probe("ready").getInt("pid") > 0 }
        dismissVerificationNotice()
        await("radio home ready") { device.hasObject(By.res("radio_home")) }
    }

    /**
     * Since 2026-12-01 (VerificationTimeline.NOTICE_FROM) a non-debug Android build shows the
     * VERIFICATION_ENFORCEMENT dialog after a data clear when VERIFICATION_NOTICE_SHOWN_AT is
     * ABSENT, blocking every UI lookup. Dismiss it through its OK button when present; on debug
     * builds or before the notice date the short wait simply finds nothing.
     */
    private fun dismissVerificationNotice() {
        if (device.wait(Until.findObject(By.text("OK").pkg(PACKAGE)), VERIFICATION_DIALOG_TIMEOUT_MS) == null) return
        await("verification notice dismissed") {
            if (device.hasObject(By.res("radio_home"))) return@await true
            // A dialog can be visible before its button accepts input. Retry the scoped button
            // until the underlying home appears instead of trusting one accessibility click.
            device.findObject(By.text("OK").pkg(PACKAGE))?.takeIf { it.isClickable }?.click()
            false
        }
    }

    /** The radio home owns destinations in its Menu; other screens have no bottom navigation. */
    fun openDestination(tag: String) {
        repeat(HOME_BACK_ATTEMPTS) {
            if (device.hasObject(By.res("radio_home"))) {
                node(By.res("radio_menu")).click()
                node(By.res(tag)).click()
                return
            }
            device.pressBack()
            SystemClock.sleep(POLL_MS)
        }
        error("Could not return to the radio home to open $tag")
    }

    fun background() {
        val output = shell("am start -W -n $TEST_PACKAGE/.BackgroundStandInActivity")
        assertTrue(output, output.contains("Status: ok"))
        // ProcessLifecycleOwner debounces onStop; a still-visible target could schedule UIDT.
        SystemClock.sleep(BACKGROUND_SETTLE_MS)
    }

    fun probe(
        command: String,
        url: String? = null,
    ): JSONObject {
        require(command in setOf("ready", "seed", "resume", "status"))
        require(url == null || url.matches(Regex("http://127\\.0\\.0\\.1:[0-9]+/episode\\.wav")))
        val output =
            shell(
                "am broadcast --receiver-foreground -a ch.lkmc.neutrodyne.SYSTEM_TEST -p $PACKAGE" +
                    " --es command $command" + (url?.let { " --es url $it" } ?: ""),
            )
        val data = checkNotNull(Regex("data=\"([A-Za-z0-9+/=]+)\"").find(output)) { output }
        val json = JSONObject(String(Base64.decode(data.groupValues[1], Base64.DEFAULT)))
        check(output.contains("result=1") && !json.has("error")) { json.toString() }
        check(json.isNull("runnerError")) { json.toString() }
        return json
    }

    fun node(selector: BySelector): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), UI_TIMEOUT_MS)) {
            "Missing UI node $selector"
        }

    fun clickText(text: String) = node(By.text(text)).click()

    fun await(
        description: String,
        timeoutMs: Long = UI_TIMEOUT_MS,
        condition: () -> Boolean,
    ) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var lastFailure: Exception? = null
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                if (condition()) return
            } catch (error: Exception) {
                lastFailure = error
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError("Timed out: $description", lastFailure)
    }

    fun clear() {
        assertTrue("clear target data", shell("pm clear $PACKAGE").contains("Success"))
    }

    fun subscribe(server: FixtureServer) {
        openDestination("nav_discover")
        clickText("Add by URL")
        // The sheet composes over Discover's search field: the URL field is addressed by its
        // test tag, never by EditText class (a class query can match the search field behind
        // the modal, leaving the confirm disabled and the click dead).
        node(By.res("add_url_field")).text = server.feedUrl
        dismissIme()
        clickConfirm()
        node(By.text(FixtureServer.PODCAST))
        clickConfirm()
        clickText("Open")
        node(By.text(FixtureServer.EPISODE))
    }

    /** The sheet's confirm action, by tag: its label changes between steps (Subscribe/Open). */
    private fun clickConfirm() {
        await("add sheet confirm enabled") { node(By.res("add_confirm")).isEnabled }
        node(By.res("add_confirm")).click()
    }

    /**
     * Setting text through accessibility does not raise the IME, and a dialog that auto-focused its field
     * may have: pressing back unconditionally would dismiss the Add-by-URL dialog itself when no IME is
     * up. Only a shown keyboard is dismissed.
     */
    private fun dismissIme() {
        if (!imeShown()) return
        device.pressBack()
        await("IME hidden") { !imeShown() }
    }

    private fun imeShown(): Boolean =
        instrumentation.uiAutomation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    companion object {
        const val PACKAGE = "ch.lkmc.neutrodyne"
        const val TEST_PACKAGE = "ch.lkmc.neutrodyne.benchmark"
        const val UI_TIMEOUT_MS = 30_000L
        const val TRANSFER_TIMEOUT_MS = 120_000L
        private const val VERIFICATION_DIALOG_TIMEOUT_MS = 5_000L
        private const val POLL_MS = 200L
        private const val HOME_BACK_ATTEMPTS = 6
        private const val BACKGROUND_SETTLE_MS = 1_500L
    }
}
