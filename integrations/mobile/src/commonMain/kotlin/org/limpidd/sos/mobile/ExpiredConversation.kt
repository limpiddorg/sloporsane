package org.limpidd.sos.mobile

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.session_sail
import kotlin.time.TimeSource

// A non-interactive copy: the deleted session must no longer accept taps or menu actions.
@Composable
internal fun ExpiredConversation(title: String) {
    val time = remember { Animatable(0f) }
    LaunchedEffect(Unit) { time.animateTo(880f, tween(880, easing = LinearEasing)) }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.clearAndSetSemantics {}.padding(end = 96.dp).layout { measurable, constraints ->
        val row = measurable.measure(constraints)
        val fraction = ((880f - time.value) / 360f).coerceIn(0f, 1f)
        layout(row.width, (row.height * fraction * fraction * (3 - 2 * fraction)).toInt()) { row.place(0, 0) }
    }.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        val ms = time.value
        val edge = (ms - 160) / 380 * size.width
        drawContent()
        drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), edge - 40.dp.toPx(), edge + 40.dp.toPx()),
            blendMode = BlendMode.DstIn)
        val count = (size.width / 1.dp.toPx()).toInt() * 2
        for (i in 0 until count) {
            val age = (ms - 380f * i / count - i * 31 % 90) / 250
            if (age <= 0 || age >= 1) continue
            val x = i / 2f + (i * 13 % 19 - 6) * age
            val y = i * 7 % 15 - 7 - (5 + i % 11) * age
            drawCircle(color, .6.dp.toPx(), Offset(x.dp.toPx(), center.y + y.dp.toPx()), alpha = .8f * (1 - age))
        }
    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        AnimatedSignal(Res.drawable.session_sail, color, Modifier.padding(horizontal = 6.dp).size(36.dp),
            active = false, expiry = remember { TimeSource.Monotonic.markNow() })
        ChatIcon.TemporaryChat.Draw(color, Modifier.padding(end = 6.dp).size(16.dp))
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    }
}
