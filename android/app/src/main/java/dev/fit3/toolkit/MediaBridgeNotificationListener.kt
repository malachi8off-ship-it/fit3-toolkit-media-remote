package dev.fit3.toolkit

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Grants MediaSessionManager access to active media controllers on the phone.
 * Vivo Funtouch OS requires the user to enable Notification Access once in Android Settings.
 */
class MediaBridgeNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        MediaBridgeService.refreshFromListener(this)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MediaBridgeService.refreshFromListener(this)
    }

    companion object {
        fun component(ctx: Context) = ComponentName(ctx, MediaBridgeNotificationListener::class.java)

        fun isEnabled(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val target = component(ctx).flattenToString()
            return flat.split(':').any { it.equals(target, ignoreCase = true) || ComponentName.unflattenFromString(it)?.packageName == ctx.packageName }
        }
    }
}
