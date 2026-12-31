package xyz.frentzel.audral.source

import java.io.IOException

/** An HTTPS folder index: lists its pages and streams its files through [cache]. */
class RemoteSource(private val http: Http, private val cache: StreamCache) : MusicSource {

    override fun list(path: String): List<Entry> {
        http.get(path, isFolder = true).use { answer ->
            if (answer.contentType?.contains("html", ignoreCase = true) != true) throw SourceException.NotAListing()
            val html = try {
                answer.body.readNBytes(MAX_PAGE)
            } catch (e: IOException) {
                throw SourceException.Unreachable(e)
            }
            if (html.size == MAX_PAGE) throw SourceException.NotAListing()
            return IndexParser.parse(html.decodeToString(), answer.url).sortedWith(EntryOrder)
        }
    }

    override fun open(path: String, entry: Entry): ByteSource = cache.open(http, path, entry)

    /** The file from the cache, if it was streamed in full before. */
    fun kept(path: String, entry: Entry): ByteSource? = cache.kept(http, path, entry)

    private companion object {
        /** A folder of 10,000 files is about 10 MB of rclone's HTML. */
        const val MAX_PAGE = 32 * 1024 * 1024
    }
}
