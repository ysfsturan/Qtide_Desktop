package com.qtide.core.sources.qobuz

import org.junit.Assert.assertEquals
import org.junit.Test

class QobuzSignTest {

    @Test
    fun signatureMatchesKnownVector() {
        assertEquals(
            "trackgetFileUrlformat_id27intentstreamtrack_id1234561700000000",
            QobuzSign.message(27, "123456", 1_700_000_000L),
        )
        assertEquals(
            "69fed27e27f175dcdf87ee7739727f1e",
            QobuzSign.signature("secret", 27, "123456", 1_700_000_000L),
        )
    }

    @Test
    fun defaultSecretAndCdFormatVector() {
        assertEquals(
            "e35cec1fcf5beb4aefbbd589bd2f9afc",
            QobuzSign.signature(QobuzAuth.SECRETS.single(), 6, "9876543210", 1_700_000_000L),
        )
    }
}
