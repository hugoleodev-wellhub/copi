package com.copi.android

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.content.Intent
import android.os.Bundle
import android.util.Log
import com.copi.sync.Preview
import com.copi.sync.SendOutcome
import com.copi.sync.SendPolicy

/**
 * The share target: "Share, copi (send to PC)" from any app, for plain text.
 *
 * **It never sends silently, on purpose.** A share target has to be exported, so any app on the phone can
 * start this activity with an explicit intent of its own making. If it sent without asking, a malicious app
 * could put text on the PC's clipboard (the next thing the user pastes there) without the user ever seeing
 * it. So a confirmation always appears first, with a preview of the text and its length, and only the Send
 * button transmits. The cost is one extra tap on every share.
 *
 * Only `ACTION_SEND` with type `text/plain` and `EXTRA_TEXT` are read; nothing else in the intent is looked
 * at. Anything else, or empty or oversized text, is refused with a Toast. The preview is a short single line
 * with control and direction-changing characters removed ([Preview]), so what the sender chose to write
 * cannot reshape the dialog. The buttons ignore touches while another window overlays them. The text is not
 * logged (only its length, at debug level) or stored.
 */
class ShareActivity : Activity() {
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = sharedText(intent)
        val source = ClipSender.Source.SHARE
        if (text == null) {
            ClipSender.toast(this, SendOutcome.NOT_TEXT, source)
            finish()
            return
        }
        SendPolicy.precheck(text)?.let {
            ClipSender.toast(this, it, source)
            finish()
            return
        }
        Log.d(TAG, "share received: text, ${text.length} chars")
        confirm(text)
    }

    override fun onDestroy() {
        dialog?.setOnDismissListener(null)
        dialog?.dismiss() // a dialog left open when the activity goes away would leak its window
        dialog = null
        super.onDestroy()
    }

    private fun confirm(text: CharSequence) {
        val length = text.length
        val message = Preview.of(text, PREVIEW_CHARS) + "\n\n" +
            resources.getQuantityString(R.plurals.share_length, length, length)
        val shown = AlertDialog.Builder(this)
            .setTitle(R.string.share_confirm_title)
            .setMessage(message)
            .setPositiveButton(R.string.share_send) { _, _ -> ClipSender.send(this, text, ClipSender.Source.SHARE) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { finish() } // Send, Cancel, Back and a tap outside all end here
            .create()
        dialog = shown
        shown.show()
        // Do not accept a tap that another app's overlay is drawn on top of.
        shown.getButton(DialogInterface.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        shown.getButton(DialogInterface.BUTTON_NEGATIVE).filterTouchesWhenObscured = true
    }

    /** The shared text, or null when this is not a plain-text share. Reads `EXTRA_TEXT` only. */
    private fun sharedText(intent: Intent?): CharSequence? {
        if (intent?.action != Intent.ACTION_SEND || intent.type != "text/plain") return null
        return try {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
        } catch (e: RuntimeException) { // a sender that put something unparcelable there
            Log.w(TAG, "share rejected: ${e.javaClass.simpleName}")
            null
        }
    }

    private companion object {
        const val TAG = "copi"
        const val PREVIEW_CHARS = 200
    }
}
