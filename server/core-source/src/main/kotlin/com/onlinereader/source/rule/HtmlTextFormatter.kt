package com.onlinereader.source.rule

import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.safety.Safelist

/**
 * Converts raw chapter HTML or text into safe, normalized plain-text paragraphs
 * (stripping scripts, styles, iframes, comments, and dangerous elements/attributes)
 * and provides safe HTML sanitization if HTML output is ever needed.
 */
object HtmlTextFormatter {
    private val zeroWidthRegex = Regex("""[\u200B-\u200F\uFEFF\u00A0]+""")
    private val horizontalWhitespaceRegex = Regex("""[ \t\r\u3000]+""")
    private val multiNewlineRegex = Regex("""\n{3,}""")
    private val htmlTagHintRegex = Regex("""<(?:p|br|div|span|h[1-6]|li|script|style|iframe|object|embed|svg|img|a|section|article|blockquote|pre|table|tr|td|font|b|i|em|strong)\b|&(?:nbsp|lt|gt|amp|quot|#\d+|#x[0-9a-fA-F]+);""", RegexOption.IGNORE_CASE)

    private val blockTags = setOf(
        "p", "div", "section", "article", "header", "footer", "main", "aside",
        "h1", "h2", "h3", "h4", "h5", "h6", "li", "tr", "blockquote", "pre",
        "table", "ul", "ol", "dl", "dt", "dd",
    )

    private val dropTags = setOf(
        "script", "style", "iframe", "frame", "frameset", "noscript",
        "object", "embed", "applet", "svg", "math", "canvas", "audio", "video", "template",
    )

    private val safeHtmlList: Safelist = Safelist.relaxed()
        .removeTags("img", "a")

    /**
     * Produces safe normalized plain text split by single newline per paragraph.
     * Never returns raw `<script>`, `<iframe>`, event handler code, or HTML markup.
     */
    fun formatToCleanText(raw: String, indentParagraphs: Boolean = false): String {
        if (raw.isBlank()) return ""

        val text = if (htmlTagHintRegex.containsMatchIn(raw)) {
            htmlToPlainText(raw)
        } else {
            raw
        }

        val paragraphs = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .map { line ->
                line.replace(zeroWidthRegex, " ")
                    .replace(horizontalWhitespaceRegex, " ")
                    .trim()
            }
            .filter { it.isNotEmpty() }

        if (paragraphs.isEmpty()) return ""
        return if (indentParagraphs) {
            paragraphs.joinToString("\n") { "　　$it" }
        } else {
            paragraphs.joinToString("\n")
        }.replace(multiNewlineRegex, "\n\n")
    }

    /**
     * Sanitizes HTML using a strict Safelist (disallows script/style/iframe/handlers/javascript: URLs).
     */
    fun sanitizeHtml(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        val doc = Jsoup.parseBodyFragment(rawHtml)
        doc.select(dropTags.joinToString(",")).remove()
        return Jsoup.clean(
            doc.body().html(),
            "",
            safeHtmlList,
            Document.OutputSettings().prettyPrint(false),
        )
    }

    /**
     * Strips dangerous tags and converts HTML entities/breaks into clean plain text.
     */
    fun stripDangerousTags(rawHtml: String): String {
        if (rawHtml.isBlank()) return ""
        val doc = Jsoup.parseBodyFragment(rawHtml)
        doc.outputSettings().prettyPrint(false)
        doc.select(dropTags.joinToString(",")).remove()
        removeComments(doc.body())
        return doc.body().html()
    }

    private fun htmlToPlainText(html: String): String {
        val doc = Jsoup.parseBodyFragment(html)
        doc.outputSettings().prettyPrint(false)
        doc.select(dropTags.joinToString(",")).remove()

        val out = StringBuilder(html.length)
        appendNode(doc.body(), out)
        return out.toString()
    }

    private fun appendNode(node: Node, out: StringBuilder) {
        when (node) {
            is Comment -> return
            is TextNode -> out.append(node.wholeText)
            is Element -> {
                val tag = node.normalName()
                if (tag in dropTags) return
                if (tag == "br") {
                    out.append('\n')
                    return
                }
                val isBlock = tag in blockTags
                if (isBlock && out.isNotEmpty() && out.last() != '\n') {
                    out.append('\n')
                }
                for (child in node.childNodes()) {
                    appendNode(child, out)
                }
                if (isBlock && out.isNotEmpty() && out.last() != '\n') {
                    out.append('\n')
                }
            }
            else -> {
                for (child in node.childNodes()) {
                    appendNode(child, out)
                }
            }
        }
    }

    private fun removeComments(node: Node) {
        val toRemove = mutableListOf<Node>()
        for (child in node.childNodes()) {
            if (child is Comment) {
                toRemove.add(child)
            } else {
                removeComments(child)
            }
        }
        toRemove.forEach(Node::remove)
    }
}
