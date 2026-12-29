// SPDX-License-Identifier: Unlicense
import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.Provider
import java.util.concurrent.TimeUnit

private const val DISPOSABLE_DEVICE = "neutrodyne.disposableDevice"
private const val ADB_TIMEOUT_SECONDS = 30L
private const val ONLINE = "device"

/** Android emulators set one of these to 1, depending on the platform version; phones set neither. */
private val EMULATOR_PROPERTIES = listOf("ro.kernel.qemu", "ro.boot.qemu")

/** The per-variant tasks. The aggregate `connectedAndroidTest` only depends on them. */
private val CONNECTED_TEST = Regex("connected.+AndroidTest")

/**
 * A connected test run erases the app it tests: the orchestrator clears its data after each test and
 * the task uninstalls it at the end (09 Instrumented hygiene). On a phone in use that is the user's
 * library, so these tasks refuse every device that is neither an emulator nor named disposable.
 */
internal fun Project.guardConnectedTests() =
    guardConnectedTests(
        adb =
            extensions
                // The raw class: each plugin registers its own subtype with other type arguments.
                .getByType(AndroidComponentsExtension::class.java)
                .sdkComponents.adb
                .map { it.asFile.absolutePath },
        // The variable AGP itself reads to choose among the attached devices.
        selected = providers.environmentVariable("ANDROID_SERIAL"),
        disposable = providers.gradleProperty(DISPOSABLE_DEVICE),
    )

/** [selected] and [disposable] hold comma-separated adb serials. */
internal fun Project.guardConnectedTests(
    adb: Provider<String>,
    selected: Provider<String>,
    disposable: Provider<String>,
) {
    val guard = ConnectedTestGuard(adb, selected, disposable)
    tasks.named { CONNECTED_TEST.matches(it) }.configureEach { doFirst(guard) }
}

private class ConnectedTestGuard(
    private val adb: Provider<String>,
    private val selected: Provider<String>,
    private val disposable: Provider<String>,
) : Action<Task> {
    override fun execute(task: Task) {
        val selection = serials(selected)
        val targets = onlineDevices().filter { selection.isEmpty() || it in selection }
        if (targets.isEmpty()) {
            val chosen = selection.joinToString(",")
            val reason = if (chosen.isEmpty()) "is attached" else "matches ANDROID_SERIAL=$chosen"
            throw GradleException("${task.path}: no online device $reason.")
        }

        val released = serials(disposable)
        val refused = targets.filterNot { it in released || isEmulator(it) }
        if (refused.isEmpty()) return

        val names = refused.joinToString()
        throw GradleException(
            "${task.path} would erase Neutrodyne on $names, which is not an emulator: the run clears its data " +
                "after each test and uninstalls it at the end. Select an emulator with ANDROID_SERIAL or use a " +
                "managed device (ciGroupDebugAndroidTest). Only if nothing on the device is worth keeping, pass " +
                "-P$DISPOSABLE_DEVICE=${refused.joinToString(",")}.",
        )
    }

    private fun onlineDevices(): List<String> {
        val listing =
            runAdb("devices") ?: throw GradleException("adb devices failed; cannot tell which devices are attached.")
        return listing
            .lineSequence()
            .map { it.trim().split('\t') }
            .filter { it.size == 2 && it[1] == ONLINE }
            .map { it[0] }
            .toList()
    }

    /** False when the device does not answer: an unknown device may be a phone. */
    private fun isEmulator(serial: String): Boolean =
        EMULATOR_PROPERTIES.any { runAdb("-s", serial, "shell", "getprop $it")?.trim() == "1" }

    /** The command's output, or null when it fails or does not finish in time. */
    private fun runAdb(vararg arguments: String): String? {
        val process =
            ProcessBuilder(adb.get(), *arguments)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        process.outputStream.close()
        // The answers fit the pipe's buffer, so the process can finish before they are read.
        if (!process.waitFor(ADB_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        return process.inputReader().readText().takeIf { process.exitValue() == 0 }
    }

    private fun serials(value: Provider<String>): Set<String> =
        value
            .orNull
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
}
