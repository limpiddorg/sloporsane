package org.limpidd.sos.mobile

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
        // Serialize delivery with session binding, title updates and foreground changes.
        runBlocking(Dispatchers.Main.immediate) { AndroidStorage(application).push.receive(ref, active) }
    }
}
