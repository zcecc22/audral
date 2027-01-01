package xyz.frentzel.audral.download

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import xyz.frentzel.audral.source.Http
import xyz.frentzel.audral.source.SourceException

/** A 407 without a proxy. Here, as the JVM hands it on like any other answer, and Android fails over it. */
@RunWith(AndroidJUnit4::class)
class ProxyLoginTest {
    @Test
    fun fromAServerItIsAnError() = HttpsServer(emptyMap()).use { server ->
        server.statuses["a.flac"] = "407 Proxy Authentication Required"
        val why = assertThrows(SourceException.ServerError::class.java) { Http(URL(server.address), null).get("a.flac") }
        assertEquals(407, why.code)
    }
}
