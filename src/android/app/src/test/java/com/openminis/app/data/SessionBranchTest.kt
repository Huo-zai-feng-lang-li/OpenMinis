package com.openminis.app.data

import androidx.room.Room
import com.openminis.app.agent.jobs.AgentCallback
import com.openminis.app.agent.userask.UserAskAnsweredStall
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.db.ChatDao
import com.openminis.app.data.db.ChatSessionEntity
import com.openminis.app.data.db.CompactMarkerEntity
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.MediaRef
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.session.SessionStorage
import com.openminis.app.data.storage.MediaStore
import com.openminis.app.imagerepro.ImageRealFixtures
import com.openminis.app.imagerepro.ImageRealJvmCodec
import com.openminis.app.ui.chat.ChatAttachmentIngest
import com.openminis.app.ui.chat.ChatHistoryRebuild
import com.openminis.app.ui.chat.ChatMessage
import com.openminis.app.ui.chat.ChatPartsJson
import com.openminis.app.ui.chat.ModelImageRef
import com.openminis.app.ui.chat.PastedMedia
import com.openminis.app.ui.chat.PreparedAttachments
import com.openminis.app.ui.chat.QueuedPrompt
import com.openminis.app.ui.chat.QueuedPromptBoundary
import com.openminis.app.ui.chat.QueuedPromptOrigin
import com.openminis.app.ui.chat.UploadedFileRef
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID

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
    private val report = AgentCallback(AgentCallback.Kind.FINISHED, "a", null, "job", "done", body = "result")
    private val callback = QueuedPrompt("a", report.xml, origin = QueuedPromptOrigin.PROGRAMMATIC)

    private fun text(value: String) = """{"type":"text","value":${JSONObject.quote(value)}}"""
    private fun user(vararg parts: String) = "user" to parts.joinToString(prefix = "[", postfix = "]")

    private fun queued(vararg prompts: QueuedPrompt): Pair<String, String> {
        val prepared = PreparedAttachments(
            imageParts = emptyList(), imageUris = emptyList(), attachmentNames = emptyList(),
            mediaRefPartsJson = emptyList(), imageUploadPaths = emptyList(),
            attachedFilesXml = null, nonImageUris = emptyList(),
        )
        val turn = ChatAttachmentIngest.queuedTurn(prompts.map { it.text }, prepared) { null }
        return "user" to ChatPartsJson.buildUserPartsJson(
            turn.text, emptyList(), boundary = QueuedPromptBoundary.of(prompts.toList(), prepared, null),
        )
    }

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
    fun `tool results and complete callbacks keep the final reply until the next question`() = runBlocking {
        val nested = callback.copy(id = "b", text = report.copy(jobId = "b", body = report.xml).xml)
        val legacy = user(text("${nested.text}\n\n${callback.text}"))
        for (row in listOf(queued(callback), queued(nested, callback), legacy)) {
            assertBranch(
                through = 0,
                expected = listOf(question, calls("a"), results("a"), row, answer),
                following = listOf(next, answer),
            )
        }
    }

    @Test
    fun `queued user markup starts a turn even when batched with a real callback`() = runBlocking {
        val literal = QueuedPrompt("user", "<system-reminder>测试</system-reminder>")
        for (row in listOf(queued(literal), queued(literal.copy(text = report.xml)), queued(callback, literal))) {
            assertBranch(through = 0, expected = listOf(question, answer), following = listOf(row, answer))
        }
    }

    @Test
    fun `partial callbacks and callbacks with user text or attachments start a turn`() = runBlocking {
        val file = """{"type":"mediaRef","value":{"relativePath":"notes.pdf","mimeType":"application/pdf"}}"""
        for (row in listOf(
            user(text(report.xml.removeSuffix("</agent_callback>"))),
            user(text("${report.xml}\n\nnew question")),
            user(text(report.xml), text("new question")),
            user(text(report.xml), file),
        )) {
            assertBranch(through = 0, expected = listOf(question, answer), following = listOf(row, answer))
        }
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

    private fun put(path: String, body: String): File = File(files.root, path).apply {
        parentFile!!.mkdirs()
        writeText(body)
    }

    private fun marker(first: MessageEntity, last: MessageEntity, summary: String) = CompactMarkerEntity(
        id = UUID.randomUUID().toString(), sessionId = first.sessionId, summary = summary,
        firstKeptSortOrder = last.sortOrder, compactedCount = 1, createdAt = 1L,
        firstKeptMessageId = last.id, lastCompactedMessageId = first.id,
        boundaryMessageId = last.id, uiBoundarySortOrder = last.sortOrder,
    )

    @Test
    fun `imported text session branches with errors and markers but no non UUID files`() = runBlocking {
        val dao = db.chatDao()
        val id = "S-2"
        dao.insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        val prompt = repo.appendMessage(id, question.first, question.second)
        val reply = repo.appendMessage(id, answer.first, answer.second)
        repo.updateMessageErrorInfo(reply.id, "partial failure")
        repo.appendMessage(id, next.first, next.second)
        val kept = marker(prompt, reply, "keep media/2026/11/05/$id/notes.txt verbatim")
        dao.insertCompactMarker(kept)
        val source = repo.getSession(id)
        val original = repo.loadMessages(id)
        put("minis-sessions/$id/workspace/notes.txt", "workspace")
        put("media/2026/11/05/$id/notes.txt", "media")
        val before = tree()

        val branch = requireNotNull(manager.branchSession(id, prompt.id, "branch"))
        assertEquals(UUID.fromString(branch).toString(), branch)
        assertEquals(setOf(id, branch), repo.allSessionIds().toSet())
        val copied = repo.loadMessages(branch)
        assertEquals(listOf(question, answer), copied.map { it.role to it.partsJson })
        assertEquals(listOf(null, "partial failure"), copied.map { it.errorInfo })
        assertNotEquals(prompt.id, copied.first().id)
        assertNotEquals(reply.id, copied.last().id)
        val compact = dao.listCompactMarkers(branch).single()
        assertNotEquals(kept.id, compact.id)
        assertEquals(
            kept.copy(
                id = compact.id, sessionId = branch, firstKeptMessageId = copied.last().id,
                lastCompactedMessageId = copied.first().id, boundaryMessageId = copied.last().id,
            ),
            compact,
        )
        assertEquals(source, repo.getSession(id))
        assertEquals(original, repo.loadMessages(id))
        assertEquals(listOf(kept), dao.listCompactMarkers(id))
        assertEquals(before, tree())
    }

    @Test
    fun `unsafe imported id never becomes a path or regex and skips the media scan`() = runBlocking {
        val id = "../legacy["
        db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        val prompt = repo.appendMessage(id, question.first, question.second)
        files.newFolder("minis-sessions")
        put("legacy[/notes.txt", "outside the sessions root")
        put("media", "strict media enumeration would fail here")
        val before = tree()

        val branch = requireNotNull(manager.branchSession(id, prompt.id, "branch"))
        assertEquals(question.second, repo.loadMessages(branch).single().partsJson)
        assertEquals(before, tree())
    }

    @Test
    fun `local image and paste in a restored short id replay before and after source deletion`() = runBlocking {
        val id = "s1"
        db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        repo.appendMessage(id, question.first, question.second)
        val store = MediaStore(ImageRealFixtures.context(files.root))
        val original = ImageRealFixtures.png(32, 24)
        val image = ImageRealJvmCodec.with {
            requireNotNull(ChatAttachmentIngest.ingestImage(
                original, "image/png", "picture.png", id, store, UploadedFileRef.uploadsDir(files.root, id),
            ))
        }
        val body = "本机长粘贴".repeat(1500)
        val paste = store.saveMedia(body.toByteArray(), PastedMedia.MIME, id, PastedMedia.fileNameFor(1))
        val parts = ChatPartsJson.buildUserPartsJson(
            "", listOf(image.mediaRefPartJson, ChatPartsJson.buildMediaRefPartJson(paste)),
            attachedFilesXml = """<user-attached-files><file path="${image.linuxPath}" /></user-attached-files>""",
        )
        val cut = repo.appendMessage(id, "user", parts)
        val branch = requireNotNull(manager.branchSession(id, cut.id, "branch"))
        val storage = SessionStorage(files.root)
        suspend fun assertReadable() {
            val row = repo.loadMessages(branch).last()
            val copied = JSONArray(row.partsJson)
            val ref = copied.getJSONObject(0).getJSONObject("value")
            assertEquals("$branch/attachments/${image.modelFile.name}", ref.getString("relativePath"))
            val model = requireNotNull(ModelImageRef.modelFile(ref, branch, storage.sessionsRoot))
            val upload = requireNotNull(ModelImageRef.originalFile(ref, branch, storage.sessionsRoot))
            assertArrayEquals(image.imagePart.data, model.readBytes())
            assertArrayEquals(original, upload.readBytes())
            assertEquals(paste.relativePath.replace("/$id/", "/$branch/"),
                copied.getJSONObject(1).getJSONObject("value").getString("relativePath"))
            val replay = ChatHistoryRebuild.toLLMMessage(row, storage.mediaRoot) { null }
            assertArrayEquals(image.imagePart.data, replay.imageParts.single().data)
            assertEquals(body, replay.content)
        }
        assertReadable()
        assertEquals(parts, repo.loadMessages(id).last().partsJson)
        repo.deleteSessionOnly(id)
        assertTrue(storage.deleteFilesDetailed(id).isComplete)
        assertFalse(storage.hasFiles(id))
        assertReadable()
    }

    @Test
    fun `rebase replaces only the owner and escapes a dotted id in summaries`() = runBlocking {
        for (id in listOf("2026", "11", "s.1")) {
            db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
            val path = "2026/11/05/$id/paste.txt"
            put("media/$path", "body")
            val ref = MediaRef("paste", path, PastedMedia.MIME, PastedMedia.fileNameFor(2))
            val prompt = repo.appendMessage(id, "user", "[${ChatPartsJson.buildMediaRefPartJson(ref)}]")
            val reply = repo.appendMessage(id, answer.first, answer.second)
            val other = "2026/11/05/sx1/other.txt"
            db.chatDao().insertCompactMarker(marker(prompt, reply, "media/$path $other"))
            val branch = requireNotNull(manager.branchSession(id, prompt.id, "branch"))
            val expected = "2026/11/05/$branch/paste.txt"
            val copied = JSONArray(repo.loadMessages(branch).first().partsJson)
            assertEquals(expected, copied.getJSONObject(0).getJSONObject("value").getString("relativePath"))
            assertEquals("media/$expected $other", db.chatDao().listCompactMarkers(branch).single().summary)
        }
    }

    private suspend fun assertAttachmentRejected(id: String, cut: MessageEntity) {
        val sessions = db.chatDao().listSessions()
        val messages = repo.loadMessages(id)
        val before = tree()
        val failure = runCatching { manager.branchSession(id, cut.id, "branch") }.exceptionOrNull()
        assertTrue("Expected an attachment error, got $failure", failure is BranchAttachmentException)
        assertEquals(sessions, db.chatDao().listSessions())
        assertEquals(messages, repo.loadMessages(id))
        assertEquals(before, tree())
    }

    private val inventory = """<user-attached-files><file path="/var/minis/attachments/uploads/file.zip" /></user-attached-files>"""

    @Test
    fun `unsafe imported id rejects images pastes and uploads but not the preceding text turn`() = runBlocking {
        val id = "../legacy["
        val dao = db.chatDao()
        files.newFolder("minis-sessions")
        put("legacy[/attachments/uploads/file.zip", "outside the sessions root")
        put("media", "must not be scanned")
        val image = MediaRef("img", "$id/attachments/photo.png", "image/png")
        val paste = MediaRef("txt", "2026/11/05/$id/paste.txt", PastedMedia.MIME, PastedMedia.fileNameFor(1))
        for (part in listOf(
            ChatAttachmentIngest.modelCopyPartJson(image, UploadedFileRef.LINUX_DIR + "photo.png", null),
            ChatPartsJson.buildMediaRefPartJson(paste),
            text(inventory),
            """{"type":"mediaRef","value":{"store":"uploads","linuxPath":"/var/minis/attachments/uploads/file.zip"}}""",
        )) {
            dao.insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
            val prompt = repo.appendMessage(id, question.first, question.second)
            val cut = repo.appendMessage(id, "user", "[$part]")
            val textOnly = requireNotNull(manager.branchSession(id, prompt.id, "text only"))
            assertEquals(question.second, repo.loadMessages(textOnly).single().partsJson)
            assertAttachmentRejected(id, cut)
            repo.deleteSessionOnly(id)
        }
    }

    @Test
    fun `only bounded single component source ids and fresh UUID targets are addressable`() {
        val to = UUID.randomUUID().toString()
        for (id in listOf("", ".", "..", "a..b", "a/b", "a\\b", "../legacy[", "a ", "a".repeat(129), to)) {
            assertFalse(id, SessionFolderCopy.canCopyBranchFiles(id, to))
        }
        assertTrue(SessionFolderCopy.canCopyBranchFiles("S-2", to))
        assertFalse(SessionFolderCopy.canCopyBranchFiles("S-2", "unsafe/target"))
    }

    @Test
    fun `missing inventory file or paste rolls back every staged directory`() = runBlocking {
        val id = "s1"
        db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        put("minis-sessions/$id/workspace/notes.txt", "source")
        put("media/2026/11/05/$id/other.txt", "other")
        val upload = repo.appendMessage(id, "user", "[${text(inventory)}]")
        assertAttachmentRejected(id, upload)
        put("minis-sessions/$id/attachments/uploads/file.zip", "upload")
        val branch = requireNotNull(manager.branchSession(id, upload.id, "with file"))
        assertEquals("upload", File(files.root, "minis-sessions/$branch/attachments/uploads/file.zip").readText())
        val paste = MediaRef("p", "2026/11/05/$id/paste.txt", PastedMedia.MIME, PastedMedia.fileNameFor(1))
        val cut = repo.appendMessage(id, "user", "[${ChatPartsJson.buildMediaRefPartJson(paste)}]")
        assertAttachmentRejected(id, cut)
    }

    @Test
    fun `foreign or escaping media paths and lenient JSON cannot bypass the copy check`() = runBlocking {
        val id = "s1"
        db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        put("media/2026/11/05/other/paste.txt", "not this session")
        put("media/2026/11/05/$id/keep.txt", "this session")
        for (path in listOf("other/paste.txt", "$id/../other/paste.txt", "$id/missing.txt")) {
            val ref = MediaRef("p", "2026/11/05/$path", PastedMedia.MIME, PastedMedia.fileNameFor(1))
            val json = "[${ChatPartsJson.buildMediaRefPartJson(ref)}]"
            val parts = if (path.endsWith("missing.txt")) json.replace('"', '\'') else json
            val cut = repo.appendMessage(id, "user", parts)
            assertAttachmentRejected(id, cut)
            db.chatDao().deleteMessages(id)
        }
    }

    @Test
    fun `skipped symlink is not a successful copy of a referenced image`() = runBlocking {
        val id = "s1"
        db.chatDao().insertSession(ChatSessionEntity(id = id, modelId = "m", createdAt = 1L, updatedAt = 1L))
        val source = put("minis-sessions/$id/attachments/uploads/photo.png", "original")
        val link = File(source.parentFile!!.parentFile, "copy.png").toPath()
        val image = MediaRef("img", "$id/attachments/copy.png", "image/png")
        val part = ChatAttachmentIngest.modelCopyPartJson(image, UploadedFileRef.LINUX_DIR + "photo.png", null)
        val cut = repo.appendMessage(id, "user", "[$part]")
        try {
            Files.createSymbolicLink(link, source.toPath())
            assertAttachmentRejected(id, cut)
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test
    fun `after source deletion the branch replays the paste and owns all dates and attachments`() = runBlocking {
        val id = repo.createSession("m", "source", memoryEnabled = false, category = "code", categorySource = "manual").id
        repo.updateSessionBinding(id, "pinned", "m")
        db.chatDao().updateThinkingOverride(id, "HIGH")
        val body = "粘贴的文本。".repeat(2048)
        val paste = "2026/11/05/$id/paste.txt"
        val old = "2026/12/06/$id/nested/photo.png"
        put("media/$paste", body)
        put("media/$old", "photo")
        put("media/2027/01/02/$id/unreferenced.bin", "extra")
        put("media/2027/01/02/$id/$id/preserved.txt", "nested")
        put("minis-sessions/$id/browser/page.png", "snapshot")
        put("minis-sessions/$id/attachments/uploads/file.zip", "upload")
        val ref = MediaRef("paste", paste, PastedMedia.MIME, PastedMedia.fileNameFor(1))
        val prompt = repo.appendMessage(id, "user", "[${ChatPartsJson.buildMediaRefPartJson(ref)}]")
        val reply = repo.appendMessage(
            id, "assistant",
            """[{"type":"toolResult","value":{
                "output":"$old", "mediaRef":{"relativePath":"$old"},
                "snapshots":[{"relativePath":"$id/browser/page.png"},{"relativePath":"2026/11/05/other/x"},
                    {"relativePath":"media/$old"},{"relativePath":"2026/12/06/$id-other/photo.png"}]
            }}]""",
        )
        val later = repo.appendMessage(id, next.first, next.second)
        val kept = marker(prompt, reply, "media/$paste and $old")
        val omitted = marker(reply, later, "after cut")
        db.chatDao().insertCompactMarker(kept)
        db.chatDao().insertCompactMarker(omitted)
        val original = repo.loadMessages(id)

        val branch = requireNotNull(manager.branchSession(id, prompt.id, "branch"))
        val session = requireNotNull(repo.getSession(branch))
        assertEquals(0, session.memoryEnabled)
        assertEquals("pinned", session.modelBinding)
        assertEquals("HIGH", session.thinkingOverride)
        assertEquals("code", session.category)
        assertEquals("manual", session.categorySource)
        assertEquals(original, repo.loadMessages(id))
        assertEquals(setOf(kept, omitted), db.chatDao().listCompactMarkers(id).toSet())

        val storage = SessionStorage(files.root)
        repo.deleteSessionOnly(id)
        assertTrue(storage.deleteFilesDetailed(id).isComplete)
        assertNull(repo.getSession(id))
        assertFalse(storage.hasFiles(id))
        val copied = repo.loadMessages(branch)
        assertEquals(2, copied.size)
        val movedPaste = JSONArray(copied.first().partsJson).getJSONObject(0).getJSONObject("value")
        assertEquals("2026/11/05/$branch/paste.txt", movedPaste.getString("relativePath"))
        assertEquals(body, ChatHistoryRebuild.toLLMMessage(copied.first(), storage.mediaRoot) { null }.content)
        val tool = JSONArray(copied.last().partsJson).getJSONObject(0).getJSONObject("value")
        assertEquals(old, tool.getString("output"))
        val photo = tool.getJSONObject("mediaRef").getString("relativePath")
        assertEquals("2026/12/06/$branch/nested/photo.png", photo)
        assertEquals("photo", File(storage.mediaRoot, photo).readText())
        assertEquals("extra", File(storage.mediaRoot, "2027/01/02/$branch/unreferenced.bin").readText())
        assertEquals("nested", File(storage.mediaRoot, "2027/01/02/$branch/$id/preserved.txt").readText())
        val snapshots = tool.getJSONArray("snapshots")
        val snapshot = snapshots.getJSONObject(0).getString("relativePath")
        assertEquals("$branch/browser/page.png", snapshot)
        assertEquals("snapshot", File(storage.sessionsRoot, snapshot).readText())
        assertEquals("2026/11/05/other/x", snapshots.getJSONObject(1).getString("relativePath"))
        assertEquals("media/$photo", snapshots.getJSONObject(2).getString("relativePath"))
        assertEquals("2026/12/06/$id-other/photo.png", snapshots.getJSONObject(3).getString("relativePath"))
        assertEquals("upload", File(storage.sessionDir(branch), "attachments/uploads/file.zip").readText())
        val compact = db.chatDao().listCompactMarkers(branch).single()
        assertNotEquals(kept.id, compact.id)
        assertEquals(copied.first().id, compact.lastCompactedMessageId)
        assertEquals(copied.last().id, compact.firstKeptMessageId)
        assertEquals(copied.last().id, compact.boundaryMessageId)
        assertEquals("media/2026/11/05/$branch/paste.txt and $photo", compact.summary)
    }

    @Test
    fun `branch skips links inside both roots and never descends through a date link`() = runBlocking {
        val id = repo.createSession("m").id
        val cut = repo.appendMessage(id, question.first, question.second)
        val workspace = put("minis-sessions/$id/workspace/notes.md", "notes").parentFile!!
        val dated = put("media/2026/11/05/$id/clip.bin", "clip").parentFile!!
        val outside = put("outside/12/06/$id/keep.txt", "outside")
        val workspaceLink = File(workspace, "linked").toPath()
        val fileLink = File(dated, "linked").toPath()
        val dateLink = File(files.root, "media/2027").toPath()
        try {
            Files.createSymbolicLink(workspaceLink, outside.parentFile!!.toPath())
            Files.createSymbolicLink(fileLink, outside.toPath())
            Files.createSymbolicLink(dateLink, File(files.root, "outside").toPath())
            val branch = requireNotNull(manager.branchSession(id, cut.id, "branch"))
            val work = File(files.root, "minis-sessions/$branch/workspace")
            val media = File(files.root, "media/2026/11/05/$branch")
            assertEquals("notes", File(work, "notes.md").readText())
            assertEquals("clip", File(media, "clip.bin").readText())
            assertFalse(File(work, "linked").exists())
            assertFalse(File(media, "linked").exists())
            assertFalse(File(files.root, "outside/12/06/$branch").exists())
            assertTrue(SessionStorage(files.root).deleteFilesDetailed(id).isComplete)
            assertEquals("outside", outside.readText())
        } finally {
            for (link in listOf(workspaceLink, fileLink, dateLink)) Files.deleteIfExists(link)
        }
    }

    // Captures empty directories too: failing halfway through a copy must leave no branch root.
    private fun tree() = files.root.walkTopDown().associate {
        it.relativeTo(files.root).invariantSeparatorsPath to if (it.isFile) it.readText() else null
    }

    @Test
    fun `a non-directory media root aborts after the workspace copy without publishing a branch`() = runBlocking {
        val id = repo.createSession("m").id
        val cut = repo.appendMessage(id, question.first, question.second)
        put("minis-sessions/$id/workspace/a.txt", "source")
        put("media/2026/11/05/$id", "not a directory")
        val before = tree()

        val failure = runCatching { manager.branchSession(id, cut.id, "branch") }.exceptionOrNull()
        assertTrue("Expected copy failure, got $failure", failure is IOException)
        assertEquals(listOf(id), repo.allSessionIds())
        assertEquals(listOf(cut), repo.loadMessages(id))
        assertEquals(before, tree())
    }

    @Test
    fun `a pre-existing destination is never overwritten or reclaimed on rollback`() = runBlocking {
        val from = UUID.randomUUID().toString()
        val to = UUID.randomUUID().toString()
        put("minis-sessions/$from/attachments/a.txt", "source")
        put("media/2026/11/05/$from/photo.png", "photo")
        put("media/2026/11/05/$to/keep.txt", "already here")
        val before = tree()

        val failure = runCatching {
            SessionFolderCopy.withBranchFiles(files.root, from, to) { error("must not reach the DB write") }
        }.exceptionOrNull()
        assertTrue("Expected copy failure, got $failure", failure is IOException)
        assertEquals(before, tree())
    }

    private suspend fun assertWriteRollback(trigger: String) {
        val dao = db.chatDao()
        val id = repo.createSession("m", "source").id
        val prompt = repo.appendMessage(id, question.first, question.second)
        val reply = repo.appendMessage(id, answer.first, answer.second)
        repo.updateMessageErrorInfo(reply.id, "source error")
        dao.insertCompactMarker(marker(prompt, reply, "first"))
        dao.insertCompactMarker(marker(prompt, reply, "second").copy(createdAt = 2L))
        put("minis-sessions/$id/attachments/uploads/a.txt", "upload")
        put("media/2026/11/05/$id/paste.txt", "paste")
        put("media/2026/12/06/$id/clip.bin", "clip")
        val sessions = dao.listSessions()
        val messages = repo.loadMessages(id)
        val markers = dao.listCompactMarkers(id)
        val before = tree()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("CREATE TRIGGER fail_branch BEFORE $trigger BEGIN SELECT RAISE(ABORT, 'branch rejected'); END")

        val failure = runCatching { manager.branchSession(id, prompt.id, "branch") }.exceptionOrNull()
        assertTrue("Expected trigger failure, got $failure", generateSequence(failure) { it.cause }.any {
            it.message?.contains("branch rejected") == true
        })
        assertEquals(sessions, dao.listSessions())
        assertEquals(messages, repo.loadMessages(id))
        assertEquals(markers, dao.listCompactMarkers(id))
        for (table in listOf("messages", "compact_markers")) {
            sql.query("SELECT COUNT(*) FROM $table WHERE session_id != ?", arrayOf(id)).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals(table, 0, rows.getInt(0))
            }
        }
        assertEquals(before, tree())
    }

    @Test
    fun `failure inserting the session removes all staged files`() = runBlocking {
        assertWriteRollback("INSERT ON sessions")
    }

    @Test
    fun `failure inserting the second message rolls back the whole branch`() = runBlocking {
        assertWriteRollback("INSERT ON messages WHEN NEW.sort_order = 1")
    }

    @Test
    fun `failure updating the copied error rolls back both messages and files`() = runBlocking {
        assertWriteRollback("UPDATE OF error_info ON messages")
    }

    @Test
    fun `failure writing a later marker also rolls back the first marker and all dates`() = runBlocking {
        assertWriteRollback("INSERT ON compact_markers WHEN NEW.created_at = 2")
    }

    @Test
    fun `cancellation after Room inserts a message rolls back the row and files`() = runBlocking {
        val id = repo.createSession("m").id
        val cut = repo.appendMessage(id, question.first, question.second)
        put("media/2026/11/05/$id/paste.txt", "paste")
        val before = tree()
        val attempt = launch {
            val caller = coroutineContext.job
            val real = db.chatDao()
            val cancelling = object : ChatDao by real {
                // Delegation bypasses an insertMessage override. Cancel after the real write,
                // before the outer writeBranch transaction commits.
                override suspend fun appendAndTouch(
                    message: MessageEntity,
                    preview: String?,
                    replaceFrom: Int?,
                ): MessageEntity {
                    val row = real.appendAndTouch(message, preview, replaceFrom)
                    caller.cancel()
                    return row
                }
            }
            SessionForkManager(ChatRepository(cancelling), filesDir = files.root)
                .branchSession(id, cut.id, "branch")
        }
        attempt.join()
        assertTrue(attempt.isCancelled)
        assertEquals(listOf(id), repo.allSessionIds())
        assertEquals(listOf(cut), repo.loadMessages(id))
        assertEquals(before, tree())
    }

    @Test
    fun `duplicated session branches again and copies shared pasted media`() = runBlocking {
        val source = repo.createSession("m").id
        val body = "粘贴正文".repeat(350)
        val path = "2026/11/05/$source/paste.txt"
        put("media/$path", body)
        val ref = MediaRef("p", path, PastedMedia.MIME, PastedMedia.fileNameFor(1))
        val prompt = repo.appendMessage(source, "user", "[${ChatPartsJson.buildMediaRefPartJson(ref)}]")
        val copy = requireNotNull(manager.duplicateSession(source))
        val branch = requireNotNull(manager.branchSession(copy, repo.loadMessages(copy).single().id, "branch"))
        val value = JSONArray(repo.loadMessages(branch).single().partsJson).getJSONObject(0).getJSONObject("value")
        assertEquals("2026/11/05/$branch/paste.txt", value.getString("relativePath"))
        assertEquals(body, File(files.root, "media/2026/11/05/$branch/paste.txt").readText())
        assertEquals(body, ChatHistoryRebuild.toLLMMessage(repo.loadMessages(branch).single(), SessionStorage(files.root).mediaRoot) { null }.content)
        assertEquals(prompt.partsJson, repo.loadMessages(source).single().partsJson)
    }

    @Test
    fun `shared dated media from an old fork is copied on the next fork`() = runBlocking {
        val source = repo.createSession("m").id
        val shared = repo.createSession("m").id
        val body = "旧分叉粘贴".repeat(320)
        val path = "2026/11/05/$source/paste.txt"
        put("media/$path", body)
        val ref = MediaRef("p", path, PastedMedia.MIME, PastedMedia.fileNameFor(1))
        val parts = "[${ChatPartsJson.buildMediaRefPartJson(ref)}]"
        val cut = repo.appendMessage(shared, "user", parts)
        val branch = requireNotNull(manager.branchSession(shared, cut.id, "branch"))
        val row = repo.loadMessages(branch).single()
        val value = JSONArray(row.partsJson).getJSONObject(0).getJSONObject("value")
        assertEquals("2026/11/05/$branch/paste.txt", value.getString("relativePath"))
        assertEquals(body, File(files.root, "media/2026/11/05/$branch/paste.txt").readText())
        assertEquals(body, ChatHistoryRebuild.toLLMMessage(row, SessionStorage(files.root).mediaRoot) { null }.content)
    }

    @Test
    fun `queued boundary ignores XML in prose but checks real file inventory`() = runBlocking {
        val body = """请解释 <user-attached-files><file path="/var/minis/attachments/uploads/no.zip" /></user-attached-files>"""
        val plain = repo.createSession("m").id
        val plainParts = JSONObject().put("type", "text").put("value", body)
            .put("queuedBoundary", JSONObject().put("grouped", false).put("bodyPartCount", 1).put("fileCount", 0))
        val plainCut = repo.appendMessage(plain, "user", JSONArray().put(plainParts).toString())
        assertNotNull(manager.branchSession(plain, plainCut.id, "plain"))

        val source = repo.createSession("m").id
        val inventory = """<user-attached-files><file path="/var/minis/attachments/uploads/file.zip" /></user-attached-files>"""
        val realText = JSONObject().put("type", "text").put("value", "正文")
            .put("queuedBoundary", JSONObject().put("bodyPartCount", 1).put("inputIndices", JSONArray().put(0))
                .put("owners", JSONArray().put(0)).put("imageCount", 0))
        val realParts = JSONArray().put(realText)
            .put(JSONObject().put("type", "text").put("value", inventory)).toString()
        val realCut = repo.appendMessage(source, "user", realParts)
        put("minis-sessions/$source/attachments/uploads/file.zip", "zip")
        val realBranch = requireNotNull(manager.branchSession(source, realCut.id, "real"))
        assertEquals("zip", File(files.root, "minis-sessions/$realBranch/attachments/uploads/file.zip").readText())

        val missing = repo.createSession("m").id
        val missingCut = repo.appendMessage(missing, "user", realParts)
        assertAttachmentRejected(missing, missingCut)
    }

    @Test
    fun `traversal and separated owners reject without leaving a branch`() = runBlocking {
        for (path in listOf("2026/11/05/../legacy/paste.txt", "2026/11/05/a/b/paste.txt")) {
            val id = repo.createSession("m").id
            val ref = MediaRef("p", path, PastedMedia.MIME, PastedMedia.fileNameFor(1))
            val cut = repo.appendMessage(id, "user", "[${ChatPartsJson.buildMediaRefPartJson(ref)}]")
            assertAttachmentRejected(id, cut)
        }
    }

    @Test
    fun `missing external model copy falls back to the branch upload`() = runBlocking {
        val external = repo.createSession("m").id
        val source = repo.createSession("m").id
        File(files.root, "minis-sessions/$external/attachments").mkdirs()
        val original = ImageRealFixtures.png(32, 24)
        put("minis-sessions/$source/attachments/uploads/photo.png", "placeholder").writeBytes(original)
        val ref = MediaRef("img", "$external/attachments/missing.png", "image/png")
        val part = ChatAttachmentIngest.modelCopyPartJson(ref, UploadedFileRef.LINUX_DIR + "photo.png", null)
        val cut = repo.appendMessage(source, "user", "[$part]")
        val branch = requireNotNull(manager.branchSession(source, cut.id, "model fallback"))
        val value = JSONArray(repo.loadMessages(branch).single().partsJson).getJSONObject(0).getJSONObject("value")
        assertEquals("$branch/attachments/missing.png", value.getString("relativePath"))
        assertTrue(File(files.root, "minis-sessions/$branch/attachments/uploads/photo.png").isFile)
        val replay = ChatHistoryRebuild.toLLMMessage(repo.loadMessages(branch).single(), SessionStorage(files.root).mediaRoot) { null }
        assertEquals(1, replay.imageParts.size)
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
