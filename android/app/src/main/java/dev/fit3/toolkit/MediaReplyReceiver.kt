package dev.fit3.toolkit

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Receives RemoteInput commands forwarded from the Galaxy Fit3 via Samsung's companion plugin. */
class MediaReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cmd = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(MediaBridgeService.KEY_CMD)?.toString()?.trim()
            ?: return
        if (cmd.isEmpty()) return
        if (MediaBridgeService.isNotesCommand(cmd) && !MediaBridgeService.status.value.running) {
            MediaBridgeService.handleNotesCommand(context, cmd)
        } else {
            MediaBridgeService.dispatchCommand(context, cmd)
        }
    }
}
