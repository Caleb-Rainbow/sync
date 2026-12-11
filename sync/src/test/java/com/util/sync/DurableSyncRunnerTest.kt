package com.util.sync

import com.util.ktor.model.ResultModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DurableSyncRunnerTest {
    data class Row(override val id: Long, val value: String = "old", override val updateTime: String = "2026-10-28 08:00:00",
        override val isDelete: Boolean = false) : SyncableEntity {
        override val officeId: Int? = 1
        override val canteenId: Int? = 1
        override val deviceNumber = "test"
        override val createTime = "2020-01-01 00:00:00"
        override fun getPhotoPath(): String? = null
    }
    class Repo : DurableSyncRepository<Row> {
        val rows = sortedMapOf<Long, PendingSyncItem<Row>>()
        val received = mutableListOf<Row>()
        var calls = 0
        var maxPage = 0
        var failCall = -1
        var scope = "one"
        var afterSend: () -> Unit = {}
        var remote: List<Row> = emptyList()
        var downloadTime = ""
        fun write(row: Row) { rows[row.id] = PendingSyncItem((rows[row.id]?.revision ?: 0) + 1, row) }
        override suspend fun beginSyncScope(option: SyncOption) = scope
        override fun isSyncScopeCurrent(scope: String) = scope == this.scope
        override suspend fun pendingPage(scope: String, limit: Int) = rows.values.filter { it.pending }.take(limit).also { maxPage = maxOf(maxPage, it.size) }
        override suspend fun pendingPageAfter(scope: String, limit: Int, cursor: PendingSyncCursor) =
            rows.values.filter { it.pending &&
                (it.revision > cursor.revision || it.revision == cursor.revision && it.value.id > cursor.recordId) }
                .sortedWith(compareBy({ it.revision }, { it.value.id })).take(limit)
        override suspend fun currentSyncItem(id: Long) = rows[id]
        override suspend fun confirmUploaded(scope: String, items: List<SyncConfirmation<Row>>): Set<Long> {
            val result = mutableSetOf<Long>()
            for (item in items) if (rows[item.original.value.id] == item.original) {
                rows[item.uploaded.id] = item.original.copy(value = item.uploaded, pending = false)
                result.add(item.uploaded.id)
            }
            return result
        }
        override suspend fun markPending(scope: String, item: PendingSyncItem<Row>): Boolean {
            if (rows[item.value.id] != item) return false
            rows[item.value.id] = item.copy(pending = true); return true
        }
        override suspend fun acceptRemote(scope: String, original: PendingSyncItem<Row>?, updated: Row): Boolean {
            if (rows[updated.id] != original) return false
            rows[updated.id] = PendingSyncItem((original?.revision ?: 0) + 1, updated, false); return true
        }
        override suspend fun sendPendingPage(scope: String, data: List<Row>): ResultModel<String> {
            calls++
            if (calls == failCall) return ResultModel.error("offline")
            received.addAll(data); afterSend(); return ResultModel.success("ok")
        }
        override suspend fun downloadSince(scope: String, fallback: String) = downloadTime.ifEmpty { fallback }
        override suspend fun saveDownloadTime(scope: String, time: String) { downloadTime = time }
        override suspend fun withRemoteSnapshot(scope: String, since: String, block: suspend (RemoteSyncSnapshot<Row>) -> Unit) {
            var offset = 0
            block(object : RemoteSyncSnapshot<Row> {
                override suspend fun nextPage(limit: Int) = remote.drop(offset).take(limit).also { offset += it.size }
            })
        }
        override suspend fun replaceRemoteSnapshot(scope: String, snapshot: RemoteSyncSnapshot<Row>, limit: Int, transform: suspend (Row) -> Row) {
            rows.clear()
            while (true) {
                val page = snapshot.nextPage(limit); if (page.isEmpty()) break
                page.forEach { val value = transform(it); rows[value.id] = PendingSyncItem(1, value, false) }
            }
        }
        // 持久路径绝不能退回整表读取或整表 ID/对象集合。
        override suspend fun localGetAfterUpdateTimeBatch(lastSyncTime: String): List<Row> = error("unbounded read")
        override suspend fun localGetAfterUpdateTime(lastSyncTime: String): List<Long> = error("unbounded IDs")
        override suspend fun remoteGetAfterUpdateTimeBatch(lastSyncTime: String): ResultModel<List<Row>> = error("unbounded remote")
        override suspend fun remoteGetAfterUpdateTime(lastSyncTime: String): ResultModel<List<Long>> = error("unbounded remote IDs")
        override suspend fun remoteGetById(id: Long): ResultModel<Row> = error("N+1 remote")
        override suspend fun localGetById(id: Long) = rows[id]?.value
        override suspend fun remoteBatchUpsert(data: List<Row>): ResultModel<String> = error("wrong upload path")
        override suspend fun localBatchUpsert(data: List<Row>) { data.forEach(::write) }
        override suspend fun localDeleteAll() { rows.clear() }
        override suspend fun localDeleteAllExcept(retainedIds: Set<Long>) { rows.keys.retainAll(retainedIds) }
    }
    private suspend fun run(repo: Repo, option: SyncOption = SyncOption.DEVICE_UPLOAD, overwrite: Boolean = false,
        prepare: suspend (Row) -> Row = { it }) = DurableSyncRunner(repo, prepare, { it }).run(option, overwrite,
        "1970-01-01 08:00:00", "2026-10-28 09:00:00", 150)

    @Test fun identicalSecondsAndOldTimestampsDoNotOmitAnyId() = runBlocking {
        val repo = Repo(); (30_000L downTo 1).forEach { repo.write(Row(it)) }
        run(repo)
        assertEquals((1L..30_000L).toSet(), repo.received.map { it.id }.toSet())
        assertEquals(30_000, repo.received.size)
        assertTrue(repo.rows.values.none { it.pending }); assertEquals(150, repo.maxPage)
        run(repo); assertEquals(30_000, repo.received.size)
        repo.write(Row(0, updateTime = "2000-01-01 00:00:00")); run(repo)
        assertEquals(0L, repo.received.last().id)
    }
    @Test fun firstFailureStopsAndRestartOnlyRetriesUnconfirmedPages() = runBlocking {
        val repo = Repo(); (1L..501).forEach { repo.write(Row(it)) }; repo.failCall = 2
        assertTrue(runCatching { run(repo) }.isFailure)
        assertEquals(2, repo.calls); assertEquals(150, repo.received.size)
        repo.failCall = -1; run(repo)
        assertEquals(501, repo.received.size); assertEquals(501, repo.received.map { it.id }.toSet().size)
    }
    @Test fun sameSecondMutationDuringUploadRemainsPendingAndLatestValueIsSent() = runBlocking {
        val repo = Repo(); repo.write(Row(1)); repo.write(Row(2))
        repo.afterSend = { repo.afterSend = {}; repo.write(Row(1, "edited")) }
        assertTrue(runCatching { run(repo) }.isFailure)
        assertTrue(repo.rows.getValue(1).pending); assertFalse(repo.rows.getValue(2).pending)
        run(repo)
        assertEquals("edited", repo.received.last { it.id == 1L }.value)
        assertEquals(1, repo.received.count { it.id == 2L })
    }
    @Test fun changedTargetAndCancellationNeverAcknowledgeOldWork() = runBlocking {
        val repo = Repo(); repo.write(Row(1)); repo.afterSend = { repo.scope = "two" }
        assertTrue(runCatching { run(repo) }.isFailure); assertTrue(repo.rows.getValue(1).pending)
        repo.afterSend = { throw CancellationException("cancel") }
        assertTrue(runCatching { run(repo) }.exceptionOrNull() is CancellationException)
        assertTrue(repo.rows.getValue(1).pending)
    }
    @Test fun preparationFailureDoesNotDropBadRowsOrReplayConfirmedGoodRows() = runBlocking {
        val repo = Repo(); repo.write(Row(1)); repo.write(Row(2, isDelete = true))
        assertTrue(runCatching { run(repo, prepare = { if (it.id == 1L) error("missing image") else it }) }.isFailure)
        assertTrue(repo.rows.getValue(1).pending); assertFalse(repo.rows.getValue(2).pending)
        run(repo); assertEquals(setOf(1L, 2L), repo.received.map { it.id }.toSet())
        assertEquals(1, repo.received.count { it.id == 2L })
    }
    @Test fun missingAttachmentsDoNotBlockEvenWhenTheEntireFirstPageIsMissing() = runBlocking {
        val repo = Repo()
        (1L..302L).forEach { repo.write(Row(it)) }
        val missingIds = (1L..150L).toSet() + 155L
        val outcome = run(repo, prepare = {
            if (it.id in missingIds) throw MissingSyncAttachmentException("missing image")
            it
        })
        assertEquals(DurableUploadResult(151, 151), outcome)
        assertEquals(((151L..302L).toSet() - 155L), repo.received.map { it.id }.toSet())
        assertEquals(missingIds, repo.rows.values.filter { it.pending }.map { it.value.id }.toSet())
        assertEquals(DurableUploadResult(151), run(repo))
        assertEquals(302, repo.received.size)
        assertTrue(repo.rows.values.none { it.pending })
    }
    @Test fun bidirectionalDownloadKeepsConflictRulesAndRequeuesStaleServerCopy() = runBlocking {
        val repo = Repo(); repo.write(Row(1)); repo.write(Row(2))
        repo.rows[2] = repo.rows.getValue(2).copy(pending = false)
        repo.remote = listOf(Row(1, "server", "2026-10-28 08:01:00"), Row(2, "stale", "2026-10-28 07:00:00"), Row(3, "download"))
        run(repo, SyncOption.TWO_WAY_SYNC)
        assertEquals("server", repo.rows.getValue(1).value.value)
        assertEquals(listOf(2L), repo.received.map { it.id })
        assertFalse(repo.rows.getValue(3).pending)
        assertEquals("2026-10-28 08:01:00", repo.downloadTime)
    }
    @Test fun explicitEmptyOverwriteClearsSnapshotButDoesNotUploadAnything() = runBlocking {
        val repo = Repo(); repo.write(Row(1)); run(repo, SyncOption.SERVER_DOWNLOAD, true)
        assertTrue(repo.rows.isEmpty()); assertEquals(0, repo.calls)
    }
    @Test fun serverMillisecondsUseAnInclusiveCanonicalSecondCursor() = runBlocking {
        val repo=Repo(); repo.remote=listOf(Row(1,"download","2026-10-28 08:01:00.999"))
        run(repo,SyncOption.SERVER_DOWNLOAD)
        assertEquals("2026-10-28 08:01:00",repo.downloadTime)
    }

    @Test fun downloadDoesNotAddTimestampValidationAndKeepsAnUncertainCursor() = runBlocking {
        val repo=Repo();repo.remote=listOf(Row(1,"legacy","legacy-time"),Row(2,"valid"))
        run(repo,SyncOption.SERVER_DOWNLOAD)
        assertEquals(setOf(1L,2L),repo.rows.keys)
        assertEquals("1970-01-01 08:00:00",repo.downloadTime)
    }
}
