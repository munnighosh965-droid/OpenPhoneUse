package com.phoneuse.auth

import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.i18n.tr
import com.phoneuse.model.ModelAuth
import com.phoneuse.model.ModelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Official Google Cloud OAuth 2.0 endpoints and scopes for the Gemini Developer API
 * (`generativelanguage.googleapis.com`). Uses the user's own Desktop app OAuth client ID and
 * Google Cloud / AI Studio quota (not consumer Antigravity or Google One subscriptions).
 */
object GeminiOAuth {
    const val AUTHORIZE = "https://accounts.google.com/o/oauth2/v2/auth"
    const val TOKEN = "https://oauth2.googleapis.com/token"
    const val REVOKE = "https://oauth2.googleapis.com/revoke"
    const val USERINFO = "https://www.googleapis.com/oauth2/v2/userinfo"

    val SCOPES = listOf(
        "openid",
        "email",
        "https://www.googleapis.com/auth/generative-language.retriever",
        "https://www.googleapis.com/auth/cloud-platform",
    )

    val GUIDE: String get() = tr(
        "1. In Google Cloud Console (console.cloud.google.com), select or create a project and enable the Generative Language API.\n" +
            "2. Under Google Auth platform › Audience (or OAuth consent screen), set External in testing mode and add your Google account as a test user.\n" +
            "3. Under Clients › Create client, choose Desktop app.\n" +
            "4. Paste the Client ID, Client secret (if shown), and optional Project ID below, then tap [Sign in with Google].\n" +
            "Credentials are encrypted on this phone only. Requests use your Google Cloud / AI Studio API quota.",
        "1. Google Cloud 콘솔(console.cloud.google.com)에서 프로젝트를 선택하거나 만들고 Generative Language API를 켜요.\n" +
            "2. Google Auth 플랫폼 › 대상(또는 OAuth 동의 화면)에서 외부·테스트 모드로 설정하고 내 Google 계정을 테스트 사용자로 추가해요.\n" +
            "3. 클라이언트 › 클라이언트 만들기에서 유형을 ‘데스크톱 앱’으로 골라요.\n" +
            "4. 클라이언트 ID, 클라이언트 보안 비밀번호(있는 경우), 선택 사항인 프로젝트 ID를 아래에 입력하고 [Google로 로그인]을 눌러요.\n" +
            "인증 정보는 이 폰에만 암호화해서 저장되며 Google Cloud / AI Studio API 할당량을 사용해요.",
    )

    fun authorizeUrl(clientId: String, redirectUri: String, challenge: String, state: String): String =
        AUTHORIZE.toHttpUrl().newBuilder()
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", redirectUri)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", SCOPES.joinToString(" "))
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("state", state)
            .addQueryParameter("access_type", "offline")
            .addQueryParameter("prompt", "consent")
            .build()
            .toString()

    fun looksLikeClientId(id: String): Boolean =
        id.trim().endsWith(".apps.googleusercontent.com") && !id.trim().contains(' ')
}

@Serializable
data class GeminiAccountConfig(
    val clientId: String,
    val clientSecret: String? = null,
    val projectId: String? = null,
    val tokens: OAuthTokenSet? = null,
    val email: String? = null,
) {
    val signedIn: Boolean get() = tokens != null

    /** Never print tokens or client secrets. */
    override fun toString() =
        "GeminiAccountConfig(clientId=$clientId, projectId=$projectId, email=$email, signedIn=$signedIn, secrets=<redacted>)"
}

interface GeminiOAuthStore {
    suspend fun load(): GeminiAccountConfig?
    suspend fun save(config: GeminiAccountConfig?)
}

class SettingsGeminiOAuthStore(private val settings: SettingsStore) : GeminiOAuthStore {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): GeminiAccountConfig? {
        val raw = settings.readSecret(SettingsStore.KEY_GEMINI_OAUTH) ?: return null
        return runCatching { json.decodeFromString(GeminiAccountConfig.serializer(), raw) }.getOrNull()
    }

    override suspend fun save(config: GeminiAccountConfig?) {
        settings.writeSecret(
            SettingsStore.KEY_GEMINI_OAUTH,
            config?.let { json.encodeToString(GeminiAccountConfig.serializer(), it) },
        )
    }
}

/**
 * [ModelAuth] for Gemini using standard Google Cloud OAuth 2.0 (loopback + PKCE).
 * Tokens refresh automatically when nearing expiry or on HTTP 401.
 */
class GeminiAuth(
    private val store: GeminiOAuthStore,
    private val http: OkHttpClient,
    private val tokenUrl: String = GeminiOAuth.TOKEN,
    private val revokeUrl: String = GeminiOAuth.REVOKE,
    private val userInfoUrl: String = GeminiOAuth.USERINFO,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) : ModelAuth {
    private val refreshLock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    override val baseUrl: String = ModelProviders.GEMINI_BASE_URL
    override val unauthorizedMessage: String = tr(
        "Your Gemini Google sign-in expired or was denied. Check your Google Cloud project and sign in again",
        "Gemini Google 로그인이 만료됐거나 거부됐어요. Google Cloud 프로젝트와 로그인을 확인해 주세요",
    )

    suspend fun signIn(
        clientId: String,
        clientSecret: String?,
        projectId: String?,
        openBrowser: (String) -> Unit,
    ): GeminiAccountConfig {
        val id = clientId.trim()
        if (!GeminiOAuth.looksLikeClientId(id)) {
            throw AuthException(tr(
                "The client ID must end with '…apps.googleusercontent.com'",
                "클라이언트 ID는 ‘…apps.googleusercontent.com’으로 끝나야 해요",
            ))
        }
        val existing = store.load()
        val secret = clientSecret?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing?.takeIf { it.clientId == id }?.clientSecret
        val project = projectId?.trim()?.takeIf { it.isNotEmpty() }

        val tokens = LoopbackLogin.run(
            openBrowser,
            authorizeUrl = { redirect, challenge, state -> GeminiOAuth.authorizeUrl(id, redirect, challenge, state) },
            exchange = { code, verifier, redirect ->
                OAuthTokenEndpoint.post(
                    http,
                    tokenUrl,
                    buildMap {
                        put("grant_type", "authorization_code")
                        put("code", code)
                        put("client_id", id)
                        if (secret != null) put("client_secret", secret)
                        put("redirect_uri", redirect)
                        put("code_verifier", verifier)
                    },
                    now = now,
                )
            },
        )
        val email = fetchEmail(tokens.accessToken)
        val saved = GeminiAccountConfig(id, secret, project, tokens, email)
        withContext(NonCancellable) {
            refreshLock.withLock { store.save(saved) }
        }
        return saved
    }

    suspend fun signOut(revoke: Boolean = true): Boolean = withContext(NonCancellable) {
        refreshLock.withLock {
            val current = store.load() ?: return@withLock true
            val oldTokens = current.tokens
            store.save(current.copy(tokens = null, email = null))
            val token = oldTokens?.refreshToken ?: oldTokens?.accessToken
            if (!revoke || token == null) return@withLock true
            try {
                OAuthTokenEndpoint.revoke(http, revokeUrl, token)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    override suspend fun headers(): Map<String, String> {
        val current = store.load() ?: throw ModelException(401, unauthorizedMessage)
        val tokens = current.tokens ?: throw ModelException(401, unauthorizedMessage)
        val active = if (tokens.expiresSoon(now(), REFRESH_MARGIN_S)) {
            refreshed(tokens.accessToken, force = false)
        } else {
            current
        }
        val activeTokens = active.tokens ?: throw ModelException(401, unauthorizedMessage)
        return buildMap {
            put("Authorization", "Bearer ${activeTokens.accessToken}")
            active.projectId?.takeIf { it.isNotBlank() }?.let { put("x-goog-user-project", it) }
        }
    }

    override suspend fun onUnauthorized(): Boolean {
        val token = store.load()?.tokens?.accessToken ?: return false
        return retryAfter(token)
    }

    override suspend fun onUnauthorized(rejected: Map<String, String>): Boolean {
        val stale = rejected["Authorization"]?.removePrefix("Bearer ") ?: return onUnauthorized()
        return retryAfter(stale)
    }

    private suspend fun retryAfter(stale: String): Boolean = try {
        refreshed(stale, force = true)
        true
    } catch (e: ModelException) {
        if (e.status == 401) false else throw e
    }

    private suspend fun refreshed(stale: String, force: Boolean): GeminiAccountConfig = refreshLock.withLock {
        val current = store.load() ?: throw ModelException(401, unauthorizedMessage)
        val tokens = current.tokens ?: throw ModelException(401, unauthorizedMessage)
        val fresh = !tokens.expiresSoon(now(), REFRESH_MARGIN_S)
        if (tokens.accessToken != stale && fresh) return@withLock current
        if (!force && fresh) return@withLock current
        val refresh = tokens.refreshToken ?: run {
            store.save(current.copy(tokens = null, email = null))
            throw ModelException(401, unauthorizedMessage)
        }
        try {
            withContext(NonCancellable) {
                val nextTokens = OAuthTokenEndpoint.post(
                    http,
                    tokenUrl,
                    buildMap {
                        put("grant_type", "refresh_token")
                        put("refresh_token", refresh)
                        put("client_id", current.clientId)
                        current.clientSecret?.let { put("client_secret", it) }
                    },
                    previousRefresh = refresh,
                    now = now,
                )
                val latest = store.load()
                if (latest == null || latest.tokens?.refreshToken != refresh) {
                    latest ?: throw ModelException(401, unauthorizedMessage)
                } else {
                    val updated = latest.copy(tokens = nextTokens)
                    store.save(updated)
                    updated
                }
            }
        } catch (e: AuthException) {
            if (e.status == 400 || e.status == 401) {
                if (store.load()?.tokens?.refreshToken == refresh) {
                    store.save(current.copy(tokens = null, email = null))
                }
                throw ModelException(401, unauthorizedMessage)
            }
            throw ModelException(null, e.message ?: unauthorizedMessage)
        }
    }

    private suspend fun fetchEmail(accessToken: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(userInfoUrl)
                .header("Authorization", "Bearer $accessToken")
                .get()
                .build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext null
                val body = r.body?.string().orEmpty()
                val obj = json.parseToJsonElement(body).jsonObject
                (obj["email"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val REFRESH_MARGIN_S = 300L
    }
}
