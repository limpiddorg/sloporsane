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
        assertEquals(listOf(DiffLine(1, ' ', "first"), DiffLine(2, '-', "old"), DiffLine(2, '+', "new"),
            DiffLine(3, ' ', "keep"), DiffLine(4, ' ', "last"), DiffLine(5, '+', "added")), rendered.lines)
        assertNull(rendered.changedHunk(3))
        assertEquals(0, rendered.changedHunk(1))
        assertEquals(1, rendered.changedHunk(5))
        assertEquals(listOf(1, 0), obj("diffs" to listOf(file)).orderedHunks().map { it.index })
    }

    @Test
    fun usesOnlyStoredPatchWhenFullFileIsUnavailable() {
        val patch = "@@ -1 +0,0 @@\n-old"
        val legacy = obj("path" to "deleted.txt", "patch" to patch, "after" to null)
        assertNull(historicalFile(legacy))
        assertEquals(patch, diffHunks(legacy).single().patch)
        val deleted = obj("path" to "deleted.txt", "patch" to patch, "after" to "")
        assertEquals(listOf(DiffLine(1, '-', "old")), historicalFile(deleted)?.lines)
    }

    @Test
    fun validationFollowsTheFirstUnvalidatedBuiltStepAndNeverAnArchive() {
        val done = obj("whole" to obj("complete" to true, "reviewed" to true))
        val built = obj("whole" to obj("complete" to true))
        fun run(status: String, first: Record, second: Record, cursor: Int = 1) = obj("status" to status,
            "steps" to listOf(first, second), "review_step" to cursor)
        val current = run("running", done, built)
        assertEquals(1, current.reviewableStep(false))
        assertNull(current.reviewableStep(true))
        assertNull(run("completed", built, built).reviewableStep(false))
        assertNull(run("revising", done, built).reviewableStep(false))
        assertNull(run("running", emptyRecord, built, 0).reviewableStep(false))
        assertFalse(run("completed", done, built).canFinishImplementation(false))
        assertFalse(run("running", done, done).canFinishImplementation(false))
        assertFalse(run("completed", done, done).canFinishImplementation(true))
        assertTrue(run("completed", done, done).canFinishImplementation(false))
    }

    @Test
    fun constructionCountsDismissalsButReviewSkipsMissingChangesAndFindsTheRightOwner() {
        val removed = obj("unnecessary" to true)
        val noChange = obj("complete" to true)
        val pending = obj("started" to true)
        val changed = obj("complete" to true, "diffs" to listOf(obj("path" to "src/search.py")))
        val step = obj("substeps" to listOf(removed, noChange, pending, changed))
        assertEquals(3, step.finalizedParts())
        assertTrue(noChange.skipped())
        assertEquals(3, step.inspectablePart())
        assertEquals(3, step.inspectablePart("src/search.py"))
        assertEquals(-1, step.inspectablePart("other.py"))
    }
}
