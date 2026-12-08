package org.limpidd.sos.mobile

import kotlin.test.*

class HistoricalChangesTest {
    @Test
    fun buildsAFullFileAndHunkPositionsFromFrozenEvidence() {
        val file = obj("path" to "src/sample.txt", "before" to "first\nold\nkeep\nlast\n",
            "after" to "first\nnew\nkeep\nlast\nadded\n",
            "patch" to "@@ -2 +2 @@\n-old\n+new\n@@ -4,0 +5 @@\n+added\n",
            "hunk_order" to listOf(9, 3), "hunk_explanations" to listOf("Replace the label", "Add an entry"))
        val hunks = diffHunks(file)
        assertEquals(listOf(9L, 3L), hunks.map { it.order })
        assertEquals(listOf("Replace the label", "Add an entry"), hunks.map { it.explanation })
        val rendered = assertNotNull(historicalFile(file))
        assertEquals(listOf(1, 5), rendered.positions)
        assertEquals(listOf(DiffLine(1, ' ', "first"), DiffLine(null, '-', "old"), DiffLine(2, '+', "new"),
            DiffLine(3, ' ', "keep"), DiffLine(4, ' ', "last"), DiffLine(5, '+', "added")), rendered.lines)
    }

    @Test
    fun usesOnlyStoredPatchWhenFullFileIsUnavailable() {
        val patch = "@@ -1 +0,0 @@\n-old"
        val legacy = obj("path" to "deleted.txt", "patch" to patch, "after" to null)
        assertNull(historicalFile(legacy))
        assertEquals(patch, diffHunks(legacy).single().patch)
        val deleted = obj("path" to "deleted.txt", "patch" to patch, "after" to "")
        assertEquals(listOf(DiffLine(null, '-', "old")), historicalFile(deleted)?.lines)
    }
}
