package io.github.leosonus.runningpull.network

import android.util.Log
import io.github.leosonus.runningpull.network.GarminAuth.Companion.applyNativeHeaders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Garmin API로 GET 하나를 보내는 방식. 엔드포인트와 응답 해석은 [GarminClient]가 맡고,
 * 여기서는 "어떻게 보내느냐"만 갈아 끼운다.
 *
 * [path]는 `activitylist-service/...`처럼 서비스 이름부터 쓴다(호스트·`gc-api` 없이).
 */
interface GarminTransport {
    suspend fun getText(path: String): String
    suspend fun getBytes(path: String): ByteArray
}

/**
 * DI OAuth 토큰으로 `connectapi.garmin.com`을 **일반 HTTP로** 부른다.
 *
 * 웹(`connect.garmin.com/gc-api`)은 브라우저가 아닌 클라이언트를 Cloudflare가 403으로 막아서
 * 숨은 WebView 안의 fetch로 돌아가야 했지만, connectapi는 가민 모바일 앱이 쓰는 호스트라
 * 그런 차단이 없다(2026-12-20 실기기에서 `HttpURLConnection`으로 200 확인).
 *
 * 실패 처리 정책은 [GarminWebBridge]와 같다: 일시적 실패(네트워크·5xx·429)는 1초→3초 간격
 * 최대 3회, 401/403은 토큰을 한 번 갱신해 다시 보내고 그래도 안 되면 [GarminAuthException].
 */
class GarminTokenTransport(private val auth: GarminAuth) : GarminTransport {

    override suspend fun getText(path: String): String =
        String(withRetry(path, TEXT_TIMEOUT_MS, ACCEPT_JSON), Charsets.UTF_8)

    /**
     * fit(zip) 다운로드. `Accept: application/json`으로 보내면 **HTTP 406**이 온다(실기기 실측) —
     * 파일 응답이라 아무거나 받겠다고 해야 한다.
     */
    override suspend fun getBytes(path: String): ByteArray = withRetry(path, BINARY_TIMEOUT_MS, ACCEPT_ANY)

    private suspend fun withRetry(path: String, timeoutMs: Int, accept: String): ByteArray {
        var lastError: GarminNetworkException? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            if (attempt > 0) delay(RETRY_DELAYS_MS[attempt - 1])
            try {
                return getAuthorized(path, timeoutMs, accept)
            } catch (e: GarminNetworkException) {
                lastError = e
                Log.w(TAG, "요청 실패 (${attempt + 1}/$MAX_ATTEMPTS): ${e.message}")
            }
        }
        throw lastError ?: GarminApiException("요청에 실패했습니다")
    }

    /** 401/403이면 토큰을 한 번 갱신해 다시 보낸다. 두 번째도 거절이면 로그인이 끊긴 것이다. */
    private suspend fun getAuthorized(path: String, timeoutMs: Int, accept: String): ByteArray {
        val token = auth.accessToken()
        val (status, body) = get(path, token, timeoutMs, accept)
        if (status != 401 && status != 403) return checkStatus(status, body)

        val renewed = auth.accessToken(rejected = token)
        val (retryStatus, retryBody) = get(path, renewed, timeoutMs, accept)
        if (retryStatus == 401 || retryStatus == 403) {
            throw GarminAuthException("가민이 로그인 토큰을 거절했습니다 (HTTP $retryStatus)")
        }
        return checkStatus(retryStatus, retryBody)
    }

    private fun checkStatus(status: Int, body: ByteArray): ByteArray = when {
        status in 200..299 -> body
        status == 429 || status >= 500 -> throw GarminNetworkException("HTTP $status")
        else -> throw GarminApiException("HTTP $status")
    }

    private suspend fun get(path: String, token: String, timeoutMs: Int, accept: String): Pair<Int, ByteArray> =
        withContext(Dispatchers.IO) {
            val connection = try {
                (URL(GarminAuth.API_BASE + path).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = timeoutMs
                    applyNativeHeaders()
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", accept)
                }
            } catch (e: IOException) {
                throw GarminNetworkException("가민 서버에 연결하지 못했습니다")
            }
            try {
                val status = connection.responseCode
                val stream = if (status < 400) connection.inputStream else connection.errorStream
                status to (stream?.use { it.readBytes() } ?: ByteArray(0))
            } catch (e: IOException) {
                // 연결 실패·타임아웃·도중 끊김 전부 여기로 온다. 재시도 대상이다.
                throw GarminNetworkException("네트워크 연결이 끊겼습니다 (${e.javaClass.simpleName})")
            } finally {
                connection.disconnect()
            }
        }

    companion object {
        private const val TAG = "GarminTokenTransport"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val TEXT_TIMEOUT_MS = 30_000
        private const val BINARY_TIMEOUT_MS = 120_000
        private const val MAX_ATTEMPTS = 3
        private const val ACCEPT_JSON = "application/json"
        private const val ACCEPT_ANY = "*/*"
        private val RETRY_DELAYS_MS = longArrayOf(1_000L, 3_000L)
    }
}
