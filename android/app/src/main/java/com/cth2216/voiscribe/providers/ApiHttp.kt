package com.cth2216.voiscribe.providers

import com.cth2216.voiscribe.security.SecretRedactor
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

object ApiLimits {
    const val STT_TIMEOUT_SEC = 60L
    const val POLISHER_TIMEOUT_SEC = 15L
    const val LOCAL_POLISHER_TIMEOUT_SEC = 30L
    const val MODEL_LIST_TIMEOUT_SEC = 10L
    const val MAX_RESPONSE_BYTES = 10 * 1024 * 1024
}

/** Single-attempt HTTP for key-bearing API calls: no retries, no redirects, bounded time and size. */
internal object ApiHttp {
    fun client(timeoutSec: Long, direct: Boolean = false): OkHttpClient = OkHttpClient.Builder()
        .apply { if (direct) proxy(java.net.Proxy.NO_PROXY) }
        .connectTimeout(minOf(timeoutSec, 15L), TimeUnit.SECONDS)
        .readTimeout(timeoutSec, TimeUnit.SECONDS)
        .writeTimeout(timeoutSec, TimeUnit.SECONDS)
        .callTimeout(timeoutSec, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        // OkHttp can otherwise replay a POST on 503 with Retry-After: 0.
        .addInterceptor { chain ->
            val request = chain.request()
            // The network security config cannot allow only private IP ranges, so external HTTP stops here.
            if (!request.isHttps && !CustomServerUrl.isPrivateHost(request.url.host)) {
                throw IOException("Cleartext HTTP is limited to private hosts")
            }
            val body = request.body
            if (body == null) chain.proceed(request) else {
                val once = object : RequestBody() {
                    override fun contentType() = body.contentType()
                    override fun contentLength() = body.contentLength()
                    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
                    override fun isOneShot() = true
                }
                chain.proceed(request.newBuilder().method(request.method, once).build())
            }
        }
        // The one-shot body cannot stop that replay for a GET, so OkHttp must not see the header.
        .addNetworkInterceptor { chain ->
            chain.proceed(chain.request()).newBuilder().removeHeader("Retry-After").build()
        }
        .build()

    /** Runs [request] once and returns the parsed JSON body. Cancelling the coroutine cancels the call. */
    suspend fun json(
        client: OkHttpClient,
        request: Request,
        providerName: String,
        maxResponseBytes: Int = ApiLimits.MAX_RESPONSE_BYTES,
    ): JsonObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(map(e))
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { resp ->
                        if (!resp.isSuccessful) {
                            throw ProviderException.Http(
                                resp.code,
                                SecretRedactor.friendlyHttpError(resp.code, providerName),
                            )
                        }
                        GeminiProtocolHelpers.readBoundedJson(resp, maxResponseBytes)
                    }
                }
                result.fold(
                    onSuccess = { continuation.resume(it) },
                    onFailure = { continuation.resumeWithException(if (it is IOException) map(it) else it) },
                )
            }
        })
    }

    // callTimeout surfaces as a plain InterruptedIOException, not SocketTimeoutException.
    private fun map(e: IOException): ProviderException =
        if (e is InterruptedIOException) {
            ProviderException.Timeout(SecretRedactor.friendlyNetworkError(true))
        } else {
            ProviderException.Network(SecretRedactor.friendlyNetworkError(false))
        }
}
