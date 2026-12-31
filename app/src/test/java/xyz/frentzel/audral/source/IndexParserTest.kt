package xyz.frentzel.audral.source

import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IndexParserTest {
    private val base = URL("https://media.example.org/Some%20Artist/")

    /** The rows of rclone 1.75.1's lib/http/templates/index.html. */
    private fun rclone(vararg rows: String) = """
        <h1><a href="../">/</a><a href="">Some Artist</a>/
        <a class="zip-root" href="?download=zip" title="Download root as .zip"><svg></svg></a></h1>
        <a href="?sort=namedirfirst&order=asc" class="icon sort order"></a><a href="?sort=name&order=asc" class="order">Name</a>
        <tr><td></td><td><a href=".."><span class="goup">Go up</span></a></td></tr>
        ${rows.joinToString("\n")}
    """

    private fun folderRow(href: String, name: String) = """
        <tr class="file"><td></td><td>
        <svg><use xlink:href="#folder"></use></svg><span class="name"><a href="$href">$name</a></span>
        <a class="zip" href="$href?download=zip" title="Download folder as .zip"><svg></svg></a></td>
        <td data-order="-1">&mdash;</td>
        <td class="hideable"><time datetime="2024-03-05 06:07:08.5 &#43;0000 UTC">2024-03-05 06:07:08.5 &#43;0000 UTC</time></td></tr>"""

    private fun fileRow(href: String, name: String, size: Long) = """
        <tr class="file"><td></td><td><span class="name"><a href="$href">$name</a></span></td>
        <td data-order="$size"><size>$size</size></td>
        <td class="hideable"><time datetime="2024-03-05 06:07:08 &#43;0000 UTC">2024-03-05 06:07:08 &#43;0000 UTC</time></td></tr>"""

    @Test
    fun `an attribute that only ends in href isn't the link`() {
        val html = """<a data-href="wrong.mp3" href="right.mp3">x</a>"""
        assertEquals(listOf("right.mp3"), IndexParser.parse(html, java.net.URL("https://a.org/")).map { it.name })
    }

    @Test
    fun `rclone's folders and files, with exact sizes and dates`() {
        val page = rclone(folderRow("Live%20Album/", "Live Album/"), fileRow("01%20Intro.flac", "01 Intro.flac", 31_415_926))
        assertEquals(
            listOf(Entry("Live Album", true), Entry("01 Intro.flac", false, 31_415_926, 1_709_618_828_000)),
            IndexParser.parse(page, base),
        )
    }

    @Test
    fun `names with everything that needs escaping`() {
        val names = mapOf(
            "What%27s%20%23%201%3F.flac" to "What's # 1?.flac",
            "100%25%20Pure.mp3" to "100% Pure.mp3",
            "Rock%20&amp;%20Roll/" to "Rock & Roll",
            "A&#43;B.mp3" to "A+B.mp3",
            "Bj%C3%B6rk/" to "Björk",
            "%E9%9F%B3%E6%A5%BD.flac" to "音楽.flac",
            "./a:b.flac" to "a:b.flac",
        )
        val found = IndexParser.parse(rclone(*names.map { fileRow(it.key, "x", 1) }.toTypedArray()), base)
        assertEquals(names.values.toList(), found.map { it.name })
    }

    @Test
    fun `what isn't a direct child is dropped`() {
        val page = listOf(
            "https://elsewhere.org/a.flac", "//elsewhere.org/a.flac", "http://media.example.org/Some%20Artist/a.flac", "javascript:alert(1)",
            "/other/a.flac", "/", "deeper/a.flac", "..", "../", "%2e%2e/", ".", "./", "", "#top", "a%2Fb.flac", "..%2f..%2fetc/", "a%00.flac",
        ).joinToString("") { """<a href="$it">x</a>""" }
        assertEquals(emptyList<Entry>(), IndexParser.parse(page, base))
    }

    @Test
    fun `absolute links to children count`() {
        val page = """<a href="/Some%20Artist/a.flac">a</a> <a href='https://media.example.org/Some%20Artist/b/'>b</a>"""
        assertEquals(listOf(Entry("a.flac", false), Entry("b", true)), IndexParser.parse(page, base))
    }

    @Test
    fun `nginx's index`() {
        val page = """<pre><a href="../">../</a>
<a href="Album/">Album/</a>                                             05-Mar-2024 06:07                   -
<a href="track.mp3">track.mp3</a>                                          05-Mar-2024 06:07             4096000
</pre>"""
        assertEquals(listOf(Entry("Album", true), Entry("track.mp3", false, 4_096_000, 1_709_618_820_000)), IndexParser.parse(page, base))
    }

    @Test
    fun `Apache's index, whose sizes are rounded and so not used`() {
        val page = """<th><a href="?C=N;O=D">Name</a></th><tr><td><a href="/">Parent Directory</a></td></tr>
            <tr><td><a href="track.mp3">track.mp3</a></td><td align="right">2024-03-05 06:07  </td><td align="right">3.9M</td></tr>"""
        assertEquals(listOf(Entry("track.mp3", false)), IndexParser.parse(page, base))
    }

    @Test
    fun `escaping a path and back`() {
        val path = "Björk/100% #1? & a+b [x]/音楽 'q'.flac"
        assertEquals(path, decode(encodePath(path)))
        assertEquals("a%20b/%23.flac", encodePath("a b/#.flac"))
        assertEquals("50%", decode("50%"))
        assertEquals("%zz+", decode("%zz+"))
    }

    @Test
    fun `numbers sort as numbers`() {
        val sorted = listOf("10 b.mp3", "2 a.mp3", "1 c.mp3", "Track 02", "track 1", "a", "B").map { Entry(it, false) }.plus(Entry("z", true)).sortedWith(EntryOrder)
        assertEquals(listOf("z", "1 c.mp3", "2 a.mp3", "10 b.mp3", "a", "B", "track 1", "Track 02"), sorted.map { it.name })
    }

    @Test
    fun `server addresses`() {
        assertEquals("https://media.example.org/", serverAddress(" media.example.org "))
        assertEquals("https://media.example.org/my%20music/", serverAddress("https://Media.example.org:443/my music"))
        assertEquals("https://media.example.org:8443/a/", serverAddress("https://media.example.org:8443/a/"))
        for (wrong in listOf("http://media.example.org", "", "https://", "https://user:pass@x.org/", "ftp://x.org", "https://x.org/?a=b", "https://x.org:99999/", "https://x.org:0/", "not an address"))
            assertNull(wrong, serverAddress(wrong))
    }

    @Test
    fun `the cover is the best named image`() {
        fun files(vararg names: String) = names.map { Entry(it, false) }
        assertEquals("Cover.JPG", coverOf(files("front.png", "Cover.JPG", "back.jpg"))?.name)
        assertNull(coverOf(files("back.jpg", "cover.txt")))
    }
}
