package com.youhui.mail.data.remote

import com.youhui.mail.data.local.TokenStore
import com.youhui.mail.data.local.UnauthorizedBus
import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route

/**
 * 401 处理：清除本地令牌并通知 UI 回到登录页（设计文档 A1.5）。
 * 不自动重试（避免用失效凭据死循环）；刷新逻辑由用户重新登录完成。
 */
class TokenAuthenticator(private val tokenStore: TokenStore) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.code != 401) return null
        // 未携带令牌的请求（如密码登录）返回 401 只表示密码错误，不是会话失效
        if (response.request.header("Authorization") == null) return null
        // 改密码时当前密码错误同样返回 401，会话本身仍有效
        if (response.request.url.encodedPath.endsWith("/api/password")) return null
        tokenStore.clearSession()
        UnauthorizedBus.emit()
        return null
    }
}
