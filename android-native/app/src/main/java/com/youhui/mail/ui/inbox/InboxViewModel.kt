package com.youhui.mail.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.youhui.mail.data.local.TokenStore
import com.youhui.mail.data.local.cache.MailCacheRepository
import com.youhui.mail.data.remote.dto.BatchActionItem
import com.youhui.mail.data.remote.dto.MailItemDto
import com.youhui.mail.data.repository.MailRepository
import com.youhui.mail.data.repository.toUserMessage
import com.youhui.mail.util.Formatters
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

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
    val fromCache: Boolean = false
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

    init {
        refresh()
        loadFacets()
    }

    private fun loadFacets() {
        viewModelScope.launch {
            try {
                val accResp = repository.accounts()
                val accounts = accResp.accounts.map { it.id to (it.label ?: it.email ?: it.id) }
                val folderRows = runCatching {
                    repository.folders(if (_state.value.accountId == "all") null else _state.value.accountId).folders
                }.getOrNull().orEmpty()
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
        cursorMap.clear()
        cursorDate = 0L
        _state.value = _state.value.copy(loading = true, page = 1, endReached = false, error = null)
        viewModelScope.launch {
            val current = _state.value
            try {
                val result = repository.mail(
                    folder = current.folder,
                    accountId = current.accountId,
                    page = 1,
                    limit = pageSize,
                    query = current.query,
                    searchScope = current.searchScope,
                    unreadOnly = current.listFilter == "unread"
                )
                updateCursorFromMessages(result.messages)
                _state.value = _state.value.copy(
                    loading = false,
                    messages = result.messages,
                    total = result.total,
                    endReached = !result.hasMore && (result.messages.isEmpty() || result.messages.size >= result.total),
                    fromCache = false
                )
                if (current.query.isBlank() && current.listFilter == "all") {
                    cache?.saveFolder(current.folder, result.messages)
                }
            } catch (e: Exception) {
                val cached = cache?.cachedFolder(_state.value.folder).orEmpty()
                _state.value = if (cached.isNotEmpty()) {
                    _state.value.copy(loading = false, messages = cached, total = cached.size, fromCache = true, endReached = true)
                } else {
                    _state.value.copy(loading = false, error = e.toUserMessage())
                }
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        if (current.loading || current.loadingMore || current.endReached || current.fromCache) return
        _state.value = current.copy(loadingMore = true)
        viewModelScope.launch {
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
                    beforeUid = beforeUidJson(),
                    beforeDate = if (current.folder == "Starred" && cursorDate > 0L) cursorDate else null
                )
                updateCursorFromMessages(result.messages)
                val merged = (current.messages + result.messages).distinctBy { Triple(it.accountId, it.folder, it.uid) }
                _state.value = _state.value.copy(
                    loadingMore = false,
                    messages = merged,
                    page = nextPage,
                    endReached = !result.hasMore && (result.messages.isEmpty() || merged.size >= result.total)
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(loadingMore = false, error = e.toUserMessage())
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
        if (_state.value.query.isNotBlank()) refresh()
    }

    fun setListFilter(filter: String) {
        val prev = _state.value.listFilter
        _state.value = _state.value.copy(listFilter = filter)
        if ((filter == "unread" || prev == "unread") && (_state.value.messages.size >= pageSize || !_state.value.endReached || filter == "unread")) {
            refresh()
        }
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
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun emptyCurrentFolder() {
        val current = _state.value
        if (current.folder != "Trash" && current.folder != "Spam") return
        viewModelScope.launch {
            try {
                val res = repository.emptyFolder(current.folder, current.accountId)
                _state.value = _state.value.copy(
                    notice = if (res.errors.isEmpty()) "已永久清空 ${res.removed} 封邮件" else res.errors.joinToString(" · ") { it["error"].orEmpty() }
                )
                cache?.saveFolder(current.folder, emptyList())
                refresh()
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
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
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.toUserMessage())
            }
        }
    }

    fun performAction(item: MailItemDto, action: String, targetFolder: String? = null) {
        viewModelScope.launch {
            try {
                repository.messageAction(item.accountId, item.uid, item.folder ?: _state.value.folder, action, targetFolder)
                val updated = _state.value.messages.map {
                    when {
                        it.accountId == item.accountId && it.uid == item.uid && action == "star" -> it.copy(flagged = true)
                        it.accountId == item.accountId && it.uid == item.uid && action == "unstar" -> it.copy(flagged = false)
                        it.accountId == item.accountId && it.uid == item.uid && action == "read" -> it.copy(unread = false)
                        it.accountId == item.accountId && it.uid == item.uid && action == "unread" -> it.copy(unread = true)
                        else -> it
                    }
                }
                val removed = action in setOf("archive", "delete", "spam", "move")
                _state.value = _state.value.copy(
                    messages = if (removed) updated.filterNot { it.accountId == item.accountId && it.uid == item.uid } else updated
                )
                val folder = item.folder ?: _state.value.folder
                when (action) {
                    "read" -> cache?.markRead(item.accountId, item.uid, folder, false)
                    "unread" -> cache?.markRead(item.accountId, item.uid, folder, true)
                    "star" -> cache?.markFlagged(item.accountId, item.uid, folder, true)
                    "unstar" -> cache?.markFlagged(item.accountId, item.uid, folder, false)
                    "archive", "delete", "spam", "move" -> cache?.removeItem(item.accountId, item.uid, folder)
                }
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
