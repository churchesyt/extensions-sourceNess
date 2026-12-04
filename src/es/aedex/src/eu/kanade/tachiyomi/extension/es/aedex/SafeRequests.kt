package eu.kanade.tachiyomi.extension.es.aedex

import okhttp3.HttpUrl
import okhttp3.Interceptor
import java.io.IOException

internal const val READER_FORM_HOST = "blayvia.com"
internal const val READER_SOCKET_HOST = "apiaedex.syakaihoken-web.com"
private const val READER_CAP_HOST = "cap.syakaihoken-web.com"

internal fun HttpUrl.isSecureHost(host: String): Boolean = isHttps && this.host == host && port == 443 && username.isEmpty() && password.isEmpty()

internal fun safeRequests(siteHost: () -> String, reader: Boolean = false) = Interceptor { chain ->
    var request = chain.request()
    val url = request.url
    val allowed = url.isSecureHost(siteHost()) ||
        (reader && (url.isSecureHost(READER_FORM_HOST) || url.isSecureHost(READER_CAP_HOST)))
    if (!allowed) throw IOException("Aedex intentó conectar con un destino no permitido.")

    repeat(6) {
        val response = chain.proceed(request)
        if (!response.isRedirect) return@Interceptor response
        val destination = response.header("Location")?.let(request.url::resolve)
        response.close()
        if (destination == null || !destination.isSecureHost(request.url.host)) {
            throw IOException("Aedex intentó redirigir a un destino no permitido.")
        }
        request = request.newBuilder().url(destination).apply {
            if (response.code in 300..303 && request.method != "GET" && request.method != "HEAD") {
                get()
                removeHeader("Transfer-Encoding")
                removeHeader("Content-Length")
                removeHeader("Content-Type")
            }
        }.build()
    }
    throw IOException("Aedex devolvió demasiadas redirecciones.")
}
