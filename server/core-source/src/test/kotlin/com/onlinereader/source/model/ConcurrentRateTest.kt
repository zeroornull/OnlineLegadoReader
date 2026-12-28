package com.onlinereader.source.model

import com.onlinereader.source.subscription.SourceSubscriptionParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConcurrentRateTest {
    @Test
    fun `parses single interval and ratio concurrentRate forms with clamping`() {
        assertEquals(ConcurrentRateSpec(minIntervalMs = 1_000L, burstCapacity = 1), parseConcurrentRate("1000"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 1_000L, burstCapacity = 1), parseConcurrentRate("  1000  "))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 500L, burstCapacity = 2), parseConcurrentRate("2/1000"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 500L, burstCapacity = 3), parseConcurrentRate(" 3 / 1500 "))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 100L, burstCapacity = 8), parseConcurrentRate("10/1000"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 1L, burstCapacity = 2), parseConcurrentRate("2/1"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 60_000L, burstCapacity = 1), parseConcurrentRate("999999"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 60_000L, burstCapacity = 1), parseConcurrentRate("1/999999"))
        assertEquals(ConcurrentRateSpec(minIntervalMs = 60_000L, burstCapacity = 2), parseConcurrentRate("2/999999"))
    }

    @Test
    fun `returns null for blank zero negative malformed and overflowing values`() {
        val invalidInputs = listOf(
            null,
            "",
            "   ",
            "0",
            "000",
            "-100",
            "abc",
            "0/1000",
            "2/0",
            "-5/1000",
            "5/-1000",
            "+2/1000",
            "2.5/1000",
            "1000.5",
            "1/2/3",
            "2/",
            "/1000",
            "99999999999999999999999",
            "99999999999999999999999/1000",
            "2/99999999999999999999999",
        )
        for (raw in invalidInputs) {
            assertNull(parseConcurrentRate(raw), "Expected null for concurrentRate='$raw'")
        }
    }

    @Test
    fun `validates ConcurrentRateSpec constructor bounds`() {
        assertFailsWith<IllegalArgumentException> { ConcurrentRateSpec(minIntervalMs = 0L, burstCapacity = 1) }
        assertFailsWith<IllegalArgumentException> { ConcurrentRateSpec(minIntervalMs = 60_001L, burstCapacity = 1) }
        assertFailsWith<IllegalArgumentException> { ConcurrentRateSpec(minIntervalMs = 100L, burstCapacity = 0) }
        assertFailsWith<IllegalArgumentException> { ConcurrentRateSpec(minIntervalMs = 100L, burstCapacity = 9) }
    }

    @Test
    fun `parses JSON numeric string null and malformed concurrentRate without crashing import`() {
        val numericJson = """{"bookSourceUrl":"https://num.test","bookSourceName":"Num","concurrentRate":1000}"""
        val stringJson = """{"bookSourceUrl":"https://num.test","bookSourceName":"Num","concurrentRate":"1000"}"""
        val ratioJson = """{"bookSourceUrl":"https://ratio.test","bookSourceName":"Ratio","concurrentRate":"2/1000"}"""
        val nullJson = """{"bookSourceUrl":"https://null.test","bookSourceName":"Null","concurrentRate":null}"""
        val missingJson = """{"bookSourceUrl":"https://miss.test","bookSourceName":"Miss"}"""
        val invalidObjJson = """{"bookSourceUrl":"https://obj.test","bookSourceName":"Obj","concurrentRate":{"bad":1}}"""
        val invalidBoolJson = """{"bookSourceUrl":"https://bool.test","bookSourceName":"Bool","concurrentRate":true}"""
        val invalidArrJson = """{"bookSourceUrl":"https://arr.test","bookSourceName":"Arr","concurrentRate":[1,2]}"""
        val invalidTextJson = """{"bookSourceUrl":"https://bad.test","bookSourceName":"Bad","concurrentRate":"abc"}"""
        val zeroNumJson = """{"bookSourceUrl":"https://zero.test","bookSourceName":"Zero","concurrentRate":0}"""

        val fromNum = BookSourceParser.parseSingle(numericJson)
        val fromStr = BookSourceParser.parseSingle(stringJson)
        assertEquals("1000", fromNum.concurrentRate)
        assertEquals("1000", fromStr.concurrentRate)
        assertEquals(ConcurrentRateSpec(minIntervalMs = 1_000L, burstCapacity = 1), fromNum.concurrentRateSpec)
        assertEquals(fromStr.computeHash(), fromNum.computeHash())

        val fromRatio = BookSourceParser.parseSingle(ratioJson)
        assertEquals("2/1000", fromRatio.concurrentRate)
        assertEquals(ConcurrentRateSpec(minIntervalMs = 500L, burstCapacity = 2), fromRatio.concurrentRateSpec)

        assertNull(BookSourceParser.parseSingle(nullJson).concurrentRate)
        assertNull(BookSourceParser.parseSingle(missingJson).concurrentRate)
        assertNull(BookSourceParser.parseSingle(invalidObjJson).concurrentRate)
        assertNull(BookSourceParser.parseSingle(invalidBoolJson).concurrentRate)
        assertNull(BookSourceParser.parseSingle(invalidArrJson).concurrentRate)

        val fromBadText = BookSourceParser.parseSingle(invalidTextJson)
        assertEquals("abc", fromBadText.concurrentRate)
        assertNull(fromBadText.concurrentRateSpec)

        val fromZero = BookSourceParser.parseSingle(zeroNumJson)
        assertEquals("0", fromZero.concurrentRate)
        assertNull(fromZero.concurrentRateSpec)

        val subResult = SourceSubscriptionParser.parse(
            "[$numericJson,$ratioJson,$invalidObjJson,$invalidBoolJson,$invalidArrJson]",
        )
        assertEquals(0, subResult.invalidCount)
        assertEquals(5, subResult.sources.size)
        assertEquals("1000", subResult.sources.first { it.bookSourceUrl == "https://num.test" }.concurrentRate)
        assertEquals("2/1000", subResult.sources.first { it.bookSourceUrl == "https://ratio.test" }.concurrentRate)
    }
}
