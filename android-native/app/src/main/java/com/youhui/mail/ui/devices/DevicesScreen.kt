package com.youhui.mail.ui.devices

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.youhui.mail.di.ServiceLocator
import com.youhui.mail.util.t
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 安全与设备管理：全部 Web/移动端活跃会话、一键踢出其他设备、推送诊断与工作台密码修改。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesScreen(
    serviceLocator: ServiceLocator,
    onBack: () -> Unit,
    onSessionRevokedSelf: () -> Unit
) {
    val viewModel: DevicesViewModel = viewModel(
        factory = DevicesViewModel.Factory(serviceLocator.authRepository(), serviceLocator)
    )
    val state by viewModel.state.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var confirmTarget by remember { mutableStateOf<String?>(null) }
    var confirmRevokeOthers by remember { mutableStateOf(false) }

    var currentPw by remember { mutableStateOf("") }
    var newPw by remember { mutableStateOf("") }
    var confirmPw by remember { mutableStateOf("") }
    var revokeOthers by remember { mutableStateOf(true) }

    LaunchedEffect(state.error) {
        state.error?.let { snackbar.showSnackbar(it); viewModel.clearMessages() }
    }
    LaunchedEffect(state.info) {
        state.info?.let { snackbar.showSnackbar(it); viewModel.clearMessages() }
    }
    LaunchedEffect(state.revokedSelf) {
        if (state.revokedSelf) {
            snackbar.showSnackbar(t("本机会话已吊销，请重新登录。"))
            onSessionRevokedSelf()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(t("安全与设备管理")) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = t("返回")) }
                }
            )
        }
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (state.loading || state.busy) {
                item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            }

            item {
                Card(Modifier.fillMaxWidth().padding(12.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(t("修改工作台密码"), style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = currentPw,
                            onValueChange = { currentPw = it },
                            label = { Text(t("当前密码")) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = newPw,
                            onValueChange = { newPw = it },
                            label = { Text(t("新密码（至少 12 位）")) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = confirmPw,
                            onValueChange = { confirmPw = it },
                            label = { Text(t("确认新密码")) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(t("同时注销其他设备会话"), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Switch(checked = revokeOthers, onCheckedChange = { revokeOthers = it })
                        }
                        Button(
                            onClick = {
                                viewModel.changePassword(currentPw, newPw, confirmPw, revokeOthers) {
                                    currentPw = ""; newPw = ""; confirmPw = ""
                                }
                            },
                            enabled = !state.busy && currentPw.isNotEmpty() && newPw.length >= 12,
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(t("更新工作台密码")) }
                    }
                }
            }

            item {
                Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Text(t("推送状态"), style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (state.fcmTokenPresent) "FCM 令牌已获取；新邮件经服务端唤醒后即时拉取。"
                            else "FCM 令牌未获取（服务端未配置推送或权限未授予）；正在使用 15 分钟周期拉取回退。",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            item {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${t("活跃会话")}（${state.sessions.size}）", style = MaterialTheme.typography.titleSmall)
                    if (state.sessions.size > 1) {
                        OutlinedButton(onClick = { confirmRevokeOthers = true }, enabled = !state.busy) {
                            Text(t("注销其他会话"))
                        }
                    }
                }
            }

            if (state.sessions.isEmpty() && !state.loading) {
                item {
                    Text("暂无活跃会话记录。", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp))
                }
            }

            items(state.sessions, key = { "${it.kind}:${it.deviceId ?: it.createdAt}:${it.current}" }) { session ->
                val isSelf = session.current || (session.kind == "mobile" && session.deviceId == state.currentDeviceId)
                Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (session.kind == "web") Icons.Filled.Computer else Icons.Filled.Smartphone, contentDescription = null)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                val title = if (session.kind == "web") {
                                    if (isSelf) t("当前浏览器会话") else t("Web 浏览器会话")
                                } else {
                                    session.deviceLabel?.takeIf { it.isNotBlank() } ?: t("未命名设备")
                                }
                                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = if (isSelf) FontWeight.Bold else FontWeight.Normal)
                                if (isSelf) {
                                    Text("（${t("当前")}）", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            if (!session.deviceId.isNullOrBlank()) {
                                Text("设备 ID：${session.deviceId.take(8)}…", style = MaterialTheme.typography.bodySmall)
                            }
                            Text("最近活跃：${formatEpoch(session.lastSeenAt)}", style = MaterialTheme.typography.bodySmall)
                            Text("到期时间：${formatEpoch(session.expiresAt)}", style = MaterialTheme.typography.bodySmall)
                        }
                        if (session.kind == "mobile" && !session.deviceId.isNullOrBlank()) {
                            IconButton(onClick = { confirmTarget = session.deviceId }) {
                                Icon(Icons.Filled.Delete, contentDescription = t("吊销此设备会话"))
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    confirmTarget?.let { deviceId ->
        AlertDialog(
            onDismissRequest = { confirmTarget = null },
            title = { Text(t("吊销此设备的会话？")) },
            text = { Text(t("吊销后该设备需要重新登录才能访问邮箱；该设备的推送登记也会一并移除。")) },
            confirmButton = { TextButton(onClick = { confirmTarget = null; viewModel.revokeMobile(deviceId) }) { Text(t("吊销")) } },
            dismissButton = { TextButton(onClick = { confirmTarget = null }) { Text(t("取消")) } }
        )
    }

    if (confirmRevokeOthers) {
        AlertDialog(
            onDismissRequest = { confirmRevokeOthers = false },
            title = { Text(t("注销其他全部设备？")) },
            text = { Text(t("当前设备会保持登录，其他所有网页会话与移动设备都会被踢下线并需重新解锁。")) },
            confirmButton = { TextButton(onClick = { confirmRevokeOthers = false; viewModel.revokeOtherSessions() }) { Text(t("确认注销")) } },
            dismissButton = { TextButton(onClick = { confirmRevokeOthers = false }) { Text(t("取消")) } }
        )
    }
}

private fun formatEpoch(epochMs: Long): String = if (epochMs <= 0) "未知" else
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
