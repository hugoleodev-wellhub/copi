package com.copi.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.copi.sync.Preview
import com.copi.sync.SendOutcome
import com.copi.sync.SendPolicy

/**
 * Phone to PC, shared by the Quick Settings tile ([SendClipboardActivity]) and the share target
 * ([ShareActivity]): sends text through the running sync session and tells the user the outcome with a Toast.
 *
 * [SyncHub.sendText] can block on a socket write, so the work runs on a short-lived thread of its own, never
 * on the UI thread. The caller can finish its activity right away: the thread only needs the application
 * context. Whatever goes wrong while sending (a message too big for the heap, a platform exception) ends as the
 * "Couldn't send" Toast; it never crashes the process.
 *
 * Privacy: the text is never logged (only its length, at debug level), put in a Toast, or kept after the send.
 */
internal object ClipSender {
    private const val TAG = "copi"

    /** Where the text came from, which decides how the "nothing to send" cases are worded. */
    enum class Source { CLIPBOARD, SHARE }

    /** Main thread. Returns at once; the outcome is shown as a Toast when the send is over. */
    fun send(context: Context, text: CharSequence, source: Source) {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val length = text.length
        val characters = Preview.characterCount(text)
        try {
            Thread({
                val outcome = attempt(text)
                Log.d(TAG, "send: text, $length chars: $outcome")
                main.post { toast(app, outcome, source, characters) }
            }, "copi-send").start()
        } catch (e: OutOfMemoryError) { // not even a thread could be created
            Log.w(TAG, "send failed: ${e.javaClass.simpleName}")
            toast(app, SendOutcome.FAILED, source)
        }
    }

    /**
     * Shows [outcome] as a Toast (any thread with a looper, in practice the main thread). A sent text is
     * reported with its length in characters ([characters]): content-free, and it makes text that was planted
     * on the clipboard right before the tap easier to notice.
     */
    fun toast(context: Context, outcome: SendOutcome, source: Source, characters: Int = 0) {
        Log.d(TAG, "outcome: $outcome ($source)") // the enum name only
        val app = context.applicationContext
        val text = if (outcome == SendOutcome.SENT) {
            app.resources.getQuantityString(R.plurals.send_sent, characters, characters)
        } else {
            app.getString(failureMessage(outcome, source))
        }
        Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
    }

    private fun attempt(text: CharSequence): SendOutcome {
        SendPolicy.precheck(text)?.let { return it }
        return try {
            SendPolicy.outcome(SyncHub.sendText(text.toString()))
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "send failed: ${e.javaClass.simpleName}")
            SendOutcome.FAILED
        } catch (e: RuntimeException) {
            Log.w(TAG, "send failed: ${e.javaClass.simpleName}") // class only, never the message
            SendOutcome.FAILED
        }
    }

    /** Fixed wording only: nothing here, or in a Toast, ever includes clipboard content. */
    private fun failureMessage(outcome: SendOutcome, source: Source): Int = when (outcome) {
        SendOutcome.SENT -> error("SENT is worded with the character count, see toast()")
        SendOutcome.NOT_CONNECTED -> R.string.send_not_connected
        SendOutcome.EMPTY -> if (source == Source.SHARE) R.string.send_nothing_shared else R.string.send_empty
        SendOutcome.NOT_TEXT -> if (source == Source.SHARE) R.string.send_shared_not_text else R.string.send_not_text
        SendOutcome.TOO_LARGE -> R.string.send_too_large
        SendOutcome.SENSITIVE -> R.string.send_sensitive
        SendOutcome.FAILED -> R.string.send_failed
    }
}
