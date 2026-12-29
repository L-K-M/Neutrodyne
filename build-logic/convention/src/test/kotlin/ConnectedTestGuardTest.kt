// SPDX-License-Identifier: Unlicense
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A connected test run on a phone in use cleared and uninstalled the Neutrodyne on it, library
 * included (2026-12-28). A stand-in `adb` plays the devices, so nothing here reaches a real one.
 */
class ConnectedTestGuardTest {
    @get:Rule
    val temporary: TemporaryFolder = TemporaryFolder.builder().assureDeletion().build()

    private var testsRan = false

    @Before
    fun requirePosixShell() {
        assumeFalse("the stand-in adb is a shell script", System.getProperty("os.name").startsWith("Windows"))
    }

    @Test
    fun `a phone is refused before any test runs`() {
        val refusal = assertFailsWith<GradleException> { run(devices = listOf(PHONE)) }

        assertFalse(testsRan, "the tests must not reach the phone")
        assertContains(refusal.message.orEmpty(), "phone-1")
        assertContains(refusal.message.orEmpty(), "-Pneutrodyne.disposableDevice=phone-1")
    }

    @Test
    fun `an emulator passes on either property`() {
        run(devices = listOf(EMULATOR))
        assertTrue(testsRan)

        testsRan = false
        run(devices = listOf(BOOT_PROPERTY_EMULATOR))
        assertTrue(testsRan)
    }

    @Test
    fun `a phone beside an emulator is refused, because the task runs on both`() {
        assertFailsWith<GradleException> { run(devices = listOf(EMULATOR, PHONE)) }
        assertFalse(testsRan)
    }

    @Test
    fun `selecting the emulator leaves the phone out`() {
        run(devices = listOf(EMULATOR, PHONE), selected = "emulator-5554")
        assertTrue(testsRan)
    }

    @Test
    fun `selecting the phone does not release it`() {
        assertFailsWith<GradleException> { run(devices = listOf(EMULATOR, PHONE), selected = "phone-1") }
        assertFalse(testsRan)
    }

    @Test
    fun `only the device that is named disposable is released`() {
        run(devices = listOf(PHONE), disposable = "phone-1")
        assertTrue(testsRan)

        testsRan = false
        val refusal =
            assertFailsWith<GradleException> {
                run(devices = listOf(PHONE, SECOND_PHONE), disposable = "phone-1")
            }
        assertFalse(testsRan)
        assertContains(refusal.message.orEmpty(), "phone-2")
        assertFalse("phone-1" in refusal.message.orEmpty())
    }

    @Test
    fun `a device whose properties cannot be read counts as a phone`() {
        assertFailsWith<GradleException> { run(devices = listOf(Device("silent", state = "device", property = null))) }
        assertFalse(testsRan)
    }

    @Test
    fun `no online device is an error, not a pass`() {
        val nothing = assertFailsWith<GradleException> { run(devices = emptyList()) }
        assertEquals(":connectedDebugAndroidTest: no online device is attached.", nothing.message)

        assertFailsWith<GradleException> { run(devices = listOf(EMULATOR.copy(state = "offline"))) }

        val unmatched = assertFailsWith<GradleException> { run(devices = listOf(EMULATOR), selected = "elsewhere") }
        assertContains(unmatched.message.orEmpty(), "ANDROID_SERIAL=elsewhere")
        assertFalse(testsRan)
    }

    @Test
    fun `every per-variant connected task is guarded and no other`() {
        val project = project(adb(listOf(PHONE)), selected = null, disposable = null)
        val guarded =
            listOf("connectedDebugAndroidTest", "connectedReleaseAndroidTest", "connectedBenchmarkReleaseAndroidTest")
        val others = listOf("connectedAndroidTest", "connectedCheck", "api36DebugAndroidTest", "testDebugUnitTest")
        (guarded + others).forEach { project.tasks.register(it) }

        assertEquals(
            guarded,
            (guarded + others).filter {
                project.tasks
                    .getByName(it)
                    .actions
                    .isNotEmpty()
            },
        )
    }

    /** Executes a stand-in connected test task the way Gradle does: its actions in order. */
    private fun run(
        devices: List<Device>,
        selected: String? = null,
        disposable: String? = null,
    ) {
        val project = project(adb(devices), selected, disposable)
        val task = project.tasks.register("connectedDebugAndroidTest") { doLast { testsRan = true } }.get()
        task.actions.forEach { it.execute(task) }
    }

    private fun project(
        adb: File,
        selected: String?,
        disposable: String?,
    ): Project {
        val project = ProjectBuilder.builder().withProjectDir(temporary.newFolder()).build()
        project.guardConnectedTests(
            adb = project.providers.provider { adb.absolutePath },
            selected = project.providers.provider { selected },
            disposable = project.providers.provider { disposable },
        )
        return project
    }

    /** Answers `devices` and `-s <serial> shell getprop …` like the platform tool. */
    private fun adb(devices: List<Device>): File {
        val listing = devices.joinToString("") { "${it.serial}\\t${it.state}\\n" }
        val answers =
            devices.joinToString("\n") { device ->
                val answer = device.property?.let { "case \"\$4\" in *$it*) echo 1 ;; esac; exit 0" } ?: "exit 1"
                "  ${device.serial}) $answer ;;"
            }
        return temporary.newFile().apply {
            writeText(
                """
                |#!/bin/sh
                |if [ "$1" = devices ]; then printf 'List of devices attached\n$listing\n'; exit 0; fi
                |[ "$1" = -s ] && [ "$3" = shell ] || exit 2
                |case "$2" in
                |$answers
                |esac
                |exit 1
                """.trimMargin(),
            )
            setExecutable(true)
        }
    }

    /** [property] is the emulator marker that reads 1, empty when none does, null when adb fails. */
    private data class Device(
        val serial: String,
        val state: String,
        val property: String?,
    )

    private companion object {
        val PHONE = Device("phone-1", state = "device", property = "none")
        val SECOND_PHONE = Device("phone-2", state = "device", property = "none")
        val EMULATOR = Device("emulator-5554", state = "device", property = "ro.kernel.qemu")
        val BOOT_PROPERTY_EMULATOR = Device("emulator-5556", state = "device", property = "ro.boot.qemu")
    }
}
