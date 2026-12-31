package xyz.frentzel.audral.source

/** What the phone's own decoders play. FLAC and MP3 are what Audral is tested with. */
private val AUDIO = setOf("flac", "mp3", "wav", "m4a", "aac", "ogg", "oga", "opus")
private val IMAGE = setOf("jpg", "jpeg", "png", "webp")

/** Cover names, best first. */
private val COVERS = listOf("cover", "folder", "front", "album")

private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

fun isAudio(name: String): Boolean = extension(name) in AUDIO

fun isCover(name: String): Boolean =
    extension(name) in IMAGE && name.substringBeforeLast('.').lowercase() in COVERS

/** The folder's cover image, if it has one. */
fun coverOf(entries: List<Entry>): Entry? =
    entries.filter { !it.isFolder && isCover(it.name) }
        .minByOrNull { COVERS.indexOf(it.name.substringBeforeLast('.').lowercase()) }

/** Folders first, then by name as people number things: "2 Intro" before "10 Outro". */
val EntryOrder: Comparator<Entry> =
    compareByDescending<Entry> { it.isFolder }.then { a, b -> compareNatural(a.name, b.name) }

internal fun compareNatural(a: String, b: String): Int {
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            val startA = i
            val startB = j
            while (i < a.length && a[i] in '0'..'9') i++
            while (j < b.length && b[j] in '0'..'9') j++
            val numberA = a.substring(startA, i).trimStart('0')
            val numberB = b.substring(startB, j).trimStart('0')
            val order = compareValuesBy(numberA, numberB, { it.length }, { it })
            if (order != 0) return order
        } else {
            val order = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
            if (order != 0) return order
            i++
            j++
        }
    }
    val rest = (a.length - i).compareTo(b.length - j)
    // Equal but for case or leading zeros: still a fixed order.
    return if (rest != 0) rest else a.compareTo(b)
}

/** Without what is hidden by its name, such as the "._01 Song.flac" macOS leaves beside each file. "...And Justice for All" isn't. */
internal fun List<Entry>.shown(): List<Entry> = filterNot { it.name.startsWith('.') && !it.name.startsWith("..") }

/** What a folder shows: its folders and audio files. */
fun List<Entry>.browsable(): List<Entry> = filter { it.isFolder || isAudio(it.name) }
