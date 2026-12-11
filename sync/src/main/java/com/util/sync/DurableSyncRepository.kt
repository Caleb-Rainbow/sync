package com.util.sync

import com.util.ktor.model.ResultModel

/** 读取时的数据库版本，不能用秒精度时间戳代替。 */
data class PendingSyncItem<T>(val revision: Long, val value: T, val pending: Boolean = true)
data class PendingSyncCursor(val revision: Long, val recordId: Long)
data class SyncConfirmation<T>(val original: PendingSyncItem<T>, val uploaded: T)
data class RemoteSyncChange<T>(val original: PendingSyncItem<T>?, val value: T)

/** 单条缺附件，保留原记录，有附件后可在下一轮重试。 */
class MissingSyncAttachmentException(message: String) : Exception(message)

/** 服务端完整响应已校验，实体逐页读取，生命周期由仓库管理。 */
interface RemoteSyncSnapshot<T> {
    suspend fun nextPage(limit: Int): List<T>
}

/** 可选能力：旧宿主仍使用原协议；实现方必须把确认与条件回写放在同一数据库事务。 */
interface DurableSyncRepository<T : SyncableEntity> : SyncRepository<T> {
    suspend fun beginSyncScope(option: SyncOption): String
    fun isSyncScopeCurrent(scope: String): Boolean
    suspend fun pendingPage(scope: String, limit: Int): List<PendingSyncItem<T>>
    /** 按 (revision, recordId) 排序读取游标之后的待传记录。null 表示仓库不支持跳过缺附件记录。 */
    suspend fun pendingPageAfter(scope: String, limit: Int, cursor: PendingSyncCursor): List<PendingSyncItem<T>>? = null
    suspend fun currentSyncItem(id: Long): PendingSyncItem<T>?
    suspend fun currentSyncItems(ids: List<Long>): List<PendingSyncItem<T>> = ids.mapNotNull { currentSyncItem(it) }
    suspend fun confirmUploaded(scope: String, items: List<SyncConfirmation<T>>): Set<Long>
    suspend fun markPending(scope: String, item: PendingSyncItem<T>): Boolean
    suspend fun acceptRemote(scope: String, original: PendingSyncItem<T>?, updated: T): Boolean
    suspend fun acceptRemotePage(scope: String, changes: List<RemoteSyncChange<T>>): Set<Long> =
        changes.filter { acceptRemote(scope, it.original, it.value) }.mapTo(mutableSetOf()) { it.value.id }
    suspend fun markPendingPage(scope: String, items: List<PendingSyncItem<T>>): Boolean = items.all { markPending(scope,it) }
    suspend fun sendPendingPage(scope: String, data: List<T>): ResultModel<String>
    suspend fun downloadSince(scope: String, fallback: String): String
    suspend fun saveDownloadTime(scope: String, time: String)
    suspend fun withRemoteSnapshot(scope: String, since: String, block: suspend (RemoteSyncSnapshot<T>) -> Unit)
    suspend fun replaceRemoteSnapshot(scope: String, snapshot: RemoteSyncSnapshot<T>, limit: Int, transform: suspend (T) -> T)
}
