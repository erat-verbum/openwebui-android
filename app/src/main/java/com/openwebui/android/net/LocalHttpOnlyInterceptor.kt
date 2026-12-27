package com.openwebui.android.net

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Defense-in-depth for N1/D2: even if a stored/overridden URL contains public plain HTTP, the
 * native HTTP/WebSocket stack refuses to send the request unencrypted. Local-network HTTP is
 * still allowed after the setup warning.
 */
internal class LocalHttpOnlyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        if (url.scheme == "http" && !ServerUrl.isLocalNetworkHttp(url.toString())) {
            throw IOException("Plain HTTP is only allowed for a server on your local network.")
        }
        return chain.proceed(request)
    }
}
