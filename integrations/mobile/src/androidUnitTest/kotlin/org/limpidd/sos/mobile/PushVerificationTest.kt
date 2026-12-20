package org.limpidd.sos.mobile

import kotlinx.coroutines.test.runTest
import kotlin.test.*

class PushVerificationTest {
    @Test fun declinedPromptDoesNotOverrideALaterSystemGrant() {
        assertEquals(ReplyPermission.Ask, replyPermission(false, true, false, null))
        assertEquals(ReplyPermission.Off, replyPermission(true, true, false, true))
        assertEquals(ReplyPermission.On, replyPermission(true, true, true, true))
        assertEquals(ReplyPermission.Off, replyPermission(true, true, true, false))
        assertEquals(ReplyPermission.On, replyPermission(false, true, true, null))
    }

    @Test fun olderAndroidUsesTheRepliesChannelInsteadOfRuntimePermission() {
        assertEquals(ReplyPermission.Ask, replyPermission(false, false, true, null))
        assertEquals(ReplyPermission.Off, replyPermission(true, false, true, false))
        assertEquals(ReplyPermission.On, replyPermission(true, false, true, true))
    }

    private val keys = obj("delivery" to "a".repeat(64), "management" to "b".repeat(64))

    @Test fun onlyTheMatchingSilentChallengeCompletesThisRequest() = runTest {
        val requests = mutableListOf<Record>()
        val code = "c".repeat(64)
        PushVerification.register(keys, "phone", true) { body ->
            requests += body
            if (requests.size == 1) {
                assertTrue(body.flag("create"))
                assertTrue(validToken(body.str("nonce")))
                PushVerification.receive("other", "d".repeat(64))
                PushVerification.receive(body.str("nonce"), "bad")
                PushVerification.receive(body.str("nonce"), code)
                202
            } else 204
        }
        assertEquals(2, requests.size)
        assertEquals(requests.first() + obj("proof" to code), requests.last().toMap())
    }

    @Test fun expiredProfileGetsFreshKeysOnlyAfterAnotherChallenge() = runTest {
        val requests = mutableListOf<Record>()
        val code = "c".repeat(64)
        val fresh = PushVerification.sync(keys, "phone") { body ->
            requests += body
            when (requests.size) {
                1 -> 401
                2 -> { PushVerification.receive(body.str("nonce"), code); 202 }
                else -> 204
            }
        }
        assertNotNull(fresh)
        assertEquals(listOf(false, true, true), requests.map { it.flag("create") })
        assertEquals(code, requests.last().str("proof"))
        for (field in listOf("delivery", "management")) {
            assertNotEquals(keys.str(field), fresh.str(field))
            assertEquals(fresh.str(field), requests.last().str(field))
        }
        assertNull(PushVerification.sync(fresh, "phone") { assertFalse(it.flag("create")); 204 })
    }

    @Test fun noSilentSuccessWithoutVerification() = runTest {
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", true) { 204 } }
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", true) { 202 } }
        assertFalse(PushVerification.register(keys, "phone", false) { 401 })
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", false) { 502 } }
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", true) { 401 } }
        PushVerification.register(keys, "phone", false) { assertFalse(it.flag("create")); 204 }
    }

    @Test fun groupReplacesRepeatedConversationAndSeparatesProfiles() {
        val flows = ReplyTarget("one", "", flows = true)
        assertEquals(flows.notificationTag("first"), flows.notificationTag("again"))
        assertNotEquals(flows.notificationTag("first"), flows.copy(endpoint = "two").notificationTag("first"))
        assertNotEquals(flows.notificationTag("first"), ReplyTarget("one", "").notificationTag("first"))
        val first = ReplyTarget("one", "a")
        val tag = first.notificationTag("first")
        assertEquals(tag, first.notificationTag("again"))
        val other = ReplyTarget("two", "a").notificationTag("another")
        assertNotEquals(tag, other)
        assertNotEquals(tag, ReplyTarget("one", "b").notificationTag("first"))
        val a = ReplyCard(tag, "First", 100, 500)
        val b = ReplyCard(other, "Second", 200, 500)
        val latest = a.copy(title = "Renamed", time = 300)
        assertEquals(listOf(a, b), replyGroup(listOf(a), b))
        val c = ReplyCard("third", "Third", 250, 500)
        val group = replyGroup(listOf(c, b, a), latest)
        assertEquals(listOf(latest.copy(time = 100), b, c), group)
        assertEquals(b, replyGroup(group.filterNot { it.tag == tag }).first())
        assertEquals(b, replyGroup(group.filter { it.tag == other }).single())
    }
}
