package com.sidephone.aviary.transport.instagram

import android.util.Log
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Thin client over Instagram's private mobile API (i.instagram.com/api/v1). Presents the fake
 * device from [InstagramDevice] and the saved session from [InstagramAccount] on every call, and
 * captures the rotating auth headers Instagram hands back. Login uses the instagram.com website
 * with the device's browser user agent — the legacy `accounts/login/` endpoint answers every
 * Android app version with "out of date". A session from that website login is then used for
 * the inbox and sends on `i.instagram.com/api/v1/direct_v2/` with the website app id and the
 * session cookies. `www.instagram.com/api/v1/direct_v2/` is not a route and returns the website
 * HTML 404. A session that logged in through the private Android client still uses that client.
 */
class InstagramApi(
    private val device: InstagramDevice,
    private val account: InstagramAccount,
) : InstagramPoll.InboxSource {
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val base = InstagramLogin.APP_API_BASE
    private val webLogin = InstagramLogin.WEB_LOGIN_URL
    private val webAjax = "https://www.instagram.com/api/v1/web/accounts/login/ajax/"

    private var pendingWebLogin = false
    private var webSprinkleName: String? = null
    private var webSprinkleVersion = 0
    private var webSprinkleRandomize = false
    private var webRollout: String? = null

    // ---- results -----------------------------------------------------------

    sealed class LoginResult {
        data object Success : LoginResult()
        data class TwoFactor(val identifier: String, val username: String, val method: String) : LoginResult()
        data class Challenge(val apiPath: String, val message: String) : LoginResult()
        data class Error(val message: String) : LoginResult()
    }

    // ---- headers -----------------------------------------------------------

    /** Private Android client. Login fallback only — direct calls use [sessionTransport]. */
    private fun Request.Builder.commonHeaders(): Request.Builder =
        applyHeaders(transport(InstagramLogin.SessionSurface.APP).headers)

    private fun sessionTransport(): InstagramLogin.DirectTransport {
        val stored = account.sessionSurface
        val surface = InstagramLogin.sessionSurface(stored, account.authorization, account.sessionId)
        // Remember the inference. Otherwise the first web inbox response can store a bearer and
        // the next call would be classified as the Android client.
        if (stored.isNullOrBlank() &&
            (account.authorization != null || !account.sessionId.isNullOrBlank())
        ) {
            account.sessionSurface = surface.name.lowercase()
        }
        return transport(surface)
    }

    private fun transport(surface: InstagramLogin.SessionSurface): InstagramLogin.DirectTransport =
        InstagramLogin.directTransport(
            surface = surface,
            appUserAgent = device.userAgent,
            csrf = account.csrfToken,
            sessionId = account.sessionId,
            userId = account.userId,
            wwwClaim = account.wwwClaim,
            mid = account.mid,
            rur = account.rur,
            authorization = account.authorization,
            androidId = device.androidId,
            deviceId = device.deviceId,
            familyDeviceId = device.familyDeviceId,
        )

    private fun FormBody.Builder.deviceIfApp(surface: InstagramLogin.SessionSurface): FormBody.Builder = apply {
        // Both a private-API login and a website session's IGT bearer present the Android device id.
        if (surface == InstagramLogin.SessionSurface.APP || surface == InstagramLogin.SessionSurface.WEB) {
            add("device_id", device.androidId)
        }
    }

    /** Pull the rotating auth headers/cookies Instagram sets on a response into the account. */
    private fun capture(resp: Response) {
        // A website session must not pick up a mobile bearer from a later response.
        if (account.sessionSurface != "web") {
            resp.header("IG-Set-Authorization")?.takeIf { it.isNotBlank() }?.let { account.authorization = it }
        }
        resp.header("X-IG-Set-WWW-Claim")?.takeIf { it.isNotBlank() }?.let { account.wwwClaim = it }
        resp.header("ig-set-x-mid")?.let { account.mid = it }
        for (c in resp.headers("Set-Cookie")) {
            val (k, v) = c.substringBefore(";").split("=", limit = 2).let { it[0].trim() to it.getOrElse(1) { "" } }
            when (k) {
                "sessionid" -> account.sessionId = v
                "csrftoken" -> account.csrfToken = v
                "mid" -> account.mid = v
                "rur" -> account.rur = v
                "ds_user_id" -> account.userId = v
            }
        }
    }

    private fun signedBody(json: JSONObject) =
        FormBody.Builder().add("signed_body", "SIGNATURE.$json").build()

    /** One Instagram call. Debug builds log host, path, cookie-name presence, and status. */
    private fun execute(request: Request): Response {
        val response = http.newCall(request).execute()
        if (com.sidephone.aviary.BuildConfig.DEBUG) {
            Log.d(
                TAG,
                InstagramLogin.debugRequestLine(
                    request.method,
                    request.url.toString(),
                    request.header("Cookie"),
                    response.code,
                ),
            )
        }
        return response
    }

    // ---- login -------------------------------------------------------------

    /**
     * Password key, web page first, then `launcher/sync/` and `qe/sync/`. A transport failure
     * is remembered so a total miss can be reported as unreachable rather than a missing key.
     */
    private fun fetchPasswordKey(): InstagramLogin.EncryptionKey? {
        var reached = false
        var lastIo: IOException? = null
        val key = InstagramLogin.fetchPasswordKey { source ->
            try {
                val found = if (source == "web") webKey() else appKeyFrom(source)
                reached = true
                found
            } catch (e: IOException) {
                lastIo = e
                null
            }
        }
        if (key == null && !reached) throw lastIo ?: IOException("network")
        return key
    }

    private fun appKeyFrom(endpoint: String): InstagramLogin.EncryptionKey? {
        val body = JSONObject().apply {
            put("id", device.deviceId)
            put("server_config_retrieval", "1")
        }
        val req = Request.Builder().url("$base/$endpoint").post(signedBody(body)).commonHeaders()
            .header("X-DEVICE-ID", device.deviceId).build()
        execute(req).use { resp ->
            capture(resp)
            resp.body?.close()
            return InstagramLogin.encryptionKeyFromHeaders(
                resp.header("ig-set-password-encryption-key-id"),
                resp.header("ig-set-password-encryption-pub-key"),
            )
        }
    }

    /** GET the web login page. No credentials. Reads the CSRF cookie and the browser public key. */
    private fun webKey(): InstagramLogin.EncryptionKey? {
        val req = Request.Builder().url(webLogin).get()
            .applyHeaders(InstagramLogin.webPageHeaders(device.browserUserAgent()))
            .build()
        execute(req).use { resp ->
            val cookies = resp.headers("Set-Cookie")
            val html = resp.body?.string().orEmpty()
            val page = InstagramLogin.parseWebLoginPage(html, cookies)
            webSprinkleName = page.sprinkleName
            webSprinkleVersion = page.sprinkleVersion
            webSprinkleRandomize = page.sprinkleRandomize
            webRollout = page.rolloutHash
            page.csrf?.let { account.csrfToken = it }
            return page.key
        }
    }

    fun login(username: String, password: String): LoginResult {
        pendingWebLogin = false
        val key = try {
            fetchPasswordKey()
        } catch (e: IOException) {
            return LoginResult.Error("${InstagramLogin.MSG_UNREACHABLE} ${e.message.orEmpty()}".trim())
        } ?: return LoginResult.Error(InstagramLogin.MSG_NO_KEY)
        return try {
            if (key.kind == InstagramLogin.KeyKind.WEB) {
                pendingWebLogin = true
                val enc = InstagramLogin.encryptBrowserPassword(password, key.id, key.key)
                webPasswordLogin(username, enc)
            } else {
                val enc = InstagramCrypto.encryptPassword(password, key.id, key.key)
                mobilePasswordLogin(username, enc)
            }
        } catch (e: IOException) {
            LoginResult.Error("${InstagramLogin.MSG_UNREACHABLE} ${e.message.orEmpty()}".trim())
        }
    }

    private fun mobilePasswordLogin(username: String, enc: String): LoginResult {
        val payload = JSONObject().apply {
            put("jazoest", InstagramCrypto.jazoest(device.phoneId))
            put("country_codes", JSONArray().put(JSONObject().apply {
                put("country_code", "1"); put("source", JSONArray().put("default"))
            }))
            put("phone_id", device.phoneId)
            put("enc_password", enc)
            put("username", username)
            put("adid", "")
            put("guid", device.deviceId)
            put("device_id", device.androidId)
            put("google_tokens", "[]")
            put("login_attempt_count", "0")
        }
        val req = Request.Builder().url("$base/accounts/login/").post(signedBody(payload))
            .commonHeaders().build()
        execute(req).use { resp ->
            capture(resp)
            return applyLogin(username, resp.code, resp.body?.string().orEmpty(), InstagramLogin.SessionSurface.APP)
        }
    }

    private fun webPasswordLogin(username: String, enc: String): LoginResult {
        val csrf = account.csrfToken
            ?: return LoginResult.Error("Instagram's web login page did not include a CSRF token.")
        val form = FormBody.Builder()
            .add("caaF2DebugGroup", "-1")
            .add("enc_password", enc)
            .add("isPrivacyPortalReq", "false")
            .add("loginAttemptSubmissionCount", "0")
            .add("optIntoOneTap", "false")
            .add("queryParams", "{}")
            .add("stopDeletionNonce", "")
            .add("trustedDeviceRecords", "{}")
            .add("username", username)
        webSprinkleName?.let { name ->
            form.add(name, InstagramLogin.sprinkleToken(csrf, webSprinkleVersion, webSprinkleRandomize))
        }
        val req = webLoginRequest("$webAjax", form.build(), csrf).build()
        execute(req).use { resp ->
            capture(resp)
            return applyLogin(username, resp.code, resp.body?.string().orEmpty(), InstagramLogin.SessionSurface.WEB)
        }
    }

    private fun webLoginRequest(url: String, body: FormBody, csrf: String): Request.Builder =
        Request.Builder().url(url).post(body).applyHeaders(
            InstagramLogin.webLoginHeaders(
                userAgent = device.browserUserAgent(),
                csrf = csrf,
                wwwClaim = account.wwwClaim ?: "0",
                rollout = webRollout,
            ),
        )

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder = apply {
        headers.forEach { (name, value) -> header(name, value) }
    }

    private fun applyLogin(
        username: String,
        code: Int,
        body: String,
        surface: InstagramLogin.SessionSurface,
    ): LoginResult =
        when (val c = InstagramLogin.classify(code, body)) {
            is InstagramLogin.Classified.Success -> {
                account.userId = c.userId
                account.username = c.username.ifBlank { username }
                account.sessionSurface = surface.name.lowercase()
                // A website cookie must not be sent with a leftover mobile bearer.
                if (surface == InstagramLogin.SessionSurface.WEB) account.authorization = null
                Log.i(TAG, "logged in")
                LoginResult.Success
            }
            is InstagramLogin.Classified.TwoFactor -> LoginResult.TwoFactor(
                c.identifier, c.username.ifBlankOr(username), c.method,
            )
            is InstagramLogin.Classified.Challenge -> LoginResult.Challenge(c.apiPath, c.message)
            is InstagramLogin.Classified.Failure -> LoginResult.Error(c.message)
        }

    fun submitTwoFactor(code: String, identifier: String, username: String, method: String = "SMS"): LoginResult =
        try {
            if (pendingWebLogin) webTwoFactor(code, identifier, username, method)
            else mobileTwoFactor(code, identifier, username, method)
        } catch (e: IOException) {
            LoginResult.Error("${InstagramLogin.MSG_UNREACHABLE} ${e.message.orEmpty()}".trim())
        }

    private fun mobileTwoFactor(code: String, identifier: String, username: String, method: String): LoginResult {
        val verification = InstagramLogin.verificationMethod(method)
            ?: return LoginResult.Error(InstagramLogin.MSG_CHOOSE_2FA)
        val payload = JSONObject().apply {
            put("verification_code", code)
            put("two_factor_identifier", identifier)
            put("username", username)
            put("device_id", device.androidId)
            put("guid", device.deviceId)
            put("verification_method", verification)
        }
        val req = Request.Builder().url("$base/accounts/two_factor_login/").post(signedBody(payload))
            .commonHeaders().build()
        execute(req).use { resp ->
            capture(resp)
            return applyLogin(username, resp.code, resp.body?.string().orEmpty(), InstagramLogin.SessionSurface.APP)
        }
    }

    private fun webTwoFactor(code: String, identifier: String, username: String, method: String): LoginResult {
        val csrf = account.csrfToken
            ?: return LoginResult.Error("Instagram's web login page did not include a CSRF token.")
        val verification = InstagramLogin.verificationMethod(method)
            ?: return LoginResult.Error(InstagramLogin.MSG_CHOOSE_2FA)
        val form = FormBody.Builder()
            .add("identifier", identifier)
            .add("queryParams", "{}")
            .add("trust_signal", "true")
            .add("username", username)
            .add("verificationCode", code)
            .add("verification_method", verification)
        webSprinkleName?.let { name ->
            form.add(name, InstagramLogin.sprinkleToken(csrf, webSprinkleVersion, webSprinkleRandomize))
        }
        val req = webLoginRequest("${webAjax}two_factor/", form.build(), csrf).build()
        execute(req).use { resp ->
            capture(resp)
            return applyLogin(username, resp.code, resp.body?.string().orEmpty(), InstagramLogin.SessionSurface.WEB)
        }
    }

    // ---- starting conversations -------------------------------------------

    data class IgUser(val pk: String, val username: String, val fullName: String, val profilePic: String?)

    /** Search Instagram users by name or username for the compose picker. */
    fun searchUsers(query: String): List<IgUser> {
        val q = java.net.URLEncoder.encode(query.trim().removePrefix("@"), "UTF-8")
        val transport = sessionTransport()
        val req = Request.Builder()
            .url("${transport.base}/users/search/?q=$q&count=20&timezone_offset=0")
            .get().applyHeaders(transport.headers).build()
        return execute(req).use { resp ->
            capture(resp)
            val users = runCatching { JSONObject(resp.body?.string().orEmpty()).optJSONArray("users") }.getOrNull()
                ?: return emptyList()
            (0 until users.length()).mapNotNull { i ->
                val u = users.optJSONObject(i) ?: return@mapNotNull null
                val pk = u.opt("pk")?.toString()?.ifBlank { null } ?: return@mapNotNull null
                IgUser(
                    pk = pk,
                    username = u.optString("username"),
                    fullName = u.optString("full_name"),
                    profilePic = u.optString("profile_pic_url").ifBlank { null },
                )
            }
        }
    }

    /** Resolve a username to its numeric user id (pk), or null if not found. */
    fun resolveUserId(username: String): String? {
        val handle = username.trim().removePrefix("@")
        val transport = sessionTransport()
        val req = Request.Builder()
            .url("${transport.base}/users/$handle/usernameinfo/")
            .get().applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            if (json?.optString("status") != "ok") { Log.w(TAG, "resolveUserId failed code=${resp.code}"); return null }
            return json.optJSONObject("user")?.opt("pk")?.toString()?.ifBlank { null }
        }
    }

    /** Result of first-message-to-a-new-recipient: the created message id and the thread it made. */
    data class NewThreadSend(val itemId: String?, val threadId: String?)

    sealed interface DirectTarget {
        data class Thread(val threadId: String) : DirectTarget
        data class User(val userId: String) : DirectTarget
    }

    private fun FormBody.Builder.addTarget(target: DirectTarget): FormBody.Builder = apply {
        when (target) {
            is DirectTarget.Thread -> add("thread_ids", "[${target.threadId}]")
            is DirectTarget.User -> add("recipient_users", "[[${target.userId}]]")
        }
    }

    /** Create a new DM group thread with [userIds] (2+ numeric user pks). Returns thread_id or null. */
    fun createGroupThread(userIds: List<String>, title: String? = null): String? {
        val cleanIds = userIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanIds.size < 2) return null
        val transport = sessionTransport()
        val form = FormBody.Builder()
            .add("recipient_users", JSONArray(cleanIds).toString())
            .add("_uuid", device.deviceId)
            .deviceIfApp(transport.surface)
        account.userId?.takeIf { it.isNotBlank() }?.let { form.add("_uid", it) }
        account.csrfToken?.takeIf { it.isNotBlank() }?.let { form.add("_csrftoken", it) }
        title?.trim()?.takeIf { it.isNotEmpty() }?.let { form.add("thread_title", it) }
        val req = Request.Builder()
            .url(InstagramLogin.directUrl(transport.base, "direct_v2/create_group_thread/"))
            .post(form.build())
            .applyHeaders(transport.headers)
            .build()
        execute(req).use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val threadId = if (resp.isSuccessful) parseCreatedGroupThreadId(body) else null
            if (threadId == null) {
                Log.w(TAG, "createGroupThread failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
            }
            return threadId
        }
    }

    /** Send the first message to a recipient by user id (creates the thread). */
    fun sendTextToUser(userId: String, text: String): NewThreadSend {
        val transport = sessionTransport()
        val clientContext = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("action", "send_item")
            .add("recipient_users", "[[$userId]]")
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .deviceIfApp(transport.surface)
            .add("text", text)
        val req = Request.Builder().url(InstagramLogin.directUrl(transport.base, InstagramLogin.PATH_SEND_TEXT)).post(form.build())
            .applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            if (json?.optString("status") != "ok") {
                Log.w(TAG, "sendTextToUser failed code=${resp.code} ${InstagramLogin.redactForLog(json?.toString().orEmpty())}")
                return NewThreadSend(null, null)
            }
            val payload = json.optJSONObject("payload")
            val itemId = payload?.optString("item_id")?.ifBlank { null }
            val threadId = payload?.optString("thread_id")?.ifBlank { null }
            Log.i(TAG, "sendTextToUser ok")
            return NewThreadSend(itemId, threadId)
        }
    }

    /** Get (or create) the DM thread with a single recipient [userId]; returns its thread_id. */
    fun threadIdForUser(userId: String): String? {
        val transport = sessionTransport()
        val req = Request.Builder()
            .url("${transport.base}/direct_v2/threads/get_by_participants/?recipient_users=[$userId]")
            .get().applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            return json?.optJSONObject("thread")?.optString("thread_id")?.ifBlank { null }
        }
    }

    // ---- direct messages ---------------------------------------------------

    /** One inbox thread with its most recent items, as raw JSON for the receiver to map. */
    /**
     * The DM inbox. Instagram splits DMs across folders: the default is Primary, [folder] 1 is
     * General. A thread sitting in General is a perfectly ordinary conversation — it just never
     * appears in the default response, so polling only the default silently loses those messages.
     */
    /**
     * The DM inbox for a folder, assembled by paging.
     *
     * Asking for a full page of threads at once returns HTTP 404 on this account — not an auth
     * problem, a server-side one: `limit=5` succeeds and `limit=8` fails, consistently, so some
     * thread further down the list fails to serialize and takes the whole response with it.
     * Because the listing is ordered newest-first and returns a working cursor, paging in small
     * batches walks around it and still reaches everything above it. A page that fails ends the
     * walk and we keep what we already have, which is what matters: the newest threads, the ones
     * with new messages in them.
     */
    /** One inbox GET. A 4xx is returned as-is so the poll can stop instead of trying more URLs. */
    data class InboxPage(val httpStatus: Int, val body: String, val json: JSONObject?)

    override fun fetchInbox(folder: Int?): InboxPage {
        val label = if (folder == null) "primary" else "folder$folder"
        val transport = sessionTransport()
        val folderParam = folder?.let { "&folder=$it" }.orEmpty()
        return inboxRequest(
            transport,
            InstagramLogin.directUrl(
                transport.base,
                "${InstagramLogin.PATH_INBOX}?visual_message_return_type=unseen" +
                    "&thread_message_limit=10&persistentBadging=true&limit=20$folderParam",
            ),
            label,
        )
    }

    /**
     * One thread's recent history, by id. A last resort for when the listing can't be paged at
     * all: it keeps already-known conversations receiving, though it can't discover new ones.
     */
    fun fetchThread(threadId: String): JSONObject? {
        val transport = sessionTransport()
        val req = Request.Builder()
            .url(InstagramLogin.directUrl(
                transport.base,
                "${InstagramLogin.PATH_THREAD}$threadId/?visual_message_return_type=unseen&limit=20",
            ))
            .get().applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            return json?.optJSONObject("thread")
        }
    }

    /** Message requests — threads from people the account hasn't accepted yet. */
    override fun fetchPendingInbox(): JSONObject? {
        val transport = sessionTransport()
        return inboxRequest(
            transport,
            InstagramLogin.directUrl(
                transport.base,
                "${InstagramLogin.PATH_PENDING_INBOX}?visual_message_return_type=unseen&thread_message_limit=10&persistentBadging=true&limit=20",
            ),
            "pending",
        ).json
    }

    /**
     * One inbox GET. Logs status plus key names and prompt/url fields. Cookie values and message
     * text stay out of the log.
     */
    private fun inboxRequest(
        transport: InstagramLogin.DirectTransport,
        url: String,
        label: String,
    ): InboxPage {
        val req = Request.Builder().url(url).get().applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json?.optJSONObject("inbox")?.optJSONArray("threads") == null) {
                Log.w(TAG, "inbox[$label]: HTTP ${resp.code} ${InstagramPoll.responseShape(text)}")
            } else {
                val n = json.optJSONObject("inbox")?.optJSONArray("threads")?.length() ?: 0
                Log.d(TAG, "inbox[$label]: $n threads")
            }
            return InboxPage(resp.code, text, json)
        }
    }

    /** Find a message's client_context by scanning the current inbox — needed to thread a reply. */
    fun clientContextFor(itemId: String): String? {
        val threads = fetchInbox().json?.optJSONObject("inbox")?.optJSONArray("threads") ?: return null
        for (i in 0 until threads.length()) {
            val items = threads.optJSONObject(i)?.optJSONArray("items") ?: continue
            for (j in 0 until items.length()) {
                val it = items.optJSONObject(j) ?: continue
                if (it.optString("item_id") == itemId)
                    return it.optString("client_context").ifBlank { null }
            }
        }
        return null
    }

    /**
     * Send a text message to an existing thread. When [repliedToItemId] is set, it's sent as a
     * swipe-to-reply quoting that item. Returns the server's item_id on ack, or null on failure —
     * the caller stamps that id onto its optimistic row so the inbox poll doesn't duplicate it.
     */
    fun sendText(
        threadId: String,
        text: String,
        repliedToItemId: String? = null,
        repliedToClientContext: String? = null,
    ): String? {
        val transport = sessionTransport()
        val clientContext = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("action", "send_item")
            .add("thread_ids", "[$threadId]")
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .deviceIfApp(transport.surface)
            .add("text", text)
        // Thread as a swipe-to-reply: Instagram needs BOTH the quoted item's id and its
        // client_context, otherwise the message lands as a plain (unthreaded) message.
        if (!repliedToItemId.isNullOrBlank()) {
            form.add("replied_to_item_id", repliedToItemId)
            if (!repliedToClientContext.isNullOrBlank())
                form.add("replied_to_client_context", repliedToClientContext)
        }
        val req = Request.Builder().url(InstagramLogin.directUrl(transport.base, InstagramLogin.PATH_SEND_TEXT))
            .post(form.build())
            .applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            val ok = json?.optString("status") == "ok"
            if (!ok) {
                Log.w(TAG, "sendText failed code=${resp.code} ${InstagramLogin.redactForLog(json?.toString().orEmpty())}")
                return null
            }
            // payload.item_id identifies the message so the poll can dedup it.
            val itemId = json.optJSONObject("payload")?.optString("item_id")?.ifBlank { null }
            Log.i(TAG, "sendText ok reply=${!repliedToItemId.isNullOrBlank()}")
            return itemId
        }
    }

    /**
     * Send a JPEG photo to a DM thread or new recipient: upload via rupload_igphoto, then configure
     * the upload into the thread.
     */
    fun sendPhoto(
        target: DirectTarget,
        jpeg: ByteArray,
        repliedToItemId: String? = null,
        repliedToClientContext: String? = null,
    ): NewThreadSend {
        val transport = sessionTransport()
        val uploadId = System.currentTimeMillis().toString()
        val name = "${uploadId}_0_${kotlin.random.Random.nextLong(1_000_000_000L, 9_999_999_999L)}"
        val ruploadParams = JSONObject().apply {
            put("retry_context", "{\"num_step_auto_retry\":0,\"num_reupload\":0,\"num_step_manual_retry\":0}")
            put("media_type", "1")
            put("xsharing_user_ids", "[]")
            put("upload_id", uploadId)
            put("image_compression", "{\"lib_name\":\"moz\",\"lib_version\":\"3.1.m\",\"quality\":\"80\"}")
        }.toString()
        val uploadReq = Request.Builder()
            .url("${transport.origin}/rupload_igphoto/$name")
            .post(jpeg.toRequestBody("application/octet-stream".toMediaType()))
            .applyHeaders(transport.headers)
            .header("X-Instagram-Rupload-Params", ruploadParams)
            .header("X-Entity-Type", "image/jpeg")
            .header("Offset", "0")
            .header("X-Entity-Name", name)
            .header("X-Entity-Length", jpeg.size.toString())
            .header("X_FB_PHOTO_WATERFALL_ID", UUID.randomUUID().toString())
            .build()
        execute(uploadReq).use { resp ->
            capture(resp)
            val ok = runCatching {
                JSONObject(resp.body?.string().orEmpty()).optString("status") == "ok"
            }.getOrDefault(false)
            if (!ok) { Log.w(TAG, "photo rupload failed code=${resp.code}"); return NewThreadSend(null, null) }
        }
        val clientContext = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("action", "send_item")
            .addTarget(target)
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .deviceIfApp(transport.surface)
            .add("upload_id", uploadId)
            .add("allow_full_aspect_ratio", "true")
        if (!repliedToItemId.isNullOrBlank()) {
            form.add("replied_to_item_id", repliedToItemId)
            if (!repliedToClientContext.isNullOrBlank())
                form.add("replied_to_client_context", repliedToClientContext)
        }
        val req = Request.Builder()
            .url("${transport.base}/direct_v2/threads/broadcast/configure_photo/")
            .post(form.build()).applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val json = runCatching { JSONObject(resp.body?.string().orEmpty()) }.getOrNull()
            if (json?.optString("status") != "ok") {
                Log.w(TAG, "configure_photo failed code=${resp.code}")
                return NewThreadSend(null, null)
            }
            val payload = json.optJSONObject("payload")
            return NewThreadSend(
                itemId = payload?.optString("item_id")?.ifBlank { null },
                threadId = payload?.optString("thread_id")?.ifBlank { null },
            )
        }
    }

    /**
     * Send an MP4/MOV video to a DM thread or new recipient: stream bytes via rupload_igvideo,
     * then configure via direct_v2/threads/broadcast/configure_video/. Retries briefly on HTTP 202
     * while Instagram finishes server-side transcoding.
     */
    fun sendVideo(
        target: DirectTarget,
        file: File,
        entityType: String,
        width: Int,
        height: Int,
        durationMs: Long,
        repliedToItemId: String? = null,
        repliedToClientContext: String? = null,
    ): NewThreadSend {
        val transport = sessionTransport()
        val uploadId = System.currentTimeMillis().toString()
        val name = "${uploadId}_0_${kotlin.random.Random.nextLong(1_000_000_000L, 9_999_999_999L)}"
        val ruploadParams = videoRuploadParamsJson(uploadId, width, height, durationMs)
        val uploadClient = http.newBuilder()
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        val uploadReq = Request.Builder()
            .url("${transport.origin}/rupload_igvideo/$name")
            .post(file.asRequestBody("application/octet-stream".toMediaType()))
            .applyHeaders(transport.headers)
            .header("X-Instagram-Rupload-Params", ruploadParams)
            .header("X-Entity-Type", entityType)
            .header("Offset", "0")
            .header("X-Entity-Name", name)
            .header("X-Entity-Length", file.length().toString())
            .header("X_FB_VIDEO_WATERFALL_ID", UUID.randomUUID().toString())
            .build()
        uploadClient.newCall(uploadReq).execute().use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val ok = resp.isSuccessful && runCatching {
                JSONObject(body).optString("status") == "ok"
            }.getOrDefault(false)
            if (!ok) {
                Log.w(TAG, "video rupload failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
                return NewThreadSend(null, null)
            }
        }
        val clientContext = UUID.randomUUID().toString()
        repeat(4) { attempt ->
            val form = FormBody.Builder()
                .add("action", "send_item")
                .addTarget(target)
                .add("client_context", clientContext)
                .add("mutation_token", clientContext)
                .deviceIfApp(transport.surface)
                .add("upload_id", uploadId)
                .add("video_result", "")
                .add("sampled", "true")
            if (!repliedToItemId.isNullOrBlank()) {
                form.add("replied_to_item_id", repliedToItemId)
                if (!repliedToClientContext.isNullOrBlank())
                    form.add("replied_to_client_context", repliedToClientContext)
            }
            val req = Request.Builder()
                .url("${transport.base}/direct_v2/threads/broadcast/configure_video/")
                .post(form.build()).applyHeaders(transport.headers).build()
            execute(req).use { resp ->
                capture(resp)
                val body = resp.body?.string().orEmpty()
                if (resp.code == 202 && attempt < 3) {
                    Thread.sleep(1500L)
                    return@repeat
                }
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (json?.optString("status") != "ok") {
                    Log.w(TAG, "configure_video failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
                    return NewThreadSend(null, null)
                }
                val payload = json.optJSONObject("payload")
                return NewThreadSend(
                    itemId = payload?.optString("item_id")?.ifBlank { null },
                    threadId = payload?.optString("thread_id")?.ifBlank { null },
                )
            }
        }
        return NewThreadSend(null, null)
    }

    /**
     * Send an AAC/MP4 voice clip via rupload_igvideo (media_type=11) + broadcast/share_voice/.
     */
    fun sendVoice(
        target: DirectTarget,
        file: File,
        durationMs: Long,
        repliedToItemId: String? = null,
        repliedToClientContext: String? = null,
    ): NewThreadSend {
        val transport = sessionTransport()
        val uploadId = System.currentTimeMillis().toString()
        val name = "${uploadId}_0_${kotlin.random.Random.nextLong(1_000_000_000L, 9_999_999_999L)}"
        val ruploadParams = voiceRuploadParamsJson(uploadId, durationMs)
        val uploadReq = Request.Builder()
            .url("${transport.origin}/rupload_igvideo/$name")
            .post(file.asRequestBody("application/octet-stream".toMediaType()))
            .applyHeaders(transport.headers)
            .header("X-Instagram-Rupload-Params", ruploadParams)
            .header("X-Entity-Type", "audio/mp4")
            .header("Offset", "0")
            .header("X-Entity-Name", name)
            .header("X-Entity-Length", file.length().toString())
            .header("X_FB_VIDEO_WATERFALL_ID", UUID.randomUUID().toString())
            .build()
        execute(uploadReq).use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val ok = resp.isSuccessful && runCatching {
                JSONObject(body).optString("status") == "ok"
            }.getOrDefault(false)
            if (!ok) {
                Log.w(TAG, "voice rupload failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
                return NewThreadSend(null, null)
            }
        }
        val clientContext = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("action", "send_item")
            .addTarget(target)
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .deviceIfApp(transport.surface)
            .add("upload_id", uploadId)
            .add("waveform", "[0.2,0.5,0.8,0.5,0.2]")
            .add("waveform_sampling_frequency_hz", "10")
        if (!repliedToItemId.isNullOrBlank()) {
            form.add("replied_to_item_id", repliedToItemId)
            if (!repliedToClientContext.isNullOrBlank())
                form.add("replied_to_client_context", repliedToClientContext)
        }
        val req = Request.Builder()
            .url("${transport.base}/direct_v2/threads/broadcast/share_voice/")
            .post(form.build()).applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (json?.optString("status") != "ok") {
                Log.w(TAG, "share_voice failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
                return NewThreadSend(null, null)
            }
            val payload = json.optJSONObject("payload")
            return NewThreadSend(
                itemId = payload?.optString("item_id")?.ifBlank { null },
                threadId = payload?.optString("thread_id")?.ifBlank { null },
            )
        }
    }

    /** Retract (unsend) one of our own DM items for everyone in [threadId]. */
    fun unsendMessage(threadId: String, itemId: String): Boolean {
        val transport = sessionTransport()
        val clientContext = UUID.randomUUID().toString()
        val form = FormBody.Builder()
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .add("_uuid", device.deviceId)
            .deviceIfApp(transport.surface)
        account.csrfToken?.takeIf { it.isNotBlank() }?.let { form.add("_csrftoken", it) }
        val req = Request.Builder()
            .url("${transport.base}/direct_v2/threads/$threadId/items/$itemId/delete/")
            .post(form.build())
            .applyHeaders(transport.headers)
            .build()
        execute(req).use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val ok = resp.isSuccessful && runCatching { JSONObject(body).optString("status") == "ok" }.getOrDefault(false)
            if (!ok) Log.w(TAG, "unsend failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
            return ok
        }
    }

    /**
     * React to a DM message ([itemId]) with [emoji]. ❤️ uses Instagram's classic "like" reaction;
     * any other emoji is sent as an emoji reaction. [add]=false removes the reaction. Returns true
     * on ack.
     */
    fun reactToMessage(threadId: String, itemId: String, emoji: String, add: Boolean): Boolean {
        val transport = sessionTransport()
        val clientContext = UUID.randomUUID().toString()
        val isHeart = emoji == "❤️" || emoji == "❤" || emoji == "♥"
        val form = FormBody.Builder()
            .add("action", "send_item")
            .add("thread_ids", "[$threadId]")
            .add("client_context", clientContext)
            .add("mutation_token", clientContext)
            .deviceIfApp(transport.surface)
            .add("item_type", "reaction")
            .add("reaction_type", if (isHeart) "like" else "emoji")
            .add("reaction_status", if (add) "created" else "deleted")
            .add("node_type", "item")
            .add("item_id", itemId)
        if (!isHeart) form.add("emoji", emoji)
        val req = Request.Builder()
            .url("${transport.base}/direct_v2/threads/broadcast/reaction/")
            .post(form.build()).applyHeaders(transport.headers).build()
        execute(req).use { resp ->
            capture(resp)
            val body = resp.body?.string().orEmpty()
            val ok = runCatching { JSONObject(body).optString("status") == "ok" }.getOrDefault(false)
            if (!ok) Log.w(TAG, "reaction failed code=${resp.code} ${InstagramLogin.redactForLog(body)}")
            return ok
        }
    }

    /** Fetch a public CDN asset (profile picture, media thumbnail). No auth headers needed. */
    fun download(url: String): ByteArray? = runCatching {
        http.newCall(Request.Builder().url(url).header("User-Agent", device.userAgent).get().build())
            .execute().use { if (it.isSuccessful) it.body?.bytes() else null }
    }.getOrNull()

    private fun String?.ifBlankOr(fallback: String) = this?.takeIf { it.isNotBlank() } ?: fallback

    companion object {
        private const val TAG = "InstagramApi"
        internal const val MAX_PHOTO_BYTES = 30L * 1024 * 1024
        internal const val MAX_VIDEO_BYTES = 100L * 1024 * 1024
        internal const val MAX_VOICE_BYTES = 25L * 1024 * 1024

        internal fun videoRuploadParamsJson(
            uploadId: String,
            width: Int,
            height: Int,
            durationMs: Long,
        ): String = JSONObject().apply {
            put("retry_context", "{\"num_step_auto_retry\":0,\"num_reupload\":0,\"num_step_manual_retry\":0}")
            put("media_type", "2")
            put("xsharing_user_ids", "[]")
            put("upload_id", uploadId)
            put("is_direct", "1")
            if (width > 0) put("upload_media_width", width.toString())
            if (height > 0) put("upload_media_height", height.toString())
            if (durationMs > 0) put("upload_media_duration_ms", durationMs.toString())
        }.toString()

        internal fun voiceRuploadParamsJson(uploadId: String, durationMs: Long): String = JSONObject().apply {
            put("retry_context", "{\"num_step_auto_retry\":0,\"num_reupload\":0,\"num_step_manual_retry\":0}")
            put("media_type", "11")
            put("is_direct_voice", "1")
            put("xsharing_user_ids", "[]")
            put("upload_id", uploadId)
            if (durationMs > 0) put("upload_media_duration_ms", durationMs.toString())
        }.toString()

        internal fun parseCreatedGroupThreadId(body: String): String? {
            val json = runCatching { JSONObject(body) }.getOrNull() ?: return null
            if (json.optString("status") != "ok") return null
            return json.optString("thread_id").ifBlank { null }
                ?: json.optJSONObject("thread")?.optString("thread_id")?.ifBlank { null }
        }
    }
}

internal sealed interface InstagramMediaKind {
    data object Photo : InstagramMediaKind
    data class Video(val entityType: String) : InstagramMediaKind
    data object Voice : InstagramMediaKind
    data class Unsupported(val reason: String) : InstagramMediaKind
}

internal fun classifyInstagramMedia(
    contentType: String?,
    fileName: String?,
    sizeBytes: Long,
): InstagramMediaKind {
    val rawMime = contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
    val mime = if (rawMime != null && rawMime != "application/octet-stream") {
        rawMime
    } else when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "heic", "heif" -> "image/heic"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"
        "m4a", "aac" -> "audio/mp4"
        else -> rawMime ?: "application/octet-stream"
    }
    return when {
        mime.startsWith("image/") -> {
            if (sizeBytes > InstagramApi.MAX_PHOTO_BYTES) {
                InstagramMediaKind.Unsupported("Photo is over Instagram's 30 MB limit")
            } else InstagramMediaKind.Photo
        }
        mime.startsWith("video/") -> when (mime) {
            "video/mp4", "video/m4v", "video/x-m4v", "video/3gpp" -> {
                if (sizeBytes > InstagramApi.MAX_VIDEO_BYTES) {
                    InstagramMediaKind.Unsupported("Video is over Instagram's 100 MB limit")
                } else InstagramMediaKind.Video("video/mp4")
            }
            "video/quicktime" -> {
                if (sizeBytes > InstagramApi.MAX_VIDEO_BYTES) {
                    InstagramMediaKind.Unsupported("Video is over Instagram's 100 MB limit")
                } else InstagramMediaKind.Video("video/quicktime")
            }
            else -> InstagramMediaKind.Unsupported("Instagram only supports MP4 or MOV videos")
        }
        mime.startsWith("audio/") -> when (mime) {
            "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac" -> {
                if (sizeBytes > InstagramApi.MAX_VOICE_BYTES) {
                    InstagramMediaKind.Unsupported("Voice clip is over Instagram's 25 MB limit")
                } else InstagramMediaKind.Voice
            }
            else -> InstagramMediaKind.Unsupported("Instagram only supports MP4/M4A voice clips")
        }
        else -> InstagramMediaKind.Unsupported("Instagram doesn't support sending files")
    }
}
