package com.qtide.core.server

import com.qtide.core.auth.BitChordAddonAuth
import com.qtide.core.auth.BitChordSigner
import com.qtide.core.auth.FakeJwksHttp
import com.qtide.core.auth.jwtPayload
import com.qtide.core.dummy.DummyBackend
import com.qtide.core.model.Service
import com.qtide.core.util.QtideJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Plan 07 §1.14: the BitChord auth gate covers exactly `/bc/<svc>/search` and
 * `/bc/<svc>/stream`. `/bc/<svc>/manifest.json`, `/audio/<token>` and every Mochy route
 * stay open, and the flag can be flipped live from Settings without recreating the router.
 */
class RouterAuthScopeTest {

    private val pathKey = "0123456789abcdef0123456789abcdef"
    private val now = AtomicLong(1_700_000_000_000L)
    private val signer = BitChordSigner(now.get())
    private val p256Jwk = com.qtide.core.auth.BitChordTestCrypto.p256Jwk(signer.p256.public)

    private inner class Harness(
        private val staticFlag: Boolean? = null,
        private val liveFlag: AtomicBoolean? = null,
    ) {
        val jwks = FakeJwksHttp()
        val auth = BitChordAddonAuth(jwks, clock = { now.get() })
        private val dir: File = Files.createTempDirectory("qtide-auth-scope-test").toFile()
        private val tokens = TokenManager(clock = { now.get() })
        private val jobs = DownloadJobs()
        private val server: LoopbackHttpServer
        val port: Int

        init {
            lateinit var routerRef: Router
            server = LoopbackHttpServer(port = 0, handler = { req -> routerRef.handle(req) })
            server.start()
            port = server.actualPort
            val backends = Service.entries.associateWith { DummyBackend(it) }
            routerRef = Router(
                pathKey = pathKey,
                port = port,
                backends = { backends[it] },
                tokens = tokens,
                cache = AudioCache(dir, maxBytes = 50L * 1024 * 1024, maxFiles = 10, protectRecentMs = 0, clock = { now.get() }),
                jobs = jobs,
                jobAwaitMs = 5000,
                bitchordAuthEnabled = staticFlag ?: false,
                version = "0.1.0",
                bitChordAuthVerifier = { req -> auth.verify(req) },
                bitchordAuthEnabledLive = liveFlag?.let { flag -> { flag.get() } },
            )
            jwks.enqueueJson(signer.jwks())
        }

        fun get(target: String, headers: Map<String, String> = emptyMap()) =
            TestHttp.request(port, "GET", target, headers)

        fun head(target: String, headers: Map<String, String> = emptyMap()) =
            TestHttp.request(port, "HEAD", target, headers)

        fun signedHeaders(): Map<String, String> {
            val token = signer.token(payload = jwtPayload(now.get(), cnfJwk = p256Jwk))
            val proof = signer.proof(token, host = "127.0.0.1", timestamp = now.get())
            return mapOf("X-BitChord-Token" to token, "X-BitChord-Proof" to proof)
        }

        fun close() {
            server.stop()
            jobs.shutdownNow()
            dir.deleteRecursively()
        }
    }

    private fun json(r: RawResponse): JsonObject = QtideJson.parseToJsonElement(r.text()).jsonObject

    @Test
    fun enabledFlagGatesOnlyBitChordSearchAndStream() {
        val h = Harness(staticFlag = true)
        try {
            // /bc search without headers → 401 missing with the BitChord challenge.
            val denied = h.get("/$pathKey/bc/deezer/search?q=test")
            assertEquals(401, denied.status)
            assertEquals("bitchord_auth", json(denied)["error"]!!.jsonPrimitive.content)
            assertEquals("missing", json(denied)["code"]!!.jsonPrimitive.content)
            assertEquals("no-store", denied.header("cache-control"))
            assertTrue(denied.header("www-authenticate")!!.startsWith("BitChord realm=\"bitchord-addons\", error=\"missing\""))
            assertTrue(denied.header("content-type")!!.startsWith("application/json"))

            // /bc stream without headers → 401 too.
            val streamDenied = h.get("/$pathKey/bc/deezer/stream/dummy-1?quality=lossless")
            assertEquals(401, streamDenied.status)
            assertEquals("missing", json(streamDenied)["code"]!!.jsonPrimitive.content)

            // /bc manifest stays public and advertises bitchordAuth: true.
            val bcManifest = h.get("/$pathKey/bc/deezer/manifest.json")
            assertEquals(200, bcManifest.status)
            assertTrue(json(bcManifest)["bitchordAuth"]!!.jsonPrimitive.boolean)

            // Mochy manifest and routes are untouched (no auth, no bitchordAuth field).
            val mochyManifest = h.get("/$pathKey/deezer/manifest.json")
            assertEquals(200, mochyManifest.status)
            assertNull(json(mochyManifest)["bitchordAuth"])

            val mochySearch = h.get("/$pathKey/deezer/search?q=test&quality=lossless")
            assertEquals(200, mochySearch.status)
            assertTrue(json(mochySearch)["tracks"]!!.let { it is kotlinx.serialization.json.JsonArray } )

            // Mochy stream + media route without any auth headers: 200 and Range 206.
            val mochyStream = h.get("/$pathKey/deezer/stream/dummy-1?quality=lossless")
            assertEquals(200, mochyStream.status)
            val mochyUrl = json(mochyStream)["url"]!!.jsonPrimitive.content
            val mochyToken = mochyUrl.substringAfter("/audio/")
            val range = h.get("/$pathKey/audio/$mochyToken", mapOf("Range" to "bytes=0-99"))
            assertEquals(206, range.status)
            assertEquals(100, range.body.size)
            assertEquals(200, h.get("/$pathKey/audio/$mochyToken").status)

            // /bc search with valid headers → 200; /bc stream + its media route also work.
            val okSearch = h.get("/$pathKey/bc/deezer/search?q=test&quality=lossless", h.signedHeaders())
            assertEquals(200, okSearch.status)
            val bcStream = h.get("/$pathKey/bc/deezer/stream/dummy-1?quality=lossless", h.signedHeaders())
            assertEquals(200, bcStream.status)
            val bcToken = json(bcStream)["url"]!!.jsonPrimitive.content.substringAfter("/audio/")
            assertEquals(206, h.get("/$pathKey/audio/$bcToken", mapOf("Range" to "bytes=0-99")).status)
            assertEquals(200, h.get("/$pathKey/audio/$bcToken").status)

            // A bad header pair only affects /bc; Mochy keeps working.
            val badHeaders = mapOf("X-BitChord-Token" to "x.y.z", "X-BitChord-Proof" to "v1.0.x")
            val badBc = h.get("/$pathKey/bc/deezer/search?q=test", badHeaders)
            assertEquals(401, badBc.status)
            assertEquals("invalid_token", json(badBc)["code"]!!.jsonPrimitive.content)
            assertEquals(200, h.get("/$pathKey/deezer/search?q=test").status)
        } finally {
            h.close()
        }
    }

    @Test
    fun disabledFlagLeavesBitChordOpenAndDoesNotTouchJwks() {
        val h = Harness(staticFlag = false)
        try {
            val search = h.get("/$pathKey/bc/deezer/search?q=test&quality=lossless")
            assertEquals(200, search.status)
            val manifest = h.get("/$pathKey/bc/deezer/manifest.json")
            assertEquals(200, manifest.status)
            assertFalse(json(manifest)["bitchordAuth"]!!.jsonPrimitive.boolean)
            assertEquals(200, h.get("/$pathKey/bc/deezer/stream/dummy-1?quality=lossless").status)
            assertTrue("JWKS must not be fetched while the flag is off", h.jwks.urls.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun liveFlagFromSettingsAppliesWithoutRestart() {
        val flag = AtomicBoolean(false)
        val h = Harness(liveFlag = flag)
        try {
            assertEquals(200, h.get("/$pathKey/bc/deezer/search?q=test&quality=lossless").status)
            assertFalse(json(h.get("/$pathKey/bc/deezer/manifest.json"))["bitchordAuth"]!!.jsonPrimitive.boolean)

            flag.set(true)
            assertEquals(401, h.get("/$pathKey/bc/deezer/search?q=test").status)
            assertTrue(json(h.get("/$pathKey/bc/deezer/manifest.json"))["bitchordAuth"]!!.jsonPrimitive.boolean)
            assertEquals(200, h.get("/$pathKey/deezer/search?q=test").status)

            flag.set(false)
            assertEquals(200, h.get("/$pathKey/bc/deezer/search?q=test&quality=lossless").status)
            assertFalse(json(h.get("/$pathKey/bc/deezer/manifest.json"))["bitchordAuth"]!!.jsonPrimitive.boolean)
        } finally {
            h.close()
        }
    }

    @Test
    fun headRequestOnBitChordSearchIsGatedToo() {
        val h = Harness(staticFlag = true)
        try {
            val denied = h.head("/$pathKey/bc/deezer/search?q=test")
            assertEquals(401, denied.status)
        } finally {
            h.close()
        }
    }
}
