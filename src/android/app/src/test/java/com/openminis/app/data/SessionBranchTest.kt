package com.openminis.app.data

import androidx.room.Room
import com.openminis.app.agent.userask.UserAskAnsweredStall
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.ui.chat.ChatMessage
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SessionBranchTest {
    @get:Rule val files = TemporaryFolder()
    private lateinit var db: AppDatabase
    private lateinit var repo: ChatRepository
    private lateinit var manager: SessionForkManager

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        repo = ChatRepository(db.chatDao())
        manager = SessionForkManager(repo, filesDir = files.root)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val question = "user" to """[{"type":"text","value":"question"}]"""
    private val answer = "assistant" to """[{"type":"text","value":"answer"}]"""
    private val next = "user" to """[{"type":"text","value":"next"}]"""

    private fun text(value: String) = """{"type":"text","value":${JSONObject.quote(value)}}"""
    private fun user(vararg parts: String) = "user" to parts.joinToString(prefix = "[", postfix = "]")

    private fun calls(vararg ids: String) = "assistant" to ids.joinToString(prefix = "[", postfix = "]") {
        """{"type":"toolUse","value":{"toolUseId":"$it","name":"shell","input":"{}"}}"""
    }

    private fun results(vararg ids: String) = "user" to ids.joinToString(prefix = "[", postfix = "]") {
        """{"type":"toolResult","value":{"toolUseId":"$it","name":"shell","output":"ok","success":true}}"""
    }

    private suspend fun assertBranch(
        through: Int,
        expected: List<Pair<String, String>>,
        following: List<Pair<String, String>> = emptyList(),
    ) {
        val id = repo.createSession(modelId = "m", title = "source").id
        for ((role, parts) in expected + following) repo.appendMessage(id, role, parts)
        val source = repo.getSession(id)
        val original = repo.loadMessages(id)

        val branch = requireNotNull(manager.branchSession(id, original[through].id, "branch"))
        assertNotEquals(id, branch)
        assertEquals(expected, repo.loadMessages(branch).map { it.role to it.partsJson })
        assertEquals(source, repo.getSession(id))
        assertEquals(original, repo.loadMessages(id))
    }

    @Test
    fun `branch from a prompt includes its reply but not the next turn`() = runBlocking {
        assertBranch(through = 0, expected = listOf(question, answer), following = listOf(next, answer))
    }

    @Test
    fun `branch at a tool call keeps the result and final answer even at end of history`() = runBlocking {
        assertBranch(through = 1, expected = listOf(question, calls("a"), results("a"), answer))
    }

    @Test
    fun `branch preserves earlier turns and all consecutive tool batches`() = runBlocking {
        assertBranch(
            through = 3,
            expected = listOf(question, answer, next, calls("a", "b"), results("a", "b"), calls("c"), results("c"), answer),
            following = listOf(question, answer),
        )
    }

    @Test
    fun `an image without text starts the next turn`() = runBlocking {
        val image = "user" to """[{"type":"mediaRef","value":{"id":"p","relativePath":"p.png","mimeType":"image/png"}}]"""
        assertBranch(
            through = 0,
            expected = listOf(question, calls("a"), results("a"), answer),
            following = listOf(image, answer),
        )
    }

    @Test
    fun `branch at a stopped answer keeps its resume row and continued reply`() = runBlocking {
        val stopped = text("<system-reminder>The user stopped this response. Content may be incomplete.</system-reminder>")
        val partial = "assistant" to "[${text("partial")},$stopped]"
        val resume = user(text(
            "<system-reminder>The user stopped the previous response but now wants to continue. " +
                "Pick up exactly where you left off.</system-reminder>",
        ))
        assertBranch(
            through = 1,
            expected = listOf(question, partial, resume, answer),
            following = listOf(next, answer),
        )
    }

    @Test
    fun `scheduled user ask and subagent nudges stay in the current turn`() = runBlocking {
        for (nudge in listOf(
            ChatMessage.SCHEDULED_RESUME_NUDGE_TEXT,
            UserAskAnsweredStall.REMINDER,
            ChatMessage.SUBAGENT_RESUME_NUDGE_TEXT,
        )) {
            assertBranch(
                through = 0,
                expected = listOf(question, answer, user(text(nudge)), answer),
                following = listOf(next),
            )
        }
    }

    @Test
    fun `empty user rows and tool results with only reminder text do not cut a turn`() = runBlocking {
        val result = """{"type":"toolResult","value":{"toolUseId":"a","name":"shell","output":"ok","success":true}}"""
        val hidden = text("  <system-reminder>one\ntwo</system-reminder>\n<system-reminder>three</system-reminder>  ")
        assertBranch(
            through = 1,
            expected = listOf(question, calls("a"), user(result, hidden), user(), answer),
            following = listOf(user(result, hidden, text("new input")), answer),
        )
    }

    @Test
    fun `visible input in the same or a separate part after a reminder starts a new turn`() = runBlocking {
        val nudge = UserAskAnsweredStall.REMINDER
        val file = """{"type":"mediaRef","value":{"relativePath":"notes.pdf","mimeType":"application/pdf"}}"""
        val inventory = """<user-attached-files><file path="/var/minis/attachments/uploads/notes.zip" /></user-attached-files>"""
        for (input in listOf(
            user(text("$nudge\nnew question")),
            user(text("new question\n$nudge")),
            user(text(nudge), text("new question")),
            user(text(nudge), file),
            user(text(inventory)),
            user(text("<system-reminder>unfinished\n$inventory")),
            user(text("<system-reminder>$inventory</system-reminder>")),
        )) {
            assertBranch(through = 1, expected = listOf(question, answer), following = listOf(input, answer))
        }
    }

    @Test
    fun `literal reminder fragments visible in chat start the next turn`() = runBlocking {
        for (literal in listOf(
            "<system-reminder> 这个标签是什么意思？",
            "<SYSTEM-REMINDER>question</SYSTEM-REMINDER>",
            "<system-reminder type=\"example\">question</system-reminder>",
        )) {
            assertBranch(through = 1, expected = listOf(question, answer), following = listOf(user(text(literal)), answer))
        }
    }

    @Test
    fun `unreadable user parts are a conservative boundary`() = runBlocking {
        for (bad in listOf("not json", "[null]", """[{"type":"text"}]""")) {
            assertBranch(through = 0, expected = listOf(question, answer), following = listOf("user" to bad, answer))
        }
    }

    @Test
    fun `error carrier and failed answer keep distinct errors independent of the source`() = runBlocking {
        val id = repo.createSession(modelId = "m", title = "source").id
        repo.appendMessage(id, question.first, question.second)
        val carrier = repo.persistTurnError(id, "no output") as ChatRepository.TurnErrorWrite.Carrier
        val cut = repo.appendMessage(id, next.first, next.second)
        val failed = repo.appendMessage(id, answer.first, answer.second)
        assertEquals(ChatRepository.TurnErrorWrite.Stamped(failed.id), repo.persistTurnError(id, "partial failure"))
        repo.appendMessage(id, question.first, question.second)
        val source = repo.getSession(id)
        val original = repo.loadMessages(id)

        val branch = requireNotNull(manager.branchSession(id, cut.id, "branch"))
        val copied = repo.loadMessages(branch)
        assertEquals(listOf(question, "assistant" to "[]", next, answer), copied.map { it.role to it.partsJson })
        assertEquals(listOf(null, "no output", null, "partial failure"), copied.map { it.errorInfo })
        assertNotEquals(carrier.messageId, copied[1].id)
        assertNotEquals(failed.id, copied[3].id)
        repo.updateMessageErrorInfo(copied[1].id, null)
        repo.updateMessageErrorInfo(copied[3].id, null)
        assertTrue(repo.loadMessages(branch).all { it.errorInfo == null })
        assertEquals(source, repo.getSession(id))
        assertEquals(original, repo.loadMessages(id))
    }

    @Test
    fun `missing cut leaves only the unchanged source`() = runBlocking {
        val id = repo.createSession(modelId = "m", title = "source").id
        repo.appendMessage(id, question.first, question.second)
        val sessions = db.chatDao().listSessions()
        val original = repo.loadMessages(id)

        assertNull(manager.branchSession(id, "missing", "branch"))
        assertEquals(sessions, db.chatDao().listSessions())
        assertEquals(original, repo.loadMessages(id))
    }
}
