// SPDX-License-Identifier: Unlicense
package ch.lkmc.neutrodyne.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.window.application
import ch.lkmc.neutrodyne.core.common.AppDirs
import ch.lkmc.neutrodyne.core.common.DesktopNotification
import ch.lkmc.neutrodyne.core.common.Log
import ch.lkmc.neutrodyne.core.common.LogLevel
import ch.lkmc.neutrodyne.core.common.NotificationKind
import ch.lkmc.neutrodyne.core.common.runInitializers
import ch.lkmc.neutrodyne.core.data.refresh.DesktopJobRunner
import ch.lkmc.neutrodyne.core.database.DatabaseOpenState
import ch.lkmc.neutrodyne.core.model.BuildInfo
import ch.lkmc.neutrodyne.core.model.DesktopOs
import ch.lkmc.neutrodyne.core.model.settings.AppearanceSettingKeys
import ch.lkmc.neutrodyne.core.navigation.IntentRouter
import ch.lkmc.neutrodyne.core.navigation.Route
import ch.lkmc.neutrodyne.core.navigation.RouteInput
import ch.lkmc.neutrodyne.desktop.buildinfo.BuildInfoLoader
import ch.lkmc.neutrodyne.desktop.crash.DesktopCrashOffer
import ch.lkmc.neutrodyne.desktop.crash.DesktopCrashReporter
import ch.lkmc.neutrodyne.desktop.di.createDesktopGraph
import ch.lkmc.neutrodyne.desktop.identity.WindowsAppIdentity
import ch.lkmc.neutrodyne.desktop.log.ConsoleSink
import ch.lkmc.neutrodyne.desktop.log.RecentLogBuffer
import ch.lkmc.neutrodyne.desktop.log.RollingFileSink
import ch.lkmc.neutrodyne.desktop.platform.DesktopClock
import ch.lkmc.neutrodyne.desktop.playback.DesktopEnginePaths
import ch.lkmc.neutrodyne.desktop.resources.Res
import ch.lkmc.neutrodyne.desktop.resources.desktop_cannot_open_file
import ch.lkmc.neutrodyne.desktop.shell.HandoffOutcome
import ch.lkmc.neutrodyne.desktop.shell.HandoffRequest
import ch.lkmc.neutrodyne.desktop.shell.InstanceHandshake
import ch.lkmc.neutrodyne.desktop.shell.SessionFile
import ch.lkmc.neutrodyne.desktop.shell.SessionState
import ch.lkmc.neutrodyne.desktop.shell.ShellDialogs
import ch.lkmc.neutrodyne.desktop.shell.ShutdownCoordinator
import ch.lkmc.neutrodyne.desktop.shell.SingleInstanceLock
import ch.lkmc.neutrodyne.desktop.window.AppBusySignal
import ch.lkmc.neutrodyne.desktop.window.DesktopMenuActions
import ch.lkmc.neutrodyne.desktop.window.NeutrodyneWindow
import ch.lkmc.neutrodyne.desktop.window.WindowActivator
import ch.lkmc.neutrodyne.desktop.window.WindowBoundsWriter
import ch.lkmc.neutrodyne.desktop.window.restoreWindowBounds
import coil3.SingletonImageLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.concurrent.Executors
import kotlin.time.Duration.Companion.seconds

/**
 * The shell start-up in 11's order: `AppDirs` → `SingleInstanceLock` → directories, log, crash
 * files, session → the graph and initializer bands → the window (the AWT event thread) → the
 * clean shutdown when it closes. The owner serves hand-offs for the whole process life; SIGTERM
 * runs the same [ShutdownCoordinator] through its shutdown hook. Input routing through
 * `DesktopOpenHandler`/`IntentRouter` waits for the ready root's first frame. The
 * `desktop.language` locale remains in its desktop milestone.
 */
internal object DesktopShell {
    private const val TAG = "Main"

    /** 11's exit codes: 0 normal, 2 the owner does not answer, 3 a data directory failure. */
    private const val EXIT_OK = 0
    private const val EXIT_OWNER_UNREACHABLE = 2
    private const val EXIT_DATA_DIR_FAILURE = 3

    private const val BACKGROUND_FLAG = "--background"
    private const val FLAG_PREFIX = "--"
    private const val HS_ERR_GLOB = "hs_err_pid*.log"
    private const val SHUTDOWN_THREAD = "nd-shutdown"

    /** 11 Shutdown step 2's lane budget: in-flight `NonCancellable` finalizers get this long. */
    private val RUNNER_SHUTDOWN_GRACE = 3.seconds

    /** The two [ShutdownCoordinator] callers; both mean a normal exit. */
    private const val REASON_SIGNAL = "signal"
    private const val REASON_WINDOW_CLOSED = "window closed"

    fun start(
        rawArgs: Array<String>,
        dirs: AppDirs = AppDirs.current(),
        showError: (String) -> Unit = ShellDialogs::showError,
    ): Int {
        // Step 1: split `--background` (start at login) from inputs. No sinks are installed yet,
        // so unknown flags are collected and logged once the owner side opens the log.
        var background = false
        val inputs = mutableListOf<String>()
        val unknownFlags = mutableListOf<String>()
        for (arg in rawArgs) {
            when {
                arg == BACKGROUND_FLAG -> background = true
                arg.startsWith(FLAG_PREFIX) -> unknownFlags += arg
                else -> inputs += arg
            }
        }

        val buildInfo = BuildInfoLoader.load()
        val clock = DesktopClock

        // Only `state` exists before the lock (11 start-up step 2).
        try {
            Files.createDirectories(dirs.state)
        } catch (e: IOException) {
            return dataDirFailure(dirs.state, e, showError)
        }

        // Step 3: lock, or hand off to the owner and exit before AWT is initialised.
        val lock =
            SingleInstanceLock(
                dirs = dirs,
                pid = ProcessHandle.current().pid(),
                startedAtMs = clock.now(),
                versionName = buildInfo.versionName,
            )
        val acquisition =
            try {
                lock.tryAcquire()
            } catch (e: IOException) {
                val lockPath = dirs.state.resolve(SingleInstanceLock.LOCK_FILE_NAME)
                showError("${ShellDialogs.INSTANCE_LOCK_FAILURE_PREFIX} $lockPath: ${e.message}")
                return EXIT_DATA_DIR_FAILURE
            }
        return when (acquisition) {
            SingleInstanceLock.Acquire.HeldByOther -> handOffToOwner(dirs, inputs, buildInfo)
            SingleInstanceLock.Acquire.Acquired -> runOwner(dirs, inputs, unknownFlags, background, buildInfo, lock)
        }
    }

    /** The second launch: deliver its inputs, then exit 0 — or 2 when the owner never answers. */
    private fun handOffToOwner(
        dirs: AppDirs,
        inputs: List<String>,
        buildInfo: BuildInfo,
    ): Int {
        val handshake = InstanceHandshake(dirs, SecureRandom(), buildInfo.versionName)
        val token = InstanceHandshake.readToken(dirs) ?: ""
        val request =
            HandoffRequest.fromLaunchArgs(
                token = token,
                args = inputs,
                cwd = System.getProperty("user.dir") ?: "",
            )
        return if (handshake.send(request) == HandoffOutcome.Delivered) {
            EXIT_OK
        } else {
            ShellDialogs.showError(ShellDialogs.OWNER_UNREACHABLE)
            EXIT_OWNER_UNREACHABLE
        }
    }

    private fun runOwner(
        dirs: AppDirs,
        inputs: List<String>,
        unknownFlags: List<String>,
        background: Boolean,
        buildInfo: BuildInfo,
        lock: SingleInstanceLock,
    ): Int {
        // Step 4: the other directories (0700 on POSIX), the rolling log, the crash handler,
        // the previous session review and the new session file.
        try {
            dirs.ensureCreated()
        } catch (e: IOException) {
            return dataDirFailure(dirs.data, e)
        }

        val recentLogs = RecentLogBuffer()
        val fileSink = RollingFileSink(dirs.logs, if (buildInfo.debug) LogLevel.DEBUG else LogLevel.INFO)
        val sinks = if (buildInfo.debug) arrayOf(recentLogs, fileSink, ConsoleSink) else arrayOf(recentLogs, fileSink)
        Log.install(*sinks)
        for (flag in unknownFlags) Log.w(TAG) { "ignoring unknown flag $flag" }
        if (background) Log.i(TAG) { "--background start; the window starts iconified" }
        Log.i(
            TAG,
        ) { "Neutrodyne ${buildInfo.versionName} starting (install kind ${buildInfo.desktop?.installKind?.wire})" }

        val crashReporter = DesktopCrashReporter(dirs, buildInfo, DesktopClock, recentLogs)
        crashReporter.installAsDefaultExceptionHandler()
        reviewPreviousSession(dirs, crashReporter)
        // The session's start instant, also carried by the clean-exit rewrite at shutdown.
        val sessionStartedAtMs = DesktopClock.now()
        SessionFile.write(
            dirs.state,
            SessionState(
                pid = ProcessHandle.current().pid(),
                startedAtMs = sessionStartedAtMs,
                versionName = buildInfo.versionName,
                cleanExit = false,
            ),
        )

        // Step 4's macOS AWT facts: the menu bar lives in the screen, the app menu carries our
        // name and tray images may be template images. Before any AWT class initialises.
        installMacosAwtProperties(buildInfo)

        // Step 4's Windows process identity: SetCurrentProcessExplicitAppUserModelID
        // through ndmedia, before any window or OS surface exists (11 Start-up).
        WindowsAppIdentity.applyProcessIdentity(buildInfo, DesktopEnginePaths.current().ndmedia)

        // Step 5: the graph, the initializer bands and the hand-off server.
        val graph = createDesktopGraph(dirs, buildInfo, crashReporter, fileSink)
        // The diagnostics ring is a graph singleton; it joins the sinks once the graph
        // exists (09 — the pre-graph start-up lines stay file-only).
        Log.install(*sinks, graph.ringBufferLogSink)
        val menuActions = DesktopMenuActions()
        val openHandler =
            DesktopOpenHandler(
                scope = graph.appScope,
                imports = { graph.importRepository },
                dispatch = { menuActions.applyRoute(it) },
                rejected = {
                    graph.bannerNotifier.post(
                        DesktopNotification(
                            id = "desktop-open-rejected",
                            kind = NotificationKind.IMPORT_BACKUP,
                            title = getString(Res.string.desktop_cannot_open_file),
                            route = null,
                            body = "",
                        ),
                    )
                },
            )
        openHandler.submit(inputs)
        val openEvents = installDesktopOpenEvents(openHandler)
        graph.appScope.launch { runInitializers(graph.initializers) }

        // 08 Coil ImageLoader: every AsyncImage shares the artwork-aware singleton (D58), so a
        // `u-` key resolves through ArtworkRefMapper instead of the loader's default pipeline.
        SingletonImageLoader.setSafe(graph.imageLoaderFactory)

        val handshakeDispatcher =
            Executors
                .newThreadPerTaskExecutor(Thread.ofVirtual().name("nd-handshake").factory())
                .asCoroutineDispatcher()
        val handshakeScope = CoroutineScope(SupervisorJob() + handshakeDispatcher)
        val handshake = InstanceHandshake(dirs, SecureRandom(), buildInfo.versionName)
        val activator = WindowActivator()
        // The OS surfaces' hooks (11 Linux MPRIS): Raise shows the window like a hand-off;
        // Quit is bound inside `application` below, where the clean exit path exists.
        graph.shellActions.raise = activator::bringToFront
        // 11 Notifications' click column: an OS-delivered click shows the window and, when
        // the notification carries one, applies its route through the shared router — the
        // same path the banner fallback's "Open" action takes; navigation stays on the AWT
        // thread (`applyRoute` dispatches).
        val newEpisodeSeenClear = {
            val poster = graph.newEpisodePoster
            if (poster is ch.lkmc.neutrodyne.desktop.notifications.DesktopNewEpisodePoster) poster.clearUnseen()
        }
        graph.appScope.launch {
            graph.osNotifier.clicks.collect { notification ->
                activator.bringToFront()
                newEpisodeSeenClear()
                notification.route?.let { uri ->
                    val route =
                        IntentRouter.route(RouteInput(RouteInput.Action.VIEW, uri = uri, internal = true))
                    if (route != Route.None) menuActions.applyRoute(route)
                }
            }
        }
        val serveJob =
            handshakeScope.launch {
                handshake.serve { request -> onHandoff(request, activator, openHandler) }
            }
        if (inputs.isNotEmpty()) {
            Log.i(TAG) { "${inputs.size} first-launch input(s) queued for the window" }
        }

        // One clean-shutdown path for the window close and SIGTERM (11 Shutdown).
        val windowBounds = WindowBoundsWriter(graph.settingsRepository, graph.appScope)
        val coordinator =
            ShutdownCoordinator(
                dirs = dirs,
                versionName = buildInfo.versionName,
                lock = lock,
                fileSink = fileSink,
                stopServices = {
                    // The OS surfaces go down first: no more remote commands or wake
                    // notices, and the idle-sleep inhibition is released before playback
                    // flushes its last position.
                    runCatching { graph.osSurfaces.close() }
                        .onFailure { Log.w(TAG, it) { "OS surfaces close failed" } }
                    runCatching { graph.osNotifier.close() }
                        .onFailure { Log.w(TAG, it) { "notification channel close failed" } }
                    runCatching { runBlocking { graph.desktopPlaybackController.shutdown() } }
                        .onFailure { Log.w(TAG, it) { "playback shutdown failed" } }
                    stopServices(
                        // Only an opened database means band 200 can have started the runner;
                        // resolving it otherwise would wait on, or rethrow, the open.
                        jobRunner = {
                            val opened = graph.databaseOpener.openState.value is DatabaseOpenState.Opened
                            if (opened) graph.jobRunner else null
                        },
                        appScope = graph.appScope,
                        serveJob = serveJob,
                        handshakeScope = handshakeScope,
                        closeHandshakeDispatcher = { handshakeDispatcher.close() },
                    )
                },
                startedAtMs = sessionStartedAtMs,
                saveState = { windowBounds.saveNow() },
            )
        Runtime.getRuntime().addShutdownHook(
            Thread(
                { coordinator.shutdown(REASON_SIGNAL) },
                SHUTDOWN_THREAD,
            ),
        )

        // Step 6: the window on the AWT event thread. `application` returns when the window
        // closes — a visible close runs 11's close rule over `desktop.close_behaviour` and
        // the busy signal, a hidden idle quit or a Quit item ends it here too — and the
        // clean shutdown runs before main returns. The content is gated on the database
        // open (band 100 above) exactly like Android's StartupGate.
        // 11 Notifications' fallback: banner taps route through the root's navigator.
        graph.bannerNotifier.routeDispatch = menuActions::applyRoute
        val busySignal =
            AppBusySignal(
                nowPlaying = graph.playbackStateSource.nowPlaying,
                openState = graph.databaseOpener.openState,
                downloads = { graph.downloadController() },
            )
        // The restored rectangle must be known before the window's first composition, so the
        // window state is created with it rather than updated after the frame is realised.
        val restoredWindowBounds = runBlocking { restoreWindowBounds(graph.settingsRepository) }
        application {
            // MPRIS Quit reaches the same clean-exit path as the tray's Quit item; Compose
            // ends the application on the event thread.
            graph.shellActions.quit = { java.awt.EventQueue.invokeLater { exitApplication() } }
            val rowArt =
                graph.settingsRepository
                    .observe(AppearanceSettingKeys.YOUTUBE_ROW_ART)
                    .collectAsState(initial = AppearanceSettingKeys.YOUTUBE_ROW_ART.default)
            val controlSounds =
                graph.settingsRepository
                    .observe(AppearanceSettingKeys.CONTROL_SOUNDS)
                    .collectAsState(initial = AppearanceSettingKeys.CONTROL_SOUNDS.default)
            // Remembered like MainActivity's identical flow: a fresh, unequal Flow per
            // recomposition would restart NeutrodyneRoot's collection and blip the
            // failed-downloads badge to zero until the database-gated re-subscribe emits.
            val failedDownloads =
                remember(graph) {
                    kotlinx.coroutines.flow.flow {
                        graph.databaseOpener.awaitOpen()
                        graph.downloadController().observeFailedCount().collect { emit(it) }
                    }
                }
            NeutrodyneWindow(
                rowArt = rowArt.value,
                controlSounds = controlSounds.value,
                installers = graph.entryInstallers,
                failedDownloads = failedDownloads,
                portal = graph.linuxDesktopPortal,
                openHandler = openHandler,
                menuActions = menuActions,
                banners = graph.bannerNotifier,
                activator = activator,
                background = background,
                databaseOpener = graph.databaseOpener,
                appScope = graph.appScope,
                dataDir = dirs.data,
                viewModelFactory = graph.metroViewModelFactory,
                playbackController = graph.playbackController,
                playbackState = graph.playbackStateSource,
                // Deferred until the open gate: resolving builds the database-backed service.
                syncController = { graph.syncController },
                syncHeldNotifier = { graph.syncHeldNotifier },
                reconnectDismissals = { graph.reconnectDismissals },
                busySignal = busySignal,
                windowBounds = windowBounds,
                restoredBounds = restoredWindowBounds,
                clock = DesktopClock,
                syncFocusPoke = graph.syncFocusPoke::poke,
                updateChecker = graph.appUpdateChecker,
                crashOffer =
                    DesktopCrashOffer(
                        dirs = dirs,
                        buildInfo = buildInfo,
                        clock = DesktopClock,
                        crashReporter = graph.crashReporter,
                    ),
                updateNotices = graph.updateNotices,
                settings = graph.settingsRepository,
                // Deferred until the open gate, like the sync controller: resolving it builds the
                // database-backed refresh scheduler, which throws on this thread before the open.
                refreshController = { graph.refreshController },
                desktopPlaybackController = graph.desktopPlaybackController,
                repoUrl = buildInfo.repoUrl,
                onQuitRequest = ::exitApplication,
                onWindowFocusGain = {
                    newEpisodeSeenClear()
                    if (graph.databaseOpener.openState.value is DatabaseOpenState.Opened) {
                        graph.feedRefreshScheduler.onWindowFocus(DesktopClock.elapsedRealtime())
                    }
                },
            )
        }
        openEvents.close()
        coordinator.shutdown(REASON_WINDOW_CLOSED)
        return EXIT_OK
    }

    /**
     * The service-stop half of the clean shutdown (11 Shutdown steps 2–6's M1a subset): the job
     * runner gets [RUNNER_SHUTDOWN_GRACE] *before* the scopes die — an in-flight lane's
     * `NonCancellable` finalizer (the engine's buffered flush, 03 Engine run) commits inside the
     * window, where `appScope.cancel()` alone would return while it still runs and process exit
     * would cut it off. `serve`'s `cancelAndJoin` removes the port/token files; the dispatcher
     * close frees its virtual-thread executor.
     *
     * [jobRunner] is null when the runner never started (the database is not open). A failure
     * to resolve or stop it is logged and never skips the remaining steps: the port/token files
     * and the scopes must go down on every exit path.
     */
    internal fun stopServices(
        jobRunner: () -> DesktopJobRunner?,
        appScope: CoroutineScope,
        serveJob: Job,
        handshakeScope: CoroutineScope,
        closeHandshakeDispatcher: () -> Unit,
    ) {
        runCatching { runBlocking { jobRunner()?.stop(RUNNER_SHUTDOWN_GRACE) } }
            .onFailure { Log.w(TAG, it) { "job runner stop failed" } }
        runBlocking { serveJob.cancelAndJoin() }
        handshakeScope.cancel()
        closeHandshakeDispatcher()
        appScope.cancel()
    }

    /** macOS-only AWT properties, all of which must be set before AWT initialises. */
    private fun installMacosAwtProperties(buildInfo: BuildInfo) {
        if (buildInfo.desktop?.os != DesktopOs.MACOS) return
        System.setProperty("apple.laf.useScreenMenuBar", "true")
        System.setProperty("apple.awt.application.name", ShellDialogs.APP_TITLE)
        System.setProperty("apple.awt.enableTemplateImages", "true")
    }

    /**
     * The owner's hand-off application (11 Hand-off row): the inputs go to `DesktopOpenHandler`
     * and `IntentRouter` in the same queue as first-launch arguments and drops; `activate`
     * shows the window (de-iconified, `toFront()`).
     */
    private fun onHandoff(
        request: HandoffRequest,
        activator: WindowActivator,
        openHandler: DesktopOpenHandler,
    ) {
        Log.i(TAG) { "hand-off: ${request.args.size} input(s) queued for the window" }
        val cwd = runCatching { Path.of(request.cwd) }.getOrNull()
        if (cwd == null) openHandler.submit(listOf("")) else openHandler.submit(request.args, cwd)
        if (request.activate) activator.bringToFront()
    }

    /** 11 Crash files table: an unclean previous session with an `hs_err` file is a JVM crash. */
    private fun reviewPreviousSession(
        dirs: AppDirs,
        crashReporter: DesktopCrashReporter,
    ) {
        val previous = SessionFile.read(dirs.state) ?: return
        if (previous.cleanExit) return
        val hsErr = newestHsErrFile(dirs.state)
        if (hsErr != null) {
            Log.w(TAG) { "previous session ended in a JVM crash; writing the summary report" }
            crashReporter.recordJvmCrash(hsErr)
        } else {
            Log.w(TAG) { "previous session ended without shutdown" }
        }
    }

    private fun newestHsErrFile(stateDir: Path): Path? =
        try {
            Files.newDirectoryStream(stateDir, HS_ERR_GLOB).use { stream ->
                stream.maxByOrNull { file ->
                    runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0L)
                }
            }
        } catch (_: IOException) {
            null
        }

    /** 11 Shell failure modes: name the directory and the error; nothing is written elsewhere. */
    private fun dataDirFailure(
        dir: Path,
        e: IOException,
        showError: (String) -> Unit = ShellDialogs::showError,
    ): Int {
        showError("${ShellDialogs.DATA_DIR_FAILURE_PREFIX} $dir: ${e.message}")
        return EXIT_DATA_DIR_FAILURE
    }
}
