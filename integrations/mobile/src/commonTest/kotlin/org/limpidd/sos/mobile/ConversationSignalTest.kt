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
        assertNull(conversationSignal("", working = false, unseen = false))
    }
}
