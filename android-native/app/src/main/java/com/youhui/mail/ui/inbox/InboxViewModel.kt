package com.youhui.mail.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.local.TokenStore
import com.youhui.mail.data.local.cache.MailCacheRepository
import com.youhui.mail.data.local.cache.matchesCachedHeaders
import com.youhui.mail.data.remote.dto.BatchActionItem
import com.youhui.mail.data.remote.dto.MailItemDto
import com.youhui.mail.data.repository.MailRepository
import com.youhui.mail.data.repository.toUserMessage
import com.youhui.mail.util.Formatters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import retrofit2.HttpException
import kotlin.coroutines.coroutineContext

/** 文件夹本地化显示名（特殊用途优先，其次 name/path 原文）。 */
fun folderDisplayName(path: String, name: String? = null, specialUse: String? = null): String {
    val su = specialUse.orEmpty().lowercase()
    val raw = (name?.takeIf { it.isNotBlank() } ?: path).trim()
    return when {
        su.contains("inbox") || path.equals("inbox", true) -> "收件箱"
        su.contains("sent") || path.equals("sent", true) -> "已发送"
        su.contains("draft") || path.equals("drafts", true) -> "草稿箱"
        su.contains("trash") || su.contains("deleted") || path.equals("trash", true) -> "已删除"
        su.contains("junk") || su.contains("spam") || path.equals("spam", true) -> "垃圾邮件"
        su.contains("archive") || path.equals("archive", true) -> "归档"
        su.contains("flagged") || path.equals("starred", true) -> "已加星标"
        else -> raw.ifBlank { path }
    }
}

private val coreFolderKeys = setOf(
    "inbox", "starred", "sent", "draft", "drafts", "archive", "spam", "junk", "trash",
    "sent items", "已发送", "已发邮件", "草稿", "草稿箱", "所有邮件", "all mail", "归档",
    "deleted items", "deleted messages", "已删除", "垃圾箱", "bulk", "垃圾邮件", "已加星标"
)

fun isCoreFolder(path: String, name: String? = null, specialUse: String? = null): Boolean {
    val su = specialUse.orEmpty().lowercase()
    if (listOf("inbox", "sent", "draft", "trash", "junk", "spam", "archive", "flagged").any { su.contains(it) }) return true
    val tail = (name?.takeIf { it.isNotBlank() } ?: path).split('/').last().lowercase()
    return path.lowercase() in coreFolderKeys || tail in coreFolderKeys
}

data class InboxUiState(
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val messages: List<MailItemDto> = emptyList(),
    val total: Int = 0,
    val page: Int = 1,
    val folder: String = "INBOX",
    val accountId: String = "all",
    val query: String = "",
    val searchScope: String = "all",               // all / subject / from
    val listFilter: String = "all",                // all / unread / verification / attachments
    val accounts: List<Pair<String, String>> = emptyList(),
    val folders: List<Pair<String, String>> = listOf("INBOX" to "收件箱"),
    val coreFolders: List<Pair<String, String>> = listOf("INBOX" to "收件箱"),
    val customFolders: List<Pair<String, String>> = emptyList(),
    val customFoldersExpanded: Boolean = false,
    val selectMode: Boolean = false,
    val selectedKeys: Set<String> = emptySet(),
    val error: String? = null,
    val notice: String? = null,
    val endReached: Boolean = false,
    val fromCache: Boolean = false,
    // Remain visible until a successful retry, unlike transient action snackbars.
    val syncWarnings: Map<String, String> = emptyMap()
)

fun messageSelectionKey(item: MailItemDto, fallbackFolder: String): String =
    "${item.accountId}:${item.folder ?: fallbackFolder}:${item.uid}"

class InboxViewModel(
    private val repository: MailRepository,
    private val cache: MailCacheRepository? = null,
    private val tokenStore: TokenStore? = null
) : ViewModel() {

    private val _state = MutableStateFlow(
        InboxUiState(customFoldersExpanded = tokenStore?.customFoldersExpanded == true)
    )
    val state: StateFlow<InboxUiState> = _state

    private val pageSize = 30
    private val cursorMap = mutableMapOf<String, Long>()
    private var cursorDate: Long = 0L
    private var generation = 0L
    private var refreshJob: Job? = null
    private var loadMoreJob: Job? = null
    private var facetsJob: Job? = null
    private var displayedView: List<String>? = null

    private fun InboxUiState.viewKey() = listOf(folder, accountId, query, searchScope, listFilter)

    private fun isCurrent(requestGeneration: Long, current: InboxUiState): Boolean =
        generation == requestGeneration && _state.value.viewKey() == current.viewKey()

    private fun syncWarnings(errors: List<Map<String, String>>, accountId: String): Map<String, String> =
        errors.associate { (it["accountId"]?.takeIf(String::isNotBlank) ?: accountId) to
            (it["error"]?.takeIf(String::isNotBlank) ?: "同步失败，请重试") }

    private suspend fun cachedView(current: InboxUiState): List<MailItemDto> = try {
        cache?.cachedFolder(current.folder, current.accountId, current.query, current.searchScope,
            current.listFilter == "unread").orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

    private fun mergeMessages(items: List<MailItemDto>): List<MailItemDto> =
        items.distinctBy { Triple(it.accountId, it.folder, it.uid) }
            .sortedWith(compareByDescending<MailItemDto> { Formatters.toInstant(it.date)?.toEpochMilli() ?: 0L }
                .thenByDescending { it.uid }.thenBy { it.accountId }.thenBy { it.folder.orEmpty() })

    init {
        refresh()
        loadFacets()
    }

    private fun loadFacets() {
        facetsJob?.cancel()
        val accountId = _state.value.accountId
        facetsJob = viewModelScope.launch {
            try {
                val accResp = repository.accounts()
                val accounts = accResp.accounts.map { it.id to (it.label ?: it.email ?: it.id) }
                val folderRows = try {
                    repository.folders(accountId.takeUnless { it == "all" }).folders
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                coroutineContext.ensureActive()
                if (_state.value.accountId != accountId) return@launch
                val coreDefault = listOf(
                    "INBOX" to "收件箱",
                    "Starred" to "已加星标",
                    "Sent" to "已发送",
                    "Drafts" to "草稿箱",
                    "Archive" to "归档",
                    "Spam" to "垃圾邮件",
                    "Trash" to "已删除"
                )
                val custom = folderRows
                    .filter { it.path.isNotBlank() && !isCoreFolder(it.path, it.name, it.specialUse) }
                    .distinctBy { it.path }
                    .map { it.path to (it.name?.takeIf { n -> n.isNotBlank() } ?: it.path) }
                val combined = (coreDefault + custom).distinctBy { it.first }
                _state.value = _state.value.copy(
                    accounts = accounts,
                    folders = combined,
                    coreFolders = coreDefault,
                    customFolders = custom
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private fun updateCursorFromMessages(items: List<MailItemDto>) {
        for (m in items) {
            if (m.uid > 0) {
                val prev = cursorMap[m.accountId]
                if (prev == null || m.uid < prev) cursorMap[m.accountId] = m.uid
            }
            val epoch = Formatters.toInstant(m.date)?.toEpochMilli() ?: 0L
            if (epoch > 0L && (cursorDate == 0L || epoch < cursorDate)) {
                cursorDate = epoch
            }
        }
    }

    private fun beforeUidJson(): String? {
        if (cursorMap.isEmpty()) return null
        val obj = JSONObject()
        for ((k, v) in cursorMap) obj.put(k, v)
        return obj.toString()
    }

    fun refresh() {
        refreshJob?.cancel()
        loadMoreJob?.cancel()
        val requestGeneration = ++generation
        val current = _state.value
        val sameView = displayedView == current.viewKey()
        val previous = if (sameView) current.messages else emptyList()
        val offlinePrevious = previous.filter {
            (current.folder != "Starred" || it.flagged) && (current.listFilter != "unread" || it.unread) &&
                it.matchesCachedHeaders(current.query, current.searchScope)
        }
        displayedView = current.viewKey()
        cursorMap.clear()
        cursorDate = 0L
        _state.value = current.copy(
            loading = true, loadingMore = false, page = 1, endReached = false, error = null,
            messages = previous, total = if (sameView) current.total else 0,
            fromCache = sameView && current.fromCache,
            syncWarnings = if (sameView) current.syncWarnings else emptyMap(),
            selectMode = false, selectedKeys = emptySet()
        )
        refreshJob = viewModelScope.launch {
            // Keep network failure handling separate from cache-write failure handling.
            val result = try {
                repository.mail(
                    folder = current.folder,
                    accountId = current.accountId,
                    page = 1,
                    limit = pageSize,
                    query = current.query,
                    searchScope = current.searchScope,
                    unreadOnly = current.listFilter == "unread"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (!isCurrent(requestGeneration, current)) return@launch
                // A rejected session must never be disguised as an offline success.
                val unauthorized = e is HttpException && e.code() == 401
                val cached = if (unauthorized) emptyList() else cachedView(current)
                coroutineContext.ensureActive()
                if (!isCurrent(requestGeneration, current)) return@launch
                val fallback = if (unauthorized) emptyList() else mergeMessages(offlinePrevious + cached)
                val warningIds = if (current.accountId != "all") listOf(current.accountId)
                    else (_state.value.accounts.map { it.first } + fallback.map { it.accountId }).distinct().ifEmpty { listOf("all") }
                _state.value = _state.value.copy(
                    loading = false, loadingMore = false, messages = fallback, total = fallback.size,
                    fromCache = !unauthorized, endReached = true,
                    syncWarnings = warningIds.associateWith { e.toUserMessage() }
                )
                return@launch
            }
            coroutineContext.ensureActive()
            if (!isCurrent(requestGeneration, current)) return@launch
            val warnings = syncWarnings(result.errors, current.accountId)
            val failedIds = result.errors.mapNotNull { it["accountId"]?.takeIf(String::isNotBlank) }.toSet()
            val unknownFailure = result.errors.any { it["accountId"].isNullOrBlank() }
            val cached = if (warnings.isNotEmpty()) cachedView(current) else emptyList()
            coroutineContext.ensureActive()
            if (!isCurrent(requestGeneration, current)) return@launch
            val retained = (offlinePrevious + cached).filter { unknownFailure || it.accountId in failedIds }
            val messages = mergeMessages(result.messages.filter { it.accountId !in failedIds } + retained)
            updateCursorFromMessages(result.messages.filter { it.accountId !in failedIds })
            _state.value = _state.value.copy(
                loading = false, messages = messages, total = maxOf(result.total, messages.size),
                // Retry from page one after a partial failure; do not advance failed-account cursors.
                endReached = warnings.isNotEmpty() || !result.hasMore,
                fromCache = retained.isNotEmpty(), syncWarnings = warnings
            )
            if (current.query.isBlank() && current.listFilter == "all" && !unknownFailure) {
                try {
                    cache?.saveFolder(current.folder, current.accountId, result.messages, failedIds)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (isCurrent(requestGeneration, current)) {
                        _state.value = _state.value.copy(error = "邮件已同步，但无法更新离线缓存。")
                    }
                }
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.loadingMore || current.endReached || current.fromCache) return
        val requestGeneration = generation
        val beforeUid = beforeUidJson()
        val beforeDate = if (current.folder == "Starred" && cursorDate > 0L) cursorDate else null
        _state.value = current.copy(loadingMore = true)
        loadMoreJob = viewModelScope.launch {
            try {
                val nextPage = current.page + 1
                val result = repository.mail(
                    folder = current.folder,
                    accountId = current.accountId,
                    page = nextPage,
                    limit = pageSize,
                    query = current.query,
                    searchScope = current.searchScope,
                    unreadOnly = current.listFilter == "unread",
                    beforeUid = beforeUid,
                    beforeDate = beforeDate
                )
                coroutineContext.ensureActive()
                if (!isCurrent(requestGeneration, current)) return@launch
                val warnings = syncWarnings(result.errors, current.accountId)
                val failedIds = result.errors.mapNotNull { it["accountId"] }.toSet()
                val successful = result.messages.filter { it.accountId !in failedIds }
                updateCursorFromMessages(successful)
                val merged = mergeMessages(_state.value.messages + successful)
                _state.value = _state.value.copy(
                    loadingMore = false, messages = merged, total = maxOf(result.total, merged.size),
                    page = if (warnings.isEmpty()) nextPage else current.page,
                    endReached = warnings.isNotEmpty() || !result.hasMore,
                    syncWarnings = current.syncWarnings + warnings
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                if (!isCurrent(requestGeneration, current)) return@launch
                val warningIds = if (current.accountId != "all") listOf(current.accountId)
                    else (_state.value.accounts.map { it.first } + current.messages.map { it.accountId }).distinct().ifEmpty { listOf("all") }
                _state.value = _state.value.copy(
                    loadingMore = false, endReached = true,
                    syncWarnings = current.syncWarnings + warningIds.associateWith { e.toUserMessage() }
                )
            }
        }
    }

    fun setFolder(folder: String) {
        val expanded = _state.value.customFoldersExpanded || _state.value.customFolders.any { it.first == folder }
        _state.value = _state.value.copy(
            folder = folder,
            selectMode = false,
            selectedKeys = emptySet(),
            customFoldersExpanded = expanded
        )
        refresh()
    }

    fun toggleCustomFoldersExpanded() {
        val next = !_state.value.customFoldersExpanded
        tokenStore?.customFoldersExpanded = next
        _state.value = _state.value.copy(customFoldersExpanded = next)
    }

    fun setAccount(accountId: String) {
        _state.value = _state.value.copy(accountId = accountId, selectMode = false, selectedKeys = emptySet())
        loadFacets()
        refresh()
    }

    fun setQuery(query: String) {
        _state.value = _state.value.copy(query = query)
        refresh()
    }

    fun setSearchScope(scope: String) {
        if (_state.value.searchScope == scope) return
        _state.value = _state.value.copy(searchScope = scope)
        refresh()
    }

    fun setListFilter(filter: String) {
        if (_state.value.listFilter == filter) return
        _state.value = _state.value.copy(listFilter = filter)
        refresh()
    }

    fun toggleSelectMode(enabled: Boolean? = null) {
        val next = enabled ?: !_state.value.selectMode
        _state.value = _state.value.copy(
            selectMode = next,
            selectedKeys = if (next) _state.value.selectedKeys else emptySet()
        )
    }

    fun toggleItemSelected(item: MailItemDto) {
        val key = messageSelectionKey(item, _state.value.folder)
        val next = if (key in _state.value.selectedKeys) _state.value.selectedKeys - key else _state.value.selectedKeys + key
        _state.value = _state.value.copy(selectMode = true, selectedKeys = next)
    }

    fun toggleSelectAll(visible: List<MailItemDto>) {
        val visibleKeys = visible.map { messageSelectionKey(it, _state.value.folder) }.toSet()
        val allSelected = visibleKeys.isNotEmpty() && visibleKeys.all { it in _state.value.selectedKeys }
        _state.value = _state.value.copy(
            selectedKeys = if (allSelected) emptySet() else visibleKeys
        )
    }

    fun batchPerform(action: String, targetFolder: String? = null) {
        val current = _state.value
        val chosen = current.messages.filter { messageSelectionKey(it, current.folder) in current.selectedKeys }
        if (chosen.isEmpty()) {
            _state.value = current.copy(error = "请先选择至少一封邮件。")
            return
        }
        viewModelScope.launch {
            try {
                val reqItems = chosen.map { BatchActionItem(it.accountId, it.folder ?: current.folder, it.uid) }
                val result = repository.batchAction(reqItems, action, targetFolder)
                _state.value = _state.value.copy(
                    selectMode = false,
                    selectedKeys = emptySet(),
                    notice = if (result.errors.isEmpty()) "已批量处理 ${result.updated} 封邮件" else result.errors.joinToString(" · ") { it["error"].orEmpty() }
                )
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun emptyCurrentFolder() {
        val current = _state.value
        if (current.folder != "Trash" && current.folder != "Spam") return
        val requestGeneration = generation
        viewModelScope.launch {
            try {
                val res = repository.emptyFolder(current.folder, current.accountId)
                val failedIds = res.errors.mapNotNull { it["accountId"]?.takeIf(String::isNotBlank) }.toSet()
                // Unknown failures cannot identify a safe deletion scope.
                if (res.ok && res.errors.none { it["accountId"].isNullOrBlank() }) {
                    cache?.clearFolder(current.folder, current.accountId, failedIds)
                }
                if (!isCurrent(requestGeneration, current)) return@launch
                _state.value = _state.value.copy(
                    messages = if (res.ok && res.errors.none { it["accountId"].isNullOrBlank() })
                        _state.value.messages.filter { it.accountId in failedIds } else _state.value.messages,
                    notice = if (res.ok && res.errors.isEmpty()) "已永久清空 ${res.removed} 封邮件" else null,
                    syncWarnings = syncWarnings(res.errors, current.accountId).ifEmpty {
                        if (res.ok) emptyMap() else mapOf(current.accountId to "清空失败，请重试")
                    }
                )
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(requestGeneration, current)) _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    /** 当前文件夹整体标为已读；星标聚合视图没有单一 IMAP 文件夹，需在具体文件夹操作。 */
    fun markAllRead() {
        val current = _state.value
        if (current.folder == "Starred") {
            _state.value = current.copy(error = "星标视图不支持批量已读")
            return
        }
        viewModelScope.launch {
            try {
                val result = repository.markAllRead(current.folder, current.accountId)
                if (result.errors.isNotEmpty()) {
                    _state.value = _state.value.copy(error = result.errors.joinToString(" · ") { it["error"].orEmpty() })
                    return@launch
                }
                val updated = _state.value.messages.map { if (it.unread) it.copy(unread = false) else it }
                _state.value = _state.value.copy(
                    messages = updated,
                    notice = if (result.updated > 0) "已将邮件全部标为已读" else "当前没有未读邮件"
                )
                cache?.markFolderRead(current.folder, current.accountId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun performAction(item: MailItemDto, action: String, targetFolder: String? = null) {
        val folder = item.folder ?: _state.value.folder
        val key = messageSelectionKey(item, folder)
        viewModelScope.launch {
            try {
                repository.messageAction(item.accountId, item.uid, folder, action, targetFolder)
                val updated = _state.value.messages.map {
                    when {
                        messageSelectionKey(it, _state.value.folder) == key && action == "star" -> it.copy(flagged = true)
                        messageSelectionKey(it, _state.value.folder) == key && action == "unstar" -> it.copy(flagged = false)
                        messageSelectionKey(it, _state.value.folder) == key && action == "read" -> it.copy(unread = false)
                        messageSelectionKey(it, _state.value.folder) == key && action == "unread" -> it.copy(unread = true)
                        else -> it
                    }
                }
                val removed = action in setOf("archive", "delete", "spam", "move") ||
                    (action == "unstar" && _state.value.folder == "Starred")
                _state.value = _state.value.copy(
                    messages = if (removed) updated.filterNot { messageSelectionKey(it, _state.value.folder) == key } else updated
                )
                when (action) {
                    "read" -> cache?.markRead(item.accountId, item.uid, folder, false)
                    "unread" -> cache?.markRead(item.accountId, item.uid, folder, true)
                    "star" -> cache?.markFlagged(item.accountId, item.uid, folder, true)
                    "unstar" -> cache?.markFlagged(item.accountId, item.uid, folder, false)
                    "archive", "delete", "spam", "move" -> cache?.removeItem(item.accountId, item.uid, folder)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }

    fun clearNotice() {
        _state.value = _state.value.copy(notice = null)
    }

    class Factory(
        private val repository: MailRepository,
        private val cache: MailCacheRepository? = null,
        private val tokenStore: TokenStore? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = InboxViewModel(repository, cache, tokenStore) as T
    }
}
