package com.sidephone.aviary.transport.signal

import com.sidephone.aviary.data.InMemoryStore
import com.sidephone.aviary.data.InboxCategory
import com.sidephone.aviary.data.MessageEntity
import com.sidephone.aviary.data.MessageStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class SignalGroupAndDeleteTest {

    @Test
    fun createGroupProtoEncodesMembersAccessControlAndPendingMembers() {
        val pubParams = ByteArray(96) { 0x11 }
        val encTitle = byteArrayOf(1, 2, 3, 4)
        val encTimer = byteArrayOf(5, 6)
        val selfPres = byteArrayOf(10, 11, 12)
        val memberPres = byteArrayOf(20, 21, 22)
        val pendingUid = ByteArray(60) { 0x33 }

        val encoded = SignalGroups.encodeCreateGroupProtoRaw(
            publicParams = pubParams,
            encryptedTitle = encTitle,
            encryptedTimer = encTimer,
            selfPresentation = selfPres,
            memberPresentations = listOf(memberPres),
            pendingMemberCiphertexts = listOf(pendingUid),
        )

        val fields = MiniProto.parse(encoded)
        assertArrayEquals(pubParams, MiniProto.bytesField(fields, 1))
        assertArrayEquals(encTitle, MiniProto.bytesField(fields, 2))
        assertArrayEquals(encTimer, MiniProto.bytesField(fields, 4))
        assertEquals(0L, MiniProto.varintField(fields, 6))

        val access = MiniProto.parse(MiniProto.bytesField(fields, 5)!!)
        assertEquals(2L, MiniProto.varintField(access, 1)) // attributes = MEMBER
        assertEquals(2L, MiniProto.varintField(access, 2)) // members = MEMBER
        assertEquals(4L, MiniProto.varintField(access, 3)) // invite link = UNSATISFIABLE

        val members = fields.filter { it.number == 7 }.map { MiniProto.parse(it.bytes!!) }
        assertEquals(2, members.size)
        assertEquals(2L, MiniProto.varintField(members[0], 2)) // creator = ADMINISTRATOR
        assertArrayEquals(selfPres, MiniProto.bytesField(members[0], 4))
        assertEquals(1L, MiniProto.varintField(members[1], 2)) // other = DEFAULT
        assertArrayEquals(memberPres, MiniProto.bytesField(members[1], 4))

        val pending = fields.filter { it.number == 8 }.map { MiniProto.parse(it.bytes!!) }
        assertEquals(1, pending.size)
        val pendingMember = MiniProto.parse(MiniProto.bytesField(pending[0], 1)!!)
        assertArrayEquals(pendingUid, MiniProto.bytesField(pendingMember, 1))
        assertEquals(1L, MiniProto.varintField(pendingMember, 2))
    }

    @Test
    fun parsesProfileCredentialAndBuildsBasicGroupAuthHeader() {
        val raw = byteArrayOf(9, 8, 7, 6)
        val b64 = Base64.getEncoder().encodeToString(raw)
        assertArrayEquals(raw, SignalGroups.parseProfileCredentialResponse("""{"credential":"$b64"}"""))
        assertNull(SignalGroups.parseProfileCredentialResponse("""{"name":"abc"}"""))

        val header = SignalGroups.buildGroupAuthHeader(byteArrayOf(0x0A, 0x0B), byteArrayOf(0x0C, 0x0D))
        assertEquals("Basic " + Base64.getEncoder().encodeToString("0a0b:0c0d".toByteArray()), header)
    }

    @Test
    fun deleteDataMessageEncodesField17AndOptionalGroupContext() {
        val direct = SignalSender.deleteDataMessage(targetTs = 1_700_000_111L, ts = 1_700_000_222L, groupContext = null)
        val directFields = MiniProto.parse(direct)
        assertEquals(1_700_000_222L, MiniProto.varintField(directFields, 7))
        assertNull(MiniProto.bytesField(directFields, 15))
        val del = MiniProto.parse(MiniProto.bytesField(directFields, 17)!!)
        assertEquals(1_700_000_111L, MiniProto.varintField(del, 1))

        val groupCtx = MiniProto.Writer().bytes(1, ByteArray(32) { 7 }).varint(2, 3L).toByteArray()
        val group = SignalSender.deleteDataMessage(targetTs = 1_700_000_333L, ts = 1_700_000_444L, groupContext = groupCtx)
        val groupFields = MiniProto.parse(group)
        assertEquals(1_700_000_444L, MiniProto.varintField(groupFields, 7))
        assertArrayEquals(groupCtx, MiniProto.bytesField(groupFields, 15))
        val groupDel = MiniProto.parse(MiniProto.bytesField(groupFields, 17)!!)
        assertEquals(1_700_000_333L, MiniProto.varintField(groupDel, 1))
    }

    @Test
    fun remoteDeleteRemovesBaseRowAndAllAttachmentSiblingsOnly() = runBlocking {
        val repo = InMemoryStore().repository()
        val convo = repo.upsertConversation("signal", "aci-1", "+13145550101", "Maya", InboxCategory.PRIMARY)
        val baseRows = buildSignalAttachmentMessages(
            conversationId = convo.id,
            messageExternalId = "out:5000",
            messageSender = "me",
            text = "Two pics",
            timestamp = 5000L,
            outgoing = true,
            status = MessageStatus.SENT,
            attachments = listOf("/a.jpg" to "image/jpeg", "/b.jpg" to "image/jpeg"),
        )
        baseRows.forEach { repo.recordMessage(it, expectedConversation = convo) }
        repo.recordMessage(
            MessageEntity(
                conversationId = convo.id,
                transportId = "signal",
                externalId = "out:6000",
                sender = "me",
                body = "Keep me",
                timestamp = 6000L,
                outgoing = true,
                status = MessageStatus.SENT,
            ),
            expectedConversation = convo,
        )

        repo.deleteMessageWithAttachmentsByExternal("signal", "out:5000#1")
        val remaining = repo.messages(convo.id).first()
        assertEquals(1, remaining.size)
        assertNotNull(remaining.firstOrNull { it.externalId == "out:6000" })
    }

    @Test
    fun validateSignalGroupMembersAcceptsOneOtherMemberAndRejectsEmptyOrSelfOnly() {
        val me = "00000000-0000-0000-0000-000000000001"
        val alice = "00000000-0000-0000-0000-000000000002"
        val bob = "00000000-0000-0000-0000-000000000003"

        assertEquals(listOf(alice), validateSignalGroupMembers(me, listOf(alice)))
        assertEquals(listOf(alice), validateSignalGroupMembers(me, listOf(me, alice, alice)))
        assertEquals(listOf(alice, bob), validateSignalGroupMembers(me, listOf(alice, bob)))

        var emptyRejected = false
        try {
            validateSignalGroupMembers(me, emptyList())
        } catch (_: IllegalArgumentException) {
            emptyRejected = true
        }
        assertEquals(true, emptyRejected)

        var selfOnlyRejected = false
        try {
            validateSignalGroupMembers(me, listOf(me, "  "))
        } catch (_: IllegalArgumentException) {
            selfOnlyRejected = true
        }
        assertEquals(true, selfOnlyRejected)
    }

    @Test
    fun groupStartThresholdsAllowOneForSignalAndRequireTwoForInstagram() {
        assertEquals(false, com.sidephone.aviary.ui.canStartGroup(0, com.sidephone.aviary.ui.SIGNAL_GROUP_MIN_MEMBERS))
        assertEquals(true, com.sidephone.aviary.ui.canStartGroup(1, com.sidephone.aviary.ui.SIGNAL_GROUP_MIN_MEMBERS))
        assertEquals(true, com.sidephone.aviary.ui.canStartGroup(2, com.sidephone.aviary.ui.SIGNAL_GROUP_MIN_MEMBERS))

        assertEquals(false, com.sidephone.aviary.ui.canStartGroup(0, com.sidephone.aviary.ui.INSTAGRAM_GROUP_MIN_MEMBERS))
        assertEquals(false, com.sidephone.aviary.ui.canStartGroup(1, com.sidephone.aviary.ui.INSTAGRAM_GROUP_MIN_MEMBERS))
        assertEquals(true, com.sidephone.aviary.ui.canStartGroup(2, com.sidephone.aviary.ui.INSTAGRAM_GROUP_MIN_MEMBERS))
    }

    @Test
    fun groupAuthCredentialCachesByDayAndAuthTokenAndSkipsFailures() {
        SignalGroups.clearAuthCredentialCache()
        var calls = 0
        var failNext = false
        val client = okhttp3.OkHttpClient.Builder()
            .addInterceptor { chain ->
                calls++
                val req = chain.request()
                val day = req.url.queryParameter("redemptionStartSeconds")!!.toLong()
                val auth = req.header("Authorization").orEmpty()
                if (failNext) {
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(500)
                        .message("error")
                        .body("".toResponseBody(null))
                        .build()
                } else {
                    val credBytes = "cred:$auth:$day".toByteArray()
                    val b64 = Base64.getEncoder().encodeToString(credBytes)
                    val json = """{"credentials":[{"redemptionTime":$day,"credential":"$b64"}]}"""
                    okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(json.toResponseBody(null))
                        .build()
                }
            }
            .build()

        val day1 = 1_700_006_400L
        val day2 = day1 + 86_400L
        try {
            // Failure is not cached.
            failNext = true
            assertNull(SignalGroups(client).fetchAuthCredential("acct-a", day1))
            assertEquals(1, calls)

            // Success is cached across separate SignalGroups instances for same token + day.
            failNext = false
            val c1 = SignalGroups(client).fetchAuthCredential("acct-a", day1)
            val c2 = SignalGroups(client).fetchAuthCredential("acct-a", day1)
            assertNotNull(c1)
            assertArrayEquals(c1, c2)
            assertEquals(2, calls)

            // Relink (different auth token) must not reuse old account's credential.
            val otherAcct = SignalGroups(client).fetchAuthCredential("acct-b", day1)
            assertNotNull(otherAcct)
            assertEquals(3, calls)

            // Next UTC day fetches fresh credential.
            val nextDay = SignalGroups(client).fetchAuthCredential("acct-a", day2)
            assertNotNull(nextDay)
            assertEquals(4, calls)
        } finally {
            SignalGroups.clearAuthCredentialCache()
        }
    }
}
