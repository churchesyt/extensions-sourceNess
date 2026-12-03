package eu.kanade.tachiyomi.extension.es.aedex

import android.graphics.Bitmap
import keiyoushi.lib.imagedecoder.ImageDecoder
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException

internal class CoverInterceptor(private val host: () -> String) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isSuccessful || request.method != "GET" || request.url.host != host() || !request.url.encodedPath.startsWith("/assets/")) {
            return response
        }
        val type = response.body.contentType()
        if (type?.type != "image" || type.subtype != "avif") return response

        val bytes = response.body.bytes()
        val png = staticPng(bytes) ?: return response.newBuilder().body(bytes.toResponseBody(type)).build()
        val body = png.asResponseBody("image/png".toMediaType(), png.size)
        return response.newBuilder()
            .header("Content-Type", "image/png")
            .header("Content-Length", body.contentLength().toString())
            .removeHeader("Content-Encoding")
            .body(body)
            .build()
    }

    private fun staticPng(bytes: ByteArray): Buffer? {
        val bitmap = try {
            ImageDecoder.decode(bytes)
        } catch (_: IOException) {
            return null
        }
        return try {
            val buffer = Buffer()
            buffer.takeIf { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it.outputStream()) }
        } finally {
            bitmap.recycle()
        }
    }
}
