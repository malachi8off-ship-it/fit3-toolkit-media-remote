package dev.fit3.toolkit

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager

/**
 * 1x1 translucent Activity used as a foreground proxy when OriginOS blocks background
 * AudioManager.setStreamVolume()/adjustStreamVolume() calls on the internal speaker.
 */
class VolumeProxyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setLayout(1, 1)
        window.setGravity(Gravity.TOP or Gravity.START)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        val dir = intent?.getIntExtra(EXTRA_DIR, AudioManager.ADJUST_RAISE) ?: AudioManager.ADJUST_RAISE
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
        } catch (_: Exception) {}
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        const val EXTRA_DIR = "dir"

        fun launch(ctx: Context, raise: Boolean) {
            val dir = if (raise) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            ctx.startActivity(
                Intent(ctx, VolumeProxyActivity::class.java)
                    .putExtra(EXTRA_DIR, dir)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        }
    }
}
