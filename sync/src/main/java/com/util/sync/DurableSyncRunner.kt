package com.util.sync

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class DurableUploadResult(val confirmed: Long = 0, val missingAttachments: Long = 0)

/** 每次只保留一页。已确认页不依赖整轮游标，也不在下轮重做。 */
class DurableSyncRunner<T : SyncableEntity>(
    private val repository: DurableSyncRepository<T>,
    private val prepareUpload: suspend (T) -> T,
    private val prepareDownload: suspend (T) -> T,
    private val afterConfirmed: suspend (T, T) -> Unit = { _, _ -> },
    private val progress: (String) -> Unit = {},
) {
    suspend fun run(option: SyncOption, overwrite: Boolean, since: String, startedAt: String, requestedPageSize: Int): DurableUploadResult {
        val limit = requestedPageSize.coerceIn(1, 500)
        val scope = repository.beginSyncScope(option)
        suspend fun checkScope() {
            currentCoroutineContext().ensureActive()
            check(repository.isSyncScopeCurrent(scope)) { "同步目标或选项已变化，保留待传记录" }
        }
        checkScope()
        if (option == SyncOption.SERVER_DOWNLOAD || option == SyncOption.TWO_WAY_SYNC) {
            val downloadSince = if (overwrite) "1970-01-01 08:00:00" else repository.downloadSince(scope, since)
            var newestRemoteTime: String? = null
            var unparseableRemoteTime = false
            fun observe(row: T) {
                // 旧下载逻辑不额外拒绝新记录/单向下载的时间格式；无法定位边界时保留旧游标。
                val parsed = SyncTimeUtils.parseUpdateTime(row.updateTime) ?: run {
                    unparseableRemoteTime = true
                    return
                }
                val canonical = SyncTimeUtils.formatTimestamp(parsed)
                if (newestRemoteTime == null || canonical > newestRemoteTime!!) newestRemoteTime = canonical
            }
            repository.withRemoteSnapshot(scope, downloadSince) { snapshot ->
                checkScope()
                if (overwrite) {
                    var transformed = 0
                    repository.replaceRemoteSnapshot(scope, snapshot, limit) { row ->
                        if (transformed++ % limit == 0) checkScope() else currentCoroutineContext().ensureActive()
                        observe(row)
                        prepareDownload(row).also { require(it.id == row.id) { "下载处理不能改变 ID" } }
                    }
                } else {
                    val comparator = SyncComparator<T>()
                    while (true) {
                        checkScope()
                        val page = snapshot.nextPage(limit)
                        if (page.isEmpty()) break
                        val unique = page.associateBy { it.id }.values
                        val locals = repository.currentSyncItems(unique.map { it.id }).associateBy { it.value.id }
                        val incoming = mutableListOf<RemoteSyncChange<T>>()
                        val requeue = mutableListOf<PendingSyncItem<T>>()
                        for (remote in unique) {
                            currentCoroutineContext().ensureActive()
                            observe(remote)
                            val local = locals[remote.id]
                            when (val decision = comparator.compare(local?.value, remote, option)) {
                                SyncDecision.ShouldDownload -> {
                                    val updated = prepareDownload(remote)
                                    require(updated.id == remote.id) { "下载处理不能改变 ID" }
                                    incoming.add(RemoteSyncChange(local,updated))
                                }
                                SyncDecision.Skip -> if (local != null) {
                                    incoming.add(RemoteSyncChange(local,local.value))
                                }
                                SyncDecision.ShouldUpload -> if (local != null) {
                                    requeue.add(local)
                                }
                                is SyncDecision.ParseError -> error("ID:${remote.id} 更新时间格式不正确，保留待同步状态")
                                SyncDecision.NoOp -> Unit
                            }
                        }
                        checkScope()
                        check(repository.acceptRemotePage(scope,incoming).size == incoming.size) { "下载期间本地记录已变化，保留同步进度" }
                        check(repository.markPendingPage(scope,requeue)) { "比对期间本地记录已变化，保留同步进度" }
                    }
                }
            }
            checkScope()
            // 服务端时钟落后于设备时，不能用设备当前时间越过尚未出现的服务端更新。
            repository.saveDownloadTime(scope, if (unparseableRemoteTime) downloadSince
                else newestRemoteTime?.let { minOf(it,startedAt) } ?: downloadSince)
        }
        if (option != SyncOption.DEVICE_UPLOAD && option != SyncOption.TWO_WAY_SYNC) return DurableUploadResult()
        var total = 0L
        var missingAttachments = 0L
        var uploadedPages = 0
        var pastMissingAttachments: PendingSyncCursor? = null
        // 限制持续写入时的传输量。仅含缺图记录的页不占额度，避免旧记录长期挡在队首。
        while (uploadedPages < 10_000) {
            checkScope()
            val cursor = pastMissingAttachments
            val page = if (cursor == null) repository.pendingPage(scope, limit)
                else checkNotNull(repository.pendingPageAfter(scope, limit, cursor)) {
                    "有 $missingAttachments 条记录缺少照片，仍在待传队列"
                }
            if (page.isEmpty()) {
                progress("本轮确认 $total 条，缺照片留待处理 $missingAttachments 条")
                return DurableUploadResult(total, missingAttachments)
            }
            val preparationErrors = mutableListOf<String>()
            val confirmations = page.mapNotNull { item ->
                currentCoroutineContext().ensureActive()
                try {
                    val uploaded = prepareUpload(item.value)
                    require(uploaded.id == item.value.id) { "上传处理不能改变 ID" }
                    SyncConfirmation(item, uploaded)
                } catch (e: MissingSyncAttachmentException) {
                    missingAttachments++
                    if (missingAttachments <= 10) progress("ID:${item.value.id} ${e.message}，仍在待传队列")
                    null
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) {
                    if (preparationErrors.size < 10) preparationErrors.add("ID:${item.value.id} ${e.message}")
                    null
                }
            }
            if (confirmations.isNotEmpty()) {
                checkScope()
                val result = repository.sendPendingPage(scope, confirmations.map { it.uploaded })
                check(!result.isError()) { "批次上传失败，保留 ${page.size} 条待传记录：${result.message}" }
                checkScope()
                val confirmed = repository.confirmUploaded(scope, confirmations)
                // 附件仅在服务端确认且本地原子确认之后清理。
                confirmations.filter { it.original.value.id in confirmed }.forEach {
                    afterConfirmed(it.original.value, it.uploaded)
                }
                total += confirmed.size
                uploadedPages++
                progress("已确认 $total 条，本页 ${confirmed.size}/${page.size}，上限 $limit")
                check(confirmed.size == confirmations.size) { "上传期间本地数据已变化，新版本仍在待传队列" }
            }
            check(preparationErrors.isEmpty()) { "部分附件未准备完成，失败记录仍在待传队列：${preparationErrors.joinToString("; ")}" }
            if (missingAttachments > 0) {
                val last = page.last()
                pastMissingAttachments = PendingSyncCursor(last.revision, last.value.id)
            }
        }
        error("本轮持续存在新写入，剩余记录保留在待传队列，等待下一轮")
    }
}
