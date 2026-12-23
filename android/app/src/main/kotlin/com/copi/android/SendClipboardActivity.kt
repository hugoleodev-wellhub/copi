package com.copi.android

import android.app.Activity
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.copi.sync.ClipTextDecision
import com.copi.sync.SendOutcome

/**
 * Launched by [SendTileService]: reads the clipboard and sends it to the PC. When sync is not connected it
 * says so without reading the clipboard; a clip marked sensitive (password managers) is refused.
 *
 * A Quick Settings tile cannot read the clipboard itself: since Android 10 only the app in focus (or the
 * default keyboard) may. This transparent activity exists to be that focused app for a moment. It reads
 * `primaryClip` only once its window has focus (before that the read returns nothing), sends through
 * [ClipSender], and finishes straight away; it has no animation and does not appear in Recents.
 *
 * Not exported: only the tile (this app) can start it. It reads no intent extras, so nothing outside the app
 * can influence what is sent through it. What is sent is whatever text is on the clipboard at that moment, with
 * no confirmation (the point of the tile): any app can write the clipboard from the background, so text planted
 * right before the tap is sent too. The success Toast shows the character count so that is noticeable.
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
        // Not connected: do not touch the clipboard at all (no read, no log of its size), just say so.
        if (!SyncHub.status.connected) {
            ClipSender.toast(this, SendOutcome.NOT_CONNECTED, source)
            return
        }
        when (val read = readClipboardText()) {
            is Read.Text -> ClipSender.send(this, read.text, source)
            is Read.Rejected -> ClipSender.toast(this, read.outcome, source)
        }
    }

    private sealed interface Read {
        class Text(val text: CharSequence) : Read
        class Rejected(val outcome: SendOutcome) : Read
    }

    /**
     * Reads the clipboard's first item and lets [ClipTextDecision] decide. Only `Item.getText()` is used, never
     * `coerceToText()`: that would read a URI-backed clip (a file copied in a file manager) on this thread and
     * send the file instead of what was copied, or the URI string itself.
     */
    private fun readClipboardText(): Read = try {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val decision = if (clip == null || clip.itemCount == 0) {
            ClipTextDecision.decide(false, emptyList(), null, false, false)
        } else {
            val description = clip.description
            val item = clip.getItemAt(0)
            ClipTextDecision.decide(
                hasItem = true,
                mimeTypes = (0 until description.mimeTypeCount).map { description.getMimeType(it) },
                itemText = item.text,
                itemHasUri = item.uri != null,
                sensitive = isSensitive(description),
            )
        }
        when (decision) {
            is ClipTextDecision.Decision.Send -> {
                Log.d(TAG, "clipboard read: ${decision.text.length} chars")
                Read.Text(decision.text)
            }
            is ClipTextDecision.Decision.Refuse -> {
                Log.d(TAG, "clipboard read: refused (${decision.outcome})") // the enum name only
                Read.Rejected(decision.outcome)
            }
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "clipboard read failed: ${e.javaClass.simpleName}")
        Read.Rejected(SendOutcome.FAILED)
    } catch (e: OutOfMemoryError) {
        Log.w(TAG, "clipboard read failed: ${e.javaClass.simpleName}")
        Read.Rejected(SendOutcome.FAILED)
    }

    /**
     * Password managers flag what they copy with `ClipDescription.EXTRA_IS_SENSITIVE` (Android 13+). The key is
     * spelled out so this compiles and runs below API 33, where the extra is simply absent.
     */
    private fun isSensitive(description: ClipDescription): Boolean =
        description.extras?.getBoolean(EXTRA_IS_SENSITIVE, false) == true

    private companion object {
        const val TAG = "copi"
        const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE" // ClipDescription.EXTRA_IS_SENSITIVE
        const val FOCUS_TIMEOUT_MS = 3_000L
    }
}
