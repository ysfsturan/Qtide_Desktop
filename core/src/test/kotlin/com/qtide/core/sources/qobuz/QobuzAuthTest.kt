package com.qtide.core.sources.qobuz

import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QobuzAuthTest {

    @Test
    fun verifyMapsUserGetToAccountInfo() {
        val http = FakeHttpClient()
        http.enqueueJson(
            200,
            """
            {"display_name":"Ada","login":"ada_login","email":"ada@example.com","country_code":"TR",
             "subscription":{"offer":"studio","label":"Studio"}}
            """.trimIndent(),
        )
        val source = SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "account-token"))

        val info = QobuzAuth.verify(source, http)!!

        assertEquals("Ada", info.displayName)
        assertEquals("Studio", info.plan)
        assertEquals("TR", info.country)
        assertNull(info.qualitySummary)
        assertEquals("Qtide Kobuz · Ada · Studio · TR", info.labelFor(Service.QOBUZ))
        val request = http.requests.single()
        assertEquals("https://www.qobuz.com/api.json/0.2/user/get?app_id=798273057", request.url)
        assertEquals("798273057", request.headers["X-App-Id"])
        assertEquals("account-token", request.headers["X-User-Auth-Token"])
        assertTrue(!request.url.contains("account-token"))
    }

    @Test
    fun verifyReadsQualityRightsFromCredentialParameters() {
        val hiresHttp = FakeHttpClient().apply {
            enqueueJson(
                200,
                """
                {"display_name":"Ada","country_code":"TR",
                 "subscription":{"offer":"studio"},
                 "credential":{"label":"streaming-studio","parameters":{
                   "label":"Studio","short_label":"Studio",
                   "hires_streaming":true,"lossless_streaming":true,"lossy_streaming":true,
                   "hires_purchases_streaming":false}}}
                """.trimIndent(),
            )
        }
        val hires = QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), hiresHttp)!!
        assertEquals("Studio", hires.plan)
        assertEquals("Hi-Res · Lossless", hires.qualitySummary)

        val losslessHttp = FakeHttpClient().apply {
            enqueueJson(
                200,
                """{"subscription":{"offer":"sublime_plus"},"credential":{"parameters":{"lossless_streaming":true,"lossy_streaming":true}}}""",
            )
        }
        val lossless = QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), losslessHttp)!!
        assertEquals("Sublime+", lossless.plan)
        assertEquals("Lossless", lossless.qualitySummary)

        val mp3Http = FakeHttpClient().apply {
            enqueueJson(
                200,
                """{"subscription":{"offer":"hifi"},"credential":{"parameters":{"lossy_streaming":true}}}""",
            )
        }
        val mp3 = QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), mp3Http)!!
        assertEquals("Hi-Fi", mp3.plan)
        assertEquals("MP3 320", mp3.qualitySummary)

        val purchasesHttp = FakeHttpClient().apply {
            enqueueJson(
                200,
                """{"credential":{"parameters":{"hires_purchases_streaming":true}}}""",
            )
        }
        val purchases = QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), purchasesHttp)!!
        assertEquals("Hi-Res", purchases.qualitySummary)
    }

    @Test
    fun readablePlanCapitalisesUnknownOfferValuesAndFallsBackToCredentialLabel() {
        assertEquals("Studio", QobuzAuth.readablePlan("studio"))
        assertEquals("Sublime+", QobuzAuth.readablePlan("sublime_plus"))
        assertEquals("New Tier", QobuzAuth.readablePlan("new_tier"))
        assertNull(QobuzAuth.readablePlan(" "))
        assertNull(QobuzAuth.qualitySummaryOf(null))

        val http = FakeHttpClient().apply {
            enqueueJson(200, """{"display_name":"Ada","credential":{"label":"streaming-studio"}}""")
        }
        val info = QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), http)!!
        assertEquals("streaming-studio", info.plan)
        assertNull(info.qualitySummary)
    }

    @Test
    fun verifyFallsBackToLoginThenMaskedEmailAndOfferThenLabel() {
        val emailHttp = FakeHttpClient().apply {
            enqueueJson(200, """{"email":"jane@example.com","subscription":{"label":"Sublime"}}""")
        }
        val emailInfo = QobuzAuth.verify(
            SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")),
            emailHttp,
        )!!
        assertEquals("j***@example.com", emailInfo.displayName)
        assertEquals("Sublime", emailInfo.plan)
        assertEquals("US", emailInfo.country)

        val loginHttp = FakeHttpClient().apply { enqueueJson(200, """{"login":"bob"}""") }
        val loginInfo = QobuzAuth.verify(
            SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")),
            loginHttp,
        )!!
        assertEquals("bob", loginInfo.displayName)
        assertNull(loginInfo.plan)
        assertEquals("US", loginInfo.country)

        val blankHttp = FakeHttpClient().apply {
            enqueueJson(200, """{"display_name":"  ","email":"","subscription":{"offer":"","label":" "}}""")
        }
        val blankInfo = QobuzAuth.verify(
            SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")),
            blankHttp,
        )!!
        assertNull(blankInfo.displayName)
        assertNull(blankInfo.plan)
    }

    @Test
    fun verifyRejectsMissingTokenAndRefusedRequest() {
        val untouched = FakeHttpClient()
        assertNull(QobuzAuth.verify(SecretSource.EMPTY, untouched))
        assertNull(QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to " ")), untouched))
        assertTrue(untouched.requests.isEmpty())

        val refused = FakeHttpClient().apply { enqueue(401, "unauthorized") }
        assertNull(QobuzAuth.verify(SecretSource.of(mapOf(SecretSource.QOBUZ_USER_TOKEN to "t")), refused))
    }

    @Test
    fun verifyUsesCustomAppPairAndClientVerifyDelegates() {
        val http = FakeHttpClient()
        http.enqueueJson(200, """{"display_name":"Ada","country_code":"DE"}""")
        val source = SecretSource.of(
            mapOf(
                SecretSource.QOBUZ_USER_TOKEN to "token",
                SecretSource.QOBUZ_APP_PAIR to "myid:mysecret",
            ),
        )

        val info = QobuzClient(SecretSource.EMPTY, http).verify(source)!!

        assertEquals("Ada", info.displayName)
        val request = http.requests.single()
        assertEquals("https://www.qobuz.com/api.json/0.2/user/get?app_id=myid", request.url)
        assertEquals("myid", request.headers["X-App-Id"])
        assertEquals("token", request.headers["X-User-Auth-Token"])
        assertTrue(!request.url.contains("mysecret"))
        assertTrue(request.headers.values.none { it.contains("mysecret") })
    }

    @Test
    fun parseAppPairHandlesDefaultsAndPartialPairs() {
        val default = QobuzAuth.parseAppPair(null)
        assertEquals(QobuzAuth.APP_ID, default.appId)
        assertEquals(QobuzAuth.SECRETS, default.secrets)

        assertEquals(QobuzAuth.APP_ID, QobuzAuth.parseAppPair("  ").appId)
        assertEquals(QobuzAuth.SECRETS, QobuzAuth.parseAppPair("  ").secrets)

        val idOnly = QobuzAuth.parseAppPair("myid")
        assertEquals("myid", idOnly.appId)
        assertEquals(QobuzAuth.SECRETS, idOnly.secrets)

        val secretOnly = QobuzAuth.parseAppPair(":mysecret")
        assertEquals(QobuzAuth.APP_ID, secretOnly.appId)
        assertEquals(listOf("mysecret"), secretOnly.secrets)

        val both = QobuzAuth.parseAppPair(" myid : mysecret ")
        assertEquals("myid", both.appId)
        assertEquals(listOf("mysecret"), both.secrets)
    }
}
