package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConversationSignalTest {
    @Test
    fun inputTakesPrecedenceOverWorkAndUnseenCompletion() {
        assertEquals(ConversationSignal.Approval, conversationSignal("permission", working = true, unseen = true))
        assertEquals(ConversationSignal.Reply, conversationSignal("question", working = true, unseen = false))
        assertEquals(ConversationSignal.Input, conversationSignal("bash_prompt", working = false, unseen = true))
        assertEquals(ConversationSignal.Working, conversationSignal("", working = true, unseen = true))
        assertEquals(ConversationSignal.Finished, conversationSignal("", working = false, unseen = true))
        assertEquals(ConversationSignal.Finished, conversationSignal("", working = false, unseen = true, expiring = true))
        assertEquals(ConversationSignal.Sail, conversationSignal("", working = false, unseen = false, expiring = true))
        assertNull(conversationSignal("", working = false, unseen = false))
    }

    @Test
    fun countdownFollowsTheDeadlineAndStopsAtTheWave() {
        assertEquals(0, sailFrame(30000, false))
        assertEquals(500, sailFrame(5000, false))
        assertEquals(510, sailFrame(4500, false))
        assertEquals(500, sailFrame(4500, true))
        assertEquals(520, sailFrame(4000, true))
        assertEquals(599, sailFrame(0, false))
        assertEquals(599, sailFrame(-2000, true))
    }
}
