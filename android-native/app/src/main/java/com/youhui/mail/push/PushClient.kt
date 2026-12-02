package com.youhui.mail.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.youhui.mail.MainActivity
import com.youhui.mail.data.remote.dto.NotificationEventDto
import com.youhui.mail.data.remote.dto.PushDeviceReq
import com.youhui.mail.di.ServiceLocator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * FCM 注册与本地通知呈现（移植自 WebView 版 PushClient.java，认证改用 Bearer 令牌）：
 * - FCM 只投递 type=mail.new 的唤醒信号，邮件元数据始终由设备从用户自己的服务器拉取
 * - FCM token 入加密存储（TokenStore）；游标/登记指纹用普通 prefs（按服务器地址哈希分键）
 * - 与 Java 版差异：服务端 FCM 未配置时（登记 503）仍启用 15 分钟周期拉取作为回退
 */
object PushClient {
    private const val CHANNEL_ID = "youhui_mail_new_mail"
    private const val SYNC_WORK_NAME = "youhui_mail_push_sync"
    private const val PERIODIC_WORK_NAME = "youhui_mail_push_periodic"
    internal const val PERMISSION_REQUEST = 4103
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("youhui_push", Context.MODE_PRIVATE)

    fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** 登录成功后调用：必要时请求通知权限，随后启用拉取回退并尝试登记 FCM。 */
    fun ensurePush(context: Context, locator: ServiceLocator) {
        val appContext = context.applicationContext
        if (!locator.tokenStore.hasToken) return // 未登录不启用
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val settings = prefs(appContext)
            if (!settings.getBoolean("permission_prompted", false)) {
                settings.edit().putBoolean("permission_prompted", true).apply()
                if (context is android.app.Activity) {
                    context.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_REQUEST)
                }
            }
            return
        }
        bootstrap(appContext, locator)
    }

    /** 用户授予/拒绝通知权限后的回调。 */
    fun onPermissionResult(context: Context, locator: ServiceLocator) {
        if (notificationsEnabled(context)) bootstrap(context.applicationContext, locator)
    }

    private fun bootstrap(context: Context, locator: ServiceLocator) {
        if (!notificationsEnabled(context)) return
        val store = locator.tokenStore
        val serverUrl = store.serverUrl ?: return
        val sessionToken = store.token ?: return
        if (!store.hasToken) return
        // 拉取不依赖 Firebase 初始化、token 获取或设备登记（包括登记返回 503）。
        ensureWorkScheduled(context)
        enqueueSync(context)
        if (store.fcmToken.isNullOrBlank()) {
            try {
                val messaging = com.google.firebase.messaging.FirebaseMessaging.getInstance()
                messaging.isAutoInitEnabled = true
                messaging.token.addOnSuccessListener { token ->
                    if (!token.isNullOrBlank() && store.hasToken &&
                        store.serverUrl == serverUrl && store.token == sessionToken) {
                        store.fcmToken = token
                        scope.launch { registerDevice(context, store, serverUrl, sessionToken, locator) }
                    }
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (_: IllegalStateException) {
                // 无 google-services.json 时 Firebase 未初始化；拉取回退已启用。
            }
        } else {
            scope.launch { registerDevice(context, store, serverUrl, sessionToken, locator) }
        }
    }

    private suspend fun registerDevice(context: Context, store: com.youhui.mail.data.local.TokenStore, serverUrl: String, sessionToken: String, locator: ServiceLocator) {
        fun isCurrentSession() = store.hasToken && store.serverUrl == serverUrl && store.token == sessionToken
        if (!notificationsEnabled(context) || !isCurrentSession()) return
        val fcmToken = store.fcmToken ?: return
        val deviceId = store.deviceId
        val settings = prefs(context)
        val fingerprint = sha256(serverUrl + "\n" + fcmToken + "\n" + sessionToken)
        val registrationKey = "registration:" + sha256(serverUrl)
        if (settings.getString(registrationKey, "") != fingerprint) {
            // 登记仅负责 FCM 唤醒链路；游标基线由拉取 Worker 独立初始化。
            try {
                val api = locator.api()
                if (!isCurrentSession()) return
                api.registerPushDevice(PushDeviceReq(deviceId, fcmToken))
                if (isCurrentSession() && store.fcmToken == fcmToken) {
                    settings.edit().putString(registrationKey, fingerprint).apply()
                }
            } catch (_: retrofit2.HttpException) {
                // 包括 503：保留未登记状态，下次 bootstrap 可重试；拉取不受影响。
            } catch (_: java.io.IOException) {
                // 网络恢复后可重试登记；拉取由 WorkManager 独立重试。
            }
        }
    }

    /** FCM 唤醒的一次性同步入队（由 PushMessagingService 调用）。 */
    fun enqueueSync(context: Context) {
        if (!notificationsEnabled(context)) return
        val request = OneTimeWorkRequest.Builder(PushSyncWorker::class.java)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(SYNC_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** 15 分钟周期拉取回退（Java 版无此机制；服务端 FCM 未配置时也能收到通知）。 */
    internal fun ensureWorkScheduled(context: Context) {
        if (!notificationsEnabled(context)) return
        val periodic = PeriodicWorkRequest.Builder(PushSyncWorker::class.java, 15, TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    fun cursorKey(serverUrl: String): String = "cursor:" + sha256(serverUrl)

    /** 登出：取消任务、吊销设备登记、清本地 FCM 状态。 */
    fun handleLoggedOut(context: Context, locator: ServiceLocator) {
        val appContext = context.applicationContext
        val work = WorkManager.getInstance(appContext)
        work.cancelUniqueWork(SYNC_WORK_NAME)
        work.cancelUniqueWork(PERIODIC_WORK_NAME)
        val serverUrl = locator.tokenStore.serverUrl
        if (!serverUrl.isNullOrBlank()) {
            prefs(appContext).edit()
                .remove("registration:" + sha256(serverUrl))
                .remove(cursorKey(serverUrl))
                .apply()
            // 401 触发的清理时令牌已被清空：不再试图调 unregister（防止再次 401 → 事件循环）
            if (locator.tokenStore.hasToken) {
                scope.launch {
                    runCatching { locator.api().unregisterPushDevice(locator.tokenStore.deviceId) }
                }
            }
        }
        locator.tokenStore.fcmToken = null
        // 会话失效也清空离线缓存（登出/换号不留数据）
        scope.launch { runCatching { locator.mailCache.wipeAll() } }
        runCatching {
            with(com.google.firebase.messaging.FirebaseMessaging.getInstance()) {
                isAutoInitEnabled = false
                deleteToken()
            }
        }
    }

    /** 本地通知（对齐 Java 版样式：锁屏公开版不含邮件内容）。 */
    fun showMailEvent(context: Context, event: NotificationEventDto) {
        if (!notificationsEnabled(context)) return
        if (Build.VERSION.SDK_INT >= 26) {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.let { manager ->
                val channel = NotificationChannel(CHANNEL_ID, "邮汇新邮件", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "收到新邮件时提醒；锁屏预览隐藏邮件内容。"
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                }
                manager.createNotificationChannel(channel)
            }
        }
        val eventId = if (event.id > 0) event.id else event.eventId
        if (eventId <= 0) return
        val accountLabel = event.account?.label?.trim().orEmpty().ifBlank { "邮箱" }
        var senderName = event.sender?.name?.trim().orEmpty()
        if (senderName.isBlank()) senderName = event.sender?.email?.trim().orEmpty()
        if (senderName.isBlank()) senderName = "新邮件"
        val subject = (event.subject ?: "(无主题)").replace(Regex("[\\r\\n]+"), " ").trim()
        var body = "$senderName：$subject"
        val code = event.verificationCode?.trim().orEmpty()
        if (code.isNotBlank() && !code.equals("null", ignoreCase = true)) body += "  验证码：$code"

        val openApp = android.content.Intent(context, MainActivity::class.java).apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val contentIntent = PendingIntent.getActivity(context, 0, openApp, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(com.youhui.mail.R.drawable.ic_stat_mail)
            .setContentTitle("新邮件 · $accountLabel")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_EMAIL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(com.youhui.mail.R.drawable.ic_stat_mail)
                    .setContentTitle("邮汇")
                    .setContentText("你有新邮件，解锁后打开邮汇查看。")
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .build()
            )
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        NotificationManagerCompat.from(context).notify("youhui-mail:$eventId", 0, builder.build())
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
