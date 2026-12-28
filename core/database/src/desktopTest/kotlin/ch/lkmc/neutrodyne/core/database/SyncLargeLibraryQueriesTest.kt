// SPDX-License-Identifier: Unlicense

package ch.lkmc.neutrodyne.core.database

import androidx.room3.useReaderConnection
import ch.lkmc.neutrodyne.core.testing.database.TestDb
import ch.lkmc.neutrodyne.core.testing.database.episodeEntity
import ch.lkmc.neutrodyne.core.testing.database.podcastEntity
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 10's reads over a table that holds one row for each episode ever played: bounded and indexed. */
class SyncLargeLibraryQueriesTest {
    private val db = TestDb.inMemory()

    @AfterTest
    fun tearDown() = db.close()

    @Test
    fun clockPagesCoverEveryCollectionInKeyOrder() =
        runTest {
            val keys =
                listOf("episode", "member", "podcast")
                    .flatMap { coll -> listOf("b", "a", "A", "a:1", "é", "0").map { SyncClockKey(coll, it) } }
            for (key in keys) db.syncClockDao().upsert(SyncClockEntity(key.coll, key.rid, "{${key.rid}}"))
            val expected = keys.sortedWith(compareBy({ it.coll }, { it.rid }))

            for (limit in listOf(1, 4, 6, 100)) {
                assertEquals(expected, pages(limit) { coll, rid -> db.syncClockDao().keysAfter(coll, rid, limit) })
                val rows =
                    pages(limit) { coll, rid ->
                        db.syncClockDao().rowsAfter(coll, rid, limit).map {
                            assertEquals("{${it.rid}}", it.clocks)
                            SyncClockKey(it.coll, it.rid)
                        }
                    }
                assertEquals(expected, rows)
            }
        }

    /** Each page seeks to its key: a scan would read the whole table again for every page. */
    @Test
    fun aClockPageSeeksToItsKey() =
        runTest {
            val plan =
                db.useReaderConnection { connection ->
                    connection.usePrepared(
                        "EXPLAIN QUERY PLAN SELECT * FROM sync_clock WHERE (coll, rid) > ('episode', 'a')" +
                            " ORDER BY coll, rid LIMIT 500",
                    ) { statement -> buildList { while (statement.step()) add(statement.getText(3)) } }
                }

            assertTrue("(coll,rid)>" in plan.single(), plan.toString())
        }

    @Test
    fun theStartUpRetryTakesOnlyPodcastsThatParkedRowsCanMatch() =
        runTest {
            val neverFetched = podcast(1)
            val emptyFeed = podcast(2, lastAttemptAt = 5L)
            val withEpisodes = podcast(3)
            val nothingParked = podcast(4, lastAttemptAt = 5L)
            val onlyStubs = podcast(5)
            db.ingestDao().insertEpisodes(listOf(withEpisodes, nothingParked).map { episodeEntity(podcastId = it.id) })
            db.episodeDao().insertStub(episodeEntity(podcastId = onlyStubs.id).copy(inFeed = false))
            for (syncId in listOf(neverFetched, emptyFeed, withEpisodes, onlyStubs).map { it.syncId } + syncId(9)) {
                repeat(2) { park(syncId, "g:$it") }
            }

            assertEquals(listOf(emptyFeed.syncId, withEpisodes.syncId), db.syncParkedDao().podcastsToRetry())
        }

    @Test
    fun parkedKeysNameTheirRows() =
        runTest {
            val first = park(syncId(1), "@member:one")
            val second = park(syncId(1), "g:one")
            val third = park(syncId(2), "@member:one")

            assertEquals(
                listOf(first, second, third),
                db
                    .syncParkedDao()
                    .keys()
                    .map { it.id }
                    .sorted(),
            )
            assertEquals(
                listOf(SyncParkedKey(first, syncId(1), "@member:one"), SyncParkedKey(second, syncId(1), "g:one")),
                db.syncParkedDao().keysOf(syncId(1)).sortedBy { it.id },
            )
            assertEquals(listOf(first, third), db.syncParkedDao().withIdentityKey("@member:one").map { it.id })
        }

    private suspend fun pages(
        limit: Int,
        read: suspend (String, String) -> List<SyncClockKey>,
    ): List<SyncClockKey> =
        buildList {
            while (true) {
                val page = read(lastOrNull()?.coll.orEmpty(), lastOrNull()?.rid.orEmpty())
                if (page.isEmpty()) break
                assertTrue(page.size <= limit)
                addAll(page)
            }
        }

    private suspend fun podcast(
        number: Int,
        lastAttemptAt: Long? = null,
    ): PodcastEntity {
        val url = "https://example.com/$number"
        val id =
            db.podcastDao().insertPodcast(
                podcastEntity(
                    syncId = syncId(number),
                    feedUrl = url,
                    feedKey = url,
                ).copy(lastAttemptAt = lastAttemptAt),
            )
        return checkNotNull(db.podcastDao().byId(id))
    }

    private suspend fun park(
        podcastSyncId: String,
        identityKey: String,
    ): Long =
        db.syncParkedDao().park(
            SyncParkedEntity(podcastSyncId = podcastSyncId, identityKey = identityKey, record = "{}", receivedAt = 0L),
        )

    private fun syncId(number: Int): String = "00000000-0000-4000-8000-${number.toString().padStart(12, '0')}"
}
