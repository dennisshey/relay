package com.sidephone.aviary.transport.signal

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.signal.libsignal.protocol.ServiceId
import org.signal.libsignal.zkgroup.ServerPublicParams
import org.signal.libsignal.zkgroup.auth.AuthCredentialWithPniResponse
import org.signal.libsignal.zkgroup.auth.ClientZkAuthOperations
import org.signal.libsignal.zkgroup.groups.ClientZkGroupCipher
import org.signal.libsignal.zkgroup.groups.GroupMasterKey
import org.signal.libsignal.zkgroup.groups.GroupSecretParams
import org.signal.libsignal.zkgroup.groups.ProfileKeyCiphertext
import org.signal.libsignal.zkgroup.groups.UuidCiphertext
import org.signal.libsignal.zkgroup.profiles.ClientZkProfileOperations
import org.signal.libsignal.zkgroup.profiles.ExpiringProfileKeyCredentialResponse
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.libsignal.zkgroup.profiles.ProfileKeyCredentialPresentation
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves and creates Signal GroupV2 groups on-device. Uses zkgroup auth credentials and
 * profile-key credential presentations with `storage.signal.org/v2/groups/`; all group state
 * encryption and decryption happens locally.
 */
class SignalGroups(
    private val client: OkHttpClient,
    private val chatUrl: String = "https://chat.signal.org",
    private val storageUrl: String = "https://storage.signal.org",
    private val cdnUrl: String = "https://cdn.signal.org",
) {
    data class Info(
        val title: String?,
        val avatar: ByteArray?,
        val memberAcis: List<String> = emptyList(),
        val revision: Int = 0,
        val memberProfileKeys: Map<String, ByteArray> = emptyMap(),
    )

    data class CreatedGroup(
        val masterKey: ByteArray,
        val title: String,
        val memberAcis: List<String>,
        val revision: Int = 0,
    )

    fun fetch(authToken: String, aci: String, pni: String, masterKey: ByteArray, includeAvatar: Boolean = false): Info =
        runCatching {
            val secretParams = GroupSecretParams.deriveFromMasterKey(GroupMasterKey(masterKey))
            val groupAuth = groupAuthHeader(authToken, aci, pni, secretParams) ?: return Info(null, null)

            val group = fetchGroupState(groupAuth) ?: return Info(null, null)
            // GroupResponse.group = 1; Group.title = 2, avatarUrl = 3, revision = 6, members = 7, pending = 8.
            val groupProto = MiniProto.parse(MiniProto.bytesField(MiniProto.parse(group), 1)
                ?: return Info(null, null))
            val cipher = ClientZkGroupCipher(secretParams)
            val title = MiniProto.bytesField(groupProto, 2)?.let {
                // GroupAttributeBlob.title = 1
                MiniProto.stringField(MiniProto.parse(cipher.decryptBlob(it)), 1)
            }?.takeIf { it.isNotBlank() }
            val avatar = if (!includeAvatar) null else MiniProto.stringField(groupProto, 3)?.takeIf { it.isNotBlank() }
                ?.let { downloadAvatar(it, cipher) }
            val revision = MiniProto.varintField(groupProto, 6)?.toInt() ?: 0
            val members = LinkedHashSet<String>()
            val profileKeys = HashMap<String, ByteArray>()
            // Group.members = 7 (repeated); Member.userId = 1, Member.profileKey = 3.
            for (field in groupProto.filter { it.number == 7 }) {
                val member = field.bytes ?: continue
                val memberProto = MiniProto.parse(member)
                val userId = MiniProto.bytesField(memberProto, 1) ?: continue
                val serviceId = cipher.decrypt(UuidCiphertext(userId))
                val memberAci = serviceId.rawUUID.toString()
                members += memberAci
                val encPk = MiniProto.bytesField(memberProto, 3)
                if (encPk != null && serviceId is ServiceId.Aci) {
                    runCatching {
                        cipher.decryptProfileKey(ProfileKeyCiphertext(encPk), serviceId).serialize()
                    }.getOrNull()?.takeIf { it.size == 32 }?.let { profileKeys[memberAci] = it }
                }
            }
            // Group.membersPendingProfileKey = 8 (repeated); MemberPendingProfileKey.member = 1.
            for (field in groupProto.filter { it.number == 8 }) {
                val pending = field.bytes ?: continue
                val memberBytes = MiniProto.bytesField(MiniProto.parse(pending), 1) ?: continue
                val userId = MiniProto.bytesField(MiniProto.parse(memberBytes), 1) ?: continue
                runCatching { cipher.decrypt(UuidCiphertext(userId)).rawUUID.toString() }
                    .getOrNull()?.let { members += it }
            }
            Info(title, avatar, members.toList(), revision, profileKeys)
        }.onFailure { Log.w("SignalGroups", "group fetch failed: ${it.message}") }
            .getOrDefault(Info(null, null))

    /**
     * Create a new Signal GroupV2 via `PUT /v2/groups/`.
     * The creator (self) is added as ADMINISTRATOR with an expiring profile-key credential
     * presentation. Other members whose profile keys are known are added directly to `members`;
     * members without a known profile key are added to `membersPendingProfileKey` (invited).
     */
    fun create(
        authToken: String,
        aci: String,
        pni: String,
        selfProfileKey: ByteArray,
        title: String,
        memberAcis: List<String>,
        knownProfileKeys: Map<String, ByteArray> = emptyMap(),
    ): CreatedGroup {
        require(selfProfileKey.size == 32) { "Invalid account profile key" }
        val others = memberAcis.map { it.trim() }.filter { it.isNotEmpty() && !it.equals(aci, true) }.distinct()
        require(others.isNotEmpty()) { "A group needs at least one other member" }

        val rng = SecureRandom()
        val secretParams = GroupSecretParams.generate(rng)
        val serverParams = ServerPublicParams(Base64.getDecoder().decode(SERVER_PUBLIC_PARAMS))
        val profileOps = ClientZkProfileOperations(serverParams)

        val selfPresentation = fetchProfileKeyPresentation(
            authToken = authToken,
            aci = aci,
            profileKey = selfProfileKey,
            secretParams = secretParams,
            profileOps = profileOps,
            rng = rng,
        ) ?: error("Couldn't obtain Signal profile credential for group creation")

        val memberPresentations = ArrayList<ProfileKeyCredentialPresentation>()
        val pendingMemberAcis = ArrayList<String>()
        for (memberAci in others) {
            val memberKey = knownProfileKeys[memberAci]?.takeIf { it.size == 32 }
            val presentation = if (memberKey != null) {
                fetchProfileKeyPresentation(authToken, memberAci, memberKey, secretParams, profileOps, rng)
            } else null
            if (presentation != null) memberPresentations += presentation
            else pendingMemberAcis += memberAci
        }

        val groupAuth = groupAuthHeader(authToken, aci, pni, secretParams)
            ?: error("Couldn't obtain Signal group auth credential")
        val body = encodeCreateGroupProto(
            secretParams = secretParams,
            title = title,
            selfPresentation = selfPresentation.serialize(),
            memberPresentations = memberPresentations.map { it.serialize() },
            pendingMemberAcis = pendingMemberAcis,
            rng = rng,
        )
        val request = Request.Builder()
            .url("$storageUrl/v2/groups/")
            .header("Authorization", groupAuth)
            .put(body.toRequestBody(PROTOBUF))
            .build()
        client.newCall(request).execute().use { resp ->
            val errText = if (resp.isSuccessful) "" else resp.body?.string().orEmpty().take(180)
            check(resp.isSuccessful) { "Signal group creation failed (HTTP ${resp.code}): $errText".trim() }
        }
        return CreatedGroup(
            masterKey = secretParams.masterKey.serialize(),
            title = title,
            memberAcis = listOf(aci) + others,
            revision = 0,
        )
    }

    private fun groupAuthHeader(
        authToken: String,
        aci: String,
        pni: String,
        secretParams: GroupSecretParams,
    ): String? {
        val serverParams = ServerPublicParams(Base64.getDecoder().decode(SERVER_PUBLIC_PARAMS))
        val authOps = ClientZkAuthOperations(serverParams)
        val today = System.currentTimeMillis() / 1000L / 86_400L * 86_400L
        val credential = fetchAuthCredential(authToken, today) ?: return null
        val authCredential = authOps.receiveAuthCredentialWithPniAsServiceId(
            ServiceId.Aci(UUID.fromString(aci)),
            ServiceId.Pni(UUID.fromString(pni)),
            today,
            AuthCredentialWithPniResponse(credential),
        )
        val presentation = authOps.createAuthCredentialPresentation(
            SecureRandom(), secretParams, authCredential,
        )
        return buildGroupAuthHeader(secretParams.publicParams.serialize(), presentation.serialize())
    }

    private fun fetchProfileKeyPresentation(
        authToken: String,
        aci: String,
        profileKey: ByteArray,
        secretParams: GroupSecretParams,
        profileOps: ClientZkProfileOperations,
        rng: SecureRandom,
    ): ProfileKeyCredentialPresentation? = runCatching {
        val serviceId = ServiceId.Aci(UUID.fromString(aci))
        val pk = ProfileKey(profileKey)
        val ctx = profileOps.createProfileKeyCredentialRequestContext(rng, serviceId, pk)
        val version = pk.getProfileKeyVersion(serviceId).serialize()
        val requestHex = hex(ctx.request.serialize())
        val request = Request.Builder()
            .url("$chatUrl/v1/profile/$aci/$version/$requestHex?credentialType=expiringProfileKey")
            .header("Authorization", "Basic $authToken")
            .get()
            .build()
        val responseBody = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string() ?: return null
        }
        val credentialBytes = parseProfileCredentialResponse(responseBody) ?: return null
        val credential = profileOps.receiveExpiringProfileKeyCredential(
            ctx,
            ExpiringProfileKeyCredentialResponse(credentialBytes),
        )
        profileOps.createProfileKeyCredentialPresentation(rng, secretParams, credential)
    }.onFailure { Log.w("SignalGroups", "profile credential fetch failed: ${it.javaClass.simpleName}") }
        .getOrNull()

    private fun downloadAvatar(path: String, cipher: ClientZkGroupCipher): ByteArray? {
        val request = Request.Builder().url("$cdnUrl/$path").get().build()
        val encrypted = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null else resp.body?.bytes() ?: return null
        }
        // GroupAttributeBlob.avatar = 2
        return MiniProto.bytesField(MiniProto.parse(cipher.decryptBlob(encrypted)), 2)
    }

    internal fun fetchAuthCredential(authToken: String, today: Long): ByteArray? {
        val cacheKey = AuthCredentialCacheKey(chatUrl, sha256Hex(authToken), today)
        authCredentialCache[cacheKey]?.let { return it.copyOf() }
        val end = today + 7 * 86_400L
        val request = Request.Builder()
            .url("$chatUrl/v1/certificate/auth/group?redemptionStartSeconds=$today&redemptionEndSeconds=$end")
            .header("Authorization", "Basic $authToken")
            .get()
            .build()
        val body = client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string() ?: return null
        }
        val credentials = JSONObject(body).getJSONArray("credentials")
        for (i in 0 until credentials.length()) {
            val c = credentials.getJSONObject(i)
            if (c.getLong("redemptionTime") == today) {
                val decoded = Base64.getDecoder().decode(c.getString("credential"))
                cacheAuthCredential(cacheKey, decoded)
                return decoded.copyOf()
            }
        }
        return null
    }

    private fun fetchGroupState(groupAuth: String): ByteArray? {
        val request = Request.Builder()
            .url("$storageUrl/v2/groups/")
            .header("Authorization", groupAuth)
            .get()
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.bytes()
        }
    }

    private data class AuthCredentialCacheKey(
        val chatUrl: String,
        val authTokenHash: String,
        val daySeconds: Long,
    )

    companion object {
        private val PROTOBUF = "application/x-protobuf".toMediaType()
        private const val ROLE_DEFAULT = 1L
        private const val ROLE_ADMINISTRATOR = 2L
        private const val ACCESS_MEMBER = 2L
        private const val ACCESS_UNSATISFIABLE = 4L
        private const val MAX_CACHED_AUTH_CREDENTIALS = 16
        private val authCredentialCache = ConcurrentHashMap<AuthCredentialCacheKey, ByteArray>()

        private fun sha256Hex(value: String): String =
            hex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

        private fun cacheAuthCredential(key: AuthCredentialCacheKey, bytes: ByteArray) {
            if (authCredentialCache.size >= MAX_CACHED_AUTH_CREDENTIALS) {
                authCredentialCache.keys.removeIf { it.daySeconds < key.daySeconds || it.authTokenHash != key.authTokenHash }
                if (authCredentialCache.size >= MAX_CACHED_AUTH_CREDENTIALS) authCredentialCache.clear()
            }
            authCredentialCache[key] = bytes.copyOf()
        }

        internal fun clearAuthCredentialCache() {
            authCredentialCache.clear()
        }

        internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        internal fun buildGroupAuthHeader(publicParams: ByteArray, presentation: ByteArray): String =
            "Basic " + Base64.getEncoder().encodeToString(
                "${hex(publicParams)}:${hex(presentation)}".toByteArray(Charsets.UTF_8),
            )

        internal fun parseProfileCredentialResponse(jsonBody: String): ByteArray? {
            val cred = runCatching { JSONObject(jsonBody).optString("credential") }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return null
            return runCatching { Base64.getDecoder().decode(cred) }.getOrNull()
        }

        /**
         * Encode Signal's `Groups.proto` `Group` message for `PUT /v2/groups/`.
         * Fields: publicKey(1), title(2), disappearingMessagesTimer(4), accessControl(5),
         * revision(6)=0, members(7), membersPendingProfileKey(8).
         */
        internal fun encodeCreateGroupProto(
            secretParams: GroupSecretParams,
            title: String,
            selfPresentation: ByteArray,
            memberPresentations: List<ByteArray>,
            pendingMemberAcis: List<String>,
            rng: SecureRandom = SecureRandom(),
        ): ByteArray {
            val cipher = ClientZkGroupCipher(secretParams)
            val titleBlob = MiniProto.Writer().string(1, title).toByteArray()
            val timerBlob = MiniProto.Writer().varint(3, 0L).toByteArray()
            val pendingCiphertexts = pendingMemberAcis.map { memberAci ->
                cipher.encrypt(ServiceId.Aci(UUID.fromString(memberAci))).serialize()
            }
            return encodeCreateGroupProtoRaw(
                publicParams = secretParams.publicParams.serialize(),
                encryptedTitle = cipher.encryptBlob(rng, titleBlob),
                encryptedTimer = cipher.encryptBlob(rng, timerBlob),
                selfPresentation = selfPresentation,
                memberPresentations = memberPresentations,
                pendingMemberCiphertexts = pendingCiphertexts,
            )
        }

        internal fun encodeCreateGroupProtoRaw(
            publicParams: ByteArray,
            encryptedTitle: ByteArray,
            encryptedTimer: ByteArray,
            selfPresentation: ByteArray,
            memberPresentations: List<ByteArray>,
            pendingMemberCiphertexts: List<ByteArray>,
        ): ByteArray {
            val accessControl = MiniProto.Writer()
                .varint(1, ACCESS_MEMBER)        // attributes
                .varint(2, ACCESS_MEMBER)        // members
                .varint(3, ACCESS_UNSATISFIABLE) // addFromInviteLink (off)
                .toByteArray()

            val w = MiniProto.Writer()
                .bytes(1, publicParams)
                .bytes(2, encryptedTitle)
                .bytes(4, encryptedTimer)
                .bytes(5, accessControl)
                .varint(6, 0L)

            // Creator (ADMINISTRATOR) with profile key credential presentation.
            w.bytes(
                7,
                MiniProto.Writer()
                    .varint(2, ROLE_ADMINISTRATOR)
                    .bytes(4, selfPresentation)
                    .toByteArray(),
            )
            // Other members whose profile key credentials were resolved.
            for (pres in memberPresentations) {
                w.bytes(
                    7,
                    MiniProto.Writer()
                        .varint(2, ROLE_DEFAULT)
                        .bytes(4, pres)
                        .toByteArray(),
                )
            }
            // Members without a known profile key: invited via membersPendingProfileKey(8).
            for (encUid in pendingMemberCiphertexts) {
                val member = MiniProto.Writer()
                    .bytes(1, encUid)
                    .varint(2, ROLE_DEFAULT)
                    .toByteArray()
                w.bytes(8, MiniProto.Writer().bytes(1, member).toByteArray())
            }
            return w.toByteArray()
        }

        // Signal production zkgroup server public params (from Signal-Android BuildConfig).
        private const val SERVER_PUBLIC_PARAMS =
            "AMhf5ywVwITZMsff/eCyudZx9JDmkkkbV6PInzG4p8x3VqVJSFiMvnvlEKWuRob/1eaIetR31IYeAbm0NdOuHH8Qi+Rexi1wLlpzIo1gstHWBfZzy1+qHRV5A4TqPp15YzBPm0WSggW6PbSn+F4lf57VCnHF7p8SvzAA2ZZJPYJURt8X7bbg+H3i+PEjH9DXItNEqs2sNcug37xZQDLm7X36nOoGPs54XsEGzPdEV+itQNGUFEjY6X9Uv+Acuks7NpyGvCoKxGwgKgE5XyJ+nNKlyHHOLb6N1NuHyBrZrgtY/JYJHRooo5CEqYKBqdFnmbTVGEkCvJKxLnjwKWf+fEPoWeQFj5ObDjcKMZf2Jm2Ae69x+ikU5gBXsRmoF94GXTLfN0/vLt98KDPnxwAQL9j5V1jGOY8jQl6MLxEs56cwXN0dqCnImzVH3TZT1cJ8SW1BRX6qIVxEzjsSGx3yxF3suAilPMqGRp4ffyopjMD1JXiKR2RwLKzizUe5e8XyGOy9fplzhw3jVzTRyUZTRSZKkMLWcQ/gv0E4aONNqs4P+NameAZYOD12qRkxosQQP5uux6B2nRyZ7sAV54DgFyLiRcq1FvwKw2EPQdk4HDoePrO/RNUbyNddnM/mMgj4FW65xCoT1LmjrIjsv/Ggdlx46ueczhMgtBunx1/w8k8V+l8LVZ8gAT6wkU5J+DPQalQguMg12Jzug3q4TbdHiGCmD9EunCwOmsLuLJkz6EcSYXtrlDEnAM+hicw7iergYLLlMXpfTdGxJCWJmP4zqUFeTTmsmhsjGBt7NiEB/9pFFEB3pSbf4iiUukw63Eo8Aqnf4iwob6X1QviCWuc8t0LUlT9vALgh/f2DPVOOmR0RW6bgRvc7DSF20V/omg+YBw=="
    }
}
