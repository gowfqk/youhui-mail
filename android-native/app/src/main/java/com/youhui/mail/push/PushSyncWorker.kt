package com.youhui.mail.push

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.youhui.mail.YouhuiApplication
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 拉取通知详情（移植自 WebView 版 PushSyncWorker.java）：
 * - 凭 Bearer 令牌（无 Cookie）；401 静默结束（等重新登录后 Worker 会跳过）
 * - 游标存于 youhui_push prefs（按服务器地址哈希分键）；每轮最多 5 页
 * - 服务端 5xx/网络失败 → retry；详情只在本地生成通知
 */
class PushSyncWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result = syncMutex.withLock { syncEvents() }

    private suspend fun syncEvents(): Result {
        val context = applicationContext
        if (!PushClient.notificationsEnabled(context)) return Result.success()
        val locator = (context as? YouhuiApplication)?.serviceLocator ?: return Result.success()
        val store = locator.tokenStore
        val serverUrl = store.serverUrl ?: return Result.success()
        val sessionToken = store.token ?: return Result.success()
        fun isCurrentSession() = store.hasToken && store.serverUrl == serverUrl && store.token == sessionToken
        if (!isCurrentSession()) return Result.success() // 无会话：静默结束，等下次登录

        val settings = PushClient.prefs(context)
        val cursorKey = PushClient.cursorKey(serverUrl)
        try {
            val api = locator.api()
            currentCoroutineContext().ensureActive()
            if (isStopped || !isCurrentSession()) return Result.success()
            if (!settings.contains(cursorKey)) {
                // 省略 after 获取服务器当前基线；首次拉取绝不提示历史事件。
                val baseline = api.events()
                currentCoroutineContext().ensureActive()
                if (isStopped || !isCurrentSession()) return Result.success()
                settings.edit().putLong(cursorKey, Math.max(0L, baseline.cursor)).apply()
                return Result.success()
            }
            var cursor = Math.max(0L, settings.getLong(cursorKey, 0L))
            var pages = 0
            while (pages < 5) {
                currentCoroutineContext().ensureActive()
                if (isStopped || !isCurrentSession()) return Result.success()
                pages++
                val response = api.events(after = cursor)
                currentCoroutineContext().ensureActive()
                if (isStopped || !isCurrentSession()) return Result.success()
                for (event in response.events) {
                    currentCoroutineContext().ensureActive()
                    if (isStopped || !isCurrentSession()) return Result.success()
                    PushClient.showMailEvent(context, event)
                }
                val nextCursor = Math.max(cursor, response.cursor)
                if (response.events.isNotEmpty() && nextCursor <= cursor) return Result.retry()
                currentCoroutineContext().ensureActive()
                if (isStopped || !isCurrentSession()) return Result.success()
                settings.edit().putLong(cursorKey, nextCursor).apply()
                cursor = nextCursor
                if (response.events.size < 50) return Result.success()
            }
            return Result.retry()
        } catch (error: retrofit2.HttpException) {
            return when (error.code()) {
                408, 429 -> Result.retry()
                in 500..599 -> Result.retry()
                else -> Result.success() // 包括 401：等重新登录后再启用。
            }
        } catch (_: java.io.IOException) {
            return Result.retry()
        }
    }

    private companion object {
        // 周期任务与 FCM/首次一次性任务共享游标，必须串行读取、提示和写回。
        val syncMutex = Mutex()
    }
}
