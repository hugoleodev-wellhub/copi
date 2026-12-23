package com.copi.android

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.copi.sync.SendOutcome

/**
 * Launched by [SendTileService]: reads the clipboard and sends it to the PC.
 *
 * A Quick Settings tile cannot read the clipboard itself: since Android 10 only the app in focus (or the
 * default keyboard) may. This transparent activity exists to be that focused app for a moment. It reads
 * `primaryClip` only once its window has focus (before that the read returns nothing), sends through
 * [ClipSender], and finishes straight away; it has no animation and does not appear in Recents.
 *
 * Not exported: only the tile (this app) can start it. It reads no intent extras, so nothing outside the app
 * can influence what is sent. What is sent is whatever text the user has on the clipboard, which is the point
 * of the tile.
 */
class SendClipboardActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private var handled = false
    private val giveUp = Runnable {
        if (!handled) { // the window never got focus (screen off, another window on top)
            handled = true
            ClipSender.toast(this, SendOutcome.FAILED, ClipSender.Source.CLIPBOARD)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        main.postDelayed(giveUp, FOCUS_TIMEOUT_MS)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        main.removeCallbacks(giveUp)
        sendClipboard()
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacks(giveUp)
        super.onDestroy()
    }

    private fun sendClipboard() {
        val source = ClipSender.Source.CLIPBOARD
        when (val read = readClipboardText()) {
            is Read.Text -> ClipSender.send(this, read.text, source)
            is Read.Rejected -> ClipSender.toast(this, read.outcome, source)
        }
    }

    private sealed interface Read {
        class Text(val text: CharSequence) : Read
        class Rejected(val outcome: SendOutcome) : Read
    }

    private fun readClipboardText(): Read = try {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        when {
            clip == null || clip.itemCount == 0 -> Read.Rejected(SendOutcome.EMPTY)
            !(clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                clip.description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)) -> Read.Rejected(SendOutcome.NOT_TEXT)
            else -> {
                val text = clip.getItemAt(0).coerceToText(this) // one item, one conversion; no further copy here
                Log.d(TAG, "clipboard read: ${text?.length ?: 0} chars")
                if (text == null) Read.Rejected(SendOutcome.EMPTY) else Read.Text(text)
            }
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "clipboard read failed: ${e.javaClass.simpleName}")
        Read.Rejected(SendOutcome.FAILED)
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "clipboard read failed: ${e.javaClass.simpleName}")
        Read.Rejected(SendOutcome.FAILED)
    }

    private companion object {
        const val TAG = "copi"
        const val FOCUS_TIMEOUT_MS = 3_000L
    }
}
