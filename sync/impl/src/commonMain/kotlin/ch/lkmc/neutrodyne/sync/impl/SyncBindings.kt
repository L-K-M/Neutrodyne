// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.sync.impl

import ch.lkmc.neutrodyne.core.common.AppScope
import ch.lkmc.neutrodyne.core.common.ApplicationScope
import ch.lkmc.neutrodyne.core.common.Clock
import ch.lkmc.neutrodyne.core.common.NetworkMonitor
import ch.lkmc.neutrodyne.core.database.NeutrodyneDatabase
import ch.lkmc.neutrodyne.core.domain.GroupChannelSync
import ch.lkmc.neutrodyne.core.domain.LocalNetworkGate
import ch.lkmc.neutrodyne.core.domain.PlaybackSyncPort
import ch.lkmc.neutrodyne.core.domain.RefreshController
import ch.lkmc.neutrodyne.core.domain.SecretStore
import ch.lkmc.neutrodyne.core.domain.ServerFeedCache
import ch.lkmc.neutrodyne.core.domain.SettingsSyncPort
import ch.lkmc.neutrodyne.core.domain.SettingsWriteCoordinator
import ch.lkmc.neutrodyne.core.domain.SyncActivity
import ch.lkmc.neutrodyne.core.domain.SyncIngestHook
import ch.lkmc.neutrodyne.core.domain.SyncServerAddress
import ch.lkmc.neutrodyne.core.network.NeutrodyneHttpClients
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provider
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import okio.Path.Companion.toPath

/** The sync engine's graph bindings (10 Client sync engine, 01 Dependency injection). */
@ContributesTo(AppScope::class)
@BindingContainer
object SyncBindings {
    @Provides
    @SingleIn(AppScope::class)
    fun syncNoticeBus(startup: Provider<SyncPasswordNotices>): SyncNoticeBus = SyncNoticeBus { startup().notices }

    @Provides
    @SingleIn(AppScope::class)
    fun passwordNotices(
        db: NeutrodyneDatabase,
        client: SyncClient,
        address: SyncServerAddress,
        tokens: SyncTokenStore,
        settings: ch.lkmc.neutrodyne.core.domain.SettingsRepository,
        clock: Clock,
        network: NetworkMonitor,
        gate: LocalNetworkGate,
        identity: SyncIdentityLock,
        @ApplicationScope scope: CoroutineScope,
        controller: Provider<SyncControllerImpl>,
    ): SyncPasswordNotices =
        SyncPasswordNotices(
            db,
            client,
            address,
            tokens,
            settings,
            clock,
            network,
            gate,
            identity,
            scope,
            onRevoked = { controller().markRevoked(it) },
        )

    /** 10 Now playing and handoff: the card's writer-name lookup rides the account client. */
    @Provides
    @SingleIn(AppScope::class)
    fun deviceNames(client: Provider<SyncClient>): DeviceNames = ClientDeviceNames { client().devices() }

    /** 10 Now playing and handoff: the durable-session adopter behind `remoteSession`. */
    @Provides
    @SingleIn(AppScope::class)
    fun sessionAdopter(
        db: NeutrodyneDatabase,
        playback: PlaybackSyncPort,
        names: DeviceNames,
        clock: Clock,
        secrets: SecretStore,
        flags: SyncFlags,
        @ApplicationScope scope: CoroutineScope,
    ): SessionAdopter =
        SessionAdopter(
            db = db,
            playback = playback,
            names = names,
            clock = clock,
            secrets = secrets,
            sharePasswords = { flags.sharePasswords },
            scope = scope,
        )

    @Provides
    @SingleIn(AppScope::class)
    fun syncTokenStore(secrets: SecretStore): SyncTokenStore = SyncTokenStore(secrets)

    @Provides
    @SingleIn(AppScope::class)
    fun linkFlow(): LinkFlowImpl = LinkFlowImpl()

    @Provides
    @SingleIn(AppScope::class)
    fun syncClient(
        clients: NeutrodyneHttpClients,
        tokens: SyncTokenStore,
        address: SyncServerAddress,
    ): SyncClient =
        KtorSyncClient(
            clients,
            tokenProvider = { address.serverUrl()?.let { tokens.load(hostOf(it)) } },
            baseUrlProvider = { address.serverUrl() ?: "" },
            // Each authenticated call fixes its URL once, then loads the token for that same
            // URL — an address switch between the reads can no longer pair A's URL with B's
            // token. A null result stays null; there is no second, decoupled lookup.
            tokenForBase = { url -> tokens.load(hostOf(url)) },
        )

    /**
     * 10 Batched feed refresh: the authenticated cache client uses the same durable-link
     * predicate the scheduler uses, so an unlinked or forgotten server never produces a request.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun serverFeedCache(
        db: NeutrodyneDatabase,
        client: SyncClient,
        address: SyncServerAddress,
        clock: Clock,
        tokens: SyncTokenStore,
        identity: SyncIdentityLock,
        gate: LocalNetworkGate,
    ): ServerFeedCache =
        KtorServerFeedCache(clock, linked = {
            val profile = db.syncStateDao().get()
            profile != null && profile.enabled && profile.linkedAt != null && profile.lastError != SYNC_ERROR_REVOKED
        }) {
            identity.withLock {
                val profile = db.syncStateDao().get() ?: return@withLock null
                if (!profile.enabled || profile.linkedAt == null ||
                    profile.lastError == SYNC_ERROR_REVOKED
                ) {
                    return@withLock null
                }
                val url = profile.serverUrl ?: return@withLock null
                if (address.serverUrl() != url) return@withLock null
                val granted = gate.hasPermission()
                gate.onPermissionResult(granted)
                if (!granted && gate.needsPermission(hostOf(url))) return@withLock null
                val token = tokens.load(hostOf(url)) ?: return@withLock null
                val bound = client.withCredentials(url, token) ?: return@withLock null
                FeedCacheSession(bound) {
                    val current = db.syncStateDao().get()
                    current != null && current.enabled && current.serverUrl == url &&
                        current.accountId == profile.accountId &&
                        current.deviceId == profile.deviceId && current.linkedAt == profile.linkedAt &&
                        current.lastError != SYNC_ERROR_REVOKED
                }
            }
        }

    /** The shared sync-activity flag: `:core:data`'s maintenance lane reads [SyncActivity]. */
    @Provides
    @SingleIn(AppScope::class)
    fun syncActivityState(): SyncActivityState = SyncActivityState()

    @Provides
    fun syncActivity(state: SyncActivityState): SyncActivity = state

    /** The one [SyncApplier]: the engine's rounds and the first-link merge share its rules. */
    @Provides
    @SingleIn(AppScope::class)
    fun syncApplier(
        db: NeutrodyneDatabase,
        clock: Clock,
        secrets: SecretStore,
        settings: SettingsSyncPort,
        playback: PlaybackSyncPort,
        syncIngestHook: SyncIngestHook,
        channelSync: GroupChannelSync,
        flags: SyncFlags,
        notices: SyncNoticeBus,
        deviceNames: DeviceNames,
        coordinator: ch.lkmc.neutrodyne.core.domain.CredentialCommitCoordinator,
    ): SyncApplier =
        SyncApplier(
            db = db,
            clock = clock,
            secrets = secrets,
            settings = settings,
            playback = playback,
            syncIngestHook = syncIngestHook,
            channelSync = channelSync,
            sharePasswords = { flags.sharePasswords },
            notices = notices,
            deviceNames = deviceNames,
            coordinator = coordinator,
        )

    @Provides
    @SingleIn(AppScope::class)
    fun syncEngine(
        db: NeutrodyneDatabase,
        client: SyncClient,
        applier: SyncApplier,
        playback: PlaybackSyncPort,
        clock: Clock,
        secrets: SecretStore,
        flags: SyncFlags,
        address: SyncServerAddress,
        tokens: SyncTokenStore,
        activity: SyncActivityState,
        gate: LocalNetworkGate,
        effects: SyncApplyEffects,
        capture: SettingsCapture,
        notices: SyncNoticeBus,
        adopter: SessionAdopter,
        merger: Provider<FirstLinkMerger>,
        identity: SyncIdentityLock,
        diagnosticsRuntime: SyncRuntimeDiagnostics,
        refresh: Provider<RefreshController>,
    ): SyncEngine =
        SyncEngine(
            db = db,
            client = client,
            applier = applier,
            playback = playback,
            clock = clock,
            secrets = secrets,
            sharePasswords = { flags.sharePasswords },
            address = address,
            tokens = tokens,
            activity = activity,
            gate = gate,
            effects = effects,
            capture = capture,
            notices = notices,
            // A committed session record re-evaluates the durable offer after the page's
            // commit — the adopter never runs inside the apply transaction.
            onSessionApplied = { adopter.evaluate() },
            requestFirstFetch = { refresh().requestFirstFetch() },
            refreshPreferences = { flags.refreshFromStore(address) },
            recoverExpiredCursor = { expected, scoped -> merger().resyncForRound(expected, scoped) },
            identity = identity,
            diagnosticsRuntime = diagnosticsRuntime,
        )

    /**
     * 10 Scheduling: the shared trigger engine; the platform contributes its [SyncScheduleHooks]
     * (WorkManager on Android, the `sync` lane on the desktop) and the start-up initializer
     * calls `start()`.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun syncScheduler(
        db: NeutrodyneDatabase,
        engine: SyncEngine,
        playback: PlaybackSyncPort,
        network: NetworkMonitor,
        clock: Clock,
        @ApplicationScope scope: CoroutineScope,
        hooks: SyncScheduleHooks,
        events: Provider<SyncEventsClient>,
        adopter: Provider<SessionAdopter>,
    ): SyncScheduler =
        SyncScheduler(
            db = db,
            round = { reason -> engine.round(reason) },
            playback = playback,
            network = network,
            clock = clock,
            scope = scope,
            hooks = hooks,
            // Lazy: the events client needs this scheduler for its remote-changed poke, so a
            // direct constructor edge would cycle. The scheduler only calls the callback on
            // link/unlink/revoke — long after construction. The adopter shares the edge: a
            // (re)link re-evaluates the seeded session, an unlink or revoke invalidates.
            linkStateChanged = {
                events().reevaluate()
                adopter().linkStateChanged()
            },
        )

    /** 10 Live updates: the SSE transport rides the `SYNC_STREAM` client inside. */
    @Provides
    @SingleIn(AppScope::class)
    fun syncEventTransport(clients: NeutrodyneHttpClients): SyncEventTransport = KtorSyncEventTransport(clients)

    /**
     * 10 Live updates: the events supervisor. Its `discover` reuses [SyncClient]'s
     * unauthenticated discovery call, and its callbacks feed the scheduler — the lazy edge
     * above keeps the pair out of a construction cycle.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun syncEventsClient(
        db: NeutrodyneDatabase,
        transport: SyncEventTransport,
        client: SyncClient,
        address: SyncServerAddress,
        tokens: SyncTokenStore,
        network: NetworkMonitor,
        @ApplicationScope scope: CoroutineScope,
        scheduler: SyncScheduler,
        diagnosticsRuntime: SyncRuntimeDiagnostics,
        identityMutex: SyncIdentityLock,
    ): SyncEventsClient =
        SyncEventsClient(
            db = db,
            transport = transport,
            discover = { url -> client.discover(url) },
            address = address,
            tokens = tokens,
            network = network,
            scope = scope,
            onRemoteChanged = { scheduler.onRemoteChanged() },
            onRevoked = { scheduler.onUnlinked() },
            diagnosticsRuntime = diagnosticsRuntime,
            identityMutex = identityMutex,
        )

    /**
     * The durable apply-effects drainer (10). Every drain takes the one app-scoped
     * [SettingsWriteCoordinator] `:core:data` binds for local sets/resets and a linked
     * restore, so a journaled remote setting never interleaves a local write for its key.
     * The switch gate is the persisted `SyncServerAddress.syncPlaybackSettings()` read, live
     * per drain — never `SyncFlags`' late cache, whose default would apply markers a device
     * keeps deliberately pending.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun syncApplyEffects(
        db: NeutrodyneDatabase,
        settings: SettingsSyncPort,
        writeLocks: SettingsWriteCoordinator,
        address: SyncServerAddress,
        secrets: SecretStore,
        coordinator: ch.lkmc.neutrodyne.core.domain.CredentialCommitCoordinator,
        storagePaths: ch.lkmc.neutrodyne.core.common.StoragePaths,
    ): SyncApplyEffects =
        SyncApplyEffects(
            db,
            settings,
            writeLocks,
            { address.syncPlaybackSettings() },
            secrets,
            coordinator,
            storagePaths.cacheDir.toPath(),
        )

    /**
     * 10 Settings capture: the recorder and the materialization baseline the shared port
     * carries. [SettingsCapture.reconcile] reads the persisted link and switch live at every
     * lifecycle edge — the start drain, the link's completion, both switch edges, unlink and
     * revocation — never `SyncFlags`' late cache.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun settingsCapture(
        db: NeutrodyneDatabase,
        settings: SettingsSyncPort,
        writeLocks: SettingsWriteCoordinator,
        address: SyncServerAddress,
    ): SettingsCapture = SettingsCapture(db, settings, writeLocks, { address.syncPlaybackSettings() })

    /**
     * The first-link merge; the controller drives it from the link state machine. The
     * `LibraryMerger` port is `:core:data`'s `RestoreMerger` binding (05's one routine).
     */
    @Provides
    @SingleIn(AppScope::class)
    fun firstLinkMerger(
        db: NeutrodyneDatabase,
        client: SyncClient,
        applier: SyncApplier,
        engine: SyncEngine,
        libraryMerger: ch.lkmc.neutrodyne.core.domain.LibraryMerger,
        storagePaths: ch.lkmc.neutrodyne.core.common.StoragePaths,
        effects: SyncApplyEffects,
        clock: Clock,
        activity: SyncActivityState,
        secrets: SecretStore,
        coordinator: ch.lkmc.neutrodyne.core.domain.CredentialCommitCoordinator,
        flags: SyncFlags,
        address: SyncServerAddress,
    ): FirstLinkMerger =
        FirstLinkMerger(
            db = db,
            client = client,
            applier = applier,
            engine = engine,
            libraryMerger = libraryMerger,
            storagePaths = storagePaths,
            effects = effects,
            clock = clock,
            activity = activity,
            secrets = secrets,
            coordinator = coordinator,
            beforeMerge = { flags.refreshFromStore(address) },
            address = address,
        )
}
