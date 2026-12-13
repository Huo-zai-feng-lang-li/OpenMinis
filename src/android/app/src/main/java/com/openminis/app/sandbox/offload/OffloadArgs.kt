package com.openminis.app.sandbox.offload

/**
 * Tiny long-option parser shared by android-* offload handlers.
 *
 * Supports:
 *   --flag               boolean flag (returned by [hasFlag])
 *   --key value          value read by [get]
 *   --key=value          value read by [get]
 *   -k value             only when `k` is declared in [shortValueFlags]
 *   positional args      [positional]
 *
 * Short flags (`-h`) are matched literally by [hasFlag]. Single-dash options
 * are flags by default: `am`-style `-a <action>` has to be opted into with
 * [shortValueFlags], otherwise the value would silently become a positional.
 * A negative number (`--max -5`) is a value, not a flag.
 */
internal class OffloadArgs(
    argv: List<String>,
    booleanFlags: Set<String> = emptySet(),
    shortValueFlags: Set<String> = emptySet(),
) {
    val positional: List<String>
    private val flags: Set<String>
    private val values: Map<String, String>

    /** Names of the boolean flags that were present (without the dash). */
    val flagNames: Set<String> get() = flags
    /** Names of the value options that were present (without the dash). */
    val valueNames: Set<String> get() = values.keys

    init {
        // T54: every android-* command supports --compact / -q / --quiet for
        // output shaping (see OffloadOutput). Always declare these as boolean
        // flags so e.g. `--compact list` parses as flag + positional rather
        // than `--compact=list` greedy consumption. Recognized at parser level
        // so handlers that haven't been wired through OffloadOutput.formatBody
        // yet still reject the flag's value as a no-op rather than as a
        // missing-positional error.
        val effectiveBooleanFlags = booleanFlags + OffloadOutput.OUTPUT_FLAGS
        val pos = mutableListOf<String>()
        val fs = mutableSetOf<String>()
        val vs = mutableMapOf<String, String>()
        var i = 0
        while (i < argv.size) {
            val a = argv[i]
            when {
                a.startsWith("--") && a.contains('=') -> {
                    val eq = a.indexOf('=')
                    vs[a.substring(2, eq)] = a.substring(eq + 1)
                }
                a.startsWith("--") -> {
                    val key = a.substring(2)
                    val next = argv.getOrNull(i + 1)
                    // A flag is treated as boolean when (a) the caller declared
                    // it as such, or (b) the next token is missing / itself an
                    // option. Without the declared-boolean set, `--compact foo`
                    // would greedily consume `foo` as the value of `--compact`
                    // and swallow the positional.
                    if (key in effectiveBooleanFlags || next == null || isOptionToken(next)) {
                        fs.add(key)
                    } else {
                        vs[key] = next
                        i++
                    }
                }
                a.startsWith("-") && a.length > 1 -> {
                    val name = a.substring(1)
                    val next = argv.getOrNull(i + 1)
                    if (name in shortValueFlags && next != null && !isOptionToken(next)) {
                        vs[name] = next
                        i++
                    } else {
                        fs.add(name)
                    }
                }
                else -> pos.add(a)
            }
            i++
        }
        positional = pos
        flags = fs
        values = vs
    }

    fun hasFlag(vararg names: String): Boolean = names.any { it in flags }
    fun get(vararg names: String): String? = names.firstNotNullOfOrNull { values[it] }
    fun getInt(vararg names: String): Int? = get(*names)?.toIntOrNull()
    fun getLong(vararg names: String): Long? = get(*names)?.toLongOrNull()
    fun getDouble(vararg names: String): Double? = get(*names)?.toDoubleOrNull()
    fun getBool(vararg names: String): Boolean? =
        get(*names)?.lowercase()?.let { it == "true" || it == "1" || it == "yes" }
}

private fun isOptionToken(token: String): Boolean =
    token.startsWith("-") && token.length > 1 && !isNegativeNumber(token)

private fun isNegativeNumber(token: String): Boolean {
    if (token.length < 2 || token[0] != '-') return false
    val c = token[1]
    return c.isDigit() || (c == '.' && token.length > 2 && token[2].isDigit())
}
