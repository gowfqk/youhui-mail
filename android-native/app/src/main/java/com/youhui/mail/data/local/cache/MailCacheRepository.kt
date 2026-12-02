package com.youhui.mail.data.local.cache

import com.youhui.mail.data.remote.dto.MailItemDto
import com.youhui.mail.data.remote.dto.MessageDto
import com.youhui.mail.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

// The server's "all" search includes bodies. Offline search deliberately uses headers only.
internal fun MailItemDto.matchesCachedHeaders(query: String, scope: String): Boolean {
    if (query.isBlank()) return true
    val needle = query.trim()
    val subjectMatches = subject.orEmpty().contains(needle, ignoreCase = true)
    fun List<com.youhui.mail.data.remote.dto.AddressDto>.matches() = any {
        it.name.orEmpty().contains(needle, ignoreCase = true) ||
            it.address.orEmpty().contains(needle, ignoreCase = true)
    }
    return when (scope) {
        "subject" -> subjectMatches
        "from" -> from.matches()
        else -> subjectMatches || from.matches() || to.matches()
    }
}

/**
 * 缓存仓库：网络优先、失败回落缓存（列表），详情网络优先、失败回落缓存。
 * 服务器地址变更/登出时全库清理（wipeAll）。
 */
class MailCacheRepository(private val dao: MailCacheDao) {

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    // ---------- 列表 ----------

    fun observeFolder(folder: String, accountId: String = "all") = dao.observeFolder(folder, accountId)

    /** Only call for unfiltered first-page snapshots, never for search/unread/pagination. */
    suspend fun saveFolder(
        folder: String,
        accountId: String,
        items: List<MailItemDto>,
        failedAccountIds: Set<String> = emptySet()
    ) {
        val now = System.currentTimeMillis()
        val entities = items.filter {
            (accountId == "all" || it.accountId == accountId) && it.accountId !in failedAccountIds
        }.map { it.toEntity(folder, now) }
        dao.replaceFolder(folder, accountId, failedAccountIds.toList(), entities)
    }

    suspend fun clearFolder(folder: String, accountId: String, failedAccountIds: Set<String> = emptySet()) =
        dao.clearFolder(folder, accountId, failedAccountIds.toList())

    suspend fun cachedFolder(
        folder: String,
        accountId: String = "all",
        query: String = "",
        searchScope: String = "all",
        unreadOnly: Boolean = false
    ): List<MailItemDto> = dao.observeFolder(folder, accountId).firstOrNull().orEmpty()
        .mapNotNull { it.toDto() }
        .filter { item ->
            (folder != "Starred" || item.flagged) && (!unreadOnly || item.unread) &&
                item.matchesCachedHeaders(query, searchScope)
        }

    suspend fun markRead(accountId: String, uid: Long, folder: String, unread: Boolean) =
        dao.updateRead(accountId, uid, folder, unread)

    suspend fun markFolderRead(folder: String, accountId: String) =
        dao.markFolderRead(folder, accountId)

    suspend fun markFlagged(accountId: String, uid: Long, folder: String, flagged: Boolean) =
        dao.updateFlagged(accountId, uid, folder, flagged)

    suspend fun removeItem(accountId: String, uid: Long, folder: String) =
        dao.removeItem(accountId, uid, folder)

    // ---------- 详情 ----------

    suspend fun saveDetail(dto: MessageDto, accountId: String, uid: Long, folder: String) {
        dao.upsertDetail(
            CachedMessageDetail(
                rowKey = rowKey(accountId, folder, uid),
                accountId = accountId,
                uid = uid,
                folder = folder,
                payload = json.encodeToString(MessageDto.serializer(), dto),
                cachedAt = System.currentTimeMillis()
            )
        )
        // 顺手淘汰 7 天前的详情缓存
        dao.trimOldDetails(System.currentTimeMillis() - 7 * 24 * 60 * 60_000L)
    }

    suspend fun cachedDetail(accountId: String, uid: Long, folder: String): MessageDto? {
        val payload = dao.detailPayload(accountId, uid, folder) ?: return null
        return runCatching { json.decodeFromString(MessageDto.serializer(), payload) }.getOrNull()
    }

    suspend fun wipeAll() = withContext(Dispatchers.IO) { dao.wipeAll() }

    companion object {
        fun rowKey(accountId: String, folder: String, uid: Long) = "$accountId|$folder|$uid"
    }

    private fun MailItemDto.toEntity(viewFolder: String, now: Long): CachedMailItem {
        val dateEpoch = Formatters.toInstant(date)?.toEpochMilli() ?: 0L
        val actualFolder = folder ?: viewFolder
        return CachedMailItem(
            rowKey = kotlinx.serialization.json.JsonArray(listOf(viewFolder, accountId, actualFolder, uid.toString())
                .map { kotlinx.serialization.json.JsonPrimitive(it) }).toString(),
            accountId = accountId,
            uid = uid,
            folder = actualFolder,
            viewFolder = viewFolder,
            payload = json.encodeToString(MailItemDto.serializer(), this),
            sortKey = dateEpoch,
            dateEpoch = dateEpoch,
            subject = subject.orEmpty(),
            fromNames = from.joinToString(" ") { listOfNotNull(it.name, it.address).joinToString(" ") },
            unread = unread,
            flagged = flagged,
            cachedAt = now
        )
    }

    private fun CachedMailItem.toDto(): MailItemDto? = runCatching {
        json.decodeFromString(MailItemDto.serializer(), payload).copy(
            accountId = accountId, uid = uid, folder = folder, unread = unread, flagged = flagged
        )
    }.getOrNull()
}


