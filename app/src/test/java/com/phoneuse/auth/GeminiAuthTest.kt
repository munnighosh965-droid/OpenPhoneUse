package com.phoneuse.auth

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelBackend
import com.phoneuse.app.SettingsStore
import com.phoneuse.app.chosenBackend
import com.phoneuse.i18n.tr
import com.phoneuse.model.ModelException
import com.phoneuse.security.SecretBox
import com.phoneuse.ui.loadAccount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class GeminiAuthTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    private class MemoryStore : GeminiOAuthStore {
        var config: GeminiAccountConfig? = null
        override suspend fun load() = config
        override suspend fun save(config: GeminiAccountConfig?) { this.config = config }
    }

    private class MemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeBox : SecretBox {
        override fun seal(plain: String) = "sealed:$plain"
        override fun open(sealed: String) = sealed.takeIf { it.startsWith("sealed:") }?.removePrefix("sealed:")
    }

    @Test fun authorizeUrlAndClientIdCheckMatchGoogleInstalledAppOAuth() {
        assertTrue(GeminiOAuth.looksLikeClientId("12345-abc.apps.googleusercontent.com"))
        assertFalse(GeminiOAuth.looksLikeClientId("bad-id"))
        assertFalse(GeminiOAuth.looksLikeClientId("12345.apps.googleusercontent.com extra"))

        val url = GeminiOAuth.authorizeUrl("cid.apps.googleusercontent.com", "http://127.0.0.1:4444/", "chal", "st").toHttpUrl()
        assertEquals("cid.apps.googleusercontent.com", url.queryParameter("client_id"))
        assertEquals("http://127.0.0.1:4444/", url.queryParameter("redirect_uri"))
        assertEquals("code", url.queryParameter("response_type"))
        assertEquals("chal", url.queryParameter("code_challenge"))
        assertEquals("S256", url.queryParameter("code_challenge_method"))
        assertEquals("st", url.queryParameter("state"))
        assertEquals("offline", url.queryParameter("access_type"))
        val scopes = url.queryParameter("scope")!!.split(' ')
        assertTrue("https://www.googleapis.com/auth/generative-language.retriever" in scopes)
        assertTrue("https://www.googleapis.com/auth/cloud-platform" in scopes)
    }

    @Test fun signInExchangesCodeLoadsEmailRefreshesAndSignsOut(): Unit = runBlocking<Unit> {
        val clock = AtomicLong(1_000L)
        val store = MemoryStore()
        val auth = GeminiAuth(
            store = store,
            http = http,
            tokenUrl = server.url("/token").toString(),
            revokeUrl = server.url("/revoke").toString(),
            userInfoUrl = server.url("/userinfo").toString(),
            now = { clock.get() },
        )

        server.enqueue(MockResponse().setBody("""{"access_token":"at-1","refresh_token":"rt-1","expires_in":3600}"""))
        server.enqueue(MockResponse().setBody("""{"email":"alice@gmail.com"}"""))

        val config = auth.signIn("123-abc.apps.googleusercontent.com", "sec-1", "my-gcp-proj") { url ->
            val u = url.toHttpUrl()
            val redirect = u.queryParameter("redirect_uri")!!
            val state = u.queryParameter("state")!!
            Thread {
                http.newCall(okhttp3.Request.Builder().url("$redirect?code=auth-code&state=$state").build())
                    .execute().close()
            }.start()
        }

        assertTrue(config.signedIn)
        assertEquals("alice@gmail.com", config.email)
        assertEquals("my-gcp-proj", config.projectId)
        assertFalse(config.toString().contains("sec-1"))
        assertFalse(config.toString().contains("at-1"))
        assertFalse(config.toString().contains("rt-1"))

        val tokenReq = server.takeRequest().body.readUtf8()
        assertTrue(tokenReq.contains("grant_type=authorization_code"))
        assertTrue(tokenReq.contains("code=auth-code"))
        assertTrue(tokenReq.contains("client_secret=sec-1"))
        server.takeRequest() // userinfo

        val h1 = auth.headers()
        assertEquals("Bearer at-1", h1["Authorization"])
        assertEquals("my-gcp-proj", h1["x-goog-user-project"])

        // Within refresh margin (300s): refreshes transparently.
        clock.set(4_400L)
        server.enqueue(MockResponse().setBody("""{"access_token":"at-2","expires_in":3600}"""))
        val h2 = auth.headers()
        assertEquals("Bearer at-2", h2["Authorization"])
        assertTrue(server.takeRequest().body.readUtf8().contains("refresh_token=rt-1"))

        // Forced 401 refresh: rotates again.
        server.enqueue(MockResponse().setBody("""{"access_token":"at-3","expires_in":3600}"""))
        assertTrue(auth.onUnauthorized(h2))
        server.takeRequest()
        assertEquals("Bearer at-3", auth.headers()["Authorization"])

        // Terminal 400 on refresh clears tokens while keeping clientId.
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"invalid_grant"}"""))
        assertFalse(auth.onUnauthorized(mapOf("Authorization" to "Bearer at-3")))
        server.takeRequest()
        assertFalse(store.config!!.signedIn)
        assertEquals("123-abc.apps.googleusercontent.com", store.config!!.clientId)

        // Sign out revokes if a token was present.
        store.save(config)
        server.enqueue(MockResponse().setResponseCode(200))
        assertTrue(auth.signOut())
        assertEquals("/revoke", server.takeRequest().path)
        assertFalse(store.config!!.signedIn)
        assertNull(store.config!!.email)
    }

    @Test fun settingsChooseBetweenGeminiGoogleAccountAndApiKey(): Unit = runBlocking<Unit> {
        val settings = SettingsStore(MemoryPrefs(), FakeBox())
        val planAuth = PlanAuth(SettingsPlanStore(settings), PlanTokenClient(http))
        val geminiStore = SettingsGeminiOAuthStore(settings)
        val geminiAuth = GeminiAuth(geminiStore, http)

        settings.setAuthMode(AuthMode.GEMINI)
        settings.setProviderKey(AuthMode.GEMINI, "AIza-test")
        assertTrue(settings.chosenBackend(planAuth, geminiAuth) is ModelBackend.Chat)
        assertFalse(loadAccount(settings).geminiUseOAuth)

        // Switching to Google account requires signing in first.
        settings.setGeminiUseOAuth(true)
        assertNull(settings.chosenBackend(planAuth, geminiAuth))
        assertEquals("Gemini · " + tr("Sign-in needed", "로그인이 필요해요"), loadAccount(settings).summary)

        geminiStore.save(
            GeminiAccountConfig(
                clientId = "123.apps.googleusercontent.com",
                tokens = OAuthTokenSet("at", "rt", 1_900_000_000L),
                email = "dev@example.com",
            ),
        )
        assertTrue(settings.chosenBackend(planAuth, geminiAuth) is ModelBackend.Chat)
        val account = loadAccount(settings)
        assertTrue(account.geminiSignedIn)
        assertEquals("dev@example.com", account.geminiEmail)
        assertTrue(account.summary.contains("dev@example.com"))

        // Switching back to API key uses the saved API key.
        settings.setGeminiUseOAuth(false)
        assertTrue(settings.chosenBackend(planAuth, geminiAuth) is ModelBackend.Chat)

        try {
            geminiAuth.headers()
        } catch (e: ModelException) {
            fail("unexpected error: $e")
        }
    }
}
