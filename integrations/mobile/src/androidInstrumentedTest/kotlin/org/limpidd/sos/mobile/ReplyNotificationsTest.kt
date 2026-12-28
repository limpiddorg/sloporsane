package org.limpidd.sos.mobile

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReplyNotificationsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)

    private fun replies() = manager.activeNotifications.filter { it.notification.channelId == ReplyChannel }

    // Android posts and cancels asynchronously. Wait for the children and summary together.
    private fun awaitGroup(vararg oldestFirst: ReplyTarget): List<Notification> {
        val tags = oldestFirst.map { it.notificationTag("") }
        val deadline = SystemClock.elapsedRealtime() + 5_000
        do {
            val (summaries, children) = replies().partition {
                it.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0
            }
            if (tags.isEmpty() && summaries.isEmpty() && children.isEmpty()) return emptyList()
            val summary = summaries.singleOrNull()?.notification
            val byTag = children.associateBy { it.tag }
            if (summary?.number == tags.size && byTag.keys == tags.toSet()) {
                val cards = tags.map { byTag.getValue(it).notification }
                assertEquals(cards.first().contentIntent, summary.contentIntent)
                return cards
            }
            SystemClock.sleep(25)
        } while (SystemClock.elapsedRealtime() < deadline)
        throw AssertionError("Expected replies $tags and matching summary, got ${replies()}")
    }

    @Test fun clearingFlowsKeepsOtherProfilesAndChatsUntilTheLastReplyIsCleared() {
        val push = AndroidStorage(context).push
        val flows = ReplyTarget("one", "", flows = true)
        val chat = ReplyTarget("one", "session")
        val other = ReplyTarget("two", "", flows = true)
        val expires = System.currentTimeMillis() + 60_000
        val reference = "a".repeat(64)
        check(replies().isEmpty()) { "Run with no outstanding reply notifications" }
        if (Build.VERSION.SDK_INT >= 33 && !manager.areNotificationsEnabled()) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        val createChannel = manager.getNotificationChannel(ReplyChannel) == null
        if (createChannel) {
            manager.createNotificationChannel(NotificationChannel(ReplyChannel, "Replies", NotificationManager.IMPORTANCE_HIGH))
        }
        try {
            ReplyNotifications.show(context, flows, reference, "", expires)
            val flowCard = awaitGroup(flows).single()
            val intent = Intent(context, MainActivity::class.java).setData(Uri.parse("sos-reply:$reference"))
            val tap = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            assertNotNull(tap)
            assertEquals(tap, flowCard.contentIntent)
            assertTrue(flowCard.flags and Notification.FLAG_AUTO_CANCEL != 0)

            ReplyNotifications.show(context, chat, "b".repeat(64), "Chat", expires)
            awaitGroup(flows, chat)
            ReplyNotifications.show(context, other, "c".repeat(64), "", expires)
            awaitGroup(flows, chat, other)

            push.clearFlowNotification(flows.endpoint)
            val remaining = awaitGroup(chat, other)
            assertEquals(0, remaining.first().flags and Notification.FLAG_AUTO_CANCEL)
            ReplyNotifications.clear(context, chat)
            awaitGroup(other)
            push.clearFlowNotification(other.endpoint)
            awaitGroup()
        } finally {
            replies().forEach { manager.cancel(it.tag, it.id) }
            if (createChannel) manager.deleteNotificationChannel(ReplyChannel)
        }
    }
}
