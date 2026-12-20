package io.github.leosonus.runningpull.network

import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resumeWithException

/**
 * **예비 경로.** 기본은 [GarminTokenTransport](모바일 앱 토큰)이고, 토큰 발급이 안 돼 웹 세션
 * 쿠키로 로그인했을 때만 이걸 쓴다(2026-12-20 전환). 가민이 앱 client_id를 바꿔 토큰 교환이
 * 깨져도 앱이 멈추지 않게 남겨 둔다.
 *
 * connect.garmin.com에 로그인되어 있는 WebView 안에서 그대로 fetch()를 실행해 데이터를 가져온다.
 * 외부 HTTP 클라이언트(OkHttp 등)로 같은 요청을 보내면 Cloudflare 봇 차단에 걸려 403이 나기 때문에,
 * 실제 로그인 세션을 쥐고 있는 브라우저 컨텍스트(쿠키, csrf, TLS 지문 전부 포함)를 그대로 재사용한다.
 *
 * 실패는 세 갈래로 나눠서 올려보낸다. 세션 만료([GarminAuthException])는 재로그인 말고는 방법이
 * 없으니 즉시 위로 던지고, 일시적 오류([GarminNetworkException])는 여기서 몇 번 재시도한 뒤에
 * 던진다. 응답이 영영 안 오는 경우를 대비해 모든 대기에는 타임아웃이 걸려 있다.
 */
class GarminWebBridge(private val webView: WebView) : GarminTransport {

    private enum class PageState { LOADING, READY, FAILED }

    /** JS 콜백은 WebView의 JavaBridge 스레드에서 들어오므로 스레드 안전한 맵이어야 한다. */
    private val pending = ConcurrentHashMap<String, CancellableContinuation<String>>()

    private val lock = Any()
    private val readyWaiters = mutableListOf<CancellableContinuation<Unit>>()
    private var state = PageState.LOADING
    private var loadFailure: GarminApiException? = null

    init {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.addJavascriptInterface(Bridge(), "AndroidBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                if (url == null) return
                if (isSignInUrl(url)) {
                    // 세션이 만료되면 Garmin이 로그인 페이지로 돌려보낸다. 다만 로그인이
                    // 멀쩡해도 sso 도메인을 잠깐 거쳐 갈 때가 있어서 여기서 바로 만료로
                    // 단정하면 오탐이 난다. 잠시 뒤에도 여전히 로그인 페이지에 머물러 있을
                    // 때만 세션이 끊긴 것으로 본다.
                    view.postDelayed({
                        val settled = view.url
                        if (settled != null && isSignInUrl(settled)) {
                            markFailed(GarminAuthException("Garmin 로그인 페이지에 머물러 있습니다 (세션 만료)"))
                        }
                    }, SIGN_IN_CONFIRM_DELAY_MS)
                    return
                }
                if (url.startsWith("https://connect.garmin.com/")) markReady()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                markFailed(GarminNetworkException("$PAGE_LOAD_FAILED (${error.description})"))
            }
        }
        webView.loadUrl(BASE_URL)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onSuccess(requestId: String, data: String) {
            pending.remove(requestId)?.resume(data, onCancellation = null)
        }

        @JavascriptInterface
        fun onError(requestId: String, kind: String, message: String) {
            val exception = when (kind) {
                KIND_AUTH -> GarminAuthException(message)
                KIND_NETWORK -> GarminNetworkException(readableNetworkMessage(message))
                KIND_SERVER -> GarminNetworkException(message)
                else -> GarminApiException(message)
            }
            pending.remove(requestId)?.resumeWithException(exception)
        }
    }

    // ---- 페이지 로딩 상태 ---------------------------------------------------

    private fun markReady() {
        val waiters = synchronized(lock) {
            if (state == PageState.READY) return
            state = PageState.READY
            loadFailure = null
            readyWaiters.toList().also { readyWaiters.clear() }
        }
        waiters.forEach { it.resume(Unit, onCancellation = null) }
    }

    private fun markFailed(error: GarminApiException) {
        val waiters = synchronized(lock) {
            state = PageState.FAILED
            loadFailure = error
            readyWaiters.toList().also { readyWaiters.clear() }
        }
        Log.w(TAG, "페이지 로딩 실패: ${error.message}")
        waiters.forEach { it.resumeWithException(error) }
    }

    /** 지난 로드가 실패했으면 다음 요청을 위해 한 번 더 띄워본다. */
    private fun reloadPage() {
        synchronized(lock) {
            if (state == PageState.LOADING) return
            state = PageState.LOADING
            loadFailure = null
        }
        webView.post { webView.loadUrl(BASE_URL) }
    }

    private suspend fun awaitReady() {
        val current = synchronized(lock) { state }
        if (current == PageState.READY) return
        if (current == PageState.FAILED) reloadPage()

        try {
            withTimeout(READY_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val resumeNow: (() -> Unit)? = synchronized(lock) {
                        when (state) {
                            PageState.READY -> ({ cont.resume(Unit, onCancellation = null) })
                            PageState.FAILED -> {
                                val error = loadFailure ?: GarminNetworkException(PAGE_LOAD_FAILED)
                                ({ cont.resumeWithException(error) })
                            }
                            PageState.LOADING -> {
                                readyWaiters.add(cont)
                                null
                            }
                        }
                    }
                    cont.invokeOnCancellation { synchronized(lock) { readyWaiters.remove(cont) } }
                    resumeNow?.invoke()
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw GarminNetworkException(
                "Garmin 페이지를 여는 데 너무 오래 걸립니다. 네트워크 상태를 확인해주세요."
            )
        }
    }

    // ---- 요청 --------------------------------------------------------------

    /**
     * 한 번의 fetch. 응답이 영영 안 돌아오는 경우(WebView가 죽거나 요청이 묶여버린 경우)를 대비해
     * 타임아웃을 걸고, 타임아웃되면 대기 목록에서 스스로를 지운다.
     */
    private suspend fun fetchOnce(url: String, binary: Boolean): String {
        awaitReady()
        val requestId = UUID.randomUUID().toString()
        val timeoutMs = if (binary) BINARY_TIMEOUT_MS else TEXT_TIMEOUT_MS
        return try {
            withTimeout(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    pending[requestId] = cont
                    cont.invokeOnCancellation { pending.remove(requestId) }
                    val js = buildFetchJs(url, requestId, binary)
                    webView.post { webView.evaluateJavascript(js, null) }
                }
            }
        } catch (e: TimeoutCancellationException) {
            pending.remove(requestId)
            throw GarminNetworkException("응답이 없어 요청을 중단했습니다 (${timeoutMs / 1000}초 초과)")
        }
    }

    /**
     * 일시적인 실패는 잠깐 쉬었다 다시 시도한다. 세션 만료나 4xx처럼 다시 해도 결과가 같을
     * 실패는 재시도하지 않고 그대로 올려보낸다.
     */
    private suspend fun fetchViaPage(url: String, binary: Boolean): String {
        var lastError: GarminNetworkException? = null
        for (attempt in 0 until MAX_ATTEMPTS) {
            if (attempt > 0) delay(RETRY_DELAYS_MS[attempt - 1])
            try {
                val body = fetchOnce(url, binary)
                if (!binary) requireJsonBody(body)
                return body
            } catch (e: GarminNetworkException) {
                lastError = e
                Log.w(TAG, "요청 실패 (${attempt + 1}/$MAX_ATTEMPTS): ${e.message}")
            }
        }
        throw lastError ?: GarminApiException("요청에 실패했습니다")
    }

    /** 세션이 끊기면 API가 JSON 대신 로그인 페이지 HTML을 200으로 내려주기도 한다. */
    private fun requireJsonBody(body: String) {
        if (body.trimStart().startsWith("<")) {
            throw GarminAuthException("JSON 대신 HTML 페이지가 돌아왔습니다 (세션 만료로 보임)")
        }
    }

    private fun buildFetchJs(url: String, requestId: String, binary: Boolean): String {
        val resultExpr = if (binary) {
            "r.arrayBuffer().then(function(buf){" +
                "var b=new Uint8Array(buf);var s='';" +
                "for (var i=0;i<b.length;i++) s+=String.fromCharCode(b[i]);" +
                "return btoa(s);})"
        } else {
            "r.text()"
        }
        return """
            (function() {
              function findCsrf() {
                try {
                  var m = document.querySelector('meta[name="csrf-token"]');
                  if (m && m.content) return m.content;
                } catch (e) {}
                try { if (window.Garmin && window.Garmin.csrfToken) return window.Garmin.csrfToken; } catch (e) {}
                try { var l = localStorage.getItem('csrfToken'); if (l) return l; } catch (e) {}
                try { var s = sessionStorage.getItem('csrfToken'); if (s) return s; } catch (e) {}
                return '';
              }
              function isSignIn(u) {
                return !!u && (u.indexOf('/signin') >= 0 || u.indexOf('sso.garmin.com') >= 0);
              }
              fetch("$url", {
                method: 'GET',
                credentials: 'include',
                headers: {
                  'accept': '*/*',
                  'cache-control': 'no-cache',
                  'pragma': 'no-cache',
                  'x-app-ver': '5.24.1.1',
                  'connect-csrf-token': findCsrf()
                }
              }).then(function(r) {
                if (isSignIn(r.url)) {
                  AndroidBridge.onError("$requestId", '$KIND_AUTH', '로그인 페이지로 리다이렉트됨');
                  return;
                }
                if (!r.ok) {
                  var kind = (r.status === 401 || r.status === 403) ? '$KIND_AUTH'
                           : (r.status >= 500 ? '$KIND_SERVER' : '$KIND_API');
                  AndroidBridge.onError("$requestId", kind, 'HTTP ' + r.status);
                  return;
                }
                return $resultExpr.then(function(data) {
                  AndroidBridge.onSuccess("$requestId", data);
                });
              }).catch(function(e) {
                AndroidBridge.onError("$requestId", '$KIND_NETWORK', String(e));
              });
            })();
        """.trimIndent()
    }

    // ---- GarminTransport ---------------------------------------------------

    override suspend fun getText(path: String): String = fetchViaPage(BASE_API + path, binary = false)

    /** WebView에서는 바이너리를 base64 문자열로 받아 온다. */
    override suspend fun getBytes(path: String): ByteArray {
        val base64 = fetchViaPage(BASE_API + path, binary = true)
        return try {
            Base64.decode(base64, Base64.DEFAULT)
        } catch (e: IllegalArgumentException) {
            throw GarminApiException("내려받은 파일을 읽지 못했습니다: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "GarminWebBridge"
        private const val BASE_URL = "https://connect.garmin.com/modern/"
        private const val BASE_API = "https://connect.garmin.com/gc-api/"
        private const val PAGE_LOAD_FAILED = "Garmin 페이지를 열지 못했습니다"

        /** JS 쪽에서 실패 종류를 구분해 넘겨주는 값. */
        private const val KIND_AUTH = "auth"
        private const val KIND_NETWORK = "network"
        private const val KIND_SERVER = "server"
        private const val KIND_API = "api"

        /** 로그인 페이지에 머무는 게 진짜 만료인지 확인하기 전에 기다리는 시간. */
        private const val SIGN_IN_CONFIRM_DELAY_MS = 2_500L
        private const val READY_TIMEOUT_MS = 30_000L
        private const val TEXT_TIMEOUT_MS = 30_000L
        private const val BINARY_TIMEOUT_MS = 120_000L
        private const val MAX_ATTEMPTS = 3

        private val RETRY_DELAYS_MS = longArrayOf(1_000L, 3_000L)

        private fun isSignInUrl(url: String): Boolean =
            url.contains("/signin") || url.contains("sso.garmin.com")

        /**
         * 연결이 끊기면 JS가 "TypeError: Failed to fetch"를 던지는데, 그대로 화면에 내보내면
         * 무슨 상황인지 알 수 없다. 사람이 읽을 수 있는 말로 바꿔준다.
         */
        private fun readableNetworkMessage(raw: String): String =
            if (raw.contains("Failed to fetch", ignoreCase = true)) "네트워크 연결이 끊겼습니다" else raw
    }
}
