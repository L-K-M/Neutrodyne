// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.sync.impl

import androidx.room3.withWriteTransaction
import ch.lkmc.neutrodyne.core.common.AppDirs
import ch.lkmc.neutrodyne.core.common.Outcome
import ch.lkmc.neutrodyne.core.common.StoragePaths
import ch.lkmc.neutrodyne.core.database.SyncStateEntity
import ch.lkmc.neutrodyne.core.domain.BackupError
import ch.lkmc.neutrodyne.core.domain.LibraryMerger
import ch.lkmc.neutrodyne.core.model.MergePolicy
import ch.lkmc.neutrodyne.core.model.MergeSummary
import ch.lkmc.neutrodyne.core.model.MergedRecord
import ch.lkmc.neutrodyne.core.testing.database.TestDb
import ch.lkmc.neutrodyne.core.testing.sync.InMemorySyncServer
import ch.lkmc.neutrodyne.feeds.backup.BackupCodec
import ch.lkmc.neutrodyne.sync.api.FirstLinkChoice
import ch.lkmc.neutrodyne.sync.protocol.Hlc
import ch.lkmc.neutrodyne.sync.protocol.NodeId
import ch.lkmc.neutrodyne.sync.protocol.SyncJson
import ch.lkmc.neutrodyne.sync.protocol.dto.ChangesPage
import ch.lkmc.neutrodyne.sync.protocol.dto.FieldValue
import ch.lkmc.neutrodyne.sync.protocol.dto.MatchHints
import ch.lkmc.neutrodyne.sync.protocol.dto.RecordDto
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 10 Merge step 1's bound: a new device adopts an account whose [EPISODES] episode records do not
 * fit into this task's 128 MB heap. None of its feeds is fetched yet, so every record is parked,
 * the most a first link ever holds on to. The server's pages are generated as they are asked for.
 */
class FirstLinkScaleTest {
    private val root = createTempDirectory("nd-first-link-scale")
    private val db = TestDb.inMemory()

    @AfterTest
    fun tearDown() {
        db.close()
        root.toFile().deleteRecursively()
    }

    @Test
    fun aNewDeviceAdoptsALibraryLargerThanItsHeap() =
        runBlocking {
            assertTrue(
                Runtime.getRuntime().maxMemory() <= 128L * 1024 * 1024,
                "FirstLinkScaleTest must run under the capped mutationTest heap",
            )
            db.withWriteTransaction {
                db.syncStateDao().upsert(SyncStateEntity(deviceId = "device-1", nodeId = "0000000000000001"))
            }
            val client = GeneratedLibraryClient()
            val device = SyncEngineTest.Device(db, client)
            val merger =
                FirstLinkMerger(
                    db = db,
                    client = client,
                    applier = device.applier,
                    engine = device.engine,
                    libraryMerger = NothingMatches,
                    storagePaths = StoragePaths(AppDirs(root, root, root.resolve("cache"), root, root, root)),
                    effects = device.effects,
                    clock = device.clock,
                    activity = SyncActivityState(),
                    secrets = device.secrets,
                    coordinator = device.credentials,
                )

            assertEquals(FirstLinkResult.Completed(PODCASTS + EPISODES), merger.merge(FirstLinkChoice.USE_SERVER))

            assertEquals(PODCASTS + EPISODES, db.syncClockDao().count())
            assertEquals(EPISODES, db.syncParkedDao().count())
            // The parked rows are the server's records, each under its own identity.
            for (index in listOf(0, EPISODES / 2, EPISODES - 1)) {
                val sent = episodeRecord(index)
                val row = db.syncParkedDao().withIdentityKey(episodeKey(index)).single()
                assertEquals(podcastSyncId(index % PODCASTS), row.podcastSyncId)
                assertEquals(sent, SyncJson.decodeFromString<RecordDto>(row.record))
            }
        }

    /** Serves the podcasts and then the episodes, a page at a time from the index in the cursor. */
    private class GeneratedLibraryClient : SyncClient by InMemorySyncClient(InMemorySyncServer { 0L }) {
        override suspend fun changes(
            since: String?,
            limit: Int,
        ): ChangesPage {
            val from = since?.toInt() ?: 0
            val until = minOf(from + limit, PODCASTS + EPISODES)
            return ChangesPage(
                records =
                    (from until until).map {
                        if (it <
                            PODCASTS
                        ) {
                            podcastRecord(it)
                        } else {
                            episodeRecord(it - PODCASTS)
                        }
                    },
                cursor = until.toString(),
                hasMore = until < PODCASTS + EPISODES,
                serverTime = "",
            )
        }
    }

    /** 05's port on a device without episodes: it reads the staged lines and matches none. */
    private object NothingMatches : LibraryMerger {
        override suspend fun mergeStaged(
            stagingDir: String,
            policy: MergePolicy,
            onUnmatched: suspend (podcastSyncId: String, identityKey: String) -> Unit,
            progress: (done: Int, total: Int) -> Unit,
            onApplied: (suspend (MergedRecord) -> Unit)?,
        ): Outcome<MergeSummary, BackupError> {
            val source = FileSystem.SYSTEM.source(stagingDir.toPath() / BackupCodec.ENTRY_EPISODES)
            BackupCodec(BackupCodec.Mode.STAGING).episodeLines(source).use { lines ->
                for (line in lines) onUnmatched(podcastSyncId(line.p.substringAfterLast('/').toInt()), line.k)
            }
            return Outcome.Success(MergeSummary(0, 0, 0, 0, 0, 0, 0, 0))
        }
    }

    private companion object {
        const val PODCASTS = 400
        const val EPISODES = 100_000
        val clock = Hlc.of(1_790_000_000_000L, 1, NodeId("0000000000000002")).toString()

        fun podcastSyncId(podcast: Int): String = "00000000-0000-4000-8000-${podcast.toString().padStart(12, '0')}"

        fun episodeKey(index: Int): String = "g:https://example.com/episodes/$index"

        fun podcastRecord(podcast: Int): RecordDto =
            RecordDto(
                coll = "podcast",
                id = JsonPrimitive(podcastSyncId(podcast)),
                seq = podcast.toLong(),
                by = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                fields =
                    mapOf(
                        "feedUrl" to FieldValue(JsonPrimitive("https://example.com/feed/$podcast"), clock),
                        "subscribed" to FieldValue(JsonPrimitive(true), clock),
                        "title" to FieldValue(JsonPrimitive("Podcast $podcast"), clock),
                    ),
            )

        fun episodeRecord(index: Int): RecordDto =
            RecordDto(
                coll = "episode",
                id =
                    buildJsonObject {
                        put("p", podcastSyncId(index % PODCASTS))
                        put("k", episodeKey(index))
                    },
                seq = (PODCASTS + index).toLong(),
                by = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
                fields =
                    mapOf(
                        "played" to FieldValue(JsonPrimitive(true), clock),
                        "playedAt" to FieldValue(JsonPrimitive(1_780_000_000_000L + index), clock),
                        "playCount" to FieldValue(JsonPrimitive(1), clock),
                        "lastPlayedAt" to FieldValue(JsonPrimitive(1_780_000_000_000L + index), clock),
                    ),
                match =
                    MatchHints(
                        guid = "https://example.com/episodes/$index",
                        enc = "https://media.example.com/audio/$index/episode-with-a-usual-file-name.mp3",
                        title = "Episode $index with a title of the usual length for a podcast",
                        date = "2026-03-01T06:00:00Z",
                    ),
                matchClocks = mapOf("guid" to clock, "enc" to clock, "title" to clock, "date" to clock),
            )
    }
}
