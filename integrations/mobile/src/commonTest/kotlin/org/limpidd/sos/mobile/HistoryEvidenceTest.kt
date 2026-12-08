package org.limpidd.sos.mobile

import kotlin.test.*

class HistoryEvidenceTest {
    @Test
    fun liveWindowCountsImageOnlyMessagesAndAssistantFragmentsOnce() {
        val imageOnly = obj("id" to "image", "role" to "user", "content" to emptyList<Record>())
        val firstText = textRecord("answer", "assistant", "Before the tool")
        val lastText = textRecord("answer", "assistant", "After the tool")
        val start = listOf(imageOnly, firstText, lastText) + (1..18).map { textRecord("m$it", "user", "Record $it") }
        val page = obj("first" to "image", "last" to "m18", "total" to 21)
        val compaction = obj("id" to "checkpoint", "role" to "assistant", "content" to firstText.items("content"), "compaction" to obj("source" to 3))
        val before = HistoryWindow(start, page).append(listOf(compaction))
        assertEquals("image", before.page.str("first"))
        assertFalse(before.page.flag("hasOlder"))
        val after = before.append(listOf(textRecord("latest", "user", "Latest")))
        assertEquals("answer", after.page.str("first"))
        assertEquals("latest", after.page.str("last"))
        assertTrue(after.page.flag("hasOlder"))
        assertNull(after.page.int("total"))
        assertEquals(start.drop(1) + compaction, after.records.dropLast(1))
    }

    @Test
    fun projectedTextKeepsTheSameKeysAsLiveTextAndHandlesLegacyFragments() {
        val opening = obj("type" to "text", "text" to "Opening")
        val closing = obj("type" to "text", "text" to "Closing")
        val call = obj("type" to "tool_call", "toolName" to "read", "callId" to "c1")
        val live = obj("id" to "a1", "role" to "assistant", "content" to listOf(opening, call, closing))
        val split = listOf(
            obj("id" to "a1", "role" to "assistant", "content" to listOf(opening), "textPart" to 0),
            obj("id" to "a1/activity/1", "role" to "activity", "content" to emptyList<Record>()),
            obj("id" to "a1", "role" to "assistant", "content" to listOf(closing), "textPart" to 2),
        )
        assertEquals(project(listOf(live)).map { it.key }, project(split).map { it.key })
        val legacy = project(split.map { Record(it - "textPart") }).filterIsInstance<MessageRow>()
        assertEquals(2, legacy.map { it.key }.distinct().size)
        assertFalse(legacy.first().lastPart)
        assertTrue(legacy.last().lastPart)
    }

    @Test
    fun frozenReviewUsesOnlyTheSavedPrefixAndDoesNotBorrowLiveStatus() {
        val question = textRecord("q1", "user", "Question about version one")
        val marker = textRecord("review-integrated-review1", "system", "Incorporated")
        val later = textRecord("q2", "user", "Question about version two")
        val branch = SideThread(obj("id" to "review1", "review" to true, "status" to "running", "error" to "Live error"),
            listOf(question, marker, later), retry = obj("attempt" to 2))
        val step = obj("review_branch" to "review1", "review_end" to marker.str("id"))
        val archived = assertNotNull(branch.frozenReview(step))
        assertEquals(listOf(question, marker), archived.messages)
        assertEquals("archived", archived.branch.str("status"))
        assertTrue(archived.branch.str("error").isEmpty())
        assertTrue(archived.retry.isEmpty())
        assertNull(branch.frozenReview(Record(step - "review_end")))
        assertNull(branch.frozenReview(obj("review_branch" to "review1", "review_end" to "missing")))
        assertNull(branch.frozenReview(obj("review_branch" to "other", "review_end" to marker.str("id"))))
    }
}
