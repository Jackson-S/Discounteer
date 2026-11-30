package com.discounteer.extract

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor

data class Link(val url: String, val text: String)

data class ParsedContent(
    /** Readable text with line structure preserved. */
    val text: String,
    val links: List<Link>,
    /** Remote image URLs (http/https), in document order, de-duplicated. */
    val images: List<String>,
    /** Tokens that were visually styled like a coupon code (dashed boxes, letter-spacing, monospace...). */
    val styledCodes: List<String>,
)

object HtmlContent {
    private val BLOCK_TAGS = setOf(
        "p", "div", "br", "tr", "li", "ul", "ol", "table", "tbody", "thead", "h1", "h2", "h3", "h4", "h5", "h6",
        "section", "article", "header", "footer", "blockquote", "hr", "center", "pre",
    )
    private val CELL_TAGS = setOf("td", "th")
    private val CODE_STYLE = Regex("(?i)dashed|dotted|letter-spacing|monospace|courier|consolas")
    private val CODE_CLASS = Regex("(?i)code|coupon|promo|voucher")
    private val TOKEN = Regex("^[A-Z0-9][A-Z0-9_-]{2,24}$")
    private val URL_IN_TEXT = Regex("""https?://[^\s<>"')\]]+""")

    fun parse(html: String?, plain: String?): ParsedContent {
        if (html.isNullOrBlank()) return fromPlain(plain.orEmpty())
        val doc = Jsoup.parse(html)
        doc.select("script, style, noscript, head, template").remove()

        val sb = StringBuilder()
        NodeTraversor.traverse(object : NodeVisitor {
            override fun head(node: Node, depth: Int) {
                when (node) {
                    is TextNode -> sb.append(node.text())
                    is Element -> when {
                        node.normalName() in BLOCK_TAGS -> sb.append('\n')
                        node.normalName() in CELL_TAGS -> sb.append(' ')
                        node.normalName() == "img" -> node.attr("alt").takeIf { it.isNotBlank() }?.let { sb.append(' ').append(it).append(' ') }
                    }
                }
            }

            override fun tail(node: Node, depth: Int) {
                if (node is Element && node.normalName() in BLOCK_TAGS) sb.append('\n')
            }
        }, doc.body())

        val links = doc.select("a[href]").mapNotNull { a ->
            val href = a.attr("href").trim()
            if (href.isEmpty()) return@mapNotNull null
            val text = a.text().trim().ifEmpty { a.select("img[alt]").joinToString(" ") { it.attr("alt") }.trim() }
            Link(href, text)
        }
        val images = doc.select("img[src]").map { it.attr("src").trim() }
            .filter { it.startsWith("http://", true) || it.startsWith("https://", true) }
            .distinct()

        val styled = doc.select("td, div, span, p, strong, b, h1, h2, h3, h4, code, pre").mapNotNull { el ->
            val t = el.text().trim()
            if (!TOKEN.matches(t)) return@mapNotNull null
            val styledLike = CODE_STYLE.containsMatchIn(el.attr("style")) ||
                CODE_CLASS.containsMatchIn(el.className()) ||
                el.normalName() == "code"
            if (styledLike) t else null
        }.distinct()

        return ParsedContent(normalise(sb.toString()), links, images, styled)
    }

    private fun fromPlain(plain: String): ParsedContent {
        val links = URL_IN_TEXT.findAll(plain).map { Link(it.value.trimEnd('.', ','), "") }.toList()
        return ParsedContent(normalise(plain), links, emptyList(), emptyList())
    }

    fun normalise(raw: String): String =
        raw.replace(' ', ' ')
            .replace(Regex("[​-‍﻿͏­]"), "")
            .lines()
            .map { it.replace(Regex("[ \t]+"), " ").trim() }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
}
