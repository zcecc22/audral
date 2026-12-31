package xyz.frentzel.audral.source

import java.io.ByteArrayOutputStream
import java.net.URL
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Reads the HTML folder index a web server makes. rclone's (`rclone serve http` and `webdav`) also
 * gives each file's exact size and date, and nginx's does in plain text; any other index still gives
 * its links.
 *
 * Only direct children count. Everything else on such a page is dropped: the parent, sort orders
 * (`?sort=name`), rclone's `?download=zip`, other folders and other sites. The page is the server's
 * word, so a name that isn't a plain file name ("..", or one with a slash in it) is dropped too.
 */
object IndexParser {
    private val LINK = Regex("""<a\s[^>]*?(?<![\w-])href\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
    private val SCHEME = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
    private val RCLONE_SIZE = Regex("""<size>(\d{1,18})</size>""")
    private val RCLONE_TIME = Regex("""<time datetime="(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d)[^"]*(?:\+|&#43;)0000""")
    private val NGINX = Regex("""</a>\s+(\d\d-[A-Z][a-z]{2}-\d{4} \d\d:\d\d)\s+(\d{1,18}|-)\s""")
    private val NGINX_DATE = DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm", Locale.ENGLISH)
    private val ENTITY = Regex("""&(#\d{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos);""")

    /** The children listed on [html], the page at [base] (which ends in a slash). */
    fun parse(html: String, base: URL): List<Entry> {
        val links = LINK.findAll(html).toList()
        val found = LinkedHashMap<String, Entry>()
        links.forEachIndexed { index, link ->
            val href = unescape(link.groupValues[1].ifEmpty { link.groupValues[2] })
            val (name, isFolder) = child(href, base) ?: return@forEachIndexed
            if (name in found) return@forEachIndexed
            // What the page says about an entry stands between its link and the next.
            val end = links.getOrNull(index + 1)?.range?.first ?: html.length
            val details = html.substring(link.range.last + 1, end)
            val nginx = NGINX.find(details)
            found[name] = Entry(
                name,
                isFolder,
                size = if (isFolder) null else (RCLONE_SIZE.find(details)?.groupValues?.get(1) ?: nginx?.groupValues?.get(2))?.toLongOrNull(),
                modified = if (isFolder) null else modified(details, nginx),
            )
        }
        return found.values.toList()
    }

    private fun modified(details: String, nginx: MatchResult?): Long? = try {
        RCLONE_TIME.find(details)
            ?.let { LocalDateTime.parse("${it.groupValues[1]}T${it.groupValues[2]}").toInstant(ZoneOffset.UTC).toEpochMilli() }
            ?: nginx?.let { LocalDateTime.parse(it.groupValues[1], NGINX_DATE).toInstant(ZoneOffset.UTC).toEpochMilli() }
    } catch (_: DateTimeException) {
        null
    }

    /** The name [href] gives a direct child of [base], and whether it is a folder; null for any other link. */
    private fun child(href: String, base: URL): Pair<String, Boolean>? {
        val link = href.trim().substringBefore('#')
        if (link.isEmpty() || '?' in link) return null
        val origin = "${base.protocol}://${base.authority}"
        val path = when {
            link.startsWith("$origin/") -> link.removePrefix(origin)
            SCHEME.containsMatchIn(link) || link.startsWith("//") -> return null
            link.startsWith("/") -> link
            else -> base.path + link.removePrefix("./")
        }
        val folder = decode(base.path)
        val decoded = decode(path)
        if (!decoded.startsWith(folder)) return null
        // An escaped slash is part of a name, and no file here can have one.
        if (path.contains("%2f", ignoreCase = true)) return null
        val rest = decoded.removePrefix(folder)
        val name = rest.removeSuffix("/")
        if (!isPlainName(name)) return null
        return name to rest.endsWith("/")
    }

    private fun isPlainName(name: String) =
        name.isNotEmpty() && name != "." && name != ".." && '/' !in name && name.none { it.isISOControl() }

    private fun unescape(text: String): String = ENTITY.replace(text) { match ->
        when (val entity = match.groupValues[1]) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val code = if (entity[1] in "xX") entity.drop(2).toInt(16) else entity.drop(1).toInt()
                if (Character.isValidCodePoint(code)) String(Character.toChars(code)) else match.value
            }
        }
    }
}

/** Undoes percent-escapes as UTF-8. Unlike `URLDecoder`, "+" stays a plus and a stray "%" stays itself. */
internal fun decode(text: String): String {
    if ('%' !in text) return text
    val out = ByteArrayOutputStream(text.length)
    var i = 0
    while (i < text.length) {
        val byte = if (text[i] == '%' && i + 2 < text.length) text.substring(i + 1, i + 3).toIntOrNull(16) else null
        if (byte != null && text[i + 1] != '+' && text[i + 1] != '-') {
            out.write(byte)
            i += 3
        } else {
            val next = text.offsetByCodePoints(i, 1)
            out.write(text.substring(i, next).toByteArray())
            i = next
        }
    }
    return out.toString("UTF-8")
}

/** Escapes a path for a URL, keeping its slashes. */
internal fun encodePath(path: String): String = buildString {
    for (byte in path.toByteArray()) {
        val char = byte.toInt().toChar()
        if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~/") append(char)
        else append('%').append("%02X".format(Locale.ROOT, byte.toInt() and 0xff))
    }
}
