package com.copi.sync

/**
 * What the Quick Settings tile does with the clipboard's primary item, decided without Android classes.
 *
 * **The item's raw text only.** The app passes `ClipData.Item.getText()` as [decide]'s `itemText` and never
 * `coerceToText()`: for an item that carries a content URI instead of text, `coerceToText` opens the URI's
 * stream and reads the whole file into a String (on the calling thread: a text file copied in a file manager
 * could freeze or crash the app) and sends the file's contents rather than what the user copied; with no stream
 * it returns the URI itself, and for an intent-only item the intent's URI. None of that is "text the user
 * copied". The raw text of an HTML item is its plain-text fallback, which the platform requires an HTML item to
 * carry.
 */
public object ClipTextDecision {
    /** What to do. */
    public sealed interface Decision {
        /** Send [text]. It has passed [SendPolicy.precheck]. */
        public class Send(public val text: CharSequence) : Decision

        /** Do not send; tell the user [outcome]. */
        public data class Refuse(val outcome: SendOutcome) : Decision
    }

    /** MIME types of text clips the tile accepts. */
    private val TEXT_TYPES = listOf("text/plain", "text/html")

    /**
     * @param hasItem the clip exists and has at least one item
     * @param mimeTypes the MIME types of the clip's description
     * @param itemText the first item's raw text (`Item.getText()`), null when it has none
     * @param itemHasUri the first item carries a URI (`Item.getUri() != null`)
     * @param sensitive the clip's description is flagged `EXTRA_IS_SENSITIVE` (set by password managers)
     *
     * In this order: no item, [SendOutcome.EMPTY]; sensitive, [SendOutcome.SENSITIVE] (before anything else is
     * looked at); no `text/plain` or `text/html` type, [SendOutcome.NOT_TEXT]; no usable text, which is
     * [SendOutcome.NOT_TEXT] when the item is a URI (a file; it is never read) or an HTML item without a
     * text fallback, otherwise [SendOutcome.EMPTY]; then [SendPolicy.precheck] on the text ([SendOutcome.EMPTY]
     * for blank, [SendOutcome.TOO_LARGE] for too long); otherwise [Decision.Send].
     */
    public fun decide(
        hasItem: Boolean,
        mimeTypes: List<String>,
        itemText: CharSequence?,
        itemHasUri: Boolean,
        sensitive: Boolean,
    ): Decision {
        if (!hasItem) return Decision.Refuse(SendOutcome.EMPTY)
        if (sensitive) return Decision.Refuse(SendOutcome.SENSITIVE)
        if (mimeTypes.none { it in TEXT_TYPES }) return Decision.Refuse(SendOutcome.NOT_TEXT)
        if (itemText == null || (itemText.isBlank() && itemHasUri)) {
            val plain = "text/plain" in mimeTypes
            return Decision.Refuse(if (itemHasUri || !plain) SendOutcome.NOT_TEXT else SendOutcome.EMPTY)
        }
        SendPolicy.precheck(itemText)?.let { return Decision.Refuse(it) }
        return Decision.Send(itemText)
    }
}
