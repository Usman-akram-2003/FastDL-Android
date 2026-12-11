package dev.fastdl.android

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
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
    )

    /** What the screens show; updated after every change. */
    val state = MutableStateFlow(State())

    private class SignedOut : Exception()

    private class AccessRejected : Exception()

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
    fun allowed(): Boolean = ::file.isInitialized && s.optString("refresh").isNotEmpty() && s.optString("status") == "active" &&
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
        state.value = State(allowed(), s.optString("email").ifEmpty { null }, s.optString("status").ifEmpty { null },
            s.optString("message").ifEmpty { null }, busy, plan, until)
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
    private fun call(path: String, body: JSONObject, token: String? = null): String? {
        val req = Request.Builder().url(RELAY.ifEmpty { URL } + path)
            .header("apikey", KEY).header("Authorization", "Bearer " + (token ?: KEY))
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        Downloads.client.newCall(req).execute().use { r ->
            val text = r.body?.string()
            if (r.code == 404 && (path.startsWith("/rest/v1/rpc/sync_") || path.startsWith("/rest/v1/rpc/remote_") || path == "/rest/v1/rpc/get_my_plan")) return null
            if (r.code in listOf(401, 403) && !path.startsWith("/auth/")) throw AccessRejected()
            if (r.code in listOf(400, 401, 403) && path.startsWith("/auth/")) throw SignedOut()
            if (!r.isSuccessful) throw IOException("FastDL's server answered ${r.code}")
            return text
        }
    }

    private fun tokens(grant: String, body: JSONObject): String {
        val got = JSONObject(call("/auth/v1/token?grant_type=$grant", body)!!)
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
        for (k in listOf("refresh", "access", "access_exp", "email", "last_ok", "verifier", "pending_at", "plan", "plan_until")) s.remove(k)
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
            checkIn(context, tokens("id_token", JSONObject().put("provider", "google").put("id_token", idToken).put("nonce", nonce)))
            lastAttempt.set(System.currentTimeMillis())
            Sync.syncAsync(context)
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
        s.remove("verifier"); s.remove("pending_at")
        if (code.isNullOrEmpty() || verifier.isEmpty() || !fresh) {
            s.put("message", if (code.isNullOrEmpty()) "Sign-in was cancelled." else "This sign-in has expired. Try again.")
            return save()
        }
        save(busy = true)
        try {
            checkIn(context, tokens("pkce", JSONObject().put("auth_code", code).put("code_verifier", verifier)))
            lastAttempt.set(System.currentTimeMillis())
            Sync.syncAsync(context)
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
        if (s.optString("refresh").isEmpty()) return
        lastAttempt.set(System.currentTimeMillis())
        try {
            val (access, refreshed) = accessToken()
            if (access == null) return
            try {
                checkIn(context, access)
            } catch (_: AccessRejected) {
                if (refreshed) throw SignedOut()
                val (fresh, _) = accessToken(forceRefresh = true)
                if (fresh != null) checkIn(context, fresh)
            }
        } catch (e: SignedOut) {
            forget("You were signed out. Sign in again to keep using FastDL.")
        } catch (e: Exception) {
            // offline or the server is down: keep the last answer until the grace runs out
        }
    }

    /** Settings → Sign out: ends only this device's sign-in on the server (scope=local). Background thread. */
    @Synchronized
    fun signOut() {
        runCatching {
            val (access, _) = accessToken()
            if (access != null) call("/auth/v1/logout?scope=local", JSONObject(), access)
        }
        forget(null)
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
        return null
    }
}

/** Shown instead of FastDL's screen until the user is signed in. */
@Composable
internal fun SignInScreen(activity: Activity) {
    val scope = rememberCoroutineScope()
    val a by Account.state.collectAsState()
    val off = a.status == "disabled"
    Column(
        Modifier.fillMaxSize().background(Pulse.Bg).systemBarsPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(84.dp).clip(RoundedCornerShape(20.dp)))
        Spacer(Modifier.height(20.dp))
        Text(if (off) "Account deactivated" else "Sign in to FastDL", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
        Spacer(Modifier.height(8.dp))
        Text(
            a.message ?: "FastDL is free. Sign in once with your Google account to start downloading.",
            fontSize = 15.sp, color = Pulse.Muted, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(
            onClick = {
                scope.launch {
                    if (off) withContext(Dispatchers.IO) { Account.signOut() } // deactivated: sign in with another account
                    Account.signInWithGoogle(activity)
                }
            },
            enabled = !a.busy, shape = RoundedCornerShape(14.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
        ) { Text(if (a.busy) "Signing in..." else if (off) "Use another Google account" else "Sign in with Google", fontWeight = FontWeight.SemiBold) }
    }
}
