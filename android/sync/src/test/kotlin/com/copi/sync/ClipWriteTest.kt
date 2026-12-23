package com.copi.sync

import com.copi.protocol.ClipboardContent
import com.copi.protocol.ClipboardMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipWriteTest {
    private fun msg(content: ClipboardContent) = ClipboardMessage(content, timestamp = 1_766_400_000, clientId = "pc")

    @Test
    fun `text becomes plain text, unchanged`() {
        val text = "  héllo\n  wörld 😀  "
        assertEquals(ClipWrite.PlainText(text), msg(ClipboardContent.Text(text)).toClipWrite())
    }

    @Test
    fun `empty text is not written`() {
        assertNull(msg(ClipboardContent.Text("")).toClipWrite())
    }

    @Test
    fun `images are not written`() {
        val image = msg(ClipboardContent.Image("AAAA", 1, 1))
        assertNull(image.toClipWrite())
        assertTrue(image.isImage)
        assertFalse(msg(ClipboardContent.Text("x")).isImage)
    }

    @Test
    fun `html keeps its markup and its text fallback`() {
        val html = ClipboardContent.Html("<b>hi</b>", "hi")
        assertEquals(ClipWrite.Html("hi", "<b>hi</b>"), msg(html).toClipWrite())
    }

    @Test
    fun `html without a text fallback gets a stripped one`() {
        val table = listOf(
            "<b>hi</b> there" to "hi there",
            "<p>a</p><p>b</p>" to "a\nb",
            "x<br>y<br/>z" to "x\ny\nz",
            "<style>p{color:red}</style><p>T &amp; C &lt;3 &nbsp;ok</p>" to "T & C <3  ok",
            "<script>alert('x')</script>kept" to "kept",
            "<SCRIPT type=text/javascript>a()</SCRIPT>kept" to "kept",
            "&amp;lt;" to "&lt;",
            "plain <unterminated" to "plain",
            "<a href=\"x>y\">link</a>" to "y\">link",
        )
        for ((html, expected) in table) {
            val write = msg(ClipboardContent.Html(html, "")).toClipWrite()
            assertEquals(ClipWrite.Html(expected, html), write, html)
        }
    }

    @Test
    fun `html with nothing visible is not written`() {
        assertNull(msg(ClipboardContent.Html("<img src=x>", "")).toClipWrite())
        assertNull(msg(ClipboardContent.Html("", "")).toClipWrite())
        assertNull(msg(ClipboardContent.Html("", "text only but no markup")).toClipWrite())
    }

    @Test
    fun `a given text fallback is never replaced`() {
        val write = msg(ClipboardContent.Html("<i>x</i>", "my own")).toClipWrite()
        assertEquals(ClipWrite.Html("my own", "<i>x</i>"), write)
    }
}
