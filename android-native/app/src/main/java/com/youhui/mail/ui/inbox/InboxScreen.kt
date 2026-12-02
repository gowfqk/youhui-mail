package com.youhui.mail.ui.inbox

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MarkEmailRead
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.youhui.mail.data.remote.dto.MailItemDto
import com.youhui.mail.di.ServiceLocator
import com.youhui.mail.util.Formatters
import com.youhui.mail.util.I18n
import com.youhui.mail.util.t

/** 统一收件箱：beforeUid 游标分页 / 折叠自定义文件夹 / 多选批量操作 / Trash 防误删确认 / 搜索范围筛选。 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun InboxScreen(
    serviceLocator: ServiceLocator,
    onOpenMessage: (accountId: String, uid: Long, folder: String) -> Unit,
    onCompose: () -> Unit,
    onOpenAi: () -> Unit,
    onSettings: () -> Unit
) {
    val viewModel: InboxViewModel = viewModel(
        factory = InboxViewModel.Factory(serviceLocator.mailRepository(), serviceLocator.mailCache, serviceLocator.tokenStore)
    )
    val state by viewModel.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    var showMarkAllDialog by remember { mutableStateOf(false) }
    var showEmptyFolderDialog by remember { mutableStateOf(false) }
    var pendingPermanentDelete by remember { mutableStateOf<MailItemDto?>(null) }
    var showBatchDeleteConfirm by remember { mutableStateOf(false) }
    var showBatchMoveDialog by remember { mutableStateOf(false) }
    var batchMoreMenu by remember { mutableStateOf(false) }

    val visibleMessages = remember(state.messages, state.listFilter) {
        when (state.listFilter) {
            "unread" -> state.messages.filter { it.unread }
            "verification" -> state.messages.filter { !it.verificationCode.isNullOrBlank() }
            "attachments" -> state.messages.filter { it.hasAttachments || it.attachmentCount > 0 }
            else -> state.messages
        }
    }

    val nearEnd by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }
    LaunchedEffect(nearEnd) { if (nearEnd) viewModel.loadMore() }

    LaunchedEffect(state.error) {
        state.error?.let {
            snackbar.showSnackbar(it)
            viewModel.clearError()
        }
    }
    LaunchedEffect(state.notice) {
        state.notice?.let {
            snackbar.showSnackbar(t(it))
            viewModel.clearNotice()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (state.selectMode) {
                TopAppBar(
                    title = { Text(if (I18n.lang == I18n.EN) "${state.selectedKeys.size} selected" else "已选 ${state.selectedKeys.size} 封") },
                    navigationIcon = {
                        IconButton(onClick = { viewModel.toggleSelectMode(false) }) {
                            Icon(Icons.Filled.Close, contentDescription = t("取消"))
                        }
                    },
                    actions = {
                        TextButton(onClick = { viewModel.toggleSelectAll(visibleMessages) }) {
                            Text(t("全选"))
                        }
                        IconButton(
                            onClick = { viewModel.batchPerform("read") },
                            enabled = state.selectedKeys.isNotEmpty()
                        ) { Icon(Icons.Filled.MarkEmailRead, contentDescription = t("已读")) }
                        IconButton(
                            onClick = { viewModel.batchPerform("archive") },
                            enabled = state.selectedKeys.isNotEmpty()
                        ) { Icon(Icons.Filled.Archive, contentDescription = t("归档")) }
                        IconButton(
                            onClick = { showBatchDeleteConfirm = true },
                            enabled = state.selectedKeys.isNotEmpty()
                        ) { Icon(Icons.Filled.Delete, contentDescription = t("删除")) }
                        Box {
                            IconButton(
                                onClick = { batchMoreMenu = true },
                                enabled = state.selectedKeys.isNotEmpty()
                            ) { Icon(Icons.Filled.MoreVert, contentDescription = t("更多操作")) }
                            DropdownMenu(expanded = batchMoreMenu, onDismissRequest = { batchMoreMenu = false }) {
                                DropdownMenuItem(text = { Text(t("标为未读")) }, onClick = { batchMoreMenu = false; viewModel.batchPerform("unread") })
                                DropdownMenuItem(text = { Text(t("加星标")) }, onClick = { batchMoreMenu = false; viewModel.batchPerform("star") })
                                DropdownMenuItem(text = { Text(t("标记为垃圾邮件")) }, onClick = { batchMoreMenu = false; viewModel.batchPerform("spam") })
                                DropdownMenuItem(text = { Text(t("移动到文件夹")) }, onClick = { batchMoreMenu = false; showBatchMoveDialog = true })
                            }
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        val label = state.folders.firstOrNull { it.first == state.folder }?.second
                            ?: folderDisplayName(state.folder)
                        Text("${t("邮汇 · ")}$label", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    actions = {
                        IconButton(onClick = { viewModel.toggleSelectMode(true) }) {
                            Icon(Icons.Filled.CheckBox, contentDescription = t("批量选择"))
                        }
                        if (state.folder == "Trash" || state.folder == "Spam") {
                            IconButton(onClick = { showEmptyFolderDialog = true }) {
                                Icon(Icons.Filled.DeleteSweep, contentDescription = t("清空当前文件夹"))
                            }
                        }
                        IconButton(onClick = { showMarkAllDialog = true }, enabled = state.folder != "Starred") {
                            Icon(Icons.Filled.DoneAll, contentDescription = t("全部标为已读"))
                        }
                        IconButton(onClick = onOpenAi) {
                            Icon(Icons.Filled.AutoAwesome, contentDescription = t("AI 助手"))
                        }
                        IconButton(onClick = onSettings) {
                            Icon(Icons.Filled.Settings, contentDescription = t("设置"))
                        }
                    }
                )
            }
        },
        floatingActionButton = {
            if (!state.loading && !state.selectMode) {
                ExtendedFloatingActionButton(
                    onClick = onCompose,
                    icon = { Icon(Icons.Filled.Edit, contentDescription = null) },
                    text = { Text(t("写信")) }
                )
            }
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            FilterBar(
                accounts = state.accounts,
                coreFolders = state.coreFolders,
                customFolders = state.customFolders,
                customFoldersExpanded = state.customFoldersExpanded,
                selectedAccount = state.accountId,
                selectedFolder = state.folder,
                listFilter = state.listFilter,
                query = state.query,
                searchScope = state.searchScope,
                onAccount = viewModel::setAccount,
                onFolder = viewModel::setFolder,
                onToggleCustom = viewModel::toggleCustomFoldersExpanded,
                onListFilter = viewModel::setListFilter,
                onQuery = viewModel::setQuery,
                onSearchScope = viewModel::setSearchScope
            )
            if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.fromCache && !state.loading) {
                Text(
                    if (state.query.isNotBlank()) {
                        if (I18n.lang == I18n.EN) "Includes offline results · Searches cached headers only, not full message bodies"
                        else "含离线结果 · 仅搜索已缓存的邮件头，不搜索完整正文"
                    } else {
                        if (I18n.lang == I18n.EN) "Includes offline cache · Cached messages may be incomplete or out of date"
                        else "含离线缓存 · 已缓存的邮件可能不完整或不是最新状态"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                )
            }

            if (state.syncWarnings.isNotEmpty()) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                        state.syncWarnings.forEach { (accountId, warning) ->
                            val label = state.accounts.firstOrNull { it.first == accountId }?.second
                                ?: if (accountId == "all") t("全部邮箱") else accountId
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "$label · $warning",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f).padding(vertical = 6.dp)
                                )
                                TextButton(onClick = { viewModel.refresh() }, enabled = !state.loading) {
                                    Text(if (I18n.lang == I18n.EN) "Retry sync" else "重试同步")
                                }
                            }
                        }
                    }
                }
            }

            PullToRefreshBox(
                isRefreshing = state.loading,
                onRefresh = { viewModel.refresh() },
                modifier = Modifier.fillMaxSize()
            ) {
                if (state.messages.isEmpty() && !state.loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            when {
                                state.syncWarnings.isNotEmpty() -> if (I18n.lang == I18n.EN)
                                    "Sync incomplete. Retry above; cached results may be unavailable or not match this view."
                                    else "同步未完成，请在上方重试；缓存可能不可用或没有符合当前条件的邮件。"
                                state.fromCache -> if (I18n.lang == I18n.EN) "No matching cached messages" else "没有符合条件的已缓存邮件"
                                else -> state.error ?: t("暂无邮件")
                            },
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(24.dp)
                        )
                    }
                } else if (visibleMessages.isEmpty() && !state.loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(t("没有符合筛选条件的邮件"), style = MaterialTheme.typography.bodyMedium)
                    }
                } else {
                    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                        items(visibleMessages, key = { Triple(it.accountId, it.folder ?: "", it.uid) }) { item ->
                            val selected = messageSelectionKey(item, state.folder) in state.selectedKeys
                            val dismissState = rememberSwipeToDismissBoxState(
                                confirmValueChange = { value ->
                                    if (state.selectMode) return@rememberSwipeToDismissBoxState false
                                    when (value) {
                                        SwipeToDismissBoxValue.StartToEnd -> {
                                            viewModel.performAction(item, "archive")
                                            true
                                        }
                                        SwipeToDismissBoxValue.EndToStart -> {
                                            val curFolder = item.folder ?: state.folder
                                            if (curFolder == "Trash") {
                                                pendingPermanentDelete = item
                                                false
                                            } else {
                                                viewModel.performAction(item, "delete")
                                                true
                                            }
                                        }
                                        else -> false
                                    }
                                }
                            )
                            SwipeToDismissBox(
                                state = dismissState,
                                enableDismissFromStartToEnd = !state.selectMode && state.folder == "INBOX",
                                enableDismissFromEndToStart = !state.selectMode,
                                backgroundContent = {
                                    when (dismissState.dismissDirection) {
                                        SwipeToDismissBoxValue.StartToEnd -> {
                                            Box(
                                                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.tertiaryContainer).padding(horizontal = 24.dp),
                                                contentAlignment = Alignment.CenterStart
                                            ) {
                                                Icon(Icons.Filled.Archive, contentDescription = null, tint = MaterialTheme.colorScheme.onTertiaryContainer)
                                            }
                                        }
                                        SwipeToDismissBoxValue.EndToStart -> {
                                            Box(
                                                Modifier.fillMaxSize().background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 24.dp),
                                                contentAlignment = Alignment.CenterEnd
                                            ) {
                                                Icon(Icons.Filled.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                                            }
                                        }
                                        else -> {}
                                    }
                                }
                            ) {
                                MailRow(
                                    item = item,
                                    selectMode = state.selectMode,
                                    selected = selected,
                                    onClick = {
                                        if (state.selectMode) {
                                            viewModel.toggleItemSelected(item)
                                        } else {
                                            viewModel.performAction(item, "read")
                                            onOpenMessage(item.accountId, item.uid, item.folder ?: state.folder)
                                        }
                                    },
                                    onLongClick = { viewModel.toggleItemSelected(item) },
                                    onToggleStar = { viewModel.performAction(item, if (item.flagged) "unstar" else "star") }
                                )
                            }
                        }
                        if (state.loadingMore) {
                            item {
                                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.width(28.dp).height(28.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showMarkAllDialog) {
        AlertDialog(
            onDismissRequest = { showMarkAllDialog = false },
            title = { Text(t("全部标为已读")) },
            text = { Text(t("将当前文件夹的未读邮件全部标为已读？")) },
            confirmButton = {
                TextButton(onClick = { showMarkAllDialog = false; viewModel.markAllRead() }) { Text(t("确认")) }
            },
            dismissButton = { TextButton(onClick = { showMarkAllDialog = false }) { Text(t("取消")) } }
        )
    }

    if (showEmptyFolderDialog) {
        AlertDialog(
            onDismissRequest = { showEmptyFolderDialog = false },
            title = { Text(if (state.folder == "Spam") t("清空垃圾邮件") else t("清空已删除")) },
            text = { Text(t("此文件夹中的所有邮件将被永久删除，无法恢复。")) },
            confirmButton = {
                TextButton(onClick = { showEmptyFolderDialog = false; viewModel.emptyCurrentFolder() }) { Text(t("确认清空")) }
            },
            dismissButton = { TextButton(onClick = { showEmptyFolderDialog = false }) { Text(t("取消")) } }
        )
    }

    pendingPermanentDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingPermanentDelete = null },
            title = { Text(t("彻底删除这封邮件？")) },
            text = { Text(t("此邮件已在“已删除”文件夹中，删除后无法恢复。")) },
            confirmButton = {
                TextButton(onClick = {
                    val target = pendingPermanentDelete
                    pendingPermanentDelete = null
                    if (target != null) viewModel.performAction(target, "delete")
                }) { Text(t("彻底删除")) }
            },
            dismissButton = { TextButton(onClick = { pendingPermanentDelete = null }) { Text(t("取消")) } }
        )
    }

    if (showBatchDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteConfirm = false },
            title = { Text(t("批量删除")) },
            text = { Text(if (I18n.lang == I18n.EN) "Delete ${state.selectedKeys.size} selected messages?" else "确认删除已选中的 ${state.selectedKeys.size} 封邮件？") },
            confirmButton = {
                TextButton(onClick = { showBatchDeleteConfirm = false; viewModel.batchPerform("delete") }) { Text(t("确认")) }
            },
            dismissButton = { TextButton(onClick = { showBatchDeleteConfirm = false }) { Text(t("取消")) } }
        )
    }

    if (showBatchMoveDialog) {
        AlertDialog(
            onDismissRequest = { showBatchMoveDialog = false },
            title = { Text(t("移动到文件夹")) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    state.folders.filter { it.first != "Starred" }.forEach { (path, label) ->
                        DropdownMenuItem(
                            text = { Text(t(label)) },
                            leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                showBatchMoveDialog = false
                                viewModel.batchPerform("move", path)
                            }
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showBatchMoveDialog = false }) { Text(t("取消")) } }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterBar(
    accounts: List<Pair<String, String>>,
    coreFolders: List<Pair<String, String>>,
    customFolders: List<Pair<String, String>>,
    customFoldersExpanded: Boolean,
    selectedAccount: String,
    selectedFolder: String,
    listFilter: String,
    query: String,
    searchScope: String,
    onAccount: (String) -> Unit,
    onFolder: (String) -> Unit,
    onToggleCustom: () -> Unit,
    onListFilter: (String) -> Unit,
    onQuery: (String) -> Unit,
    onSearchScope: (String) -> Unit
) {
    var accountMenu by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                OutlinedButton(onClick = { accountMenu = true }) {
                    Text(if (selectedAccount == "all") t("全部邮箱") else accounts.firstOrNull { it.first == selectedAccount }?.second ?: selectedAccount)
                }
                DropdownMenu(expanded = accountMenu, onDismissRequest = { accountMenu = false }) {
                    DropdownMenuItem(text = { Text(t("全部邮箱")) }, onClick = { accountMenu = false; onAccount("all") })
                    for ((id, label) in accounts) {
                        DropdownMenuItem(text = { Text(label) }, onClick = { accountMenu = false; onAccount(id) })
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            items(
                listOf("all" to t("全部"), "unread" to t("未读"), "verification" to t("验证码"), "attachments" to t("含附件")),
                key = { it.first }
            ) { (key, label) ->
                FilterChip(selected = key == listFilter, onClick = { onListFilter(key) }, label = { Text(label) })
            }
        }
        Spacer(Modifier.height(4.dp))
        // 系统文件夹 + 可折叠「其他文件夹 (N)」
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            items(coreFolders, key = { it.first }) { (path, label) ->
                FilterChip(selected = path == selectedFolder, onClick = { onFolder(path) }, label = { Text(t(label)) })
            }
            if (customFolders.isNotEmpty()) {
                item(key = "__custom_toggle") {
                    FilterChip(
                        selected = customFoldersExpanded || customFolders.any { it.first == selectedFolder },
                        onClick = onToggleCustom,
                        label = { Text("${t("其他文件夹")} (${customFolders.size})") },
                        trailingIcon = {
                            Icon(
                                imageVector = if (customFoldersExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    )
                }
            }
        }
        if (customFolders.isNotEmpty() && customFoldersExpanded) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            ) {
                customFolders.forEach { (path, label) ->
                    FilterChip(
                        selected = path == selectedFolder,
                        onClick = { onFolder(path) },
                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            label = { Text(t("搜索邮件")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (query.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                listOf("all" to t("全部"), "subject" to t("主题"), "from" to t("发件人")).forEach { (scopeKey, label) ->
                    FilterChip(selected = searchScope == scopeKey, onClick = { onSearchScope(scopeKey) }, label = { Text(label) })
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MailRow(
    item: MailItemDto,
    selectMode: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onToggleStar: () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else androidx.compose.ui.graphics.Color.Transparent)
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectMode) {
                Checkbox(checked = selected, onCheckedChange = { onClick() })
            } else {
                Box(
                    Modifier
                        .width(8.dp)
                        .height(8.dp)
                        .background(
                            if (item.unread) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent,
                            androidx.compose.foundation.shape.CircleShape
                        )
                )
                Spacer(Modifier.width(8.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.from.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: item.from.firstOrNull()?.address ?: "",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (item.unread) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        Formatters.friendly(item.date),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, top = 2.dp)
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        item.subject ?: t("(无主题)"),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = if (item.unread) FontWeight.Medium else FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (!item.verificationCode.isNullOrBlank()) {
                        Spacer(Modifier.width(6.dp))
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                            Text(
                                "OTP ${item.verificationCode}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
            }
            if (!selectMode) {
                IconButton(onClick = onToggleStar) {
                    Icon(
                        imageVector = if (item.flagged) Icons.Filled.Star else Icons.Outlined.StarOutline,
                        contentDescription = if (item.flagged) t("取消星标") else t("加星")
                    )
                }
            }
        }
        HorizontalDivider()
    }
}
