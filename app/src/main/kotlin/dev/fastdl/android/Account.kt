package dev.fastdl.android

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Base64

/**
 * FastDL accounts: Google sign-in through Supabase, the same project as FastDL for Windows (supabase/accounts.sql in
 * the FastDL repository). Free for everyone; new downloads need a signed-in account ([Downloads.add] asks [allowed]).
 *
 * Sign-in: a Chrome tab opens Supabase's Google page, which returns to [CALLBACK] with a code. PKCE: that code is useless
 * without the verifier only this app holds, so a code another app catches or slips in can't sign in.
 * The refresh token is kept in FastDL's private no-backup storage (not in phone backups). At start and once a day FastDL
 * checks in (public.check_in): 'active', 'disabled' (an admin deactivated the user) or 'signed_out' (an admin signed this
 * device out). No answer (offline, server down): FastDL keeps working until 7 days after the last good check.
 */
object Account {
    private const val URL = "https://viuochfrzqodtrvgmtij.supabase.co"
    private const val KEY = "sb_publishable_yhLVLNRSnAl92s3sndtJ7g_xIWwH9s2" // public (publishable); never the secret key
    // Tokens, check-in, sign-out and deleting the account go through FastDL's relay (supabase/relay-worker.js in the FastDL
    // repository) when it is set: some networks block supabase.co (seen: a mobile carrier in Pakistan). Empty: straight to URL.
    private const val RELAY = "https://fastdl.usmanakrammu.workers.dev"
    // The Google Cloud "Web application" client's ID (public; the one in Supabase's Google provider). Set: Google's own
    // account picker signs in (no browser). Empty: the Chrome tab.
    private const val WEB_CLIENT_ID = "486367362053-hdsbeorpcu3hfcnubkv3hrtdvktjdmt2.apps.googleusercontent.com"
    const val CALLBACK = "dev.fastdl.android://auth/callback"
    private const val GRACE = 7 * 86_400_000L
    private const val CHECK_EVERY = 15 * 60_000L // also when FastDL comes to the front and on new downloads (at most once a minute)
    private const val ACCESS_MARGIN = 120_000L // reuse the 1-hour access token until 2 minutes before expiry
    private const val PENDING = 10 * 60_000L // a sign-in started in the browser must finish within 10 minutes

    data class State(
        val allowed: Boolean = false,
        val email: String? = null,
        val status: String? = null,
        val message: String? = null,
        val busy: Boolean = false,
        val plan: String = "free",
        val planUntil: String? = null,
        val mfaRequired: Boolean = false,
        val mfaEnabled: Boolean = false,
    )

    data class MfaEnrollment(val id: String, val secret: String, val uri: String)
    data class PasskeyInfo(val id: String, val name: String, val createdAt: String)
    data class SecurityStatus(
        val mfaEnabled: Boolean = false,
        val mfaFactorId: String? = null,
        val passkeysEnabled: Boolean = true,
        val passkeys: List<PasskeyInfo> = emptyList(),
    )

    /** What the screens show; updated after every change. */
    val state = MutableStateFlow(State())

    private class SignedOut : Exception()

    private class AccessRejected : Exception()

    private class ApiError(val code: Int, val errorCode: String, override val message: String) : Exception(message)

    private lateinit var file: File
    private var s = JSONObject()
    private val lastAttempt = java.util.concurrent.atomic.AtomicLong(0) // no lock: read on the main thread while a check runs

    @Synchronized
    fun init(context: Context) {
        if (::file.isInitialized) return
        file = File(context.applicationContext.noBackupFilesDir, "account.json")
        s = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
        if (!s.has("device")) s.put("device", random(16, hex = true)) // this phone's random ID (no hardware serials)
        save()
    }

    @Synchronized
    fun allowed(): Boolean = ::file.isInitialized && s.optString("refresh").isNotEmpty() &&
        !s.optBoolean("mfa_pending", false) && s.optString("status") == "active" &&
        System.currentTimeMillis() - s.optLong("last_ok") < GRACE

    private fun effectivePlan(): Pair<String, String?> {
        val raw = s.optString("plan", "free")
        val until = s.optString("plan_until").ifEmpty { null }
        if (raw != "pro") return "free" to null
        if (until != null) {
            val expired = runCatching {
                java.time.Instant.parse(until).toEpochMilli() <= System.currentTimeMillis()
            }.getOrDefault(false)
            if (expired) return "free" to null
        }
        return "pro" to until
    }

    private fun save(busy: Boolean = false) {
        file.writeText(s.toString())
        val (plan, until) = effectivePlan()
        state.value = State(
            allowed(),
            s.optString("email").ifEmpty { null },
            s.optString("status").ifEmpty { null },
            s.optString("message").ifEmpty { null },
            busy,
            plan,
            until,
            s.optBoolean("mfa_pending", false),
            s.optBoolean("mfa_enabled", false),
        )
    }

    private fun random(bytes: Int, hex: Boolean = false): String {
        val b = ByteArray(bytes).also(SecureRandom()::nextBytes)
        return if (hex) b.joinToString("") { "%02x".format(it) } else Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    internal fun deviceName(context: Context): String =
        (Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}").take(80)

    @Synchronized
    internal fun deviceKey(): String = s.optString("device")

    // ---- Supabase ----
    private fun call(path: String, body: JSONObject? = null, token: String? = null, method: String = "POST"): String? {
        val builder = Request.Builder().url(RELAY.ifEmpty { URL } + path)
            .header("apikey", KEY).header("Authorization", "Bearer " + (token ?: KEY))
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "PUT" -> builder.put((body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
            else -> builder.post((body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType()))
        }
        Downloads.client.newCall(builder.build()).execute().use { r ->
            val text = r.body?.string()
            if (r.code == 404 && (path.startsWith("/rest/v1/rpc/sync_") || path.startsWith("/rest/v1/rpc/remote_") || path == "/rest/v1/rpc/get_my_plan")) return null
            if (!r.isSuccessful) {
                val errObj = runCatching { text?.let(::JSONObject) }.getOrNull()
                val errCode = errObj?.optString("error_code")?.ifEmpty { errObj.optString("error") }.orEmpty()
                val errMsg = errObj?.optString("msg")?.ifEmpty { errObj.optString("message").ifEmpty { errObj.optString("error_description") } }.orEmpty()
                // no reason in JSON: something in between answered (a hotel's Wi-Fi page, a filter), not FastDL's server
                if (r.code in listOf(401, 403) && errCode.isEmpty() && errMsg.isEmpty()) throw IOException("no answer from FastDL's server (${r.code})")
                if (path.startsWith("/auth/v1/factors") || path.startsWith("/auth/v1/passkeys") || path == "/auth/v1/user") {
                    if (r.code in listOf(401, 403) && errCode != "mfa_verification_failed" && errCode != "invalid_totp") throw AccessRejected()
                    val friendly = when (errCode) {
                        "passkey_disabled" -> "Passkeys aren't enabled on the server yet (enable in Supabase → Authentication → Passkeys)."
                        "mfa_verification_failed", "invalid_totp" -> "Invalid 6-digit code. Check your authenticator app and try again."
                        else -> errMsg.ifEmpty { "Server answered ${r.code}" }
                    }
                    throw ApiError(r.code, errCode, friendly)
                }
                if (r.code in listOf(401, 403) && !path.startsWith("/auth/")) throw AccessRejected()
                if (r.code in listOf(400, 401, 403) && path.startsWith("/auth/")) throw SignedOut()
                throw IOException(errMsg.ifEmpty { "FastDL's server answered ${r.code}" })
            }
            return text
        }
    }

    private fun storeSession(got: JSONObject): String {
        val access = got.getString("access_token")
        val expiresIn = got.optLong("expires_in", 3600L).coerceAtLeast(0L)
        s.put("refresh", got.getString("refresh_token")) // a new one every time: always keep the latest
        s.put("access", access)
        s.put("access_exp", System.currentTimeMillis() + expiresIn * 1000L)
        val user = got.optJSONObject("user")
        user?.optString("email")?.takeIf { it.isNotEmpty() }?.let { s.put("email", it) }
        save()
        return access
    }

    private fun tokens(grant: String, body: JSONObject): String =
        storeSession(JSONObject(call("/auth/v1/token?grant_type=$grant", body)!!))

    private fun jwtAal(token: String): String? = runCatching {
        val parts = token.split(".")
        if (parts.size < 2) return null
        val payload = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
        JSONObject(payload).optString("aal").takeIf { it == "aal1" || it == "aal2" }
    }.getOrNull()

    /** The account's 2FA, or null when it has none. No answer throws: it must not count as "no 2FA". */
    private fun fetchVerifiedTotpId(access: String): String? {
        val raw = call("/auth/v1/user", null, access, "GET") ?: throw IOException("no answer")
        val factors = JSONObject(raw).optJSONArray("factors") ?: return null
        for (i in 0 until factors.length()) {
            val f = factors.optJSONObject(i) ?: continue
            if (f.optString("factor_type") == "totp" && f.optString("status") == "verified" && f.optString("id").isNotEmpty()) {
                return f.optString("id")
            }
        }
        return null
    }

    private fun completeLogin(context: Context, access: String) {
        val factorId = fetchVerifiedTotpId(access)
        if (factorId != null) {
            s.put("mfa_enabled", true).put("mfa_factor_id", factorId)
            if (jwtAal(access) != "aal2") {
                s.put("mfa_pending", true).put("status", "mfa_required").put("message", "")
                save()
                return
            }
        } else {
            s.put("mfa_enabled", false).remove("mfa_factor_id")
        }
        s.put("mfa_pending", false)
        checkIn(context, access)
    }

    private fun authedCall(path: String, body: JSONObject? = null, method: String = "POST"): String? {
        val (access, refreshed) = accessToken()
        if (access == null) throw ApiError(401, "signed_out", "Sign in to FastDL first.")
        return try {
            call(path, body, access, method)
        } catch (_: AccessRejected) {
            if (refreshed) throw SignedOut()
            val (fresh, _) = accessToken(forceRefresh = true)
            if (fresh == null) throw SignedOut()
            call(path, body, fresh, method)
        }
    }

    private fun accessToken(forceRefresh: Boolean = false): Pair<String?, Boolean> {
        if (!forceRefresh) {
            val cached = s.optString("access")
            val exp = s.optLong("access_exp", 0L)
            if (cached.isNotEmpty() && System.currentTimeMillis() + ACCESS_MARGIN < exp) return cached to false
        }
        val refresh = s.optString("refresh").ifEmpty { return null to false }
        return tokens("refresh_token", JSONObject().put("refresh_token", refresh)) to true
    }

    /** Authenticated POST to a Supabase RPC via the relay; returns null if offline, signed out, or RPC not deployed. */
    @Synchronized
    internal fun callRpc(path: String, body: JSONObject): String? {
        if (!allowed()) return null
        return try {
            val (access, refreshed) = accessToken()
            if (access == null) return null
            try {
                call(path, body, access)
            } catch (_: AccessRejected) {
                if (refreshed) throw SignedOut()
                val (fresh, _) = accessToken(forceRefresh = true)
                if (fresh == null) null else call(path, body, fresh)
            }
        } catch (_: SignedOut) {
            forget("You were signed out. Sign in again to keep using FastDL.")
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun checkIn(context: Context, access: String) {
        val answer = call("/rest/v1/rpc/check_in", JSONObject()
            .put("p_device_key", s.getString("device")).put("p_device_name", deviceName(context))
            .put("p_platform", "android").put("p_app_version", Updates.current(context)), access)?.trim('"', ' ', '\n')
        if (answer == "signed_out") throw SignedOut()
        s.put("status", if (answer == "active") "active" else "disabled").put("last_ok", System.currentTimeMillis())
        s.put("message", if (answer == "active") "" else "This account was deactivated. Contact FastDL's developer.")
        if (answer == "active") {
            runCatching {
                val raw = call("/rest/v1/rpc/get_my_plan", JSONObject(), access) ?: return@runCatching
                val obj = JSONObject(raw)
                val p = obj.optString("plan")
                if (p == "free" || p == "pro") {
                    s.put("plan", p)
                    val until = if (p == "pro" && !obj.isNull("plan_until")) obj.optString("plan_until").ifEmpty { null } else null
                    if (until != null) s.put("plan_until", until) else s.remove("plan_until")
                }
            }
        }
        save()
    }

    private fun forget(message: String?) {
        for (k in listOf("refresh", "access", "access_exp", "email", "last_ok", "verifier", "pending_at", "plan", "plan_until", "mfa_pending", "mfa_enabled", "mfa_factor_id")) s.remove(k)
        if (s.optString("status") != "disabled") s.remove("status")
        s.put("message", message.orEmpty())
        save()
    }

    // ---- what the app does ----

    /**
     * "Sign in with Google": Google's own account picker on the phone, then FastDL's server through the relay. No
     * browser, so it also works where supabase.co is blocked. No Google services or no account picker: the Chrome tab.
     * Call from the main thread.
     */
    suspend fun signInWithGoogle(activity: Activity) {
        if (WEB_CLIENT_ID.isEmpty()) return signIn(activity)
        val raw = random(32) // Supabase checks that Google's token carries this nonce's SHA-256: the token is for this sign-in only
        val hashed = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
        val option = GetGoogleIdOption.Builder().setServerClientId(WEB_CLIENT_ID).setFilterByAuthorizedAccounts(false).setNonce(hashed).build()
        val idToken = try {
            val got = CredentialManager.create(activity).getCredential(activity, GetCredentialRequest.Builder().addCredentialOption(option).build()).credential
            if (got is CustomCredential && got.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) GoogleIdTokenCredential.createFrom(got.data).idToken else null
        } catch (e: GetCredentialCancellationException) {
            return // the user closed the picker
        } catch (e: GetCredentialException) {
            null // no Google account on the phone, no Google services: the browser instead
        }
        if (idToken == null) return signIn(activity)
        withContext(Dispatchers.IO) { finishWithIdToken(activity.applicationContext, idToken, raw) }
    }

    @Synchronized
    private fun finishWithIdToken(context: Context, idToken: String, nonce: String) {
        s.put("message", "")
        save(busy = true)
        try {
            completeLogin(context, tokens("id_token", JSONObject().put("provider", "google").put("id_token", idToken).put("nonce", nonce)))
            lastAttempt.set(System.currentTimeMillis())
            if (allowed()) Sync.syncAsync(context)
        } catch (e: SignedOut) {
            forget("Google sign-in was refused. Try again.")
        } catch (e: Exception) {
            forget("Couldn't reach FastDL's server. Check your connection and try again.")
        }
    }

    /** The browser way: opens Google's sign-in in a Chrome tab (it comes back to [CALLBACK]). */
    @Synchronized
    fun signIn(activity: Activity) {
        val verifier = random(48)
        s.put("verifier", verifier).put("pending_at", System.currentTimeMillis()) // kept: Android may close FastDL meanwhile
        save()
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val url = Uri.parse("$URL/auth/v1/authorize").buildUpon()
            .appendQueryParameter("provider", "google").appendQueryParameter("redirect_to", CALLBACK)
            .appendQueryParameter("code_challenge", challenge).appendQueryParameter("code_challenge_method", "s256").build()
        runCatching { CustomTabsIntent.Builder().build().launchUrl(activity, url) }
            .onFailure { activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, url)) }
    }

    /** Back from Google with [uri] ([CALLBACK]?code=...). Runs on a background thread. */
    @Synchronized
    fun finish(context: Context, uri: Uri) {
        val code = uri.getQueryParameter("code")
        val verifier = s.optString("verifier")
        val fresh = System.currentTimeMillis() - s.optLong("pending_at") < PENDING
        if (code.isNullOrEmpty() || verifier.isEmpty() || !fresh) {
            s.put("message", if (code.isNullOrEmpty()) "Sign-in was cancelled." else "This sign-in has expired. Try again.")
            return save()
        }
        save(busy = true)
        val access = try {
            tokens("pkce", JSONObject().put("auth_code", code).put("code_verifier", verifier))
        } catch (e: Exception) {
            // Any web page can open this address with a made-up code: a wrong one neither cancels the real sign-in nor signs out
            s.put("message", if (e is SignedOut) "Google sign-in didn't complete. Try again." else "Couldn't reach FastDL's server. Check your connection and try again.")
            return save()
        }
        s.remove("verifier"); s.remove("pending_at")
        try {
            completeLogin(context, access)
            lastAttempt.set(System.currentTimeMillis())
            if (allowed()) Sync.syncAsync(context)
        } catch (e: SignedOut) {
            forget("Google sign-in didn't complete. Try again.")
        } catch (e: Exception) {
            forget("Couldn't reach FastDL's server. Check your connection and try again.")
        }
    }

    /** At start and once a day: renew the sign-in and check in. Offline: changes nothing (the 7-day grace). */
    /** A check-in in the background when the last one is older than [age]: every 15 minutes, and within a minute when
     *  FastDL comes to the front or a download is added, so an admin's Deactivate or Sign out counts right away. */
    fun checkIfDue(context: Context, age: Long = CHECK_EVERY) {
        val now = System.currentTimeMillis()
        val last = lastAttempt.get()
        if (!::file.isInitialized || now - last < age || !lastAttempt.compareAndSet(last, now)) return
        Thread { check(context) }.start()
    }

    @Synchronized
    private fun check(context: Context) {
        if (s.optString("refresh").isEmpty() || s.optBoolean("mfa_pending", false)) return // refused until the 2FA code is entered
        lastAttempt.set(System.currentTimeMillis())
        try {
            val (access, refreshed) = accessToken()
            if (access == null) return
            try {
                checkIn(context, access)
            } catch (_: AccessRejected) {
                if (refreshed) throw SignedOut()
                val (fresh, _) = accessToken(forceRefresh = true)
                try {
                    if (fresh != null) checkIn(context, fresh)
                } catch (_: AccessRejected) { // a new token is refused too: e.g. 2FA was switched on elsewhere
                    throw SignedOut()
                }
            }
        } catch (e: SignedOut) {
            forget("You were signed out. Sign in again to keep using FastDL.")
        } catch (e: Exception) {
            // offline or the server is down: keep the last answer until the grace runs out
        }
    }

    // ---- 2FA (TOTP) & Native Android Passkeys (Credential Manager) ----

    @Synchronized
    fun securityStatus(): SecurityStatus {
        if (!::file.isInitialized || s.optString("refresh").isEmpty()) return SecurityStatus(passkeysEnabled = false)
        var mfaEnabled = s.optBoolean("mfa_enabled", false)
        var factorId = s.optString("mfa_factor_id").ifEmpty { null }
        runCatching {
            val raw = authedCall("/auth/v1/user", null, "GET") ?: return@runCatching
            val factors = JSONObject(raw).optJSONArray("factors") ?: JSONArray()
            var found: String? = null
            for (i in 0 until factors.length()) {
                val f = factors.optJSONObject(i) ?: continue
                if (f.optString("factor_type") == "totp" && f.optString("status") == "verified" && f.optString("id").isNotEmpty()) {
                    found = f.optString("id")
                    break
                }
            }
            mfaEnabled = found != null
            factorId = found
            s.put("mfa_enabled", mfaEnabled)
            if (found != null) s.put("mfa_factor_id", found) else s.remove("mfa_factor_id")
            save()
        }
        var passkeysEnabled = true
        val list = mutableListOf<PasskeyInfo>()
        try {
            val raw = authedCall("/auth/v1/passkeys", null, "GET")
            if (raw != null) {
                val arr = runCatching { JSONArray(raw) }.getOrNull()
                    ?: runCatching { JSONObject(raw).let { it.optJSONArray("passkeys") ?: it.optJSONArray("credentials") } }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        if (id.isNotEmpty()) {
                            list.add(PasskeyInfo(id, o.optString("friendly_name").ifEmpty { o.optString("name").ifEmpty { "Passkey" } }, o.optString("created_at")))
                        }
                    }
                }
            }
        } catch (e: ApiError) {
            if (e.code == 404 || e.errorCode == "passkey_disabled") passkeysEnabled = false
        } catch (_: Exception) {
            passkeysEnabled = false
        }
        return SecurityStatus(mfaEnabled, factorId, passkeysEnabled, list)
    }

    @Synchronized
    fun startMfaEnroll(): Result<MfaEnrollment> = runCatching {
        if (!allowed()) error("Sign in to FastDL first.")
        // Remove stale unverified TOTP factors so enrollment never collides
        runCatching {
            val raw = authedCall("/auth/v1/user", null, "GET") ?: return@runCatching
            val factors = JSONObject(raw).optJSONArray("factors") ?: return@runCatching
            for (i in 0 until factors.length()) {
                val f = factors.optJSONObject(i) ?: continue
                if (f.optString("factor_type") == "totp" && f.optString("status") != "verified" && f.optString("id").isNotEmpty()) {
                    runCatching { authedCall("/auth/v1/factors/${f.optString("id")}", null, "DELETE") }
                }
            }
        }
        val raw = authedCall("/auth/v1/factors", JSONObject().put("factor_type", "totp").put("friendly_name", "FastDL Authenticator"), "POST")
            ?: error("Couldn't start 2FA setup.")
        val obj = JSONObject(raw)
        val totp = obj.optJSONObject("totp") ?: error("Server didn't return a 2FA secret.")
        val id = obj.optString("id").ifEmpty { error("Missing factor id.") }
        val secret = totp.optString("secret").ifEmpty { error("Missing TOTP secret.") }
        MfaEnrollment(id, secret, totp.optString("uri"))
    }

    @Synchronized
    fun verifyMfa(context: Context, code: String, factorId: String? = null): String? {
        val clean = code.replace(Regex("\\s+"), "")
        if (!Regex("\\d{6}").matches(clean)) return "Enter the 6-digit code from your authenticator app."
        val fid = factorId?.takeIf { it.isNotBlank() } ?: s.optString("mfa_factor_id").ifEmpty { return "No 2FA factor found to verify." }
        return try {
            val chRaw = authedCall("/auth/v1/factors/$fid/challenge", JSONObject(), "POST") ?: return "Couldn't start 2FA verification."
            val cid = JSONObject(chRaw).optString("id").ifEmpty { return "Couldn't start 2FA verification." }
            val verRaw = authedCall("/auth/v1/factors/$fid/verify", JSONObject().put("challenge_id", cid).put("code", clean), "POST")
            val got = verRaw?.let { runCatching { JSONObject(it) }.getOrNull() }
            val access = if (got != null && got.has("access_token") && got.has("refresh_token")) {
                storeSession(got)
            } else {
                accessToken().first ?: return "Session expired. Sign in again."
            }
            val wasPending = s.optBoolean("mfa_pending", false)
            s.put("mfa_pending", false).put("mfa_enabled", true).put("mfa_factor_id", fid).put("message", "")
            if (wasPending || s.optString("status") != "active") {
                checkIn(context.applicationContext, access)
                lastAttempt.set(System.currentTimeMillis())
                Sync.syncAsync(context.applicationContext)
            } else {
                save()
            }
            null
        } catch (e: ApiError) {
            e.message
        } catch (e: SignedOut) {
            forget("Session expired. Sign in again.")
            "Session expired. Sign in again."
        } catch (e: Exception) {
            e.message ?: "Invalid 6-digit code. Try again."
        }
    }

    @Synchronized
    fun disableMfa(context: Context, code: String): String? {
        val fid = s.optString("mfa_factor_id").ifEmpty { securityStatus().mfaFactorId.orEmpty() }
        if (fid.isEmpty()) return "2FA is not currently enabled."
        val err = verifyMfa(context, code, fid)
        if (err != null) return err
        return try {
            authedCall("/auth/v1/factors/$fid", null, "DELETE")
            s.put("mfa_enabled", false).put("mfa_pending", false).remove("mfa_factor_id")
            save()
            null
        } catch (e: ApiError) {
            e.message
        } catch (e: Exception) {
            e.message ?: "Couldn't disable 2FA."
        }
    }

    private fun verifyPasskeyPayload(path: String, cid: String?, credJson: String, authed: Boolean, friendlyName: String? = null): String? {
        val cred = JSONObject(credJson)
        val wrapped = JSONObject().put("credential", cred)
        if (!cid.isNullOrEmpty()) wrapped.put("challenge_id", cid)
        if (!friendlyName.isNullOrEmpty()) wrapped.put("friendly_name", friendlyName)
        return try {
            if (authed) authedCall(path, wrapped, "POST") else call(path, wrapped, null, "POST")
        } catch (e: ApiError) {
            if (e.code == 400 || e.code == 422) {
                val flat = JSONObject(credJson)
                if (!cid.isNullOrEmpty()) flat.put("challenge_id", cid)
                if (!friendlyName.isNullOrEmpty()) flat.put("friendly_name", friendlyName)
                if (authed) authedCall(path, flat, "POST") else call(path, flat, null, "POST")
            } else {
                throw e
            }
        }
    }

    /** Native 1-tap Fingerprint/Face Passkey sign-in via Android Credential Manager (no browser). */
    suspend fun signInWithPasskey(activity: Activity): String? {
        val opts = withContext(Dispatchers.IO) {
            runCatching {
                val raw = call("/auth/v1/passkeys/authentication/options", JSONObject(), null, "POST")
                    ?: error("Server didn't return Passkey options.")
                JSONObject(raw)
            }
        }
        val optObj = opts.getOrElse { return it.message ?: "Couldn't start Passkey sign-in." }
        val cid = optObj.optString("challenge_id").ifEmpty { optObj.optString("id").ifEmpty { null } }
        val pkJson = (optObj.optJSONObject("publicKey") ?: optObj.optJSONObject("options") ?: optObj).toString()
        val authJson = try {
            val req = GetCredentialRequest.Builder().addCredentialOption(GetPublicKeyCredentialOption(pkJson)).build()
            val cred = CredentialManager.create(activity).getCredential(activity, req).credential
            (cred as? PublicKeyCredential)?.authenticationResponseJson ?: return "No Passkey selected."
        } catch (_: GetCredentialCancellationException) {
            return null
        } catch (e: GetCredentialException) {
            return e.errorMessage?.toString() ?: "No saved Passkey found on this device."
        }
        return withContext(Dispatchers.IO) {
            synchronized(this@Account) {
                s.put("message", "")
                save(busy = true)
                try {
                    val verRaw = verifyPasskeyPayload("/auth/v1/passkeys/authentication/verify", cid, authJson, authed = false)
                        ?: error("Passkey verification returned empty response.")
                    val access = storeSession(JSONObject(verRaw))
                    completeLogin(activity.applicationContext, access)
                    lastAttempt.set(System.currentTimeMillis())
                    if (allowed()) Sync.syncAsync(activity.applicationContext)
                    null
                } catch (e: Exception) {
                    forget(e.message ?: "Passkey sign-in failed.")
                    e.message ?: "Passkey sign-in failed."
                }
            }
        }
    }

    /** Native Fingerprint/Face Passkey registration via Android Credential Manager. */
    suspend fun registerPasskey(activity: Activity): String? {
        val opts = withContext(Dispatchers.IO) {
            synchronized(this@Account) {
                runCatching {
                    val raw = authedCall("/auth/v1/passkeys/registration/options", JSONObject(), "POST")
                        ?: error("Server didn't return Passkey setup options.")
                    JSONObject(raw)
                }
            }
        }
        val optObj = opts.getOrElse { return it.message ?: "Couldn't start Passkey setup." }
        val cid = optObj.optString("challenge_id").ifEmpty { optObj.optString("id").ifEmpty { null } }
        val pkJson = (optObj.optJSONObject("publicKey") ?: optObj.optJSONObject("options") ?: optObj).toString()
        val regJson = try {
            val res = CredentialManager.create(activity).createCredential(activity, CreatePublicKeyCredentialRequest(pkJson))
            (res as? CreatePublicKeyCredentialResponse)?.registrationResponseJson ?: return "Passkey creation didn't return a credential."
        } catch (_: CreateCredentialCancellationException) {
            return null
        } catch (e: CreateCredentialException) {
            return e.errorMessage?.toString() ?: "Couldn't create Passkey on this device."
        }
        return withContext(Dispatchers.IO) {
            synchronized(this@Account) {
                try {
                    verifyPasskeyPayload(
                        "/auth/v1/passkeys/registration/verify", cid, regJson, authed = true,
                        friendlyName = deviceName(activity.applicationContext),
                    )
                    null
                } catch (e: Exception) {
                    e.message ?: "Passkey verification failed."
                }
            }
        }
    }

    @Synchronized
    fun deletePasskey(id: String): String? = try {
        authedCall("/auth/v1/passkeys/$id", null, "DELETE")
        null
    } catch (e: Exception) {
        e.message ?: "Couldn't remove Passkey."
    }

    /** Settings → Sign out: ends only this device's sign-in on the server (scope=local). Background thread. */
    @Synchronized
    fun signOut() {
        runCatching {
            val (access, _) = accessToken()
            if (access != null) call("/auth/v1/logout?scope=local", JSONObject(), access)
        }
        forget(null)
        Sync.forgetAccount()
        Remote.forgetAccount()
    }

    /** Settings → Delete my account. Null, or what went wrong (nothing is deleted then). Background thread. */
    @Synchronized
    fun delete(): String? {
        val refresh = s.optString("refresh").ifEmpty { return "Sign in first: only a signed-in account can be deleted." }
        try {
            call("/rest/v1/rpc/delete_my_account", JSONObject(), tokens("refresh_token", JSONObject().put("refresh_token", refresh)))
        } catch (e: SignedOut) {
            forget("You were signed out. Sign in again, then delete the account.")
            return "You were signed out. Sign in again, then delete the account."
        } catch (e: Exception) {
            return "Couldn't reach FastDL's server: nothing was deleted. Check your connection and try again."
        }
        s.remove("status")
        forget("Your account was deleted. Signing in again starts a new one.")
        Sync.forgetAccount()
        Remote.forgetAccount()
        return null
    }
}

/** Shown instead of FastDL's screen until the user is signed in (and 2FA-verified when enabled). */
@Composable
internal fun SignInScreen(activity: Activity) {
    val scope = rememberCoroutineScope()
    val a by Account.state.collectAsState()
    var localErr by remember { mutableStateOf<String?>(null) }

    if (a.mfaRequired) {
        var code by remember { mutableStateOf("") }
        var verifying by remember { mutableStateOf(false) }
        val okGreen = Color(if (Pulse.light) 0xFF1A7F37 else 0xFF3FB950)
        val okBg = Color(if (Pulse.light) 0x1A1A7F37 else 0x243FB950)
        val okBorder = Color(if (Pulse.light) 0x471A7F37 else 0x593FB950)
        Column(
            Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding().padding(32.dp),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(64.dp).clip(RoundedCornerShape(18.dp)).background(okBg).border(1.dp, okBorder, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text("2FA", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = okGreen)
            }
            Spacer(Modifier.height(18.dp))
            Text("Enter 2FA Code", fontSize = 23.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
            Spacer(Modifier.height(8.dp))
            Text(
                a.email?.let { "Open your authenticator app and enter the 6-digit code for $it." }
                    ?: "Open your authenticator app and enter your 6-digit code.",
                fontSize = 14.sp, color = Pulse.Muted, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = code,
                onValueChange = { next -> code = next.filter { it.isDigit() }.take(6); localErr = null },
                singleLine = true,
                placeholder = { Text("000000", modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center, fontFamily = FontFamily.Monospace) },
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontSize = 24.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                    letterSpacing = 8.sp, textAlign = TextAlign.Center, color = Pulse.Text,
                ),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Pulse.Accent, unfocusedBorderColor = Pulse.Line,
                    focusedContainerColor = Pulse.Surface, unfocusedContainerColor = Pulse.Surface,
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            localErr?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, fontSize = 13.sp, color = Pulse.Error, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    verifying = true; localErr = null
                    scope.launch {
                        val err = withContext(Dispatchers.IO) { Account.verifyMfa(activity.applicationContext, code) }
                        verifying = false
                        if (err != null) localErr = err else code = ""
                    }
                },
                enabled = code.length == 6 && !verifying,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) { Text(if (verifying) "Verifying..." else "Verify code", fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { scope.launch(Dispatchers.IO) { Account.signOut() } }) {
                Text("Sign out / switch account", color = Pulse.Muted)
            }
        }
        return
    }

    val off = a.status == "disabled"
    var pkBusy by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(84.dp).clip(RoundedCornerShape(20.dp)))
        Spacer(Modifier.height(20.dp))
        Text(if (off) "Account deactivated" else "Sign in to FastDL", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
        Spacer(Modifier.height(8.dp))
        Text(
            localErr ?: a.message ?: "FastDL is free. Sign in with Google or a saved Passkey to sync across devices.",
            fontSize = 15.sp, color = if (localErr != null) Pulse.Error else Pulse.Muted, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                localErr = null
                scope.launch {
                    if (off) withContext(Dispatchers.IO) { Account.signOut() } // deactivated: sign in with another account
                    Account.signInWithGoogle(activity)
                }
            },
            enabled = !a.busy && !pkBusy, shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
            modifier = Modifier.fillMaxWidth().height(48.dp),
        ) { Text(if (a.busy) "Signing in..." else if (off) "Use another Google account" else "Sign in with Google", fontWeight = FontWeight.SemiBold) }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            HorizontalDivider(Modifier.weight(1f), color = Pulse.Line)
            Text("  or  ", fontSize = 12.sp, color = Pulse.Muted)
            HorizontalDivider(Modifier.weight(1f), color = Pulse.Line)
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = {
                localErr = null; pkBusy = true
                scope.launch {
                    if (off) withContext(Dispatchers.IO) { Account.signOut() }
                    val err = Account.signInWithPasskey(activity)
                    pkBusy = false
                    if (err != null) localErr = err
                }
            },
            enabled = !a.busy && !pkBusy, shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp),
        ) { Text(if (pkBusy) "Waiting for Passkey..." else "Sign in with Passkey", color = Pulse.Text, fontWeight = FontWeight.SemiBold) }
    }
}
