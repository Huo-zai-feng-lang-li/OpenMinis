package com.openminis.app.sandbox.offload

/**
 * Parses the per-UID byte counters out of `dumpsys netstats detail`.
 *
 * Android 14+ prints a UID header and the counters on FOLLOWING, indented
 * lines; the old line-local parser therefore returned 0 for every package
 * even though the dump had the data. Keep this pure so it is unit-testable
 * without Shizuku or a device.
 */
internal object NetstatsParser {

    // Include the negative `uid=-1` Dev/Xt header. It must switch the current
    // UID too; otherwise its `rb`/`tb` counters are attributed to the previous
    // real UID and inflate that package's traffic.
    private val UID = Regex("""\buid=(-?\d+)\b""")
    private val RX = Regex("""\b(?:rb|rxBytes|rx_bytes|rx)=(\d+)""", RegexOption.IGNORE_CASE)
    private val TX = Regex("""\b(?:tb|txBytes|tx_bytes|tx)=(\d+)""", RegexOption.IGNORE_CASE)

    fun parse(dump: String, uid: Int): Pair<Long, Long> {
        if (uid <= 0) return 0L to 0L
        var currentUid: Int? = null
        var rx = 0L
        var tx = 0L
        for (line in dump.lineSequence()) {
            UID.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { currentUid = it }
            if (currentUid != uid) continue
            RX.findAll(line).forEach { rx += it.groupValues[1].toLongOrNull() ?: 0L }
            TX.findAll(line).forEach { tx += it.groupValues[1].toLongOrNull() ?: 0L }
        }
        return rx to tx
    }
}
