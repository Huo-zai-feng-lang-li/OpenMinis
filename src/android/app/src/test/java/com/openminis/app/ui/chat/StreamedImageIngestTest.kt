package com.openminis.app.ui.chat

import android.net.Uri
import com.openminis.app.ProductionSources
import com.openminis.app.data.db.MessageEntity
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.storage.MediaStore
import com.openminis.app.imagerepro.ImageRealFixtures
import com.openminis.app.imagerepro.ImageRealJvmCodec
import com.openminis.app.provider.ImageBudget
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * [PERF-261121-08] (OpenMinis/OpenMinis#593) An image is no longer read into
 * memory when it is sent: it streams to disk and the model's copy is decoded
 * from the stored file. These tests run the real ingest and the real history
 * rebuild (pixel work on [ImageRealJvmCodec], as the image repro suite does)
 * and hold: the model gets what it got before, the originals are stored where
 * they were, and a file that is not a readable picture is handled without
 * being loaded whole.
 */
@RunWith(RobolectricTestRunner::class)
class StreamedImageIngestTest {

    private val F = ImageRealFixtures
    private val context get() = RuntimeEnvironment.getApplication()
    private val filesDir get() = context.filesDir
    private lateinit var store: MediaStore
    private val sid = "0a000000-0000-4000-8000-00000000e0e1"

    @Before fun setUp() { wipe(); store = MediaStore(context) }
    @After fun tearDown() = wipe()

    private fun wipe() {
        File(filesDir, "media").deleteRecursively()
        File(filesDir, "minis-sessions/$sid").deleteRecursively()
    }

    private val uploads get() = UploadedFileRef.uploadsDir(filesDir, sid)
    private fun mediaFiles(): List<File> =
        if (store.mediaBaseDir.isDirectory) store.mediaBaseDir.walkTopDown().filter { it.isFile }.toList() else emptyList()
    private fun uploadFiles(): List<File> = uploads.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()

    private fun image(name: String, mime: String = "image/jpeg") = InputAttachment(
        fileName = name, uri = Uri.parse("content://test/$name"), mimeType = mime, kind = InputAttachment.Kind.IMAGE,
    )

    private class Run {
        val unsaved = mutableListOf<String>()
        val tooLarge = mutableListOf<String>()
        val undecodable = mutableListOf<String>()
    }

    private fun prepare(
        bodies: Map<String, ByteArray>,
        run: Run = Run(),
        open: (InputAttachment) -> InputStream? = { ByteArrayInputStream(bodies.getValue(it.fileName)) },
        check: () -> Unit = {},
    ) = ChatAttachmentIngest.prepare(
        attachments = bodies.keys.map { image(it) },
        sessionId = sid,
        filesDir = filesDir,
        mediaStore = store,
        openStream = open,
        clockMs = { 1_794_000_000_000L },
        onBudgetMutated = {},
        fileUri = { Uri.fromFile(it) },
        onUnsaved = { run.unsaved += it },
        onTooLarge = { run.tooLarge += it },
        checkCancelled = check,
        onUndecodableImages = { run.undecodable += it },
    )

    /** Bytes no decoder reads. */
    private fun junk(size: Int) = ByteArray(size) { (it * 31 % 251).toByte() }

    private fun tmp(bytes: ByteArray, name: String) = File(filesDir, "minis-sessions/$sid/$name").apply { parentFile!!.mkdirs(); writeBytes(bytes) }

    // -- the model's copy, made from a file -----------------------------------

    @Test fun `a large image decoded from its file gives the copy the byte path gave`() = ImageRealJvmCodec.with {
        for (raw in listOf(F.jpeg(4032, 3024), F.png(1264, 6000))) {
            val fromBytes = ImageBudget.downscaleForModel(raw)!!
            val fromFile = ImageBudget.modelImageFromFile(tmp(raw, "big")) as ImageBudget.ModelImage.Ready
            assertArrayEquals(fromBytes.bytes, fromFile.bytes)
            val d = fromFile.downscaled!!
            assertEquals(listOf(fromBytes.originalWidth, fromBytes.originalHeight, fromBytes.width, fromBytes.height),
                listOf(d.originalWidth, d.originalHeight, d.width, d.height))
            assertEquals(fromBytes.mimeType, d.mimeType)
        }
    }

    @Test fun `an image that already fits is sent as the file's own bytes, with no note`() = ImageRealJvmCodec.with {
        val raw = F.jpeg(800, 600)
        val out = ImageBudget.modelImageFromFile(tmp(raw, "small.jpg")) as ImageBudget.ModelImage.Ready
        assertArrayEquals(raw, out.bytes)
        assertNull(out.downscaled)
    }

    @Test fun `a small file the decoder cannot read is still passed on as it is`() = ImageRealJvmCodec.with {
        val heic = F.heicHeaderOnly()
        val out = ImageBudget.modelImageFromFile(tmp(heic, "p.heic")) as ImageBudget.ModelImage.Ready
        assertArrayEquals(heic, out.bytes)
        assertNull(out.downscaled)
    }

    @Test fun `a large file the decoder cannot read is not a picture for the model`() = ImageRealJvmCodec.with {
        val over = junk(ImageBudget.UNDECODABLE_PASSTHROUGH_MAX_BYTES.toInt() + 1)
        assertTrue(ImageBudget.modelImageFromFile(tmp(over, "fake.jpg")) === ImageBudget.ModelImage.Unreadable)
        val at = junk(ImageBudget.UNDECODABLE_PASSTHROUGH_MAX_BYTES.toInt())
        assertTrue(ImageBudget.modelImageFromFile(tmp(at, "fake2.jpg")) is ImageBudget.ModelImage.Ready)
    }

    @Test fun `the two caps are what their reasons say`() {
        assertEquals(2000L * 2000 * 4, ImageBudget.PASSTHROUGH_MAX_BYTES)
        assertEquals(ImageBudget.MAX_PER_IMAGE_RAW_BYTES, ImageBudget.UNDECODABLE_PASSTHROUGH_MAX_BYTES)
    }

    // -- the send ---------------------------------------------------------------

    @Test fun `a sent image keeps one original and the model's reduced copy`() = ImageRealJvmCodec.with {
        // [FIX-261121-11] The original once (uploads); the media store gets nothing.
        val raw = F.jpeg(4032, 3024)
        val prepared = prepare(mapOf("photo.jpg" to raw))
        assertEquals("no media-store copy", emptyList<File>(), mediaFiles())
        assertArrayEquals("uploads keeps the original", raw, uploadFiles().single().readBytes())
        assertEquals("photo.jpg", uploadFiles().single().name)
        assertArrayEquals(ImageBudget.downscaleForModel(raw)!!.bytes, prepared.imageParts.single().data)
        assertEquals(listOf("photo.jpg"), prepared.attachmentNames)
        val copy = File(filesDir, "minis-sessions/$sid/attachments").listFiles()!!.single { it.isFile }
        assertArrayEquals("the stored copy is what was sent", prepared.imageParts.single().data, copy.readBytes())
        assertEquals(listOf(Uri.fromFile(copy)), prepared.imageUris)
        assertEquals(listOf(Uri.fromFile(uploadFiles().single())), prepared.imageOriginalUris)
        val v = JSONObject(prepared.mediaRefPartsJson.single()).getJSONObject("value")
        assertFalse("not the uploads-file form", v.has("store"))
        assertEquals("model", v.getString("copy"))
        assertEquals("$sid/attachments/${copy.name}", v.getString("relativePath"))
        assertEquals("/var/minis/attachments/uploads/photo.jpg", v.getString("linuxPath"))
        assertEquals("image/jpeg", v.getString("mimeType"))
        assertNotNull(prepared.imageModelNotes.single())
        assertTrue(prepared.attachedFilesXml!!.contains("size=\"${raw.size}\""))
    }

    @Test fun `a budget hole preserves the later photo and its queue owner, not the skipped files`() = ImageRealJvmCodec.with {
        // ~24.5 MiB on the wire: 512 KiB raw no longer fits, but the later PNGs do.
        val large = F.jpeg(16, 16).copyOf(3 * 1024 * 1024 + 64 * 1024)
        val skipped = F.jpeg(24, 24).copyOf(512 * 1024)
        val small = F.png(120, 4000) // has a downscale note
        val compress = F.png(32, 32).copyOf(4 * 1024 * 1024) // ladder rewrites this copy to JPEG
        val previous = prepare(mapOf("reuse.jpg" to skipped))
        val previousRow = ChatPartsJson.buildUserPartsJson("old", previous.mediaRefPartsJson, previous.attachedFilesXml)
        val reused = image("reuse.jpg").copy(uri = previous.imageOriginalUris.single(), fromMessageId = "old")
        val doc = InputAttachment(fileName = "doc.pdf", uri = Uri.parse("content://test/doc.pdf"),
            mimeType = "application/pdf", kind = InputAttachment.Kind.DOCUMENT)
        val batch = listOf(
            QueuedPrompt("a", "", listOf(doc) + List(6) { image("a$it.jpg") }),
            QueuedPrompt("b", "", listOf(image("skip.jpg"), reused)),
            QueuedPrompt("c", "", listOf(image("c.png", "image/png"))),
            QueuedPrompt("d", "", listOf(image("d.png", "image/png"))),
        )
        val budgets = mutableListOf<ImageBudget.BudgetResult>()
        val prepared = ChatAttachmentIngest.prepare(
            attachments = batch.flatMap { it.attachments }, sessionId = sid, filesDir = filesDir,
            mediaStore = store, clockMs = { 0L }, fileUri = Uri::fromFile,
            openStream = { attachment ->
                val bytes = when (attachment.fileName) {
                    "doc.pdf" -> byteArrayOf(1)
                    "skip.jpg" -> skipped
                    "reuse.jpg" -> error("must reuse the stored copy")
                    "c.png" -> small
                    "d.png" -> compress
                    else -> large
                }
                ByteArrayInputStream(bytes)
            },
            onBudgetMutated = { budgets += it }, deferNotices = true,
            reuseSource = EditResendReuse.Source.of(listOf(previousRow)),
        )
        assertTrue(budgets.isEmpty())
        prepared.publishNotices()
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 8, 9), budgets.single().keptIndices)
        assertEquals(1, budgets.single().compressedCount)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 9, 10, 0), prepared.attachmentInputIndices)
        val names = List(6) { "a$it.jpg" } + listOf("c.png", "d.png")
        assertEquals(names + "doc.pdf", prepared.attachmentNames)
        assertEquals(names.map { UploadedFileRef.LINUX_DIR + it }, prepared.imageUploadPaths)
        assertEquals(prepared.imageUploadPaths, prepared.imageParts.map { it.linuxPath })
        assertEquals(names, prepared.imageOriginalUris.map { it.lastPathSegment })
        val noted = prepared.imageModelNotes.withIndex().single { it.value != null }
        assertEquals(6, noted.index)
        assertEquals(8, budgets.single().keptIndices[noted.index])
        assertTrue(checkNotNull(noted.value).contains(prepared.imageUploadPaths[noted.index]))
        assertTrue(prepared.imageUploadPaths[noted.index].endsWith("/c.png"))
        assertEquals("image/png", prepared.imageParts[6].mimeType)
        assertEquals("image/jpeg", prepared.imageParts[7].mimeType)
        assertArrayEquals(small, File(prepared.imageOriginalUris[6].path!!).readBytes())
        assertArrayEquals(compress, File(prepared.imageOriginalUris[7].path!!).readBytes())
        assertFalse(prepared.attachedFilesXml!!.contains("skip.jpg"))
        assertFalse(prepared.attachedFilesXml!!.contains("reuse.jpg"))
        assertFalse(File(uploads, "skip.jpg").exists())
        assertArrayEquals(skipped, File(previous.imageOriginalUris.single().path!!).readBytes())
        assertArrayEquals(skipped, File(previous.imageUris.single().path!!).readBytes())
        val copies = uploads.parentFile!!.listFiles()!!.filter { it.isFile }.map { Uri.fromFile(it) }
        assertEquals((previous.imageUris + prepared.imageUris).toSet(), copies.toSet())
        val row = ChatPartsJson.buildUserPartsJson("", prepared.mediaRefPartsJson, prepared.attachedFilesXml)
        val rebuilt = ChatHistoryRebuild.toLLMMessage(entity(row), store.mediaBaseDir) { null }
        assertEquals(prepared.imageUploadPaths, rebuilt.imageParts.map { it.linuxPath })
        prepared.imageParts.forEachIndexed { index, part ->
            val ref = JSONObject(prepared.mediaRefPartsJson[index]).getJSONObject("value")
            assertEquals(part.mimeType, ref.getString("mimeType"))
            assertEquals(part.linuxPath, ref.getString("linuxPath"))
            assertArrayEquals(part.data, File(prepared.imageUris[index].path!!).readBytes())
            assertArrayEquals(part.data, rebuilt.imageParts[index].data)
        }
        val bubbles = batch.map { ChatMessage(id = it.id, role = "user", content = "", isQueued = true, queuedPromptId = it.id) }
        val sent = ChatViewModel.drainedMessages(bubbles, batch, listOf("row"), prepared)
        assertEquals(listOf("a", "c", "d"), sent.map { it.id })
        assertEquals(listOf("c.png"), sent[1].attachmentNames)
        assertEquals(prepared.imageUris[6], sent[1].imageUris.single())
        assertEquals(prepared.imageOriginalUris[6], sent[1].imageOriginalUris.single())
        assertEquals(prepared.nonImageUris, sent.first().attachmentUris)
    }

    @Test fun `the source is read in pieces, never asked for all of it`() = ImageRealJvmCodec.with {
        val raw = F.jpeg(4032, 3024)
        var largest = 0
        var singleByteReads = 0
        val watched: (InputAttachment) -> InputStream? = {
            object : InputStream() {
                private val inner = ByteArrayInputStream(raw)
                override fun read(): Int { singleByteReads++; return inner.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { largest = maxOf(largest, len); return inner.read(b, off, len) }
                override fun available(): Int = throw AssertionError("the size of the source is not asked for")
            }
        }
        val prepared = prepare(mapOf("photo.jpg" to raw), open = watched)
        assertEquals(1, prepared.imageParts.size)
        assertTrue("largest single read was $largest bytes", largest in 1..(64 * 1024))
        assertEquals(0, singleByteReads)
        val src = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val branch = src.substringAfter("if (attachment.isImage) {").substringBefore("// T150: non-image attachment")
        assertFalse("the image branch reads no file whole", branch.contains("readBytes()"))
    }

    @Test fun `a small undecodable image goes to the model as it did before`() = ImageRealJvmCodec.with {
        val heic = F.heicHeaderOnly()
        val run = Run()
        val prepared = prepare(mapOf("p.heic" to heic), run)
        assertArrayEquals(heic, prepared.imageParts.single().data)
        assertEquals(emptyList<String>(), run.undecodable)
        // [FIX-261121-11] Its stored copy is the bytes as they came.
        assertEquals(emptyList<File>(), mediaFiles())
        assertArrayEquals(heic, File(filesDir, "minis-sessions/$sid/attachments").listFiles()!!.single { it.isFile }.readBytes())
    }

    @Test fun `a large undecodable image is attached as a file, and both the user and the model are told`() = ImageRealJvmCodec.with {
        val fake = junk(5 * 1024 * 1024)
        val run = Run()
        val prepared = prepare(mapOf("fake.jpg" to fake), run)
        assertTrue("nothing is sent as a picture", prepared.imageParts.isEmpty())
        assertEquals(emptyList<Uri>(), prepared.imageUris)
        assertEquals(listOf("fake.jpg"), run.undecodable)
        assertEquals(emptyList<String>(), run.unsaved + run.tooLarge)
        assertEquals("no media-store copy: nothing would draw it", emptyList<File>(), mediaFiles())
        assertArrayEquals(fake, uploadFiles().single().readBytes())
        // A file card; like every file it has no part of its own.
        assertEquals(listOf("fake.jpg"), prepared.attachmentNames)
        assertEquals(listOf(Uri.fromFile(uploadFiles().single())), prepared.nonImageUris)
        assertEquals(emptyList<String>(), prepared.mediaRefPartsJson)
        val stored = ChatPartsJson.buildUserPartsJson("", prepared.mediaRefPartsJson, prepared.attachedFilesXml)
        assertEquals(listOf("fake.jpg"), com.openminis.app.data.repository.AttachedFilesInventory.uploadedFiles(stored).map { it.name })
        // The model: an ordinary file entry plus one line of explanation.
        val xml = prepared.attachedFilesXml!!
        assertTrue(xml.contains("<file path=\"/var/minis/attachments/uploads/fake.jpg\""))
        val note = AttachmentLimits.undecodableImageNote("/var/minis/attachments/uploads/fake.jpg")
        assertTrue(xml.contains("  <!-- $note -->\n</user-attached-files>"))
        assertFalse("a comment must not contain --", note.contains("--"))
        assertFalse("line parsers look for <file", note.contains("<file "))
    }

    @Test fun `a readable image next to an unreadable one keeps its place and its picture`() = ImageRealJvmCodec.with {
        val run = Run()
        val prepared = prepare(linkedMapOf("fake.jpg" to junk(5 * 1024 * 1024), "ok.jpg" to F.jpeg(800, 600)), run)
        assertEquals(1, prepared.imageParts.size)
        assertEquals("images first, then files", listOf("ok.jpg", "fake.jpg"), prepared.attachmentNames)
        assertEquals(1, prepared.imageUris.size)
        assertEquals(1, prepared.nonImageUris.size)
        assertEquals("only the image has a part", 1, prepared.mediaRefPartsJson.size)
        // On reopen the image's line is not drawn a second time as a file.
        val stored = ChatPartsJson.buildUserPartsJson("", prepared.mediaRefPartsJson, prepared.attachedFilesXml)
        assertEquals(listOf("fake.jpg"), com.openminis.app.data.repository.AttachedFilesInventory.uploadedFiles(stored).map { it.name })
    }

    @Test fun `a source that passes the limit while it is copied leaves nothing behind`() = ImageRealJvmCodec.with {
        val written = mutableListOf<File>()
        val out = ChatAttachmentIngest.ingestImage(
            open = { ByteArrayInputStream(junk(5000)) }, limitBytes = 1000, check = {}, written = written,
            mimeType = "image/jpeg", fileName = "big.jpg", sessionId = sid, mediaStore = store,
            uploadsHostDir = uploads.apply { mkdirs() },
        )
        assertTrue(out === ChatAttachmentIngest.ImageIngest.TooLarge)
        assertEquals(emptyList<File>(), mediaFiles())
        assertEquals(emptyList<File>(), uploadFiles())
        assertEquals(emptyList<File>(), written)
    }

    @Test fun `a source that cannot be opened is skipped and reported once`() = ImageRealJvmCodec.with {
        val run = Run()
        val prepared = prepare(mapOf("gone.jpg" to ByteArray(0)), run, open = { null })
        assertTrue(prepared.imageParts.isEmpty() && prepared.attachmentNames.isEmpty())
        assertEquals(listOf("gone.jpg"), run.unsaved)
        assertTrue(run.tooLarge.isEmpty() && run.undecodable.isEmpty())
    }

    @Test fun `a stopped document opener cannot truncate or remove the replacement upload`() {
        val document = InputAttachment(fileName = "same.pdf", uri = Uri.parse("content://test/same"),
            mimeType = "application/pdf", kind = InputAttachment.Kind.DOCUMENT)
        val replacement = "committed".toByteArray()
        class Stop : RuntimeException()
        var stopped = false
        fun ingest(check: () -> Unit, open: () -> InputStream) = ChatAttachmentIngest.prepare(
            attachments = listOf(document), sessionId = sid, filesDir = filesDir, mediaStore = store,
            openStream = { open() }, clockMs = { 1000L }, onBudgetMutated = {},
            fileUri = { Uri.fromFile(it) }, checkCancelled = check,
        )
        val failure = runCatching {
            ingest({ if (stopped) throw Stop() }) {
                // Reenter while the old provider has not returned a stream yet.
                stopped = true
                val retried = ingest({}) { ByteArrayInputStream(replacement) }
                assertEquals(listOf("same.pdf"), retried.attachmentNames)
                ByteArrayInputStream("stale".toByteArray())
            }
        }
        assertTrue(failure.exceptionOrNull() is Stop)
        assertEquals("same.pdf", uploadFiles().single().name)
        assertArrayEquals(replacement, uploadFiles().single().readBytes())
    }

    @Test fun `stopping while the image is copied removes what was written and stops the send`() = ImageRealJvmCodec.with {
        val raw = F.jpeg(4032, 3024)
        var calls = 0
        class Stop : RuntimeException()
        try {
            prepare(mapOf("photo.jpg" to raw), check = { if (++calls > 3) throw Stop() })
            fail("the stop must reach the caller")
        } catch (e: Stop) {
            // expected
        }
        assertEquals(emptyList<File>(), mediaFiles())
        assertEquals(emptyList<File>(), uploadFiles())
    }

    @Test fun `an image that cannot be stored is reported`() = ImageRealJvmCodec.with {
        File(filesDir, "minis-sessions/$sid/attachments").mkdirs()
        uploads.writeText("not a directory")
        val run = Run()
        val prepared = prepare(mapOf("photo.jpg" to F.jpeg(800, 600)), run)
        assertEquals(listOf("photo.jpg"), run.unsaved)
        uploads.delete()
        assertTrue(prepared.imageParts.isEmpty() && prepared.mediaRefPartsJson.isEmpty())
    }

    // -- the history rebuild -------------------------------------------------------

    private fun entity(parts: String) =
        MessageEntity(id = "u1", sessionId = sid, role = "user", partsJson = parts, createdAt = 0L, sortOrder = 0)

    @Test fun `a rebuilt turn resends exactly what the first send sent`() = ImageRealJvmCodec.with {
        for (raw in listOf(F.jpeg(4032, 3024), F.jpeg(800, 600))) {
            wipe()
            val prepared = prepare(mapOf("photo.jpg" to raw))
            val parts = ChatPartsJson.buildUserPartsJson("look", prepared.mediaRefPartsJson)
            val rebuilt = ChatHistoryRebuild.toLLMMessage(entity(parts), store.mediaBaseDir) { null }
            assertArrayEquals(prepared.imageParts.single().data, rebuilt.imageParts.single().data)
        }
    }

    @Test fun `an image stored by an older build is rebuilt as before`() = ImageRealJvmCodec.with {
        // What every build before this one wrote: saveMedia of the whole byte array.
        val raw = F.jpeg(4032, 3024)
        val ref = store.saveMedia(raw, "image/jpeg", sid, "old.jpg")
        val parts = ChatPartsJson.buildUserPartsJson("look", listOf(ChatPartsJson.buildMediaRefPartJson(ref, "/var/minis/attachments/uploads/old.jpg")))
        val rebuilt = ChatHistoryRebuild.toLLMMessage(entity(parts), store.mediaBaseDir) { null }
        assertArrayEquals(ImageBudget.downscaleForModel(raw)!!.bytes, rebuilt.imageParts.single().data)
        assertTrue(rebuilt.contentParts.any { it is AgentContentPart.Text && it.text.startsWith("[Image downscaled before sending") })
    }

    @Test fun `a stored original that cannot be decoded and is large becomes one line for the model`() = ImageRealJvmCodec.with {
        val ref = store.saveMedia(junk(5 * 1024 * 1024), "image/jpeg", sid, "old-fake.jpg")
        val parts = ChatPartsJson.buildUserPartsJson("look", listOf(ChatPartsJson.buildMediaRefPartJson(ref, "/var/minis/attachments/uploads/old-fake.jpg")))
        val rebuilt = ChatHistoryRebuild.toLLMMessage(entity(parts), store.mediaBaseDir) { null }
        assertTrue(rebuilt.imageParts.isEmpty())
        val line = "[Attached image omitted: it could not be decoded as an image. The file is at /var/minis/attachments/uploads/old-fake.jpg.]"
        assertTrue(rebuilt.contentParts.any { it is AgentContentPart.Text && it.text == line })
    }

    @Test fun `the rebuild does not read the stored original whole`() {
        val src = ProductionSources.read("ui/chat/ChatViewModel.kt")
        val rebuild = src.substringAfter("fun toLLMMessage(").substringBefore("internal data class PreparedAttachments(")
        assertFalse(rebuild.contains("val original = try { file.readBytes() }"))
        assertTrue(rebuild.contains("ImageBudget.modelImageFromStoredFile(file)"))
        assertTrue("the image limit of FIX-261121-01 is kept", rebuild.contains("if (storedBytes > AttachmentLimits.MAX_IMAGE_BYTES) {"))
    }

    // -- the notice ------------------------------------------------------------------

    @Test fun `the chat tells the user, in every language`() {
        val vm = ProductionSources.read("ui/chat/ChatViewModel.kt")
        assertTrue(vm.contains("_attachmentImageAsFileEvent.tryEmit(names.size)"))
        val screen = ProductionSources.read("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("viewModel.attachmentImageAsFileEvent.collect"))
        assertTrue(screen.contains("R.string.attachment_image_as_file"))
        val res = File(ProductionSources.mainRoot()!!, "../../../../res").canonicalFile
        val dirs = res.listFiles { f -> f.isDirectory && File(f, "strings_attachment_limits.xml").exists() }!!
        assertTrue(dirs.size >= 26)
        for (d in dirs) {
            val text = File(d, "strings_attachment_limits.xml").readText()
            assertTrue(d.name, text.contains("<string name=\"attachment_image_as_file\">") && text.contains("%1\$d"))
        }
        assertEquals(100L * 1024 * 1024, AttachmentLimits.MAX_IMAGE_BYTES)
    }
}
