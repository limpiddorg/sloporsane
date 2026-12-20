package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlin.math.abs
import kotlin.math.roundToInt

internal class TriggerDrag(tree: TriggerGroup) {
    private val order = TriggerOrder(tree)
    private val handles = mutableMapOf<TriggerLeaf, LayoutCoordinates>()
    private lateinit var root: LayoutCoordinates
    var preview by mutableStateOf<TriggerGroup?>(null)
        private set
    var moving by mutableStateOf<TriggerLeaf?>(null)
        private set
    var top by mutableFloatStateOf(0f)
        private set

    // Keep the pointer on the stable tree, not the handle that may move between parents.
    // Snapshot the initial layout so opening a gap does not move the hit targets.
    fun capture(indent: Dp, commit: (TriggerGroup) -> Unit) = Modifier.onGloballyPositioned { root = it }
        .pointerInput(this, indent) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val bounds = order.rows.map { leaf ->
                    val handle = handles[leaf]?.takeIf { it.isAttached } ?: return@awaitEachGesture
                    Rect(root.localPositionOf(handle, Offset.Zero), handle.size.toSize())
                }
                val from = bounds.indexOfFirst { down.position in it }
                if (from < 0) return@awaitEachGesture
                val start = awaitTouchSlopOrCancellation(down.id) { event, _ -> event.consume() } ?: return@awaitEachGesture
                val leaf = order.rows[from]
                fun move(position: Offset) {
                    val margin = 12.dp.toPx()
                    if (position.x !in -margin..size.width + margin || position.y !in -margin..size.height + margin) {
                        moving = null
                        preview = null
                        return
                    }
                    val delta = position - down.position
                    val center = bounds[from].center.y + delta.y
                    // A point anywhere between two rows targets that gap. Crossing a
                    // row center includes that row in the shift, in either direction.
                    val gap = when {
                        abs(delta.y) <= bounds[from].height / 2 -> null
                        delta.y < 0 -> bounds.indexOfFirst { it.center.y >= center - 1 }
                        else -> bounds.indexOfLast { it.center.y <= center + 1 } + 1
                    }
                    val nearerNext = gap != null && gap in 1..bounds.lastIndex &&
                        center > (bounds[gap - 1].center.y + bounds[gap].center.y) / 2
                    val depth = ((bounds[from].left + delta.x) / indent.toPx()).roundToInt()
                    moving = leaf
                    top = bounds[from].top + delta.y
                    preview = order.place(leaf, gap, depth, nearerNext)
                }
                try {
                    move(start.position)
                    if (drag(start.id) { it.consume(); move(it.position) }) preview?.let(commit)
                } finally {
                    moving = null
                    preview = null
                }
            }
        }

    @Composable
    fun Handle(leaf: TriggerLeaf, name: String, depth: Int, commit: ((TriggerGroup) -> Unit)?) {
        val index = order.rows.indexOf(leaf)
        Canvas(Modifier.size(32.dp, 48.dp).onGloballyPositioned { handles[leaf] = it }.semantics {
            contentDescription = "Reorder $name"
            if (commit != null) customActions = buildList {
                if (index > 0) add(CustomAccessibilityAction("Move up") { commit(order.move(leaf, index - 1, depth)); true })
                if (index < order.rows.lastIndex) add(CustomAccessibilityAction("Move down") { commit(order.move(leaf, index + 1, depth)); true })
            }
        }) {
            for (x in listOf(-3, 3)) for (y in -1..1) {
                drawCircle(SosColors.outline, 1.5.dp.toPx(), center + Offset(x.dp.toPx(), (y * 6).dp.toPx()))
            }
        }
    }
}
