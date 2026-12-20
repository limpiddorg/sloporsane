package org.limpidd.sos.mobile

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import java.security.MessageDigest

// Keep the conversation identity out of notification tags, which are visible to listeners.
internal fun ReplyTarget.notificationTag(reference: String): String {
    if (session.isBlank() && !flows) return reference
    val identity = if (flows) "flows:$endpoint" else "${endpoint.length}:$endpoint$session"
    return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class ReplyCard(val tag: String, val title: String, val time: Long, val expires: Long, val tap: PendingIntent? = null)

internal fun replyGroup(cards: List<ReplyCard>, replacement: ReplyCard? = null): List<ReplyCard> {
    // Replace the tap and title, but preserve the first unanswered reply's place in line.
    val updated = replacement?.let { next ->
        cards.firstOrNull { it.tag == next.tag }?.let { next.copy(time = it.time) } ?: next
    }
    return (listOfNotNull(updated) + cards).distinctBy { it.tag }.sortedWith(compareBy({ it.time }, { it.tag }))
}

internal object ReplyNotifications {
    private const val Group = "sos.replies"
    private const val Child = 2
    private const val Summary = 3
    private const val Expiry = "replyExpiry"
    private var lastAlert: Long? = null

    // Android owns the list: never recreate dismissed children from the route cache.
    private fun cards(manager: NotificationManager): List<ReplyCard> = manager.activeNotifications.mapNotNull {
        val n = it.notification
        if (it.id != Child || n.group != Group) return@mapNotNull null
        ReplyCard(it.tag, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString(), n.`when`, n.extras.getLong(Expiry), n.contentIntent)
    }

    private fun builder(context: Context, expires: Long): Notification.Builder {
        val public = Notification.Builder(context, ReplyChannel)
            .setSmallIcon(R.drawable.ic_reply_notification).setContentTitle("SOS")
            .setContentText("Your response is ready.").build()
        return Notification.Builder(context, ReplyChannel)
            .setSmallIcon(R.drawable.ic_reply_notification).setGroup(Group)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(public)
            .setTimeoutAfter((expires - System.currentTimeMillis()).coerceAtLeast(1))
    }

    fun show(context: Context, target: ReplyTarget, reference: String, title: String, expires: Long) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = target.notificationTag(reference)
        val intent = Intent(context, MainActivity::class.java).apply {
            data = Uri.parse("sos-reply:$reference")
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("replyReference", reference)
        }
        val dismiss = Intent(context, ReplyDismissed::class.java).setData(intent.data)
        val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val label = if (target.flows) "Flows" else title.ifBlank { "SOS" }
        val group = replyGroup(cards(manager), ReplyCard(tag, label, System.currentTimeMillis(), expires, tap))
        val card = group.first { it.tag == tag }
        val elapsed = SystemClock.elapsedRealtime()
        val quiet = lastAlert?.let { elapsed - it < 3_000 } == true
        val child = builder(context, expires)
            .setContentTitle(card.title).setContentText(when {
                target.flows -> "Job finished"
                title.isBlank() -> "Your response is ready."
                else -> "Response ready"
            })
            .setWhen(card.time).setSortKey("${card.time}:${card.tag}")
            .setContentIntent(tap)
            .setDeleteIntent(PendingIntent.getBroadcast(context, 0, dismiss, PendingIntent.FLAG_IMMUTABLE))
            .setGroupAlertBehavior(if (quiet) Notification.GROUP_ALERT_SUMMARY else Notification.GROUP_ALERT_CHILDREN)
            // Clear on actual display, not on a tap that might fail to connect.
            .setAutoCancel(target.session.isBlank()).also { it.extras.putLong(Expiry, expires) }.build()
        manager.notify(card.tag, Child, child)
        if (!quiet) lastAlert = elapsed
        summary(context, manager, group)
    }

    fun clear(context: Context, target: ReplyTarget, reference: String = "") {
        val manager = context.getSystemService(NotificationManager::class.java)
        val tag = target.notificationTag(reference)
        val current = cards(manager)
        if (current.none { it.tag == tag }) return
        manager.cancel(tag, Child)
        summary(context, manager, replyGroup(current.filterNot { it.tag == tag }))
    }

    fun refresh(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        summary(context, manager, replyGroup(cards(manager)))
    }

    private fun summary(context: Context, manager: NotificationManager, group: List<ReplyCard>) {
        val oldest = group.firstOrNull() ?: return manager.cancel(Summary)
        // Cancelling a group summary also removes its children. Keep it even for one child;
        // Android presents the single child directly and expands a stack for multiple chats.
        val summary = builder(context, group.maxOf { it.expires })
            .setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setContentIntent(oldest.tap)
            .setOnlyAlertOnce(true).setWhen(oldest.time).setNumber(group.size)
            .setContentTitle(if (group.size == 1) oldest.title else "${group.size} chats with new replies")
            .setContentText(if (group.size == 1) "Response ready" else "${oldest.title} + ${group.size - 1} more")
            .build()
        manager.notify(Summary, summary)
    }
}

class ReplyDismissed : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = ReplyNotifications.refresh(context)
}
