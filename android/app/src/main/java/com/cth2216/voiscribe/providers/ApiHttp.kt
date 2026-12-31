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
import okhttp3.Response

object ApiLimits {
    const val STT_TIMEOUT_SEC = 60L
    const val POLISHER_TIMEOUT_SEC = 15L
    const val LOCAL_POLISHER_TIMEOUT_SEC = 30L
    const val MAX_RESPONSE_BYTES = 10 * 1024 * 1024
}

/** Single-attempt HTTP for key-bearing API calls: no retries, no redirects, bounded time and size. */
internal object ApiHttp {
    fun client(timeoutSec: Long): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(minOf(timeoutSec, 15L), TimeUnit.SECONDS)
        .readTimeout(timeoutSec, TimeUnit.SECONDS)
        .writeTimeout(timeoutSec, TimeUnit.SECONDS)
        .callTimeout(timeoutSec, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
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
