package org.limpidd.sos.mobile

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class ReplyMessagingService : FirebaseMessagingService() {
    internal companion object {
        var active: MobileController? = null
    }

    override fun onNewToken(token: String) = AndroidStorage(application).push.refresh(token)

    override fun onMessageReceived(message: RemoteMessage) {
        message.data["challenge"]?.let {
            PushVerification.receive(message.data["nonce"] ?: return, it)
            return
        }
        val ref = message.data["reference"] ?: return
        val push = AndroidStorage(application).push
        if (!push.allowed()) return
        val target = push.target(ref) ?: return
        if (runBlocking(Dispatchers.Main.immediate) { active?.viewing(target) == true }) return
        val manager = getSystemService(NotificationManager::class.java)
        val intent = Intent(this, MainActivity::class.java).apply {
            data = Uri.parse("sos-reply:$ref")
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("replyReference", ref)
        }
        val tap = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, ReplyChannel)
            .setSmallIcon(R.drawable.ic_reply_notification)
            .setContentTitle("SOS").setContentText("Your response is ready.")
            .setContentIntent(tap).setAutoCancel(true).setOnlyAlertOnce(true)
            .setTimeoutAfter(86_400_000L).build()
        manager.notify(ref, 1, notification)
    }
}
