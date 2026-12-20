package io.github.leosonus.runningpull

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import io.github.leosonus.runningpull.data.SessionManager
import io.github.leosonus.runningpull.data.TokenStore
import io.github.leosonus.runningpull.network.GarminApiException
import io.github.leosonus.runningpull.network.GarminAuth
import io.github.leosonus.runningpull.network.GarminNetworkException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 가민 로그인 페이지를 WebView로 띄워 사용자가 직접 로그인하게 한다. 아이디/비번을 앱이 직접
 * 다루지 않으므로 2단계 인증 등도 가민 페이지가 그대로 처리한다.
 *
 * **기본은 모바일 앱 방식(DI OAuth, 2026-12-20 전환).** 가민 안드로이드 앱과 같은 로그인 페이지를
 * 열고, 로그인이 끝나 나오는 서비스 티켓을 토큰으로 바꿔 저장한다. 토큰은 쓸 때마다 30일씩
 * 연장되므로 웹 세션처럼 자주 풀리지 않는다. 자세한 흐름은 [GarminAuth].
 *
 * 티켓은 세 군데서 잡는다(실기기 실측):
 * 1. 로그인 페이지가 [GarminAuth.SERVICE_URL]`?ticket=`로 이동하려는 순간 — 그 URL은 앱 전용
 *    주소라 실제로 열지 않고 가로챈다. SSO 쿠키가 이미 있으면 비밀번호 없이 바로 여기로 온다.
 * 2. 로그인 API(`/mobile/api/login`, 2단계 인증 `verifyCode`) 응답 JSON의 `serviceTicketId`.
 *    처음 비밀번호로 로그인했을 때는 1번 이동이 일어나지 않고 `portal/sso/embed`에서 멈췄다
 *    (페이지 JS가 결과를 가민 앱 네이티브 쪽에 넘기려 하는데 우리 WebView엔 그게 없어서로 보인다).
 * 3. 그래도 embed에서 멈추면 로그인 페이지를 다시 연다 — 방금 로그인으로 SSO 쿠키가 생겼으니
 *    1번 경로로 곧장 티켓이 온다.
 *
 * 토큰 교환이 실패하면(가민이 client_id를 바꾼 경우 등) **예비 경로**로 기존 웹 로그인
 * (`connect.garmin.com/signin/`)으로 물러나 세션 쿠키를 저장한다. SSO 쿠키가 살아 있어 대개
 * 비밀번호를 다시 묻지 않는다.
 */
class LoginActivity : AppCompatActivity() {

    private enum class Mode { MOBILE_TOKEN, WEB_COOKIE }

    private lateinit var sessionManager: SessionManager
    private lateinit var auth: GarminAuth
    private lateinit var webView: WebView
    private lateinit var progress: View

    private var mode = Mode.MOBILE_TOKEN
    private var ticketTaken = false
    private var signInReloads = 0
    private var sessionCaptured = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        sessionManager = SessionManager(applicationContext)
        auth = GarminAuth(TokenStore(applicationContext))

        webView = findViewById(R.id.webView)
        progress = findViewById(R.id.loginProgress)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        // 모바일 로그인 페이지(GCM_ANDROID_DARK)는 어두운 배경을 전제로 글자를 흰색으로 그린다.
        // WebView 기본 배경(흰색)에서는 입력란 제목이 거의 안 보였다(실기기 스크린샷).
        webView.setBackgroundColor(DARK_PAGE_BACKGROUND)
        webView.addJavascriptInterface(TicketBridge(), JS_BRIDGE_NAME)

        // 기본값은 "가림". 보여도 되는 페이지임을 확인했을 때만 보여준다(아래 onPageFinished).
        coverWebView()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (mode != Mode.MOBILE_TOKEN) return false
                return interceptServiceUrl(request.url.toString())
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // 이동이 시작되면 일단 덮는다. 도착지를 보고 판단하면 늦는다.
                coverWebView()
                when (mode) {
                    // 서버 리다이렉트는 shouldOverrideUrlLoading을 안 거칠 수 있어 여기서도 본다.
                    Mode.MOBILE_TOKEN -> if (url != null && interceptServiceUrl(url)) view.stopLoading()
                    Mode.WEB_COOKIE ->
                        if (!sessionCaptured && url != null && isLoggedInWebUrl(url)) tryCaptureWebSession(url)
                }
            }

            /** 리다이렉트가 커밋될 때마다 불린다. 체인 중간에 대시보드가 떠도 여기서 다시 덮인다. */
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (mode == Mode.WEB_COOKIE && url != null && isLoggedInWebUrl(url)) coverWebView()
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                when (mode) {
                    Mode.MOBILE_TOKEN -> onMobilePageFinished(view, url)
                    Mode.WEB_COOKIE -> onWebPageFinished(view, url)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                // 메인 프레임이 아예 안 열리면 빈 화면만 남아 사용자가 뭘 해야 할지 알 수 없다.
                if (!request.isForMainFrame) return
                // 가로채서 멈춘 서비스 URL은 오류가 아니다.
                if (request.url.toString().startsWith(GarminAuth.SERVICE_URL)) return
                revealWebView()
                Toast.makeText(
                    this@LoginActivity,
                    "로그인 페이지를 열지 못했습니다 (${error.description}). 네트워크 상태를 확인해주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        webView.loadUrl(GarminAuth.MOBILE_SIGN_IN_URL)
    }

    // ---- 모바일 앱 토큰 방식 ------------------------------------------------

    private fun onMobilePageFinished(view: WebView, url: String?) {
        if (ticketTaken || url == null) return
        // 로그인 API 응답을 엿보는 훅. 사용자가 로그인 버튼을 누르기 전에 걸려 있어야 한다.
        view.evaluateJavascript(API_HOOK_JS, null)

        if (url.contains(EMBED_PATH)) {
            // 로그인은 끝났는데 티켓 이동 없이 여기서 멈춘 경우(첫 비밀번호 로그인에서 실측).
            // 보통은 위 훅이 이미 티켓을 잡았다. 잠깐 기다려도 없으면 로그인 페이지를 다시 연다.
            coverWebView()
            view.postDelayed({ if (!ticketTaken) reopenSignIn() }, EMBED_SETTLE_MS)
            return
        }
        revealWebView()
    }

    /**
     * 서비스 URL로 가려는 이동이면 열지 않고 가로챈다(true). 티켓이 붙어 있으면 교환을 시작한다.
     * 이 주소는 가민 앱이 받아 처리하는 주소라 WebView로 열어봐야 빈 페이지다.
     */
    private fun interceptServiceUrl(url: String): Boolean {
        if (!url.startsWith(GarminAuth.SERVICE_URL)) return false
        if (ticketTaken) return true
        val ticket = GarminAuth.TICKET_REGEX.find(url)?.groupValues?.get(1)
        if (ticket != null) onTicket(ticket) else reopenSignIn()
        return true
    }

    /** 로그인 페이지를 다시 연다. SSO 쿠키가 있으면 곧장 티켓과 함께 서비스 URL로 온다. */
    private fun reopenSignIn() {
        if (signInReloads >= MAX_SIGN_IN_RELOADS) {
            fallBackToWebLogin("티켓을 받지 못함")
            return
        }
        signInReloads++
        webView.loadUrl(GarminAuth.MOBILE_SIGN_IN_URL)
    }

    private fun onTicket(ticket: String) {
        if (ticketTaken) return
        ticketTaken = true
        webView.stopLoading()
        coverWebView()
        lifecycleScope.launch {
            try {
                auth.exchangeTicket(ticket)
                setResult(RESULT_OK)
                finish()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GarminNetworkException) {
                // 네트워크 문제는 웹 방식으로 바꿔도 같다. 알리고 닫는다 — 다시 누르면 SSO 쿠키로
                // 비밀번호 없이 곧장 이어진다.
                Toast.makeText(this@LoginActivity, e.message, Toast.LENGTH_LONG).show()
                setResult(RESULT_CANCELED)
                finish()
            } catch (e: GarminApiException) {
                fallBackToWebLogin(e.message ?: "토큰 교환 실패")
            }
        }
    }

    /**
     * 로그인 API 응답을 JS 훅이 넘겨준다. 응답 본문 중 `serviceTicketId`만 쓴다.
     * 이 인터페이스는 WebView에 뜨는 모든 페이지에 노출되므로, 가민 SSO 페이지에서 온 것만 믿는다.
     */
    private inner class TicketBridge {
        @JavascriptInterface
        fun onApiResponse(body: String) {
            val ticket = try {
                JSONObject(body).optString("serviceTicketId")
            } catch (e: Exception) {
                return
            }
            if (!ticket.startsWith("ST-")) return
            runOnUiThread {
                if (mode == Mode.MOBILE_TOKEN && webView.url.orEmpty().startsWith(SSO_ORIGIN)) onTicket(ticket)
            }
        }
    }

    // ---- 예비 경로: 웹 세션 쿠키 방식 ----------------------------------------

    private fun fallBackToWebLogin(reason: String) {
        if (mode == Mode.WEB_COOKIE) return
        Log.w(TAG, "모바일 토큰 로그인 실패, 웹 로그인으로 전환: $reason")
        mode = Mode.WEB_COOKIE
        webView.setBackgroundColor(Color.WHITE)
        coverWebView()
        webView.loadUrl(WEB_SIGN_IN_URL)
    }

    private fun onWebPageFinished(view: WebView, url: String?) {
        if (sessionCaptured) return

        // 가려야 하는 건 "로그인이 끝난 가민 화면" 하나뿐이다. 그 외에는 전부 보여준다
        // — 로그인 폼, 2단계 인증, 소셜 로그인 같은 외부 인증 페이지까지. 반대로
        // "폼일 때만 보여준다"로 두면 예상 못 한 인증 페이지에서 영영 가린 채 갇힌다.
        if (url == null || !isLoggedInWebUrl(url)) {
            revealWebView()
            return
        }

        coverWebView()
        if (tryCaptureWebSession(url)) return
        // 쿠키가 아직 안 올라온 드문 경우. 잠깐 뒤 한 번 더 보고, 그래도 안 되면
        // 무한 로딩으로 붙잡아 두지 않도록 화면을 되돌린다.
        view.postDelayed({
            if (!sessionCaptured && !tryCaptureWebSession(view.url)) revealWebView()
        }, RETRY_DELAY_MS)
    }

    /**
     * 로그인이 끝나 connect.garmin.com 안쪽 화면으로 돌아온 시점. 세션으로 인정하는 유일한
     * 조건이자, 화면을 가려야 하는 유일한 조건이기도 하다.
     */
    private fun isLoggedInWebUrl(url: String): Boolean =
        url.startsWith("https://connect.garmin.com/") &&
            !url.contains("/signin") &&
            !url.contains("sso.garmin.com")

    /** 쿠키가 준비돼 있으면 저장하고 즉시 화면을 닫는다. 준비 안 됐으면 false. */
    private fun tryCaptureWebSession(url: String?): Boolean {
        if (sessionCaptured || url == null || !isLoggedInWebUrl(url)) return false
        val cookieHeader = CookieManager.getInstance().getCookie("https://connect.garmin.com")
        if (cookieHeader.isNullOrBlank()) return false

        sessionCaptured = true
        sessionManager.saveSession(cookieHeader)
        // 실제 인증은 prefs가 아니라 WebView 쿠키 저장소가 쥐고 있다. 바로 flush하지 않으면
        // 방금 받은 로그인 쿠키가 디스크에 닿기 전에 프로세스가 죽을 수 있다.
        CookieManager.getInstance().flush()
        setResult(RESULT_OK)
        finish()
        return true
    }

    // ---- 화면 -------------------------------------------------------------

    private fun coverWebView() {
        webView.visibility = View.INVISIBLE
        progress.visibility = View.VISIBLE
    }

    private fun revealWebView() {
        webView.visibility = View.VISIBLE
        progress.visibility = View.GONE
    }

    companion object {
        private const val TAG = "LoginActivity"

        // 끝에 슬래시가 없으면 Garmin 서버가 http://.../signin/ 로 잠깐 리다이렉트했다가 다시
        // https로 돌아오는데, WebView는 targetSdk 28+에서 그 중간 http 홉을 cleartext로 차단한다
        // (ERR_CLEARTEXT_NOT_PERMITTED). 처음부터 슬래시를 붙여 그 홉을 건너뛴다.
        private const val WEB_SIGN_IN_URL = "https://connect.garmin.com/signin/"

        private const val SSO_ORIGIN = "https://sso.garmin.com/"
        private const val EMBED_PATH = "/sso/embed"
        private const val EMBED_SETTLE_MS = 1_500L
        private const val MAX_SIGN_IN_RELOADS = 2
        private const val RETRY_DELAY_MS = 500L
        private val DARK_PAGE_BACKGROUND = Color.parseColor("#121212")

        private const val JS_BRIDGE_NAME = "RunningPullLogin"

        /**
         * 페이지의 fetch·XHR 중 `/api/` 응답 본문을 [TicketBridge]로 넘긴다. 페이지 동작은 바꾸지
         * 않는다(응답을 복제해 읽기만 한다). 페이지마다 한 번만 건다.
         */
        private val API_HOOK_JS = """
            (function() {
              if (window.__rpHooked) return; window.__rpHooked = true;
              function report(u, t) {
                try { if (String(u).indexOf('/api/') >= 0 && String(t).indexOf('serviceTicketId') >= 0) $JS_BRIDGE_NAME.onApiResponse(String(t)); } catch (e) {}
              }
              var origFetch = window.fetch;
              if (origFetch) window.fetch = function(input, init) {
                return origFetch.apply(this, arguments).then(function(r) {
                  try { r.clone().text().then(function(t) { report(r.url || input, t); }); } catch (e) {}
                  return r;
                });
              };
              var origOpen = XMLHttpRequest.prototype.open, origSend = XMLHttpRequest.prototype.send;
              XMLHttpRequest.prototype.open = function(m, u) { this.__rpUrl = u; return origOpen.apply(this, arguments); };
              XMLHttpRequest.prototype.send = function() {
                var x = this;
                x.addEventListener('load', function() { report(x.responseURL || x.__rpUrl, x.responseText); });
                return origSend.apply(this, arguments);
              };
            })();
        """.trimIndent()
    }
}
