package com.qtide.core.server

import org.junit.Assert.assertEquals
import org.junit.Test

class RangeTest {

    private fun check(header: String?, size: Long, expected: RangeResult) {
        assertEquals("header=$header size=$size", expected, RangeParser.parse(header, size))
    }

    @Test
    fun table() {
        check(null, 1000, RangeResult.None)
        check("bytes=0-99", 1000, RangeResult.Partial(0, 99))
        check("bytes=0-", 1000, RangeResult.Partial(0, 999))
        check("bytes=900-", 1000, RangeResult.Partial(900, 999))
        check("bytes=-100", 1000, RangeResult.Partial(900, 999))
        check("bytes=-5000", 1000, RangeResult.Partial(0, 999))
        check("bytes=0-99999", 1000, RangeResult.Partial(0, 999))
        check("bytes=1000-", 1000, RangeResult.NotSatisfiable)
        check("bytes=500-100", 1000, RangeResult.NotSatisfiable)
        check("bytes=abc-def", 1000, RangeResult.None)
        check("items=0-1", 1000, RangeResult.None)
        check("bytes=0-1,4-5", 1000, RangeResult.Partial(0, 1))
        check("bytes=0-99", 0, RangeResult.NotSatisfiable)
        check("bytes=0-", 0, RangeResult.NotSatisfiable)
        check("bytes=-100", 0, RangeResult.NotSatisfiable)
        check("bytes=0-0", 1, RangeResult.Partial(0, 0))
        check("bytes=-1", 1, RangeResult.Partial(0, 0))
        check("bytes=5-4", 1000, RangeResult.NotSatisfiable)
        check("bytes=--5", 1000, RangeResult.None)
        check("bytes=-", 1000, RangeResult.None)
        check("bytes=10-20", 21, RangeResult.Partial(10, 20))
        check("bytes=20-20", 21, RangeResult.Partial(20, 20))
        check("bytes=21-21", 21, RangeResult.NotSatisfiable)
        check("bytes=-100", 100_000_000_000L, RangeResult.Partial(100_000_000_000L - 100, 99_999_999_999L))
    }

    @Test
    fun partialLength() {
        val p = RangeResult.Partial(0, 99)
        assertEquals(100, p.length)
    }
}
