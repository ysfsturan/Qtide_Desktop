package com.qtide.core.sources.deezer

import com.qtide.core.model.Quality
import com.qtide.core.model.SecretSource
import com.qtide.core.model.ResolvedStream
import com.qtide.core.net.OkHttpHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Manual live check against a real Deezer account. Runs only with `-Dqtide.live=1` and
 * `QTIDE_DZ_EMAIL` / `QTIDE_DZ_PW` set in the environment; CI skips it. Values are never
 * printed and no token/ARL is ever included in assertions or failure messages.
 */
class DeezerLiveTest {

    @Test
    fun loginSearchAndFullFlacDownload() {
        assumeTrue("live tests disabled", System.getProperty("qtide.live") == "1")
        val email = System.getenv("QTIDE_DZ_EMAIL").orEmpty()
        val password = System.getenv("QTIDE_DZ_PW").orEmpty()
        assumeTrue("Deezer credentials not set", email.isNotBlank() && password.isNotBlank())

        val http = OkHttpHttpClient()
        val login = DeezerAuth.login(email, password, http)
        assertTrue("login failed", login is DeezerLoginResult.Ok)
        val arl = (login as DeezerLoginResult.Ok).arl
        val secrets = SecretSource.of(mapOf(SecretSource.DEEZER_ARL to arl))

        val info = DeezerClient(secrets, http).verify(secrets)
        assertTrue(info?.plan?.isNotBlank() == true)

        val client = DeezerClient(secrets, http)
        val tracks = client.search("Daft Punk Harder Better Faster Stronger", Quality.LOSSLESS)
        assertTrue(tracks.isNotEmpty())

        val resolved = client.resolveStream("3135556", Quality.LOSSLESS)
        assertTrue(resolved is ResolvedStream.Cached)

        val audio = client.cachedAudio("3135556", Quality.LOSSLESS)
        assertTrue(audio != null && audio.bytes.size > 1_000_000)
        if (audio!!.codec == "flac") {
            assertEquals(25_275_843, audio.bytes.size)
            assertEquals("fLaC", String(audio.bytes, 0, 4, Charsets.US_ASCII))
        }
    }
}
