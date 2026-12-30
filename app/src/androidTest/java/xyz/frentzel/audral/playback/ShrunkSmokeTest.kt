package xyz.frentzel.audral.playback

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import xyz.frentzel.audral.playback.platform.PlatformDecoders
import xyz.frentzel.audral.playback.platform.PlatformOutputs

/** FLAC and MP3 play to the end. Also run against the shrunk build: tools/device-tests.sh. */
@RunWith(AndroidJUnit4::class)
class ShrunkSmokeTest {
    @Test
    fun plays() {
        val engine = PlaybackEngine({ TestAudio.source(it.location.name) }, PlatformDecoders, PlatformOutputs)
        try {
            engine.play(TestAudio.queue("a16.flac", "a16.mp3"))
            TestAudio.waitFor("the MP3") { engine.state.value.queue.index == 1 && engine.state.value.info?.codec == "MP3" }
            TestAudio.waitFor("the end") { !engine.state.value.playing }
            assertEquals(null, engine.state.value.error)
        } finally {
            engine.release()
        }
    }
}
