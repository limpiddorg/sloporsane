package org.limpidd.sos.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MarkdownMathTest {
    @Test
    fun markdownPreservesInlineAndDisplayExpressions() {
        val text = "**Sum** \$a_i+b_j\$ and \\(x^2\\)\n\\[\n\\frac{1}{2}\n\\]\n$$\\sqrt{3}$$"
        val math = MarkdownCache().parse(text).children.flatMap { node ->
            formulas(text.substring(node.startOffset, node.endOffset))
        }
        assertEquals(listOf("a_i+b_j", "x^2", "\\frac{1}{2}", "\\sqrt{3}"), math.map { it.latex })
        assertEquals(listOf(false, false, true, true), math.map { it.display })
    }

    @Test
    fun codeLinksPricesAndUnfinishedFormulasStayLiteral() {
        assertTrue(formulas("`\$x\$` and `\\(x\\)` [path](https://example.test/\$x\$)").isEmpty())
        assertTrue(formulas("\\\$x\\\$ and $5 to $10 and \\(unfinished").isEmpty())
        val text = "Price $5, value \$x^2\$ and more"
        assertEquals("\$x^2\$", text.substring(formulas(text).single().range))
    }
}
