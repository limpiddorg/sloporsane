package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals

class LeadingEllipsisTest {
    @Test
    fun keepsFullTextWhenItFits() {
        val path = "/repo/main"
        assertEquals(path, leadingEllipsis(path) { it.length <= path.length })
    }

    @Test
    fun keepsTheEndWhenSpaceIsLimited() {
        val path = "/root/workspaces/active-worktree"
        assertEquals("…/active-worktree", leadingEllipsis(path) { it.length <= 17 })
        assertEquals("…", leadingEllipsis(path) { it.length <= 1 })
    }

    @Test
    fun doesNotStartTheSuffixInsideASurrogatePair() {
        val character = "\uD840\uDC00"
        val title = "Long title $character!"
        assertEquals("…!", leadingEllipsis(title) { it.length <= 3 })
        assertEquals("…$character!", leadingEllipsis(title) { it.length <= 4 })
    }
}
