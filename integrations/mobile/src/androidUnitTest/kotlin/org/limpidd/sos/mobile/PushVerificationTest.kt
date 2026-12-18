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

    @Test fun noSilentSuccessWithoutVerification() = runTest {
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", true) { 204 } }
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", true) { 202 } }
        assertFailsWith<IllegalStateException> { PushVerification.register(keys, "phone", false) { 401 } }
        PushVerification.register(keys, "phone", false) { assertFalse(it.flag("create")); 204 }
    }
}
