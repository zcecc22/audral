package xyz.frentzel.audral

import android.app.Application
import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import xyz.frentzel.audral.core.crypto.KeystorePasswordVault
import xyz.frentzel.audral.core.db.AudralDatabase
import xyz.frentzel.audral.core.net.Connectivity
import xyz.frentzel.audral.core.prefs.Prefs
import xyz.frentzel.audral.download.DownloadManager
import xyz.frentzel.audral.download.DownloadRunner
import xyz.frentzel.audral.playback.PlaybackEngine
import xyz.frentzel.audral.playback.Player
import xyz.frentzel.audral.playback.platform.PlatformDecoders
import xyz.frentzel.audral.playback.platform.PlatformOutputs
import xyz.frentzel.audral.source.Library
import xyz.frentzel.audral.source.StreamCache

/** The app's objects, wired by hand, one of each for as long as the process lives. */
class AppContainer(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val database = AudralDatabase(context)
    val prefs = Prefs(context)
    val connectivity = Connectivity(context)
    /** Counts how often Audral came on screen: files may have changed meanwhile. */
    val returns = MutableStateFlow(0)
    val library by lazy {
        Library(
            database, KeystorePasswordVault(), context.contentResolver,
            StreamCache(File(context.cacheDir, "streams")), connectivity.state::value, prefs,
        )
    }
    val downloads by lazy {
        DownloadManager(
            context, library, database.downloads, prefs,
            DownloadRunner(database.downloads, library::http, library::folderOf),
        )
    }
    val player by lazy {
        val engine = PlaybackEngine({ library.open(it.location, it.entry) }, PlatformDecoders, PlatformOutputs)
        Player(context, scope, library, database.queue, prefs, engine)
    }
}

class AudralApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
    }
}

val Context.appContainer: AppContainer get() = (applicationContext as AudralApplication).container
