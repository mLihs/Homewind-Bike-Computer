package io.homewind.karoo.light.setup

import io.homewind.karoo.light.LightLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * HTTPS client for the Xiaomi and Dyson clouds: its own OkHttp client, separate from the one
 * that talks plain HTTP to Homewind on the LAN. HTTPS only, no redirects followed (the login
 * follows them by hand), no cookie jar of its own, nothing logged but host and status.
 */
class OkCloudHttp : CloudHttp {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    override fun perform(request: CloudRequest): CloudResponse {
        if (!CloudUrl.isHttps(request.url)) return CloudResponse(CloudResponse.REFUSED)
        val host = CloudUrl.host(request.url)
        return try {
            val builder = Request.Builder().url(request.url)
            request.headers.forEach { (name, value) -> builder.header(name, value) }
            val body = request.body?.toByteArray(Charsets.UTF_8)?.toRequestBody(null)
            builder.method(request.method, body ?: if (request.method == "POST") ByteArray(0).toRequestBody(null) else null)
            val timeout = request.timeoutMs.toLong()
            val call = client.newBuilder()
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .writeTimeout(timeout, TimeUnit.MILLISECONDS)
                .callTimeout(timeout + 10_000, TimeUnit.MILLISECONDS)
                .build()
                .newCall(builder.build())
            call.execute().use { res ->
                val headers = ArrayList<Pair<String, String>>()
                for (i in 0 until res.headers.size) headers += res.headers.name(i) to res.headers.value(i)
                val bytes = try {
                    val source = res.body?.source()
                    if (source == null) ByteArray(0)
                    else {
                        source.request(MAX_BODY + 1)
                        if (source.buffer.size > MAX_BODY) return CloudResponse(CloudResponse.UNREADABLE)
                        source.buffer.readByteArray()
                    }
                } catch (e: SocketTimeoutException) {
                    // Headers came, the body did not: the long poll is still waiting.
                    ByteArray(0)
                } catch (e: Exception) {
                    return CloudResponse(CloudResponse.UNREADABLE)
                }
                LightLog.d("cloud $host: HTTP ${res.code}")
                CloudResponse(res.code, headers, bytes)
            }
        } catch (e: SocketTimeoutException) {
            CloudResponse(CloudResponse.TIMEOUT)
        } catch (e: InterruptedIOException) {
            CloudResponse(CloudResponse.TIMEOUT)
        } catch (e: Exception) {
            LightLog.d("cloud $host: ${e.javaClass.simpleName}")
            CloudResponse(CloudResponse.NO_CONNECTION)
        }
    }

    private companion object {
        /** Largest answer read (a device list of a big account stays far below). */
        const val MAX_BODY = 2L * 1024 * 1024
    }
}
