// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.sync.impl

import androidx.room3.withWriteTransaction
import ch.lkmc.neutrodyne.core.common.Outcome
import ch.lkmc.neutrodyne.core.database.PlaySessionEntity
import ch.lkmc.neutrodyne.core.database.SyncStateEntity
import ch.lkmc.neutrodyne.core.domain.GroupChannelSync
import ch.lkmc.neutrodyne.core.domain.NoPlaybackSync
import ch.lkmc.neutrodyne.core.domain.PlaybackSyncPort
import ch.lkmc.neutrodyne.core.domain.SyncIngestHook
import ch.lkmc.neutrodyne.core.model.ContextType
import ch.lkmc.neutrodyne.core.testing.FakeCredentialCommitCoordinator
import ch.lkmc.neutrodyne.core.testing.FakeLocalNetworkGate
import ch.lkmc.neutrodyne.core.testing.FakePlaybackSyncPort
import ch.lkmc.neutrodyne.core.testing.FakeRefreshController
import ch.lkmc.neutrodyne.core.testing.FakeSecretStore
import ch.lkmc.neutrodyne.core.testing.FakeSettingsSyncPort
import ch.lkmc.neutrodyne.core.testing.FakeSyncServerAddress
import ch.lkmc.neutrodyne.core.testing.TestClock
import ch.lkmc.neutrodyne.core.testing.database.TestDb
import ch.lkmc.neutrodyne.core.testing.database.episodeEntity
import ch.lkmc.neutrodyne.core.testing.database.groupEntity
import ch.lkmc.neutrodyne.core.testing.database.memberEntity
import ch.lkmc.neutrodyne.core.testing.database.podcastEntity
import ch.lkmc.neutrodyne.core.testing.database.queueEntryEntity
import ch.lkmc.neutrodyne.core.testing.sync.InMemorySyncServer
import ch.lkmc.neutrodyne.core.testing.sync.SyncAddress
import ch.lkmc.neutrodyne.sync.api.SyncRoundFailure
import ch.lkmc.neutrodyne.sync.api.SyncRoundPhase
import ch.lkmc.neutrodyne.sync.api.SyncRoundReason
import ch.lkmc.neutrodyne.sync.protocol.ProtocolLimits
import ch.lkmc.neutrodyne.sync.protocol.ProtocolValidation
import ch.lkmc.neutrodyne.sync.protocol.ValidatedChange
import ch.lkmc.neutrodyne.sync.protocol.dto.AccountSummary
import ch.lkmc.neutrodyne.sync.protocol.dto.ChangeDto
import ch.lkmc.neutrodyne.sync.protocol.dto.ChangeResultDto
import ch.lkmc.neutrodyne.sync.protocol.dto.ChangesPage
import ch.lkmc.neutrodyne.sync.protocol.dto.DeviceDto
import ch.lkmc.neutrodyne.sync.protocol.dto.DeviceInfoDto
import ch.lkmc.neutrodyne.sync.protocol.dto.DiscoveryDocument
import ch.lkmc.neutrodyne.sync.protocol.dto.InviteRedeemRequest
import ch.lkmc.neutrodyne.sync.protocol.dto.LinkApproveResponse
import ch.lkmc.neutrodyne.sync.protocol.dto.LinkConfirmRequest
import ch.lkmc.neutrodyne.sync.protocol.dto.LinkStartResponse
import ch.lkmc.neutrodyne.sync.protocol.dto.LinkTokenRequest
import ch.lkmc.neutrodyne.sync.protocol.dto.LoginRequest
import ch.lkmc.neutrodyne.sync.protocol.dto.SyncResponse
import ch.lkmc.neutrodyne.sync.protocol.dto.TokenResponse
import dev.zacsweers.metro.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** AC2 at the engine level: two devices converge through the shared merge rules. */
private const val NOW = 1_800_000_000_000L

class SyncEngineTest {
    @Test
    fun aSyncResponseCorrectsTheDeviceClockFromTheRequestMidpoint() =
        runTest {
            val db = TestDb.inMemory()
            lateinit var device: Device
            val base = InMemorySyncClient(InMemorySyncServer { NOW })
            val timed =
                object : SyncClient by base {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse {
                        device.clock.advanceBy(1.seconds)
                        return base.sync(since, changes).copy(
                            serverTime = Instant.fromEpochMilliseconds(NOW - 21_600_000 + 500).toString(),
                        )
                    }
                }
            try {
                seedRound(db)
                device = Device(db, timed)
                device.engine.round(SyncRoundReason.PERIODIC)
                assertEquals(-21_600_000L, db.syncStateDao().get()!!.clockOffsetMs)
            } finally {
                db.close()
            }
        }

    @Test
    fun aLaterPullPageAlsoUpdatesTheClockOffset() =
        runTest {
            val db = TestDb.inMemory()
            lateinit var device: Device
            val base = InMemorySyncClient(InMemorySyncServer { NOW })
            val timed =
                object : SyncClient by base {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse = base.sync(since, changes).copy(hasMore = true, serverTime = "")

                    override suspend fun changes(
                        since: String?,
                        limit: Int,
                    ): ChangesPage {
                        device.clock.advanceBy(1.seconds)
                        return base.changes(since, limit).copy(
                            serverTime = Instant.fromEpochMilliseconds(NOW - 7_200_000 + 500).toString(),
                        )
                    }
                }
            try {
                seedRound(db)
                device = Device(db, timed)
                device.engine.round(SyncRoundReason.PERIODIC)
                assertEquals(-7_200_000L, db.syncStateDao().get()!!.clockOffsetMs)
            } finally {
                db.close()
            }
        }

    @Test
    fun diagnosticsRecordTheActualCompletedRoundAndItsReason() =
        runTest {
            val device = device("d", InMemorySyncServer { NOW })
            try {
                val report = device.engine.round(SyncRoundReason.PERIODIC)
                val runtime = device.engine.diagnosticsRuntime
                val ticket = assertNotNull(runtime.currentTicket())
                val summary = runtime.snapshot(ticket.profile).rounds.single()
                assertEquals(SyncRoundReason.PERIODIC, summary.reason)
                assertEquals(report, summary.report)
                assertEquals(NOW, summary.completedAtMs)
                assertNull(summary.failure)
            } finally {
                device.close()
            }
        }

    @Test
    fun diagnosticsKeepTheOriginalFailureWithoutItsMessageOrProblemPayload() =
        runTest {
            val failure = SyncTransportException(503, "private-problem-code", "https://secret.example/?token=secret")
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse = throw failure
                }
            val db = TestDb.inMemory()
            val activity = SyncActivityState()
            val device = Device(db, client, activity)
            try {
                db.syncStateDao().upsert(SyncStateEntity(enabled = true, nodeId = "0000000000000001"))
                assertSame(failure, assertFailsWith<SyncTransportException> { device.round() })
                val runtime = device.engine.diagnosticsRuntime
                val summary = runtime.snapshot(assertNotNull(runtime.currentTicket()).profile).rounds.single()
                assertEquals(SyncRoundFailure.TRANSPORT, summary.failure)
                assertEquals(503, summary.httpStatus)
                assertNull(summary.report)
                assertFalse(summary.toString().contains("secret"))
                assertFalse(summary.toString().contains("private-problem"))
                assertFalse(activity.active)
            } finally {
                device.close()
            }
        }

    @Test
    fun aCancelledRoundIsRecordedAsCancelledRatherThanAsAnError() =
        runTest {
            val cancelled = CancellationException("cancel requested")
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse = throw cancelled
                }
            val db = TestDb.inMemory()
            val activity = SyncActivityState()
            val device = Device(db, client, activity)
            try {
                db.syncStateDao().upsert(SyncStateEntity(enabled = true, nodeId = "0000000000000001"))
                assertSame(cancelled, assertFailsWith<CancellationException> { device.round() })
                val runtime = device.engine.diagnosticsRuntime
                val snapshot = runtime.snapshot(assertNotNull(runtime.currentTicket()).profile)
                val summary = snapshot.rounds.single()
                assertEquals(SyncRoundFailure.CANCELLED, summary.failure)
                assertNull(summary.report)
                assertNull(summary.httpStatus)
                assertTrue(snapshot.inFlight.isEmpty())
                assertFalse(activity.active)
            } finally {
                device.close()
            }
        }

    @Test
    fun twoDevicesConvergeAfterOfflineEdits() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            try {
                // A subscribes to one feed, B to another, both offline.
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                b.addPodcast(syncId("0b"), "https://b.example/feed", "B")

                a.round()
                b.round()
                a.round()

                val aPodcasts =
                    a.db
                        .podcastDao()
                        .allForExport()
                        .sortedBy { it.syncId }
                val bPodcasts =
                    b.db
                        .podcastDao()
                        .allForExport()
                        .sortedBy { it.syncId }
                assertEquals(aPodcasts.map { it.syncId }, bPodcasts.map { it.syncId })
                assertEquals(2, aPodcasts.size)

                // A plays an episode with an enclosure hint; B stubs it and sees the state.
                val aPodcast = aPodcasts.first { it.syncId == syncId("0a") }
                val aEpisode =
                    a.addEpisode(
                        aPodcast.id,
                        "g:one",
                        enclosureUrl = "https://cdn.example.com/one.mp3",
                    )
                a.setPosition(aEpisode, 1_000L)
                a.round()
                b.round()

                val bPodcast = b.db.podcastDao().bySyncId(syncId("0a"))!!
                val bEpisode = b.db.episodeDao().byIdentityKey(bPodcast.id, "g:one")!!
                assertEquals(
                    1_000L,
                    b.db
                        .positionDao()
                        .byEpisode(bEpisode.id)
                        ?.positionMs,
                )

                a.markPlayed(aEpisode)
                a.round()
                b.round()
                assertEquals(
                    a.db
                        .episodeStateDao()
                        .byEpisode(aEpisode)
                        ?.playedAt,
                    b.db
                        .episodeStateDao()
                        .byEpisode(bEpisode.id)
                        ?.playedAt,
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aGroupAndMembershipConverge() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            try {
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                a.addGroup(syncId("07"), "News")
                a.round()
                b.round()
                b.addMember(syncId("07"), syncId("0a"))
                b.round()
                a.round()

                val aGroup = a.db.groupDao().groupByUuid(syncId("07"))
                val bGroup = b.db.groupDao().groupByUuid(syncId("07"))
                assertEquals("News", aGroup?.name)
                assertEquals("News", bGroup?.name)
                assertEquals(
                    1,
                    a.db
                        .groupDao()
                        .membersOf(aGroup!!.id)
                        .size,
                )
                assertEquals(
                    1,
                    b.db
                        .groupDao()
                        .membersOf(bGroup!!.id)
                        .size,
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aRemoteUnsubscribeAndGroupDeleteBelowTheThresholdApply() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            try {
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                a.addPodcast(syncId("0b"), "https://b.example/feed", "B")
                a.addGroup(syncId("07"), "News")
                a.addGroup(syncId("08"), "Other")
                a.addMember(syncId("08"), syncId("0b"))
                a.round()
                b.round()

                // A unsubscribes one podcast and deletes one group — below every threshold.
                a.db.withWriteTransaction {
                    a.db.podcastDao().deleteCascade(
                        a.db
                            .podcastDao()
                            .bySyncId(syncId("0a"))!!
                            .id,
                        NOW,
                    )
                    a.db.groupDao().deleteGroup(
                        a.db
                            .groupDao()
                            .groupByUuid(syncId("07"))!!
                            .id,
                    )
                }
                // The group deletion pushes once 05's 10-s undo window has passed.
                a.clock.advanceBy(11.seconds)
                a.round()
                val report = b.round()

                assertEquals(
                    0,
                    report.held,
                    "a below-threshold batch applies — nothing was held",
                )
                assertNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "the below-threshold unsubscribe applies",
                )
                assertNotNull(b.db.podcastDao().bySyncId(syncId("0b")))
                assertNull(
                    b.db.groupDao().groupByUuid(syncId("07")),
                    "the below-threshold group delete applies",
                )
                val other = b.db.groupDao().groupByUuid(syncId("08"))
                assertNotNull(other, "an unrelated group is untouched")
                assertEquals(
                    1,
                    b.db
                        .groupDao()
                        .membersOf(other.id)
                        .size,
                )
                assertTrue(
                    b.db
                        .syncHeldDao()
                        .all()
                        .isEmpty(),
                    "no provisional or held row remains",
                )
                assertTrue(
                    b.db
                        .syncOutboxDao()
                        .rows()
                        .isEmpty(),
                    "applied removals never re-capture",
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun fourRemoteRemovalsOfFifteenStayHeldDespiteRemoteAdds() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            try {
                // The rid must stay a hex UUID: `syncId` pads the name, so only 0-9a-f is
                // safe — anything else drops the whole change at `RecordId.fromRid`.
                repeat(15) { i ->
                    a.addPodcast(syncId("a$i"), "https://a.example/$i", "A$i")
                }
                a.round()
                b.round()

                // A unsubscribes 4 of the 15 and adds 10 more in the same push. The removals
                // are 4/15 > 20 % of the library B starts the round with — the pull's own
                // adds must not dilute the denominator (10 Mass-change guard 1).
                val removed =
                    a.db
                        .podcastDao()
                        .allForExport()
                        .take(4)
                        .map { it.syncId }
                a.db.withWriteTransaction {
                    removed.forEach { rid ->
                        a.db
                            .podcastDao()
                            .deleteCascade(
                                a.db
                                    .podcastDao()
                                    .bySyncId(rid)!!
                                    .id,
                                NOW,
                            )
                    }
                }
                repeat(10) { i ->
                    a.addPodcast(syncId("e$i"), "https://e.example/$i", "E$i")
                }
                a.round()
                val report = b.round()

                assertEquals(
                    4,
                    report.held,
                    "the held batch reports its removals exactly once",
                )
                val held =
                    b.db
                        .syncHeldDao()
                        .all()
                        .single()
                val batch = MassChangeGuard.heldBatch(held.batch)
                assertNotNull(batch, "4/15 removals hold despite the pull's ten adds")
                assertEquals(4, batch.podcasts.size)
                removed.forEach { rid ->
                    assertNotNull(b.db.podcastDao().bySyncId(rid), "a held removal never applies")
                }
                assertEquals(
                    25,
                    b.db
                        .podcastDao()
                        .allForExport()
                        .size,
                    "the held four and the pulled ten all stay",
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aPausedLoadedPodcastKeepsItsDeferredRemovalAcrossRounds() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val playback = FakePlaybackSyncPort()
            val b = device("b", server, playback)
            try {
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                a.round()
                b.round()

                // The removal defers while B plays the podcast's loaded episode.
                val bPodcast = b.db.podcastDao().bySyncId(syncId("0a"))!!
                val bEpisode = b.addEpisode(bPodcast.id, "g:playing")
                playback.setActive(episodeId = bEpisode, isPlaying = true)

                a.db.withWriteTransaction {
                    a.db.podcastDao().deleteCascade(
                        a.db
                            .podcastDao()
                            .bySyncId(syncId("0a"))!!
                            .id,
                        NOW,
                    )
                }
                a.round()
                b.round()
                assertNotNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "the playing podcast's removal defers",
                )

                // 10 Scheduling runs an ordinary round on the pause boundary: the item is
                // still loaded, so an already-deferred removal of its podcast must not
                // release just because `isPlaying` dropped.
                playback.setPlaying(false)
                b.round()

                assertNotNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "the paused, still-loaded podcast keeps its deferred removal",
                )
                val row =
                    b.db
                        .syncHeldDao()
                        .all()
                        .single()
                assertEquals(HeldState.DEFERRED, MassChangeGuard.stateOf(row.batch))

                // A real stop unloads the item — the next ordinary round applies the
                // still-winning removal.
                playback.setActive(null, isPlaying = false)
                b.round()

                assertNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "after the stop's unload the removal applies",
                )
                assertTrue(
                    b.db
                        .syncHeldDao()
                        .all()
                        .isEmpty(),
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aBelowThresholdGroupDeleteClearsThePlayContext() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            try {
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                a.addGroup(syncId("07"), "News")
                a.addMember(syncId("07"), syncId("0a"))
                a.round()
                b.round()

                // B is playing from inside that group's feed context (02 play_session).
                val episode =
                    b.addEpisode(
                        b.db
                            .podcastDao()
                            .bySyncId(syncId("0a"))!!
                            .id,
                        "g:news",
                    )
                val group = b.db.groupDao().groupByUuid(syncId("07"))!!
                b.db.withWriteTransaction {
                    b.db
                        .playSessionDao()
                        .write(
                            PlaySessionEntity(
                                currentEpisodeId = episode,
                                contextType = ContextType.GROUP,
                                contextId = group.id,
                                updatedAt = NOW,
                            ),
                        )
                }

                a.db.withWriteTransaction {
                    a.db
                        .groupDao()
                        .deleteGroup(
                            a.db
                                .groupDao()
                                .groupByUuid(syncId("07"))!!
                                .id,
                        )
                }
                a.clock.advanceBy(11.seconds)
                a.round()
                b.round()

                assertNull(
                    b.db.groupDao().groupByUuid(syncId("07")),
                    "the below-threshold group delete applies",
                )
                val session = b.db.playSessionDao().get()!!
                assertNull(session.contextType, "the deleted group's context clears")
                assertNull(session.contextId)
                assertEquals(
                    episode,
                    session.currentEpisodeId,
                    "the current item keeps playing — the player is never stopped",
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aPlayingPodcastDefersItsRemoteUnsubscribe() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val playback = FakePlaybackSyncPort()
            val b = device("b", server, playback)
            try {
                a.addPodcast(syncId("0a"), "https://a.example/feed", "A")
                a.addPodcast(syncId("0b"), "https://b.example/feed", "B")
                a.round()
                b.round()

                // B is playing an episode of the podcast A is about to remove; 10 Mass-change
                // guard 4 defers the approved removal while the loaded item plays.
                val bPodcast = b.db.podcastDao().bySyncId(syncId("0a"))!!
                val bEpisode = b.addEpisode(bPodcast.id, "g:playing")
                playback.setActive(episodeId = bEpisode, isPlaying = true)

                a.db.withWriteTransaction {
                    a.db.podcastDao().deleteCascade(
                        a.db
                            .podcastDao()
                            .bySyncId(syncId("0a"))!!
                            .id,
                        NOW,
                    )
                }
                a.round()
                b.round()

                assertNotNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "the playing podcast's removal defers",
                )
                assertNotNull(b.db.podcastDao().bySyncId(syncId("0b")))
                assertEquals(
                    1,
                    b.db
                        .syncHeldDao()
                        .all()
                        .size,
                    "the deferred remainder is retained",
                )

                // A real stop unloads the item — the boundary the deferred row waits for.
                playback.setActive(null, isPlaying = false)
                b.round()
                assertNull(
                    b.db.podcastDao().bySyncId(syncId("0a")),
                    "the next round applies the deferred removal",
                )
                assertTrue(
                    b.db
                        .syncHeldDao()
                        .all()
                        .isEmpty(),
                )
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun theHasMoreDrainAdvancesTheCursor() =
        runTest {
            val calls = mutableListOf<String>()
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse =
                        SyncResponse(
                            results = emptyList(),
                            records = emptyList(),
                            cursor = "c:00000001:5",
                            hasMore = true,
                            serverTime = "",
                        )

                    override suspend fun changes(
                        since: String?,
                        limit: Int,
                    ): ChangesPage {
                        calls += since.orEmpty()
                        return ChangesPage(
                            records = emptyList(),
                            cursor = "c:00000001:9",
                            hasMore = since != "c:00000001:9",
                            serverTime = "",
                        )
                    }
                }
            val db = TestDb.inMemory()
            try {
                db.withWriteTransaction {
                    db
                        .syncStateDao()
                        .upsert(SyncStateEntity(enabled = true, nodeId = "a".padStart(16, '0'), hlc = 1L shl 16))
                }
                Device(db, client).round()
                assertEquals(listOf("c:00000001:5", "c:00000001:9"), calls)
            } finally {
                db.close()
            }
        }

    /** The history of a large library fills a hundred pages; a round that ends early looks finished. */
    @Test
    fun aRoundPullsEveryPageOfALargeLibrary() =
        runTest {
            val lastPage = 120
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse =
                        SyncResponse(emptyList(), emptyList(), "c:00000001:0", hasMore = true, serverTime = "")

                    override suspend fun changes(
                        since: String?,
                        limit: Int,
                    ): ChangesPage {
                        val page = checkNotNull(since).substringAfterLast(':').toInt() + 1
                        return ChangesPage(emptyList(), "c:00000001:$page", hasMore = page < lastPage, serverTime = "")
                    }
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                Device(db, client).round()
                assertEquals("c:00000001:$lastPage", db.syncStateDao().get()?.cursor)
            } finally {
                db.close()
            }
        }

    @Test
    fun aPullWhoseCursorStandsStillFails() =
        runTest {
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse =
                        SyncResponse(emptyList(), emptyList(), "c:00000001:5", hasMore = true, serverTime = "")

                    override suspend fun changes(
                        since: String?,
                        limit: Int,
                    ): ChangesPage = ChangesPage(emptyList(), "c:00000001:5", hasMore = true, serverTime = "")
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                assertFailsWith<IllegalStateException> { Device(db, client).round() }
            } finally {
                db.close()
            }
        }

    /**
     * 03 Subscriptions that arrive through sync: a pulled podcast is a pending row, which stays
     * empty until the next periodic refresh unless the round asks for its first fetch.
     */
    @Test
    fun aRoundRequestsTheFirstFetchOfEachPulledPodcastOnce() =
        runTest {
            val server = InMemorySyncServer { NOW }
            var requests = 0
            val a = device("a", server, requestFirstFetch = { requests++ })
            val b = device("b", server)
            try {
                a.round()
                assertEquals(0, requests, "nothing is pending yet")

                b.addPodcast(syncId("0b"), "https://b.example/feed", "B")
                b.round()
                a.round()
                assertEquals(1, requests)

                // A long first fetch leaves rows pending; later rounds must not queue it again.
                a.round()
                assertEquals(1, requests)

                b.addPodcast(syncId("0c"), "https://c.example/feed", "C")
                b.round()
                a.round()
                assertEquals(2, requests)
            } finally {
                a.close()
                b.close()
            }
        }

    /** The binding hands the engine the refresh controller; without it no feed is ever requested. */
    @Test
    fun theBoundEngineRequestsTheFirstFetchFromTheRefreshController() =
        runTest {
            val server = InMemorySyncServer { NOW }
            val a = device("a", server)
            val b = device("b", server)
            val refresh = FakeRefreshController()
            try {
                val address = FakeSyncServerAddress().apply { setServerUrl("https://sync.example") }
                val engine =
                    SyncBindings.syncEngine(
                        db = a.db,
                        client = a.client,
                        applier = a.applier,
                        playback = NoPlaybackSync,
                        clock = a.clock,
                        secrets = a.secrets,
                        flags = SyncFlags(),
                        address = address,
                        tokens = SyncTokenStore(a.secrets).apply { save("sync.example", "token") },
                        activity = SyncActivityState(),
                        gate = a.gate,
                        effects = a.effects,
                        capture = SettingsCapture(a.db, a.settingsPort, a.writeLocks) { true },
                        notices = SyncNoticeBus(),
                        adopter =
                            SessionAdopter(
                                db = a.db,
                                playback = NoPlaybackSync,
                                names = DeviceNames { null },
                                clock = a.clock,
                                secrets = a.secrets,
                                sharePasswords = { false },
                                scope = backgroundScope,
                            ),
                        merger = Provider { error("no cursor recovery in this test") },
                        identity = SyncIdentityLock(),
                        diagnosticsRuntime = SyncRuntimeDiagnostics(),
                        refresh = Provider { refresh },
                    )
                b.addPodcast(syncId("0b"), "https://b.example/feed", "B")
                b.round()

                engine.round(SyncRoundReason.SYNC_NOW)

                assertEquals(listOf("requestFirstFetch()"), refresh.calls)
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun aMalformedRecordClockDoesNotFailTheRound() =
        runTest {
            val badRecord =
                ch.lkmc.neutrodyne.sync.protocol.dto.RecordDto(
                    coll = "setting",
                    id = kotlinx.serialization.json.JsonPrimitive("theme"),
                    seq = 1,
                    by = null,
                    fields =
                        mapOf(
                            "v" to
                                ch.lkmc.neutrodyne.sync.protocol.dto.FieldValue(
                                    v = kotlinx.serialization.json.JsonPrimitive("dark"),
                                    c = "not-an-hlc",
                                ),
                        ),
                )
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse =
                        SyncResponse(
                            results = emptyList(),
                            records = listOf(badRecord),
                            cursor = "c:00000001:5",
                            hasMore = false,
                            serverTime = "",
                        )
                }
            val db = TestDb.inMemory()
            try {
                db.withWriteTransaction {
                    db
                        .syncStateDao()
                        .upsert(SyncStateEntity(enabled = true, nodeId = "a".padStart(16, '0'), hlc = 1L shl 16))
                }
                Device(db, client).round()
            } finally {
                db.close()
            }
        }

    @Test
    fun aRoundMarksSyncActivityUntilItReturns() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse {
                        gate.await()
                        return SyncResponse(emptyList(), emptyList(), "c:00000001:1", false, "")
                    }
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                val activity = SyncActivityState()
                val device = Device(db, client, activity)
                val job = launch { device.round() }
                activity.count.first { it > 0 }
                assertTrue(activity.active, "the round must mark sync active while it runs")
                gate.complete(Unit)
                job.join()
                assertEquals(0, activity.count.value, "a completed round clears the activity flag")
                assertFalse(activity.active)
            } finally {
                db.close()
            }
        }

    @Test
    fun aFailedRoundClearsSyncActivity() =
        runTest {
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse = error("client down")
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                val activity = SyncActivityState()
                val device = Device(db, client, activity)
                val result = runCatching { device.round() }
                assertTrue(result.isFailure, "the round must propagate the client failure")
                assertEquals(0, activity.count.value, "a failed round must clear the activity flag")
                assertFalse(activity.active)
            } finally {
                db.close()
            }
        }

    @Test
    fun anUnfinishedRoundShowsItsPhaseAndALaterRoundWaitsBehindIt() =
        // Real time: the rounds run on Room's own threads, so a virtual-time timeout could lapse early.
        runBlocking {
            val requested = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse {
                        requested.complete(Unit)
                        gate.await()
                        return SyncResponse(emptyList(), emptyList(), "c:00000001:1", false, "")
                    }
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                val activity = SyncActivityState()
                val device = Device(db, client, activity)
                val runtime = device.engine.diagnosticsRuntime
                // In-flight rounds are not profile-scoped, so any profile reads them.
                val anyProfile = SyncDiagnosticProfile(null, null, null, null, null, enabled = false)
                val first = launch { device.engine.round(SyncRoundReason.SSE) }
                withTimeout(10.seconds) { requested.await() }
                val running = runtime.snapshot(anyProfile).inFlight.single()
                assertEquals(SyncRoundReason.SSE, running.reason)
                assertEquals(SyncRoundPhase.REQUESTING, running.phase)

                val second = launch { device.engine.round(SyncRoundReason.SYNC_NOW) }
                val both =
                    withTimeout(10.seconds) {
                        while (runtime
                                .snapshot(anyProfile)
                                .inFlight
                                .getOrNull(1)
                                ?.phase != SyncRoundPhase.WAITING
                        ) {
                            delay(10)
                        }
                        runtime.snapshot(anyProfile).inFlight
                    }
                assertEquals(listOf(SyncRoundReason.SSE, SyncRoundReason.SYNC_NOW), both.map { it.reason })
                assertEquals(SyncRoundPhase.REQUESTING, both.first().phase)

                gate.complete(Unit)
                first.join()
                second.join()
                assertTrue(runtime.snapshot(anyProfile).inFlight.isEmpty())
                assertEquals(0, activity.count.value)
            } finally {
                db.close()
            }
        }

    @Test
    fun aCancelledRoundClearsSyncActivity() =
        runTest {
            val gate = CompletableDeferred<Unit>() // never completed; the cancel interrupts the await
            val client =
                object : SyncClient by InMemorySyncClient(InMemorySyncServer { NOW }) {
                    override suspend fun sync(
                        since: String?,
                        changes: List<ChangeDto>,
                    ): SyncResponse {
                        gate.await()
                        return SyncResponse(emptyList(), emptyList(), "c:00000001:1", false, "")
                    }
                }
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                val activity = SyncActivityState()
                val device = Device(db, client, activity)
                val job = launch { device.round() }
                activity.count.first { it > 0 }
                job.cancelAndJoin()
                assertEquals(0, activity.count.value, "a cancelled round must clear the activity flag")
                assertFalse(activity.active)
            } finally {
                db.close()
            }
        }

    @Test
    fun aRoundAppliesTheGateVerdictToTheSyncBypass() =
        runTest {
            val db = TestDb.inMemory()
            try {
                seedRound(db)
                val device = Device(db, InMemorySyncClient(InMemorySyncServer { NOW }))
                // The engine is the one boundary every round crosses: it must apply the gate's
                // live verdict before the first request, so an already-granted permission works
                // after a restart and a revocation blocks the round (10 Local-network gate 3-4).
                device.gate.setPermissionGranted(false)
                device.round()
                assertEquals(listOf(false), device.gate.results)
                device.gate.setPermissionGranted(true)
                device.round()
                assertEquals(listOf(false, true), device.gate.results)
            } finally {
                db.close()
            }
        }

    @Test
    fun aPulledSessionOffersTheRemoteEpisodePositionAndWriter() =
        runTest {
            // Match the wall time used by SQLite's session capture triggers for offer eligibility.
            val now = System.currentTimeMillis()
            val server = InMemorySyncServer { now }
            lateinit var adopter: SessionAdopter
            val a = device("a", server, onSessionApplied = { adopter.evaluate() })
            val b = device("b", server)
            try {
                adopter =
                    SessionAdopter(
                        db = a.db,
                        playback = NoPlaybackSync,
                        names = DeviceNames { if (it == syncId("d0b")) "Phone" else null },
                        clock = TestClock(now),
                        secrets = a.secrets,
                        sharePasswords = { false },
                        scope = backgroundScope,
                    )
                b.addPodcast(syncId("0b"), "https://b.example/feed", "B")
                b.round()
                a.round()

                // B plays its own episode: the session capture pushes `episode` + `context`.
                val bPodcast =
                    b.db
                        .podcastDao()
                        .bySyncId(syncId("0b"))!!
                        .id
                val bEpisode = b.addEpisode(bPodcast, "g:one", enclosureUrl = "https://cdn.example.com/one.mp3")
                b.setPosition(bEpisode, 42_000L)
                b.db.withWriteTransaction {
                    b.db.playSessionDao().ensureNow(NOW)
                    b.db
                        .playSessionDao()
                        .restoreSession(
                            currentEpisodeId = bEpisode,
                            contextType = null,
                            contextId = null,
                            contextOrder = ch.lkmc.neutrodyne.core.model.FeedOrder.NEWEST_FIRST,
                            contextFilterFlags = 0,
                            contextMediaFilter = ch.lkmc.neutrodyne.core.model.MediaFilter.ALL,
                            contextMinSortDate = null,
                            contextAnchorEpisodeId = null,
                            contextAnchorSortDate = null,
                            onlyWhenIdle = false,
                            now = NOW,
                        )
                }
                b.round()

                a.round()
                adopter.drainOffers()
                val raw = assertNotNull(SyncClockStore(a.db).get("session", "current"))
                assertEquals(syncId("d0b"), raw.by)
                val podcast = assertNotNull(a.db.podcastDao().bySyncId(syncId("0b")))
                val episode = assertNotNull(a.db.episodeDao().byIdentityKey(podcast.id, "g:one"))
                assertEquals(
                    episode.id,
                    a.db
                        .playSessionDao()
                        .get()
                        ?.currentEpisodeId,
                )
                val offer = assertNotNull(adopter.offer.value)
                assertEquals(episode.id, offer.episodeId)
                assertEquals(42_000L, offer.positionMs)
                assertEquals("Phone", offer.deviceName)
            } finally {
                a.close()
                b.close()
            }
        }

    @Test
    fun overlappingRoundsKeepTheActivityFlagUntilTheLastOneEnds() {
        val activity = SyncActivityState()
        activity.begin()
        activity.begin()
        activity.end()
        assertTrue(activity.active)
        activity.end()
        assertFalse(activity.active)
    }

    private suspend fun seedRound(db: ch.lkmc.neutrodyne.core.database.NeutrodyneDatabase) {
        db.withWriteTransaction {
            db
                .syncStateDao()
                .upsert(SyncStateEntity(enabled = true, nodeId = "a".padStart(16, '0'), hlc = 1L shl 16))
        }
    }

    internal class Device(
        val db: ch.lkmc.neutrodyne.core.database.NeutrodyneDatabase,
        val client: SyncClient,
        private val activity: SyncActivityState = SyncActivityState(),
        playback: PlaybackSyncPort = NoPlaybackSync,
        onSessionApplied: suspend () -> Unit = {},
        requestFirstFetch: () -> Unit = {},
    ) {
        val clock = TestClock(NOW)
        val secrets = FakeSecretStore()
        val gate = FakeLocalNetworkGate()
        val settingsPort = FakeSettingsSyncPort()
        val writeLocks = TestSettingsWriteCoordinator()
        val credentials = FakeCredentialCommitCoordinator()
        val effects =
            SyncApplyEffects(
                db,
                settingsPort,
                writeLocks,
                { true },
                secrets,
                credentials,
                "__absent_cache__".toPath(),
            )
        val applier =
            SyncApplier(
                db = db,
                clock = clock,
                secrets = secrets,
                settings = settingsPort,
                playback = playback,
                syncIngestHook = SyncIngestHook.None,
                channelSync =
                    object : GroupChannelSync {
                        override suspend fun sync() = Unit

                        override suspend fun onUuidChanged(
                            oldUuid: String,
                            newUuid: String,
                        ) = Unit

                        override suspend fun onDeleted(uuid: String) = Unit
                    },
                notices = SyncNoticeBus(),
                deviceNames = ClientDeviceNames { emptyList() },
                sharePasswords = { false },
                coordinator = credentials,
            )
        val engine =
            SyncEngine(
                db = db,
                client = client,
                applier = applier,
                playback = playback,
                clock = clock,
                secrets = secrets,
                sharePasswords = { false },
                address =
                    object : ch.lkmc.neutrodyne.core.domain.SyncServerAddress {
                        override suspend fun serverUrl(): String = "https://sync.example"

                        override suspend fun username(): String? = null

                        override suspend fun deviceName(): String? = null

                        override suspend fun setDeviceName(name: String?) = Outcome.Success(Unit)

                        override suspend fun shareFeedPasswords(): Boolean = false

                        override suspend fun syncPlaybackSettings(): Boolean = true

                        override suspend fun setServerUrl(url: String?) = Unit

                        override suspend fun setUsername(username: String?) = Unit

                        override suspend fun clearServerIdentity() = Outcome.Success(Unit)

                        override suspend fun setShareFeedPasswords(enabled: Boolean) = Outcome.Success(Unit)

                        override suspend fun setSyncPlaybackSettings(enabled: Boolean) = Outcome.Success(Unit)
                    },
                tokens = SyncTokenStore(FakeSecretStore()).apply { runBlocking { save("sync.example", "token") } },
                activity = activity,
                gate = gate,
                effects = effects,
                capture = SettingsCapture(db, settingsPort, writeLocks) { true },
                notices = SyncNoticeBus(),
                onSessionApplied = onSessionApplied,
                requestFirstFetch = requestFirstFetch,
            )

        suspend fun round() = engine.round(SyncRoundReason.SYNC_NOW)

        suspend fun addPodcast(
            syncId: String,
            feedUrl: String,
            title: String,
        ) {
            db.withWriteTransaction {
                db
                    .podcastDao()
                    .insertPodcast(podcastEntity(syncId = syncId, feedUrl = feedUrl, feedKey = feedUrl, title = title))
            }
        }

        suspend fun addEpisode(
            podcastId: Long,
            key: String,
            enclosureUrl: String? = null,
        ): Long =
            db
                .ingestDao()
                .insertEpisodes(
                    listOf(
                        episodeEntity(podcastId = podcastId, identityKey = key).let { episode ->
                            if (enclosureUrl == null) episode else episode.copy(enclosureUrl = enclosureUrl)
                        },
                    ),
                ).single()

        suspend fun setPosition(
            episodeId: Long,
            positionMs: Long,
        ) {
            db.withWriteTransaction {
                db
                    .positionDao()
                    .upsert(
                        ch.lkmc.neutrodyne.core.database.EpisodePositionEntity(
                            episodeId = episodeId,
                            positionMs = positionMs,
                            positionSource = ch.lkmc.neutrodyne.core.model.PositionSource.STREAM,
                            updatedAt = NOW,
                        ),
                    )
            }
        }

        suspend fun markPlayed(episodeId: Long) {
            db.withWriteTransaction {
                db.episodeStateDao().ensure(
                    ch.lkmc.neutrodyne.core.database
                        .EpisodeStateEntity(episodeId, updatedAt = 1),
                )
                db.episodeStateDao().markPlayed(listOf(episodeId), NOW)
            }
        }

        suspend fun addGroup(
            uuid: String,
            name: String,
        ) {
            db.withWriteTransaction {
                db
                    .groupDao()
                    .insert(groupEntity(uuid = uuid, name = name, orderKey = "a0"))
            }
        }

        suspend fun addMember(
            groupUuid: String,
            podcastSyncId: String,
        ) {
            db.withWriteTransaction {
                val group = db.groupDao().groupByUuid(groupUuid) ?: return@withWriteTransaction Unit
                val podcast = db.podcastDao().bySyncId(podcastSyncId) ?: return@withWriteTransaction Unit
                db.groupDao().insertMember(memberEntity(groupId = group.id, podcastId = podcast.id, orderKey = "a0"))
            }
        }

        fun close() = db.close()
    }

    private suspend fun device(
        name: String,
        server: InMemorySyncServer,
        playback: PlaybackSyncPort = NoPlaybackSync,
        onSessionApplied: suspend () -> Unit = {},
        requestFirstFetch: () -> Unit = {},
    ): Device {
        val db = TestDb.inMemory()
        val deviceId = syncId("d0$name")
        db.withWriteTransaction {
            db
                .syncStateDao()
                .upsert(
                    SyncStateEntity(
                        enabled = true,
                        nodeId = name.padStart(16, '0'),
                        deviceId = deviceId,
                        linkedAt = NOW,
                        hlc = 1L shl 16,
                    ),
                )
        }
        return Device(
            db,
            InMemorySyncClient(server, deviceId),
            playback = playback,
            onSessionApplied = onSessionApplied,
            requestFirstFetch = requestFirstFetch,
        )
    }

    private fun syncId(name: String): String = "00000000-0000-4000-8000-${name.padStart(12, '0')}"
}

/** The MS0 in-memory server behind the [SyncClient] surface, for engine tests. */
internal class InMemorySyncClient(
    private val server: InMemorySyncServer,
    private val deviceId: String? = null,
) : SyncClient {
    override suspend fun discover(baseUrl: String): DiscoveryDocument = unsupported()

    override suspend fun login(
        baseUrl: String,
        username: String,
        password: String,
        device: DeviceInfoDto,
    ): TokenResponse = unsupported()

    override suspend fun redeemInvite(
        baseUrl: String,
        code: String,
        device: DeviceInfoDto,
    ): TokenResponse = unsupported()

    override suspend fun linkStart(
        baseUrl: String,
        device: DeviceInfoDto,
    ): LinkStartResponse = unsupported()

    override suspend fun linkToken(
        baseUrl: String,
        deviceCode: String,
    ): TokenResponse = unsupported()

    override suspend fun linkApprove(
        baseUrl: String,
        token: String,
        userCode: String,
    ): LinkApproveResponse = unsupported()

    override suspend fun linkConfirm(
        baseUrl: String,
        token: String,
        userCode: String,
        approve: Boolean,
    ) = unsupported()

    override suspend fun logout() = unsupported()

    override suspend fun devices(): List<DeviceDto> = unsupported()

    override suspend fun renameDevice(
        deviceId: String,
        name: String,
    ): DeviceDto = unsupported()

    override suspend fun revokeDevice(deviceId: String) = unsupported()

    override suspend fun account(): AccountSummary = unsupported()

    override suspend fun sync(
        since: String?,
        changes: List<ChangeDto>,
    ): SyncResponse {
        val results =
            changes.map { change ->
                when (val validated = ProtocolValidation.change(change)) {
                    is ValidatedChange.Write -> {
                        server.push(SyncAddress(validated.state.coll, validated.id), validated.state, deviceId)
                        ChangeResultDto(0, "applied")
                    }

                    is ValidatedChange.Rekey -> {
                        server.rekey(validated.from, validated.to)
                        ChangeResultDto(0, "merged")
                    }
                }
            }
        val page = server.page(since, ProtocolLimits.MAX_RECORDS)
        return SyncResponse(
            results = results.mapIndexed { index, result -> result.copy(i = index) },
            records = page.records.map { it.state.toDto(it.address.id, it.seq, it.by) },
            cursor = page.cursor,
            hasMore = page.hasMore,
            serverTime = "",
        )
    }

    override suspend fun changes(
        since: String?,
        limit: Int,
    ): ChangesPage {
        val page = server.page(since, limit)
        return ChangesPage(
            records = page.records.map { it.state.toDto(it.address.id, it.seq, it.by) },
            cursor = page.cursor,
            hasMore = page.hasMore,
            serverTime = "",
        )
    }

    override suspend fun reset(
        confirm: String,
        mode: String,
        beforeCursor: String?,
    ): AccountSummary = unsupported()

    private fun unsupported(): Nothing = throw UnsupportedOperationException()
}
