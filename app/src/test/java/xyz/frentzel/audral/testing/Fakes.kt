package xyz.frentzel.audral.testing

import java.io.File
import java.io.FileOutputStream
import xyz.frentzel.audral.core.crypto.PasswordVault
import xyz.frentzel.audral.core.crypto.SealedPassword
import xyz.frentzel.audral.download.DownloadStore
import xyz.frentzel.audral.download.NoSpace

/** Not encryption: the JVM has no Android Keystore. The real one is tested on the emulator. */
class FakeVault : PasswordVault {
    override fun seal(password: String) = SealedPassword(password.reversed().toByteArray())
    override fun open(sealed: SealedPassword) = sealed.bytes.decodeToString().reversed()
}

/** A download folder in plain files; its URIs are paths. */
class FileStore(private val root: File) : DownloadStore {
    /** Full once this many bytes were written. */
    @Volatile var capacity = Long.MAX_VALUE

    /** The next file that is whole can't be put in its place. */
    @Volatile var failFinish = false

    override fun find(path: String, size: Long): String? = File(root, path).takeIf { it.isFile && it.length() == size }?.path

    override fun part(path: String, version: String): DownloadStore.Part {
        val whole = File(root, path)
        val part = File(root, "$path.$version.part")
        whole.parentFile!!.mkdirs()
        parts(path).filter { it != part }.forEach(File::delete)
        return object : DownloadStore.Part {
            private val out = FileOutputStream(part, true)
            override var length = part.length()

            override fun clear() {
                out.channel.truncate(0)
                length = 0
            }

            override fun append(bytes: ByteArray, count: Int) {
                if (length + count > capacity) throw NoSpace(null)
                out.write(bytes, 0, count)
                length += count
            }

            override fun discard() {
                close()
                part.delete()
            }

            override fun finish(): String {
                close()
                if (failFinish) {
                    failFinish = false
                    throw java.io.IOException("busy")
                }
                whole.delete()
                check(part.renameTo(whole))
                return whole.path
            }

            override fun close() = out.close()
        }
    }

    override fun deletePart(path: String) {
        parts(path).forEach(File::delete)
    }

    fun parts(path: String): List<File> = File(root, path).let { whole ->
        whole.parentFile?.listFiles().orEmpty().filter { it.name.startsWith(whole.name + ".") && it.name.endsWith(".part") }
    }

    override fun delete(uri: String) {
        File(uri).delete()
    }
}
