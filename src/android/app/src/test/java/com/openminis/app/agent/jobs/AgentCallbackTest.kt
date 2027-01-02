package com.openminis.app.agent.jobs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [T-p2-agent-callback] The envelope must round-trip and match the iOS shape byte for byte. */
class AgentCallbackTest {
    @Test
    fun `finished envelope serialises in the iOS shape and parses back`() {
        val cb = AgentCallback(
            kind = AgentCallback.Kind.FINISHED, jobId = "ab12cd34", childSessionId = "S1", title = "Survey \"repo\" <tests>",
            status = "done", tier = "primary", elapsed = "1m02s", summary = "tools browser_use×2 · turns 4 · tokens in 12k / out 2k",
            body = "# Report\nline & more",
        )
        val xml = cb.xml
        assertTrue(xml.startsWith("<agent_callback kind=\"finished\" job=\"ab12cd34\" session=\"S1\" title=\"Survey &quot;repo&quot; &lt;tests&gt;\" status=\"done\" model=\"primary\" elapsed=\"1m02s\">"))
        assertTrue(xml.contains("<summary>tools browser_use×2 · turns 4 · tokens in 12k / out 2k</summary>"))
        assertTrue(xml.contains("<result>\n# Report\nline & more\n</result>\n</agent_callback>"))
        assertTrue(AgentCallback.isCallbackText(xml))
        val back = AgentCallback.parse(xml)!!
        assertEquals(cb.copy(), back)
        assertEquals(62, back.elapsedSeconds)
    }

    @Test
    fun `progress envelope uses last_message and carries tool attributes`() {
        val cb = AgentCallback(AgentCallback.Kind.PROGRESS, "J", "S", "t", "running", "sub", "45s", tool = "shell_execute", activity = "ls -la", turn = 3, summary = null, body = "so far")
        val xml = cb.xml
        assertTrue(xml.contains("tool=\"shell_execute\" activity=\"ls -la\" turn=\"3\">"))
        assertTrue(xml.contains("<last_message>\nso far\n</last_message>"))
        val back = AgentCallback.parse(xml)!!
        assertEquals("shell_execute", back.tool); assertEquals(3, back.turn); assertEquals("so far", back.body); assertEquals(45, back.elapsedSeconds)
    }

    @Test
    fun `plain text and malformed envelopes are not callbacks`() {
        assertFalse(AgentCallback.isCallbackText("hello <agent_callback"))
        assertNull(AgentCallback.parse("<agent_callback kind=\"nope\" job=\"x\">body</agent_callback>"))
        assertNull(AgentCallback.parse("<agent_callback>no attrs</agent_callback>"))
    }

    @Test
    fun `preview line reads Agent result · title · status`() {
        val cb = AgentCallback.parse(AgentCallback(AgentCallback.Kind.FINISHED, "J", null, "Deep research", "timeout", body = "x").xml)!!
        assertEquals("Agent result · Deep research · timeout", AgentCallbackLabels.previewLine(cb))
    }

    @Test
    fun `split confines parsing to the envelope even when both texts quote closing tags`() {
        val cb = AgentCallback(AgentCallback.Kind.FINISHED, "J", "S", "title", "done",
            body = "Example: </agent_callback> and </result> in markdown")
        val user = "    <result>user example</result>\n</agent_callback>\n\nnext paragraph  "
        val prefix = AgentCallback.splitLeading(cb.xml + "\n\n" + user)!!
        assertEquals(cb.xml, prefix.envelopes.single().xml)
        assertEquals(cb, prefix.envelopes.single().callback)
        assertEquals(user, prefix.remainder)
    }

    @Test
    fun `consume consecutive callbacks only until the first user text`() {
        val warning = AgentCallback(AgentCallback.Kind.EXPIRING, "A", null, "timer", "running",
            body = "still working", timeLeft = "45s", options = "extend <A> or wait")
        val stop = AgentCallback(AgentCallback.Kind.INTERRUPTED, "B", null, "report", "interrupted", body = "stopped")
        val user = "please explain this example:\n\n${stop.xml}"
        val prefix = AgentCallback.splitLeading("${warning.xml}\n\n${stop.xml}\n\n$user")!!
        assertEquals(listOf(warning, stop), prefix.envelopes.map { it.callback })
        assertEquals(user, prefix.remainder)
    }

    @Test
    fun `a compact callback keeps literal reminders and incomplete tags in the suffix`() {
        val xml = """<agent_callback kind="progress" job="J">working</agent_callback>"""
        val user = "<system-reminder>example</system-reminder>\n\n<agent_callback>"
        val prefix = AgentCallback.splitLeading("$xml\n\n$user")!!
        assertEquals("working", prefix.envelopes.single().callback.body)
        assertEquals(user, prefix.remainder)
        assertEquals("", AgentCallback.splitLeading(xml)!!.remainder)
        val incomplete = xml.removeSuffix("</agent_callback>")
        assertEquals(incomplete, AgentCallback.splitLeading("$xml\n\n$incomplete")!!.remainder)
    }

    @Test
    fun `raw markdown examples never supply the queue boundary`() {
        val report = AgentCallback(AgentCallback.Kind.FINISHED, "J", null, "report", "done", body = "")
        val warning = report.copy(kind = AgentCallback.Kind.EXPIRING, status = "running", options = "wait <45s>")
        for (cb in listOf(
            report.copy(body = "defer: `</result></agent_callback>` then continue"),
            report.copy(body = "example:\n\n<agent_callback kind=\"finished\" job=\"example\">\n\nnot a new prompt"),
            report.copy(body = "quoted lines:\n</result>\n</agent_callback>\nmore report"),
            report.copy(body = "nested example:\n${report.copy(body = "sample").xml}\n\nend of report"),
            report.copy(body = "nested example:\n\n${report.copy(body = "sample").xml}\nend of report"),
            warning.copy(body = "literal </last_message></agent_callback>\n\n<agent_callback example"),
        )) {
            val alone = AgentCallback.splitLeading(cb.xml)!!
            assertEquals(cb, alone.envelopes.single().callback)
            assertEquals("", alone.remainder)
            val mixed = AgentCallback.splitLeading("${cb.xml}\n\n  my question")!!
            assertEquals(cb.xml, mixed.envelopes.single().xml)
            assertEquals("  my question", mixed.remainder)
        }
    }

    @Test
    fun `a complete first footer wins over every matching example in a user prompt`() {
        val first = AgentCallback(AgentCallback.Kind.FINISHED, "A", null, "report", "done", body = "result")
        val footer = "</result>\n</agent_callback>"
        for (question in listOf(
            "explain this:\n$footer",
            "  explain:\n$footer\n\nnext paragraph\n$footer\n\n  ",
            "quoted:\n$footer\n\n${first.copy(jobId = "B").xml}",
        )) {
            val prefix = AgentCallback.splitLeading("${first.xml}\n\n$question")!!
            assertEquals(first, prefix.envelopes.single().callback)
            assertEquals(question, prefix.remainder)
        }
        // The same bytes can be a footer example inside a report. With no stored
        // boundaries, show the ambiguous suffix rather than swallowing user text.
        val ambiguous = first.copy(body = "result\n$footer\n\nmore report")
        val split = AgentCallback.splitLeading(ambiguous.xml)!!
        assertEquals(first.xml, split.envelopes.single().xml)
        assertEquals("more report\n$footer", split.remainder)
    }

    @Test
    fun `single programmatic frame ignores footer-looking markup inside its body`() {
        val text = """<agent_callback kind="finished" job="J" title="t" status="done">
<result>
A<summary>x</summary>
</result>
</agent_callback>

B
</result>
</agent_callback>"""
        val prefix = AgentCallback.splitLeading(text, singleReport = true)!!
        assertEquals(text, prefix.envelopes.single().xml)
        assertEquals("", prefix.remainder)
        assertEquals("J", prefix.envelopes.single().callback.jobId)
    }

    @Test
    fun `a close without a queue separator is not permission to split`() {
        val report = AgentCallback(AgentCallback.Kind.FINISHED, "J", null, "t", "done", body = "answer")
        assertNull(AgentCallback.splitLeading("  ${report.xml}"))
        assertNull(AgentCallback.splitLeading(report.xml.replace("\n</result>", "inline</result>")))
        assertNull(AgentCallback.splitLeading(report.xml.replace("\n</agent_callback>", " </agent_callback>")))
        assertNull(AgentCallback.splitLeading("${report.xml}not queued"))
        assertNull(AgentCallback.splitLeading("${report.xml}\nonly one newline"))
        val broken = report.xml.substringBefore("</result>")
        assertNull(AgentCallback.splitLeading("$broken\n\n${report.xml}"))
    }

    @Test
    fun `do not split ordinary text or incomplete and invalid callback prefixes`() {
        val xml = AgentCallback(AgentCallback.Kind.FINISHED, "J", null, "t", "done", body = "r").xml
        val truncated = xml.removeSuffix("</agent_callback>")
        for (text in listOf(
            "look at $xml", "<agent_callback>bare</agent_callback>",
            """<agent_callback kind="progress">x</agent_callback> please explain""",
            """<agent_callback kind="finished" job="J"</agent_callback>""",
            """<agent_callback kind="finished" job="">x</agent_callback>""",
            """<agent_callback kind="unknown" job="J">x</agent_callback>""",
            truncated, "$truncated\n\n$xml", xml.replace("</result>", ""),
        )) assertNull(text, AgentCallback.splitLeading(text))
    }
}
