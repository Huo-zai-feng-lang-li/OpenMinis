package com.openminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Test

class NetstatsParserTest {

    @Test
    fun parsesCountersFromFollowingLines() {
        val dump = """
            Detailed stats:
              uid=10477 set=DEFAULT tag=0x0
                rxBytes=12345
                txBytes=6789
              uid=10478 set=DEFAULT tag=0x0
                rxBytes=1
                txBytes=2
        """.trimIndent()
        assertEquals(12345L to 6789L, NetstatsParser.parse(dump, 10477))
    }

    @Test
    fun sumsEveryBlockForTheSameUid() {
        val dump = """
              uid=10477 set=DEFAULT
                rxBytes=100
                txBytes=200
              uid=10478 set=DEFAULT
                rxBytes=999
                txBytes=999
              uid=10477 set=FOREGROUND
                rx_bytes=11
                tx_bytes=22
        """.trimIndent()
        assertEquals(111L to 222L, NetstatsParser.parse(dump, 10477))
    }

    @Test
    fun acceptsLegacyShortNamesAndSameLineCounters() {
        val dump = "  uid=1000 rb=7 tb=8\n  uid=2000 rb=70 tb=80"
        assertEquals(7L to 8L, NetstatsParser.parse(dump, 1000))
    }

    @Test
    fun devXtMinusOneBlockIsNotAttributedToPreviousUid() {
        val dump = """
              uid=10477 set=DEFAULT
                rxBytes=100
                txBytes=200
              uid=-1 set=Dev
                rb=999
                tb=999
              uid=10478 set=DEFAULT
                rxBytes=7
                txBytes=8
        """.trimIndent()
        assertEquals(100L to 200L, NetstatsParser.parse(dump, 10477))
    }

    @Test
    fun parsesRealUidAgainAfterNegativeBlock() {
        val dump = """
              uid=-1 set=Dev
                rb=999
                tb=999
              uid=10477 set=DEFAULT
                rxBytes=7
                txBytes=8
        """.trimIndent()
        assertEquals(7L to 8L, NetstatsParser.parse(dump, 10477))
    }

    @Test
    fun unknownOrInvalidUidIsZero() {
        assertEquals(0L to 0L, NetstatsParser.parse("uid=10477 rxBytes=1 txBytes=2", 99999))
        assertEquals(0L to 0L, NetstatsParser.parse("uid=10477 rxBytes=1 txBytes=2", 0))
    }
}
