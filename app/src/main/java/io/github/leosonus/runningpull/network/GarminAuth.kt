package io.github.leosonus.runningpull.network

import android.util.Base64
import io.github.leosonus.runningpull.data.DiTokens
import io.github.leosonus.runningpull.data.TokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 가민 **모바일 앱(Garmin Connect Mobile)** 과 같은 DI OAuth 토큰으로 인증한다.
 *
 * 웹사이트 세션 쿠키는 수명이 짧아 로그인이 자주 풀렸다. 모바일 앱 토큰은
 * 액세스 토큰(약 20시간, JWT) + 리프레시 토큰(30일, **갱신할 때마다 다시 30일**)이라
 * 한 번 로그인하면 앱을 쓰는 동안 계속 유지된다.
 *
 * 흐름 (2026-12-20 실기기 실측으로 전부 확인):
 * 1. WebView로 [MOBILE_SIGN_IN_URL]을 열어 사용자가 로그인 → [SERVICE_URL]`?ticket=ST-...`
 * 2. [exchangeTicket]: 티켓을 [TOKEN_URL]에 POST → access/refresh 토큰
 * 3. 데이터는 `connectapi.garmin.com`에 `Authorization: Bearer` 로 GET (WebView 불필요)
 * 4. 액세스 토큰이 만료 10분 전이거나 401을 받으면 [accessToken]이 리프레시한다
 *
 * client_id·헤더는 가민 공식 앱의 것을 그대로 쓴다(garminconnect 0.3.21과 동일). 가민이
 * client_id를 분기마다 바꾸므로(2024Q4 → 2025Q2) 후보를 순서대로 시도한다. 전부 실패하면
 * 로그인 화면이 기존 웹 세션 방식으로 물러난다.
 *
 * **토큰과 티켓은 절대 로그에 남기지 않는다** — 계정 전체 접근권이다.
 */
class GarminAuth(private val store: TokenStore) {

    private val mutex = Mutex()

    fun hasTokens(): Boolean = store.hasTokens()

    /**
     * 로그인으로 받은 서비스 티켓을 토큰으로 바꿔 저장한다. 티켓은 한 번만 쓸 수 있고 금방
     * 만료되므로 받자마자 부른다.
     *
     * 429(요청 과다)면 다른 client_id로 넘어가지 않고 바로 멈춘다 — 연타하면 더 오래 막힌다.
     */
    suspend fun exchangeTicket(ticket: String) = withContext(Dispatchers.IO) {
        var lastStatus = 0
        for (clientId in DI_CLIENT_IDS) {
            val form = formOf(
                "client_id" to clientId,
                "service_ticket" to ticket,
                "grant_type" to DI_GRANT_TYPE,
                // 로그인 때 쓴 service와 같아야 교환이 된다.
                "service_url" to SERVICE_URL
            )
            val (status, body) = postToken(clientId, form, "application/json,text/html;q=0.9,*/*;q=0.8")
            lastStatus = status
            when {
                status == 200 -> {
                    store.save(parseTokens(body, clientId, previousRefresh = null))
                    return@withContext
                }
                status == 429 -> throw GarminNetworkException(
                    "가민 로그인 요청이 너무 잦다고 거절됐습니다. 잠시 뒤 다시 시도해주세요."
                )
            }
        }
        throw GarminApiException("로그인 토큰을 발급받지 못했습니다 (HTTP $lastStatus)")
    }

    /**
     * 쓸 수 있는 액세스 토큰. 만료가 가까우면 먼저 갱신한다.
     *
     * [rejected]: 방금 서버가 401로 거절한 토큰. 주면 만료 시각과 상관없이 갱신한다. 다만
     * 그 사이 다른 요청이 이미 갱신해 저장된 토큰이 바뀌었으면 새로 갱신하지 않고 그것을 준다.
     */
    suspend fun accessToken(rejected: String? = null): String = mutex.withLock {
        val current = store.load()
            ?: throw GarminAuthException("저장된 로그인 정보가 없습니다")
        val mustRefresh = if (rejected != null) {
            current.accessToken == rejected
        } else {
            System.currentTimeMillis() / 1000 > jwtExpiry(current.accessToken) - EARLY_REFRESH_SEC
        }
        if (!mustRefresh) return@withLock current.accessToken
        refreshLocked(current).accessToken
    }

    private suspend fun refreshLocked(current: DiTokens): DiTokens = withContext(Dispatchers.IO) {
        val form = formOf(
            "grant_type" to "refresh_token",
            "client_id" to current.clientId,
            "refresh_token" to current.refreshToken
        )
        val (status, body) = postToken(current.clientId, form, "application/json")
        when {
            status == 200 -> parseTokens(body, current.clientId, current.refreshToken).also(store::save)
            // 리프레시 토큰이 만료(30일 미사용)됐거나 취소됨 — 다시 로그인하는 수밖에 없다.
            status == 400 || status == 401 || status == 403 ->
                throw GarminAuthException("로그인이 만료됐습니다 (토큰 갱신 HTTP $status)")
            // 429에서 재시도하면 더 오래 막힌다. 네트워크 오류로 분류해 재시도 루프를 태우지 않는다.
            status == 429 -> throw GarminApiException("가민이 토큰 갱신 요청을 잠시 막았습니다 (HTTP 429)")
            else -> throw GarminNetworkException("토큰 갱신에 실패했습니다 (HTTP $status)")
        }
    }

    /**
     * 응답에 새 refresh_token이 없으면 기존 것을 유지한다. 실제 client_id는 JWT의 `client_id`
     * 클레임이 정본이다(교환에 쓴 후보와 다를 수 있다).
     */
    private fun parseTokens(body: String, fallbackClientId: String, previousRefresh: String?): DiTokens {
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw GarminApiException("토큰 응답을 해석하지 못했습니다")
        }
        val access = json.optString("access_token")
        val refresh = json.optString("refresh_token").ifBlank { previousRefresh.orEmpty() }
        if (access.isBlank() || refresh.isBlank()) throw GarminApiException("토큰 응답에 토큰이 없습니다")
        val clientId = jwtClaims(access)?.optString("client_id")?.takeIf { it.isNotBlank() }
            ?: fallbackClientId
        return DiTokens(access, refresh, clientId, System.currentTimeMillis())
    }

    private fun postToken(clientId: String, form: String, accept: String): Pair<Int, String> {
        val connection = try {
            (URL(TOKEN_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                applyNativeHeaders()
                setRequestProperty(
                    "Authorization",
                    // 콜론 뒤가 비어 있는 Basic 인증 — 공식 앱과 같다.
                    "Basic " + Base64.encodeToString("$clientId:".toByteArray(), Base64.NO_WRAP)
                )
                setRequestProperty("Accept", accept)
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Cache-Control", "no-cache")
            }
        } catch (e: IOException) {
            throw GarminNetworkException("가민 인증 서버에 연결하지 못했습니다")
        }
        return try {
            connection.outputStream.use { it.write(form.toByteArray()) }
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            status to (stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: "")
        } catch (e: IOException) {
            throw GarminNetworkException("가민 인증 서버와 통신 중 연결이 끊겼습니다")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        /** 로그인 페이지 — 가민 안드로이드 앱이 여는 것과 같다. */
        const val SERVICE_URL = "https://mobile.integration.garmin.com/gcm/android"
        val MOBILE_SIGN_IN_URL =
            "https://sso.garmin.com/mobile/sso/en_US/sign-in?clientId=GCM_ANDROID_DARK&service=" +
                URLEncoder.encode(SERVICE_URL, "UTF-8")

        /** 데이터 API. 웹의 `connect.garmin.com/gc-api/X`와 같은 서비스, 같은 응답 모양이다. */
        const val API_BASE = "https://connectapi.garmin.com/"

        private const val TOKEN_URL = "https://diauth.garmin.com/di-oauth2-service/oauth/token"
        private const val DI_GRANT_TYPE =
            "https://connectapi.garmin.com/di-oauth2-service/oauth/grant/service_ticket"

        /** 순서대로 시도한다. 2026-12-20 실측: 첫 번째로 성공. */
        private val DI_CLIENT_IDS = listOf(
            "GARMIN_CONNECT_MOBILE_ANDROID_DI_2025Q2",
            "GARMIN_CONNECT_MOBILE_ANDROID_DI_2024Q4",
            "GARMIN_CONNECT_MOBILE_ANDROID_DI",
            "GARMIN_CONNECT_MOBILE_IOS_DI",
        )

        /** 만료 직전에 실패하지 않도록 10분 일찍 갱신한다. */
        private const val EARLY_REFRESH_SEC = 600L
        private const val TIMEOUT_MS = 30_000

        /** 공식 앱과 같은 식별 헤더. 다르게 보내면 가민이 거부할 수 있다. */
        private val NATIVE_HEADERS = mapOf(
            "User-Agent" to "GCM-Android-5.23",
            "X-Garmin-User-Agent" to "com.garmin.android.apps.connectmobile/5.23; ; " +
                "Google/sdk_gphone64_arm64/google; Android/33; Dalvik/2.1.0",
            "X-Garmin-Paired-App-Version" to "10861",
            "X-Garmin-Client-Platform" to "Android",
            "X-App-Ver" to "10861",
            "X-Lang" to "en",
            "X-GCExperience" to "GC5",
            "Accept-Language" to "en-US,en;q=0.9",
        )

        fun HttpURLConnection.applyNativeHeaders() {
            NATIVE_HEADERS.forEach { (k, v) -> setRequestProperty(k, v) }
        }

        /** 로그인 페이지 응답·URL에서 서비스 티켓을 찾는 패턴. */
        val TICKET_REGEX = Regex("[?&]ticket=(ST-[^&\\s\"#]+)")

        private fun formOf(vararg pairs: Pair<String, String>): String =
            pairs.joinToString("&") { (k, v) ->
                URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
            }

        private fun jwtClaims(jwt: String): JSONObject? = try {
            val payload = jwt.split(".")[1]
            JSONObject(String(Base64.decode(payload, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)))
        } catch (e: Exception) {
            null
        }

        /** JWT `exp`(epoch 초). 못 읽으면 0 → 곧바로 갱신하게 된다. */
        private fun jwtExpiry(jwt: String): Long = jwtClaims(jwt)?.optLong("exp", 0L) ?: 0L
    }
}
