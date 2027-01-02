package com.openminis.app.data

import com.openminis.app.data.session.SessionStorage
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * [FIX-261105-13] (INV-261105-03 F3) A duplicated chat's own copy of the
 * session folder, `<filesDir>/minis-sessions/<id>/` (attachments, offloads,
 * workspace, browser). Before, a duplicate shared nothing on disk: its shell
 * saw an empty /var/minis/attachments and workspace, although the copied
 * messages refer to files there.
 *
 * Same rules as Windows `copy_session_dir` and iOS
 * `SessionForkManager.copySessionFiles`, except that `browser/` is copied:
 * on Android it holds downloads and snapshots the messages refer to, not a
 * WebView profile. Symlinks are skipped (a link can point outside the
 * session). Duplicate is best effort per file; a branch requires an independent copy.
 */
object SessionFolderCopy {
    private const val TAG = "SessionFolderCopy"

    private val SESSION_ID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val BRANCH_SOURCE_ID = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")
    private val DATE_PARTS = arrayOf(Regex("[0-9]{4}"), Regex("[0-9]{2}"), Regex("[0-9]{2}"))

    private data class ParsedBranchPath(
        val rootName: String,
        val parts: List<String>,
        val ownerIndex: Int,
        val ownerOffset: Int,
    )

    /** Copies `minis-sessions/<from>` to `minis-sessions/<to>`; returns the files copied. */
    fun copy(filesDir: File, from: String, to: String): Int {
        // A non-UUID id could name something that is not a session folder.
        if (!SESSION_ID.matches(from) || !SESSION_ID.matches(to)) return 0
        val root = File(filesDir, "minis-sessions")
        val source = File(root, from)
        if (!source.isDirectory) return 0
        return copyTree(source, File(root, to))
    }

    // Backup IDs can be valid database keys without being safe session directory names.
    internal fun canCopyBranchFiles(from: String, to: String): Boolean =
        from != to && SESSION_ID.matches(to) && isSafeBranchId(from)

    /** Character offset of the owner component in a safe branch path shape. */
    internal fun branchOwnerOffset(relativePath: String): Int? = parseBranchPath(relativePath)?.ownerOffset

    /**
     * The physical key of a branch file, independent of how the JSON spells
     * its root: `media/yyyy/MM/dd/<owner>/…` and the bare dated form
     * `yyyy/MM/dd/<owner>/…` are the same file on disk. `required` and the
     * copy walk must agree on this key or a copy can never clear its slot.
     */
    internal fun branchFileKey(relativePath: String): String? {
        val parsed = parseBranchPath(relativePath) ?: return null
        val owner = parsed.parts[parsed.ownerIndex]
        val suffix = parsed.parts.subList(parsed.ownerIndex, parsed.parts.size).joinToString("/")
        return if (parsed.rootName == "media") {
            // Keep the date prefix; only the spelling of the root is normalised.
            "media/" + parsed.parts.subList(0, parsed.ownerIndex).joinToString("/") + "/" + suffix
        } else {
            "minis-sessions/" + suffix
        }
    }

    /** Resolve a safe existing branch file or owner directory. */
    internal fun safeBranchPath(filesDir: File, relativePath: String, requireFile: Boolean = true): File? {
        val parsed = parseBranchPath(relativePath) ?: return null
        val root = File(filesDir, parsed.rootName).toPath()
        val owner = parsed.parts[parsed.ownerIndex]
        if (!isSafeBranchId(owner) || Files.isSymbolicLink(root)) return null
        val target = parsed.parts.fold(root) { path, part -> path.resolve(part) }
        if (!target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) return null
        if (!noSymbolicLinks(root, target)) return null
        val ownerDir = parsed.parts.take(parsed.ownerIndex + 1).fold(root) { path, part -> path.resolve(part) }
        // A shape-only check (requireFile = false) is also used for a model copy
        // whose owner tree is already gone: the reference is still safe to re-point,
        // and replay falls back to the uploads original. Every real file check still
        // requires the owner directory to exist.
        if (requireFile && !Files.isDirectory(ownerDir, LinkOption.NOFOLLOW_LINKS)) return null
        if (!requireFile && Files.exists(ownerDir, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(ownerDir, LinkOption.NOFOLLOW_LINKS)
        ) return null
        if (requireFile && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return null
        return target.toFile()
    }

    /** Copy before opening the DB transaction; undo only the roots this attempt created. */
    internal suspend fun withBranchFiles(
        filesDir: File,
        from: String,
        to: String,
        required: Set<String> = emptySet(),
        externalCopies: Map<String, String> = emptyMap(),
        write: suspend (copied: Boolean) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            if (!canCopyBranchFiles(from, to)) {
                if (required.isNotEmpty()) throw BranchAttachmentException()
                return@withContext write(false)
            }
            // A text-only import must not acquire unrelated files just because its key matches a directory.
            if (required.isEmpty() && !SESSION_ID.matches(from)) return@withContext write(false)
            val storage = SessionStorage(filesDir)
            val created = mutableListOf<File>()
            // Canonical physical keys: the bare dated form and the media/-prefixed
            // form name the same file, and the walk reports only the latter.
            // Callers register filesDir-relative keys (`media/…`, `minis-sessions/…`).
            val missing = required.mapTo(mutableSetOf()) { it }
            // Compare names from the no-follow walk. Never open a path supplied by message JSON.
            val copied: (Path) -> Unit = { file ->
                if (missing.isNotEmpty()) {
                    val relative = file.toFile().relativeTo(filesDir).invariantSeparatorsPath
                    missing.remove(relative)
                }
            }
            var staged = false
            try {
                copyBranchDir(storage.sessionsRoot, from, to, created, copied)
                for (day in storage.mediaDays(strict = true)) {
                    copyBranchDir(day, from, to, created, copied)
                }
                for ((source, target) in externalCopies.entries.distinctBy { branchFileKey(it.key) ?: it.key }) {
                    copyRequiredFile(filesDir, source, target, created, copied)
                }
                if (missing.isNotEmpty()) throw IOException("A referenced attachment was not copied")
                staged = true
                write(true)
            } catch (failure: Throwable) {
                // No suspensions: cancellation must not interrupt cleanup between dates.
                for (dir in created.asReversed()) {
                    runCatching { check(storage.deleteTreeNoFollow(dir)) { "Branch directory not removed" } }
                        .onFailure { cleanup ->
                            failure.addSuppressed(cleanup)
                            AppLogger.warning(TAG, "Branch cleanup failed: ${cleanup.javaClass.simpleName}")
                        }
                }
                if (!staged && (failure is IOException || failure is SecurityException)) {
                    throw BranchAttachmentException(failure)
                }
                throw failure
            }
        }
    }

    private fun copyRequiredFile(
        filesDir: File,
        sourceRelativePath: String,
        targetRelativePath: String,
        created: MutableList<File>,
        copied: (Path) -> Unit,
    ) {
        val source = safeBranchPath(filesDir, sourceRelativePath) ?:
            throw IOException("Referenced branch file is missing or unsafe")
        val target = destinationBranchPath(filesDir, targetRelativePath) ?:
            throw IOException("Branch destination is unsafe")
        ensureDestinationParents(target, filesDir, targetRelativePath, created)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Branch destination already exists")
        }
        Files.copy(source.toPath(), target, LinkOption.NOFOLLOW_LINKS)
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("Branch file changed during copy")
        }
        created += target.toFile()
        copied(source.toPath())
    }

    private fun destinationBranchPath(filesDir: File, relativePath: String): Path? {
        val parsed = parseBranchPath(relativePath) ?: return null
        val root = File(filesDir, parsed.rootName).toPath()
        if (Files.isSymbolicLink(root)) return null
        val target = parsed.parts.fold(root) { path, part -> path.resolve(part) }
        if (!target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) return null
        if (!noSymbolicLinks(root, target)) return null
        return target
    }

    private fun ensureDestinationParents(
        target: Path,
        filesDir: File,
        relativePath: String,
        created: MutableList<File>,
    ) {
        val parsed = parseBranchPath(relativePath) ?: throw IOException("Branch destination is unsafe")
        var cursor = File(filesDir, parsed.rootName).toPath()
        val root = cursor
        for (part in parsed.parts.dropLast(1)) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) throw IOException("Branch destination contains a link")
            if (Files.notExists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(cursor)
                created += cursor.toFile()
            } else if (!Files.isDirectory(cursor, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Branch destination parent is not a directory")
            }
        }
        if (!target.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())) {
            throw IOException("Branch destination escaped storage root")
        }
    }

    private fun parseBranchPath(relativePath: String): ParsedBranchPath? {
        if (relativePath.isEmpty() || relativePath.contains('\\') || relativePath.contains('\u0000')) return null
        val parts = relativePath.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.any(Char::isISOControl) }) return null
        val prefixedMedia = parts.firstOrNull() == "media" && hasDateParts(parts, 1)
        val datedMedia = hasDateParts(parts, 0)
        val rootName = if (prefixedMedia || datedMedia) "media" else "minis-sessions"
        val relativeParts = if (prefixedMedia) parts.drop(1) else parts
        val ownerIndex = if (prefixedMedia || datedMedia) 3 else 0
        if (relativeParts.size <= ownerIndex) return null
        val ownerOffset = if (prefixedMedia || datedMedia) {
            relativeParts.take(ownerIndex).joinToString("/").length + 1 + if (prefixedMedia) "media/".length else 0
        } else 0
        return ParsedBranchPath(rootName, relativeParts, ownerIndex, ownerOffset)
    }

    private fun hasDateParts(parts: List<String>, start: Int): Boolean =
        parts.size > start + 2 && DATE_PARTS.indices.all { DATE_PARTS[it].matches(parts[start + it]) }

    private fun noSymbolicLinks(root: Path, target: Path): Boolean {
        if (Files.isSymbolicLink(root)) return false
        var current = root
        for (part in root.relativize(target)) {
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) return false
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) break
        }
        return true
    }

    private fun isSafeBranchId(id: String): Boolean =
        BRANCH_SOURCE_ID.matches(id) && ".." !in id && !id.endsWith('.')

    private fun copyBranchDir(
        parent: File, from: String, to: String, created: MutableList<File>, copied: (Path) -> Unit,
    ) {
        if (Files.isSymbolicLink(parent.toPath())) return
        val source = File(parent, from).toPath()
        if (Files.notExists(source, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(source)) return
        val dest = File(parent, to).toPath()
        // No FOLLOW_LINKS, no overwrite, and listing or copying errors propagate to the caller.
        Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.createDirectory(dest.resolve(source.relativize(dir)))
                if (dir == source) created.add(dest.toFile())
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file == source) throw IOException("Expected a session directory")
                if (attrs.isRegularFile) {
                    val target = dest.resolve(source.relativize(file))
                    Files.copy(file, target, LinkOption.NOFOLLOW_LINKS)
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Session file changed during copy")
                    }
                    copied(file)
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    internal fun copyTree(source: File, dest: File): Int {
        var copied = 0
        val children = source.listFiles() ?: return 0
        dest.mkdirs()
        for (child in children) {
            if (Files.isSymbolicLink(child.toPath())) continue
            val target = File(dest, child.name)
            if (child.isDirectory) {
                copied += copyTree(child, target)
            } else if (child.isFile) {
                runCatching { child.copyTo(target, overwrite = false) }
                    .onSuccess { copied += 1 }
                    .onFailure { AppLogger.warning(TAG, "copy ${child.name} failed: ${it.javaClass.simpleName}") }
            }
        }
        return copied
    }
}
