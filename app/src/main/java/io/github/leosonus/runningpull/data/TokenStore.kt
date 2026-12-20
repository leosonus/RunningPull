package io.github.leosonus.runningpull.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** 가민 모바일 앱 방식(DI OAuth)으로 받은 토큰 한 벌. */
data class DiTokens(
    val accessToken: String,
    val refreshToken: String,
    val clientId: String,
    /** 마지막으로 토큰을 받거나 갱신한 시각(epoch ms). 리프레시 토큰 수명(30일)을 가늠하는 데 쓴다. */
    val refreshedAtMs: Long
)

/**
 * DI OAuth 토큰을 암호화 저장소에 보관한다. 웹 세션 쿠키(`SessionManager`)와는 파일을 나눠,
 * 한쪽을 지워도 다른 쪽이 엉키지 않게 한다.
 *
 * 토큰은 계정 전체 접근권이다. 여기 말고는 어디에도 남기지 않는다(로그 포함).
 */
class TokenStore(context: Context) {

    private val prefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    fun load(): DiTokens? {
        val access = prefs.getString(KEY_ACCESS, null)
        val refresh = prefs.getString(KEY_REFRESH, null)
        val clientId = prefs.getString(KEY_CLIENT_ID, null)
        if (access.isNullOrBlank() || refresh.isNullOrBlank() || clientId.isNullOrBlank()) return null
        return DiTokens(access, refresh, clientId, prefs.getLong(KEY_REFRESHED_AT, 0L))
    }

    fun hasTokens(): Boolean = load() != null

    /** 동기 저장(`commit`). 갱신된 리프레시 토큰이 디스크에 닿기 전에 프로세스가 죽으면 안 된다. */
    fun save(tokens: DiTokens) {
        prefs.edit()
            .putString(KEY_ACCESS, tokens.accessToken)
            .putString(KEY_REFRESH, tokens.refreshToken)
            .putString(KEY_CLIENT_ID, tokens.clientId)
            .putLong(KEY_REFRESHED_AT, tokens.refreshedAtMs)
            .commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    companion object {
        private const val PREFS_FILE_NAME = "runningpull_di_tokens"
        private const val KEY_ACCESS = "access_token"
        private const val KEY_REFRESH = "refresh_token"
        private const val KEY_CLIENT_ID = "client_id"
        private const val KEY_REFRESHED_AT = "refreshed_at"
    }
}
