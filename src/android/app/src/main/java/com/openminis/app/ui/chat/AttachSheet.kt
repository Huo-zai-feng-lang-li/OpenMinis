package com.openminis.app.ui.chat

import android.Manifest
import android.content.ContentUris
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.openminis.app.R
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [T-android-media-gallery] The composer's attach sheet, rebuilt to match the
 * shape Doubao uses:
 *
 *   collapsed  — three entry cards (camera / album / file) over a strip of
 *                recent media; swiping up (or tapping a shot) expands it;
 *   expanded   — "All photos ▾" header with an album dropdown, a full grid
 *                with drag-to-select, and the N/limit footer.
 *
 * Why not the system picker: `PickMultipleVisualMedia` hands the job to the
 * photo-picker activity, which on Android 14+ is the sandboxed "secure access"
 * surface — no album browsing, no drag selection. Doubao and every messenger
 * instead own the grid: `com.larus.photopicker.v2.impl.data
 * .ContentResolverMediaSource` queries `MediaStore.Images/Video` and folds the
 * rows on `bucket_id` / `bucket_display_name`, exactly like the repository
 * below. The system picker stays reachable from the overflow for users who
 * prefer per-item grants.
 */

// MediaColumns.BUCKET_ID is API 29+ while this module ships minSdk 26. The
// columns are populated by the media provider on 26-28 too, so the literal
// names keep one code path for every version (same choice Doubao makes).
private const val COL_BUCKET_ID = "bucket_id"
private const val COL_BUCKET_NAME = "bucket_display_name"

private const val PAGE_SIZE = 240
private const val RECENT_ROWS = 3
private const val GRID_COLUMNS = 4

/** Selection accent: a warm amber that reads on both light and dark grids. */
private val SelectAccent = Color(0xFFFFB020)

data class MediaBucket(
    val id: String,
    val name: String,
    val count: Int,
    val cover: Uri? = null,
)

data class MediaEntry(
    val id: Long,
    val uri: Uri,
    val name: String,
    val mimeType: String,
    val isVideo: Boolean,
    val bucketId: String,
    val bucketName: String,
    val dateAdded: Long,
)

private object MediaGalleryRepository {

    private fun filesUri(): Uri = MediaStore.Files.getContentUri("external")

    private val mediaTypeSelection: String =
        MediaStore.Files.FileColumns.MEDIA_TYPE + " IN (" +
            MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE + "," +
            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO + ")"

    suspend fun buckets(context: Context): List<MediaBucket> = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            COL_BUCKET_ID,
            COL_BUCKET_NAME,
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
        )
        val counts = LinkedHashMap<String, Int>()
        val names = LinkedHashMap<String, String>()
        val covers = LinkedHashMap<String, Uri>()
        runCatching {
            // Newest first: the first row a bucket yields is also its cover.
            context.contentResolver.query(
                filesUri(),
                projection,
                mediaTypeSelection,
                null,
                "${MediaStore.Files.FileColumns.DATE_ADDED} DESC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(COL_BUCKET_ID)
                val nameCol = c.getColumnIndexOrThrow(COL_BUCKET_NAME)
                val fileIdCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val typeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
                var guard = 0
                while (c.moveToNext() && guard < 60_000) {
                    guard++
                    val id = c.getString(idCol) ?: continue
                    names[id] = c.getString(nameCol)?.takeIf { it.isNotBlank() } ?: id
                    counts[id] = (counts[id] ?: 0) + 1
                    if (!covers.containsKey(id)) {
                        val fileId = c.getLong(fileIdCol)
                        val base = if (c.getInt(typeCol) ==
                            MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                        ) {
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        } else {
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        }
                        covers[id] = ContentUris.withAppendedId(base, fileId)
                    }
                }
            }
        }
        counts.map { (id, count) ->
            MediaBucket(id, names[id] ?: id, count, covers[id])
        }.sortedByDescending { it.count }
    }

    suspend fun items(
        context: Context,
        bucketId: String?,
        offset: Int,
        limit: Int = PAGE_SIZE,
    ): List<MediaEntry> = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATE_ADDED,
            COL_BUCKET_ID,
            COL_BUCKET_NAME,
        )
        val selection = if (bucketId == null) {
            mediaTypeSelection
        } else {
            "$mediaTypeSelection AND $COL_BUCKET_ID = ?"
        }
        val selectionArgs = if (bucketId == null) emptyArray<String>() else arrayOf(bucketId)
        val sort = "${MediaStore.Files.FileColumns.DATE_ADDED} DESC"
        val out = ArrayList<MediaEntry>(limit)

        fun consume(cursor: Cursor?) {
            cursor ?: return
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val typeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
            val bucketIdCol = cursor.getColumnIndexOrThrow(COL_BUCKET_ID)
            val bucketNameCol = cursor.getColumnIndexOrThrow(COL_BUCKET_NAME)
            cursor.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val id = c.getLong(idCol)
                    val mediaType = c.getInt(typeCol)
                    val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    val mime = c.getString(mimeCol) ?: if (isVideo) "video/mp4" else "image/jpeg"
                    val base = if (isVideo) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    val bucket = c.getString(bucketIdCol) ?: ""
                    val bucketName =
                        c.getString(bucketNameCol)?.takeIf { it.isNotBlank() } ?: bucket
                    out.add(
                        MediaEntry(
                            id = id,
                            uri = ContentUris.withAppendedId(base, id),
                            name = c.getString(nameCol) ?: "media",
                            mimeType = mime,
                            isVideo = isVideo,
                            bucketId = bucket,
                            bucketName = bucketName,
                            dateAdded = c.getLong(dateCol),
                        ),
                    )
                }
            }
        }

        // LIMIT must ride in the query-args bundle, NOT appended to the sort
        // order: Android 16's MediaProvider rejects that with
        // "IllegalArgumentException: Invalid token LIMIT" (verified on device,
        // 2026-11-29) and the old code swallowed the throw as an empty list.
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            if (selectionArgs.isNotEmpty()) {
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
            }
            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, sort)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            putInt(ContentResolver.QUERY_ARG_OFFSET, offset)
        }
        try {
            consume(context.contentResolver.query(filesUri(), projection, args, null))
        } catch (t: Throwable) {
            AppLogger.warning("MediaGallery", "query args rejected: ${t.message}")
            // Fallback for providers that ignore QUERY_ARG_LIMIT: plain query,
            // then slice the window locally.
            try {
                val all = ArrayList<MediaEntry>()
                consumeInto(
                    context,
                    projection,
                    selection,
                    if (selectionArgs.isEmpty()) null else selectionArgs,
                    sort,
                    all,
                )
                out.clear()
                out.addAll(all.drop(offset).take(limit))
            } catch (t2: Throwable) {
                AppLogger.warning("MediaGallery", "plain query failed: ${t2.message}")
            }
        }
        out
    }

    /** Reads every matching row; only used by the fallback path above. */
    private fun consumeInto(
        context: Context,
        projection: Array<String>,
        selection: String,
        selectionArgs: Array<String>?,
        sort: String,
        into: MutableList<MediaEntry>,
    ) {
        context.contentResolver.query(filesUri(), projection, selection, selectionArgs, sort)
            ?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
                val typeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
                val mimeCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val dateCol = c.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_ADDED)
                val bucketIdCol = c.getColumnIndexOrThrow(COL_BUCKET_ID)
                val bucketNameCol = c.getColumnIndexOrThrow(COL_BUCKET_NAME)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val mediaType = c.getInt(typeCol)
                    val isVideo = mediaType == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    val mime = c.getString(mimeCol) ?: if (isVideo) "video/mp4" else "image/jpeg"
                    val base = if (isVideo) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    val bucket = c.getString(bucketIdCol) ?: ""
                    val bucketName =
                        c.getString(bucketNameCol)?.takeIf { it.isNotBlank() } ?: bucket
                    into.add(
                        MediaEntry(
                            id = id,
                            uri = ContentUris.withAppendedId(base, id),
                            name = c.getString(nameCol) ?: "media",
                            mimeType = mime,
                            isVideo = isVideo,
                            bucketId = bucket,
                            bucketName = bucketName,
                            dateAdded = c.getLong(dateCol),
                        ),
                    )
                }
            }
    }
}

private fun hasFullMediaAccess(context: Context): Boolean = when {
    Build.VERSION.SDK_INT >= 33 -> ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_MEDIA_IMAGES,
    ) == PackageManager.PERMISSION_GRANTED
    else -> ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_EXTERNAL_STORAGE,
    ) == PackageManager.PERMISSION_GRANTED
}

/** Android 14+: the user granted "select photos" instead of "allow all". */
private fun hasPartialMediaAccess(context: Context): Boolean =
    Build.VERSION.SDK_INT >= 34 && ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
    ) == PackageManager.PERMISSION_GRANTED

private fun mediaPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= 34 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
    )
    Build.VERSION.SDK_INT >= 33 -> arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

private enum class AttachPane { Blocks, Albums, Grid }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachSheet(
    maxSelection: Int,
    onDismiss: () -> Unit,
    /**
     * [T-1.77-attach-ssot] The composer's attachments, uri → 1-based order.
     * This is the sheet's ONLY selection state: closing and reopening the
     * panel, or removing a chip above the keyboard, both land here.
     */
    preselected: Map<String, Int>,
    /** One commit for a whole marquee gesture, in display order. */
    onSelect: (List<MediaEntry>) -> Unit,
    /** One commit for a whole marquee gesture, every uri it un-picked. */
    onDeselect: (List<Uri>) -> Unit,
    onTakePhoto: () -> Unit,
    onAddFile: () -> Unit,
    onUseSystemPicker: (() -> Unit)? = null,
    /**
     * [T-2.00-attach-inline-composer] Doubao keeps the message box above the
     * attachment panel: picking a photo leaves the chip row and the caret
     * visible, so you can add a caption and send without closing the sheet and
     * reopening the keyboard. The sheet therefore hosts a compact copy of the
     * composer that is bound to the SAME state as the real one — [inputText]
     * plus the composer's attachment list — so nothing is duplicated or lost
     * when the sheet closes.
     */
    attachments: List<InputAttachment> = emptyList(),
    inputText: String = "",
    onInputChange: (String) -> Unit = {},
    onRemoveAttachment: (InputAttachment) -> Unit = {},
    onSend: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // [T-android-attach-collapsed-first] The sheet always opens at the compact
    // height (three cards + recent strip); only an explicit swipe-up or the
    // Album card promotes it to the full grid. SheetValue alone cannot drive
    // this: with a compact content height the sheet *is* Expanded at rest.
    var pane by remember { mutableStateOf(AttachPane.Blocks) }
    // [T-android-attach-single-anchor] Only Hidden + Expanded exist here: the
    // content height *is* the resting height, so the compact pane sits at 52%
    // and the grid at 100% without a partial anchor to settle against. The old
    // two-anchor setup let the sheet's own settle cancel expand() and left the
    // grid clipped until a second swipe.
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var permissionTick by remember { mutableIntStateOf(0) }
    var hasAccess by remember(permissionTick) {
        mutableStateOf(hasFullMediaAccess(context) || hasPartialMediaAccess(context))
    }
    var partial by remember(permissionTick) {
        mutableStateOf(!hasFullMediaAccess(context) && hasPartialMediaAccess(context))
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // The result map is unreliable across OEMs (already-granted entries can
        // arrive as false or missing), so re-read the live state instead.
        hasAccess = hasFullMediaAccess(context) || hasPartialMediaAccess(context)
        partial = !hasFullMediaAccess(context) && hasPartialMediaAccess(context)
        permissionTick++
    }
    val requestAccess = { permissionLauncher.launch(mediaPermissions()); Unit }

    var buckets by remember { mutableStateOf<List<MediaBucket>>(emptyList()) }
    var selectedBucket by remember { mutableStateOf<MediaBucket?>(null) }
    var items by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var exhausted by remember { mutableStateOf(false) }
    // id → badge for the cells the composer already holds. Derived, never
    // stored: the composer is the single source of truth.
    val selectedIndexById = remember(preselected, items) {
        val out = HashMap<Long, Int>(preselected.size * 2)
        for (entry in items) preselected[entry.uri.toString()]?.let { out[entry.id] = it }
        out
    }

    fun toggle(entry: MediaEntry) {
        val uri = entry.uri.toString()
        if (preselected.containsKey(uri)) {
            onDeselect(listOf(entry.uri))
        } else if (preselected.size < maxSelection) {
            onSelect(listOf(entry))
        }
    }

    // Any change to access, album or a returned permission dialog reloads the
    // first page; the grid itself keeps its own paging state.
    LaunchedEffect(hasAccess, selectedBucket, permissionTick) {
        if (!hasAccess) return@LaunchedEffect
        loading = true
        exhausted = false
        items = emptyList()
        if (buckets.isEmpty()) buckets = MediaGalleryRepository.buckets(context)
        val first = MediaGalleryRepository.items(context, selectedBucket?.id, 0)
        items = first
        exhausted = first.size < PAGE_SIZE
        loading = false
    }

    fun openPane(target: AttachPane) {
        if (!hasAccess) {
            requestAccess()
            return
        }
        pane = target
        scope.launch { sheetState.expand() }
    }

    // [T-2.00-attach-inline-composer] One compact composer, shared by both
    // panes and bound to the real composer's state. MainActivity runs
    // adjustResize, so when the caret is focused the window shrinks and this
    // row rides up above the keyboard on its own — no imePadding needed (adding
    // it here would double-count the inset).
    val inlineComposer: @Composable () -> Unit = {
        SheetComposer(
            attachments = attachments,
            text = inputText,
            onTextChange = onInputChange,
            onRemove = onRemoveAttachment,
            onSend = onSend,
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        when (pane) {
            AttachPane.Blocks -> CollapsedPane(
                // [T-2.03-attach-strip-height] Wrap the content instead of
                // pinning the pane to 52% of the screen: a fixed pane taller
                // than its content is exactly the black band the user saw under
                // the photo strip.
                modifier = Modifier.fillMaxWidth(),
                composer = inlineComposer,
                items = items,
                hasAccess = hasAccess,
                loading = loading,
                onTakePhoto = onTakePhoto,
                onAddFile = onAddFile,
                onOpenAlbum = { openPane(AttachPane.Albums) },
                onTapEntry = { entry ->
                    if (!hasAccess) requestAccess() else toggle(entry)
                },
                onSwipeUp = { openPane(AttachPane.Grid) },
                onRequestAccess = requestAccess,
                selectedIndexById = selectedIndexById,
                preselected = preselected,
                onCommit = { added, removed ->
                    if (removed.isNotEmpty()) onDeselect(removed)
                    if (added.isNotEmpty()) onSelect(added)
                },
                selectionCount = preselected.size,
                maxSelection = maxSelection,
            )

            AttachPane.Albums -> AlbumListPane(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(1f),
                buckets = buckets,
                allCover = items.firstOrNull()?.uri,
                selectedBucket = selectedBucket,
                onBack = { pane = AttachPane.Blocks },
                onClose = onDismiss,
                onSelectAll = {
                    selectedBucket = null
                    pane = AttachPane.Grid
                    scope.launch { sheetState.expand() }
                },
                onSelectBucket = { bucket ->
                    selectedBucket = bucket
                    pane = AttachPane.Grid
                    scope.launch { sheetState.expand() }
                },
            )

            AttachPane.Grid -> GalleryPane(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(1f),
                composer = inlineComposer,
                items = items,
                loading = loading,
                loadingMore = loadingMore,
                exhausted = exhausted,
                onLoadMore = {
                    if (!loadingMore && !exhausted) {
                        loadingMore = true
                        scope.launch {
                            val next =
                                MediaGalleryRepository.items(context, selectedBucket?.id, items.size)
                            items = items + next.filter { n -> items.none { it.id == n.id } }
                            exhausted = next.size < PAGE_SIZE
                            loadingMore = false
                        }
                    }
                },
                hasAccess = hasAccess,
                partial = partial,
                preselected = preselected,
                maxSelection = maxSelection,
                onToggle = { toggle(it) },
                onCommit = { added, removed ->
                    // Order matters: drop first so a re-pick cannot bounce off
                    // the 50-item cap, then append the gesture's picks at once.
                    if (removed.isNotEmpty()) onDeselect(removed)
                    if (added.isNotEmpty()) onSelect(added)
                },
                onRequestAccess = requestAccess,
                onManagePartial = { permissionLauncher.launch(mediaPermissions()) },
                onClose = onDismiss,
                onSystemPicker = onUseSystemPicker,
                onOpenAlbums = { pane = AttachPane.Albums },
                onClearSelection = {
                    onDeselect(preselected.keys.map(Uri::parse))
                },
            )
        }
    }
}

/**
 * [T-2.00-attach-inline-composer] The message box that lives INSIDE the attach
 * sheet, matching Doubao: chips on top, a capsule input under them, send on the
 * right. It is a copy of the composer's *look*, never of its state — the text
 * and the attachment list are the ones the ViewModel already owns, so typing
 * here types into the real input and removing a chip here removes it from the
 * real message. That is what lets the sheet stay open while you caption a photo
 * and send in one motion.
 *
 * Deliberately not reusing the ChatScreen composer: that one is ~800 lines of
 * voice, model picker, thinking toggle and queue, and it sits behind
 * `ModalBottomSheet`, so it would be covered by the sheet anyway.
 */
@Composable
private fun SheetComposer(
    attachments: List<InputAttachment>,
    text: String,
    onTextChange: (String) -> Unit,
    onRemove: (InputAttachment) -> Unit,
    onSend: () -> Unit,
) {
    val canSend = text.isNotBlank() || attachments.isNotEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        if (attachments.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(attachments, key = { it.id }) { attachment ->
                    AttachmentChip(
                        attachment = attachment,
                        onRemove = { onRemove(attachment) },
                    )
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (text.isEmpty()) {
                        Text(
                            text = stringResource(R.string.attach_sheet_input_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = SolidColor(SelectAccent),
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(
                        if (canSend) SelectAccent
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                IconButton(onClick = onSend, enabled = canSend) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = stringResource(R.string.send),
                        tint = if (canSend) Color.White
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun CollapsedPane(
    modifier: Modifier,
    composer: @Composable () -> Unit,
    items: List<MediaEntry>,
    hasAccess: Boolean,
    loading: Boolean,
    onTakePhoto: () -> Unit,
    onAddFile: () -> Unit,
    onOpenAlbum: () -> Unit,
    onTapEntry: (MediaEntry) -> Unit,
    onSwipeUp: () -> Unit,
    onRequestAccess: () -> Unit,
    selectedIndexById: Map<Long, Int>,
    /**
     * [T-1.78-attach-drag-everywhere] Same contract as the full grid: the
     * composer is the only owner of the selection, and a drag is committed in
     * one batch when the finger lifts.
     */
    preselected: Map<String, Int>,
    onCommit: (added: List<MediaEntry>, removed: List<Uri>) -> Unit,
    selectionCount: Int,
    maxSelection: Int,
) {
    // [T-1.78-attach-drag-everywhere] A plain holder, not state: the strip
    // gesture only needs to tell the swipe-to-expand handler "this drag is a
    // selection", and that must not cost a recomposition.
    val stripDrag = remember { booleanArrayOf(false) }
    // A short upward flick anywhere in the panel expands it, the same gesture
    // Doubao's sheet answers to. The handler runs on the Initial pass and never
    // consumes, so the sheet's own drag handle keeps working.
    val swipeModifier = Modifier.pointerInput(Unit) {
        awaitEachGesture {
            var travelled = 0f
            var promoted = false
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: break
                // The strip claimed this pointer: paint, do not expand.
                if (stripDrag[0]) break
                if (change.changedToUpIgnoreConsumed()) {
                    // A slow drag that never crossed the threshold on a move
                    // still counts if it ends far enough up.
                    if (!promoted && travelled < -48.dp.toPx()) onSwipeUp()
                    break
                }
                travelled += change.position.y - change.previousPosition.y
                if (!promoted && travelled < -48.dp.toPx()) {
                    // Claim the gesture on the Initial pass: the sheet's own
                    // draggable never starts, so its partial-anchor settle can
                    // not cancel the expand() that takes us full screen.
                    change.consume()
                    promoted = true
                    onSwipeUp()
                } else if (promoted) {
                    change.consume()
                }
            }
        }
    }

    Column(modifier.then(swipeModifier)) {
        // [T-2.00-attach-inline-composer] Doubao's order: the message box sits
        // ABOVE the entry blocks, so the chips you just picked stay visible
        // while you add a caption, and the keyboard never covers them.
        composer()
        HorizontalDivider(
            modifier = Modifier.padding(top = 2.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
        )
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EntryBlock(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.media_block_camera),
                icon = Icons.Default.CameraAlt,
                onClick = onTakePhoto,
            )
            EntryBlock(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.media_block_album),
                icon = Icons.Default.PhotoLibrary,
                onClick = onOpenAlbum,
            )
            EntryBlock(
                modifier = Modifier.weight(1f),
                label = stringResource(R.string.media_block_file),
                icon = Icons.Default.Description,
                onClick = onAddFile,
            )
        }

        Spacer(Modifier.height(14.dp))

        when {
            !hasAccess -> PermissionRow(onRequestAccess)
            loading && items.isEmpty() -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(220.dp),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            else -> {
                // [T-1.78-attach-drag-everywhere] The recent strip is a real
                // selection surface now: press and drag across it picks a
                // range without going full screen first.
                val stripState = rememberLazyGridState()
                val strip = remember(items) { items.take(RECENT_ROWS * GRID_COLUMNS) }
                // [T-2.03-attach-strip-height] The strip must be exactly as tall
                // as the rows it actually has. A fixed 3-row box painted a photo
                // wall with dead space under it once the composer moved in, and a
                // `weight` on the grid fought the footer's own weight for the same
                // leftover pixels (the two split it 50/50, which is why the panel
                // showed one lonely row and a black hole). Rows derived from the
                // data, height derived from the rows: no dead space either way.
                val stripRows = ((strip.size + GRID_COLUMNS - 1) / GRID_COLUMNS)
                    .coerceAtLeast(1)
                val optimistic = remember { mutableStateMapOf<Long, Int>() }
                val stripHolder = androidx.compose.runtime.rememberUpdatedState(strip)
                val pickedHolder = androidx.compose.runtime.rememberUpdatedState(preselected)
                val commitHolder = androidx.compose.runtime.rememberUpdatedState(onCommit)
                // Same stale-closure trap as the full grid: the tap must reach
                // the latest `toggle`, not the one alive when the strip was
                // first composed with an empty selection.
                val tapHolder = androidx.compose.runtime.rememberUpdatedState(onTapEntry)
                LazyVerticalGrid(
                    columns = GridCells.Fixed(GRID_COLUMNS),
                    state = stripState,
                    userScrollEnabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        // [T-2.03-attach-strip-height] Square cells plus a ratio
                        // of "columns / actual rows" keeps the strip at exactly
                        // the height its photos need — no measuring infinity, no
                        // dead space when there are fewer than 12 shots.
                        .aspectRatio(GRID_COLUMNS.toFloat() / stripRows)
                        .marqueeGridSelection(
                            gridState = stripState,
                            itemsOf = { stripHolder.value },
                            pickedOf = { pickedHolder.value },
                            maxSelection = maxSelection,
                            optimistic = optimistic,
                            // No scrolling at this height, so no edge band.
                            onEdgeSpeed = {},
                            onDragState = { stripDrag[0] = it },
                            // A quick upward flick still promotes the sheet to
                            // full screen; a slow drag across the strip picks a
                            // range instead.
                            onSwipeUp = onSwipeUp,
                            onTap = { entry -> tapHolder.value(entry) },
                            onCommit = { added, removed -> commitHolder.value(added, removed) },
                        ),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(strip, key = { it.id }) { entry ->
                        MediaCell(
                            entry = entry,
                            selectedIndex = optimistic[entry.id]
                                ?: selectedIndexById[entry.id] ?: 0,
                            onClick = { onTapEntry(entry) },
                        )
                    }
                }
            }
        }

        // [T-2.03-attach-strip-height] No `Spacer(weight(1f))` here any more: it
        // used to push the footer to the bottom, but with the pane now wrapping
        // its content the footer simply follows the strip, and the weight would
        // steal the height the strip needs.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (selectionCount > 0) {
                    stringResource(R.string.media_gallery_counter, selectionCount, maxSelection)
                } else {
                    stringResource(R.string.media_gallery_swipe_hint)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (selectionCount > 0) SelectAccent
                else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (selectionCount > 0) FontWeight.SemiBold else null,
                modifier = Modifier.weight(1f),
            )
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun EntryBlock(
    modifier: Modifier = Modifier,
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    Column(
        modifier = modifier
            .height(92.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun PermissionRow(onRequestAccess: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.media_gallery_permission_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.media_gallery_permission_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Button(onClick = onRequestAccess) {
            Text(stringResource(R.string.media_gallery_grant))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GalleryPane(
    modifier: Modifier,
    composer: @Composable () -> Unit,
    items: List<MediaEntry>,
    loading: Boolean,
    loadingMore: Boolean,
    exhausted: Boolean,
    onLoadMore: () -> Unit,
    hasAccess: Boolean,
    partial: Boolean,
    /**
     * [T-1.77-attach-ssot] The composer's attachments, uri → 1-based order.
     * The sheet keeps NO selection of its own: reopened, every badge comes
     * back from here, and a chip removed in the composer un-checks its cell.
     */
    preselected: Map<String, Int>,
    maxSelection: Int,
    onToggle: (MediaEntry) -> Unit,
    /**
     * [T-1.77-attach-batch] One commit per gesture. The drag paints a local
     * optimistic overlay; on finger-up the whole delta goes to the ViewModel
     * exactly once, instead of a write per cell per frame.
     */
    onCommit: (added: List<MediaEntry>, removed: List<Uri>) -> Unit,
    onRequestAccess: () -> Unit,
    onManagePartial: () -> Unit,
    onClose: () -> Unit,
    onSystemPicker: (() -> Unit)?,
    onOpenAlbums: () -> Unit,
    onClearSelection: () -> Unit,
) {
    val context = LocalContext.current
    val gridState = rememberLazyGridState()
    // [T-1.97-attach-select-after-tap] True once the user has tapped a photo in
    // this sheet. It is the whole "multi-select mode": while false the grid
    // scrolls, while true drags paint. Derived from the tap, not a timer, so it
    // cannot fail to arm the way a long-press window can.
    var marqueeArmed by remember { mutableStateOf(false) }
    // Empty selection = nothing to extend: give scrolling back. This also
    // covers the sheet being reopened with no attachments.
    LaunchedEffect(preselected.isEmpty()) {
        if (preselected.isEmpty()) marqueeArmed = false
    }
    var showOverflow by remember { mutableStateOf(false) }
    // [T-1.78-tap-stale] The marquee is installed once (pointerInput(Unit)),
    // so a callback captured at that moment would keep the sheet's first
    // composition forever: with an empty selection every tap re-picked the
    // cell and nothing could ever be un-picked. Route the tap through a holder.
    val toggleState = androidx.compose.runtime.rememberUpdatedState(onToggle)

    val committedCount = preselected.size
    // id → 1-based badge number for cells the composer already holds.
    val committedOrder = remember(preselected, items) {
        val out = HashMap<Long, Int>(preselected.size * 2)
        for (entry in items) preselected[entry.uri.toString()]?.let { out[entry.id] = it }
        out
    }
    // The drag's private overlay: id → badge (0 = being unpicked). Only this
    // map changes while the finger moves; nothing outside the sheet is written
    // until the gesture ends.
    val optimistic = remember { mutableStateMapOf<Long, Int>() }
    // The pointer handler is installed once, so it must read the live list and
    // selection through holders rather than the composition-time captures.
    val itemsState = androidx.compose.runtime.rememberUpdatedState(items)
    val preselectedState = androidx.compose.runtime.rememberUpdatedState(preselected)
    val commitState = androidx.compose.runtime.rememberUpdatedState(onCommit)
    // [T-1.77-attach-edge-scroll] The edge auto-scroll lives in its own
    // coroutine: the pointer handler only publishes a speed, and this loop
    // turns it into pixels every frame. That keeps the gesture free of any
    // timed await (a restricted-suspend-scope trap) and keeps scrolling while
    // the finger rests on the border without producing a single move event.
    var edgeScrollPx by remember { mutableFloatStateOf(0f) }
    // [T-1.78-attach-jank] Only spin at 60 Hz while a finger actually rests in
    // the edge band. The loop used to wake the frame clock every 16 ms for the
    // whole life of the sheet, and the expand animation paid for it.
    LaunchedEffect(Unit) {
        while (true) {
            if (edgeScrollPx != 0f) {
                gridState.dispatchRawDelta(edgeScrollPx)
                kotlinx.coroutines.delay(16)
            } else {
                kotlinx.coroutines.delay(64)
            }
        }
    }

    LaunchedEffect(hasAccess, items.size, exhausted, loading) {
        if (!hasAccess || loading || loadingMore || exhausted) return@LaunchedEffect
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { last ->
                if (last >= items.size - 12) onLoadMore()
            }
    }

    Column(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.media_gallery_close),
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenAlbums)
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.media_gallery_all_photos),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            // [T-1.98-attach-select-toggle] A visible switch for the mode that
            // 1.97 derived invisibly from "did you tap a photo yet". Users kept
            // reporting they could not drag to select because nothing on screen
            // said the grid was in scroll mode. The button states the mode and
            // flips it in one tap; tapping a photo still arms it as before.
            TextButton(onClick = { marqueeArmed = !marqueeArmed }) {
                Text(
                    stringResource(
                        if (marqueeArmed) R.string.media_select_done
                        else R.string.media_select_mode,
                    ),
                )
            }
            Box {
                IconButton(onClick = { showOverflow = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.media_gallery_more),
                    )
                }
                DropdownMenu(
                    expanded = showOverflow,
                    onDismissRequest = { showOverflow = false },
                ) {
                    if (onSystemPicker != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.media_gallery_system_picker)) },
                            onClick = {
                                showOverflow = false
                                onSystemPicker()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_gallery_settings)) },
                        onClick = {
                            showOverflow = false
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${context.packageName}"),
                                    ),
                                )
                            }
                        },
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.media_multi_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 2.dp),
        )

        if (partial) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.media_gallery_partial_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onManagePartial) {
                    Text(stringResource(R.string.media_gallery_manage_access))
                }
            }
        }

        when {
            !hasAccess -> PermissionPanel(
                modifier = Modifier.weight(1f),
                onGrant = onRequestAccess,
                onOpenSettings = {
                    runCatching {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}"),
                            ),
                        )
                    }
                },
            )

            loading && items.isEmpty() -> Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }

            items.isEmpty() -> Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Default.PhotoLibrary,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(48.dp),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.media_gallery_empty),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // [T-1.97-attach-select-after-tap] Two failed arrangements came
            // before this one, both guessing at the gesture:
            //   1.95 — grid pinned shut, any drag painted a selection, so
            //          scrolling the album silently picked a photo.
            //   1.96 — long press to paint, drag to scroll. The long press
            //          never fired reliably (the cell's own tap detector
            //          consumes the down first), so multi-select was dead.
            // The mode now follows the selection instead of the clock: an
            // empty selection means the album scrolls; the first tapped photo
            // arms the marquee and the grid locks; clearing the selection
            // gives scrolling back. No timers, nothing to discover.
            else -> Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(GRID_COLUMNS),
                    state = gridState,
                    // [T-1.98-attach-select-toggle] Locked by the mode switch
                    // itself, not by "we happen to have a selection": the user
                    // can enter select mode before picking anything and drag
                    // straight away.
                    userScrollEnabled = !marqueeArmed,
                    contentPadding = PaddingValues(horizontal = 8.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .marqueeGridSelection(
                            gridState = gridState,
                            itemsOf = { itemsState.value },
                            pickedOf = { preselectedState.value },
                            maxSelection = maxSelection,
                            optimistic = optimistic,
                            onEdgeSpeed = { edgeScrollPx = it },
                            onDragState = {},
                            // [T-1.97] Paint only once this sheet has a
                            // selection the user made; before that the drag
                            // belongs to the grid's scroll.
                            marqueeEnabled = { marqueeArmed },
                            // [T-1.99-attach-drag-toggle] In the full album a
                            // drag flips what it crosses, so sliding back over
                            // the picked cells cancels them.
                            dragToggles = true,
                            onTap = { entry ->
                                marqueeArmed = true
                                toggleState.value(entry)
                            },
                            onCommit = { added, removed -> commitState.value(added, removed) },
                        ),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(items, key = { it.id }) { entry ->
                        MediaCell(
                            entry = entry,
                            selectedIndex = optimistic[entry.id] ?: committedOrder[entry.id] ?: 0,
                            onClick = {
                                marqueeArmed = true
                                onToggle(entry)
                            },
                        )
                    }
                    if (loadingMore) {
                        item(span = { GridItemSpan(GRID_COLUMNS) }) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(56.dp),
                                contentAlignment = Alignment.Center,
                            ) { CircularProgressIndicator(modifier = Modifier.size(20.dp)) }
                        }
                    }
                }
                GridScrollbar(
                    state = gridState,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .fillMaxHeight()
                        .width(20.dp)
                        .padding(vertical = 8.dp),
                )
            }
        }

        HorizontalDivider(
            modifier = Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(
                    R.string.media_gallery_counter,
                    committedCount + optimistic.count { it.value > 0 },
                    maxSelection,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (committedCount > 0) {
                TextButton(onClick = onClearSelection) {
                    Text(
                        stringResource(R.string.media_gallery_clear),
                        color = SelectAccent,
                    )
                }
            }
        }
        // [T-2.00-attach-inline-composer] Full screen: Doubao floats the message
        // box at the very bottom, under the N/limit counter, so the grid keeps
        // the whole screen and the composer is still one tap away.
        composer()
    }
}

/**
 * [T-1.80-attach-scrollbar] Right-edge handle for the album grid.
 *
 * [T-1.96-attach-scroll-vs-select] The grid scrolls natively again (the marquee
 * moved behind a long press), so this is no longer the only way down the
 * album — it stays as a visible cue that there is more below, and as a big,
 * forgiving target for one-handed scrolling.
 *
 * The bar is sized and placed from the grid's own layout info, and dragging
 * it feeds pixels straight to [androidx.compose.foundation.lazy.grid.LazyGridState.dispatchRawDelta].
 */
@Composable
private fun GridScrollbar(
    state: androidx.compose.foundation.lazy.grid.LazyGridState,
    modifier: Modifier = Modifier,
) {
    val info = state.layoutInfo
    val total = info.totalItemsCount
    val visible = info.visibleItemsInfo
    val viewport = info.viewportSize.height
    if (total <= 1 || visible.isEmpty() || viewport <= 0) return

    val spacingPx = with(LocalDensity.current) { 4.dp.toPx() }
    val pitch = visible.first().size.height + spacingPx
    if (pitch <= 0f) return
    // Whole album already on screen: nothing to drag.
    if (total * pitch <= viewport) return

    val thumbFraction = (viewport / (total * pitch)).coerceIn(0.06f, 1f)
    val progress = (
        (state.firstVisibleItemIndex + state.firstVisibleItemScrollOffset / pitch) / total.toFloat()
        ).coerceIn(0f, 1f)

    var dragging by remember { mutableStateOf(false) }
    var trackPx by remember { mutableFloatStateOf(0f) }
    val accent = MaterialTheme.colorScheme.onSurfaceVariant
    // [T-1.96-attach-scroll-vs-select] 4dp at 28% alpha was invisible on a
    // photo wall — the handle existed but nobody found it. Wider, darker, and
    // backed by a faint track so it reads as furniture, not as a scratch.
    val thumbWidth = 6.dp
    val minThumb = 48.dp

    Canvas(
        modifier = modifier
            .onSizeChanged { trackPx = it.height.toFloat() }
            .pointerInput(Unit) {
                if (trackPx <= 0f) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, dragAmount ->
                    change.consume()
                    // Live numbers: the album pages in while the handle is held.
                    val li = state.layoutInfo
                    val vis = li.visibleItemsInfo
                    if (vis.isEmpty() || trackPx <= 0f) return@detectVerticalDragGestures
                    val rowPitch = vis.first().size.height + 4.dp.toPx()
                    val rows = li.totalItemsCount
                    val vp = li.viewportSize.height.toFloat()
                    val thumb = (trackPx * (vp / (rows * rowPitch)))
                        .coerceIn(minThumb.toPx(), trackPx)
                    val travel = (trackPx - thumb).coerceAtLeast(1f)
                    state.dispatchRawDelta(dragAmount / travel * rows * rowPitch)
                }
            },
    ) {
        val thumbHeight = (size.height * thumbFraction)
            .coerceIn(minThumb.toPx(), size.height)
        val top = progress * (size.height - thumbHeight)
        val trackLeft = size.width - thumbWidth.toPx() - 5.dp.toPx()
        drawRoundRect(
            color = accent.copy(alpha = 0.10f),
            topLeft = Offset(trackLeft - 2.dp.toPx(), 0f),
            size = androidx.compose.ui.geometry.Size(thumbWidth.toPx() + 4.dp.toPx(), size.height),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius((thumbWidth.toPx() + 4.dp.toPx()) / 2f),
        )
        drawRoundRect(
            color = accent.copy(alpha = if (dragging) 0.8f else 0.45f),
            topLeft = Offset(trackLeft, top),
            size = androidx.compose.ui.geometry.Size(thumbWidth.toPx(), thumbHeight),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(thumbWidth.toPx() / 2f),
        )
    }
}

private fun gridIndexAt(state: androidx.compose.foundation.lazy.grid.LazyGridState, position: androidx.compose.ui.geometry.Offset): Int {
    state.layoutInfo.visibleItemsInfo.forEach { info ->
        val withinX = position.x >= info.offset.x && position.x <= info.offset.x + info.size.width
        val withinY = position.y >= info.offset.y && position.y <= info.offset.y + info.size.height
        if (withinX && withinY) return info.index
    }
    return -1
}

/**
 * [T-1.78-attach-drag-everywhere] One drag-to-pick gesture, shared by the
 * compact strip and the full album grid.
 *
 * A press claims the pointer at once (so no cell click fires), paints the
 * rectangle between the anchor cell and the finger, and commits the whole
 * delta exactly once on finger-up. Cells that leave the rectangle fall back
 * to whatever the composer already holds — that is what makes dragging back
 * un-pick cell by cell. A press that never travels counts as a tap.
 *
 * Installed once per grid, so the live list and selection arrive through
 * [itemsOf] / [pickedOf] instead of composition-time captures.
 */
private fun Modifier.marqueeGridSelection(
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    itemsOf: () -> List<MediaEntry>,
    pickedOf: () -> Map<String, Int>,
    maxSelection: Int,
    optimistic: androidx.compose.runtime.snapshots.SnapshotStateMap<Long, Int>,
    onEdgeSpeed: (Float) -> Unit,
    onDragState: (Boolean) -> Unit,
    /**
     * [T-1.78-attach-strip-flick] Set only where an upward flick means
     * "promote the sheet": a fast up-fling expands instead of painting a
     * one-column selection. Null in the full grid, which has nowhere to go.
     */
    onSwipeUp: (() -> Unit)? = null,
    /**
     * [T-1.97-attach-select-after-tap] Whether a drag on this surface may paint
     * at all. The album grid answers "only once the user has tapped a photo"
     * so an empty selection still scrolls; the compact strip has nothing to
     * scroll and answers true.
     */
    marqueeEnabled: () -> Boolean = { true },
    /**
     * [T-1.99-attach-drag-toggle] True where the surface has an explicit select
     * mode (the full album): a drag then flips every cell it crosses — picked
     * photos get un-picked, so "swipe back to cancel" works without a second
     * gesture. False on the compact strip, where a drag has to stay additive or
     * the tap that seeded it would be erased by the very next swipe.
     */
    dragToggles: Boolean = false,
    onTap: (MediaEntry) -> Unit,
    onCommit: (added: List<MediaEntry>, removed: List<Uri>) -> Unit,
): Modifier = this.pointerInput(Unit) {
    val edgeBand = 64.dp.toPx()

    fun atIndex(position: Offset): Int =
        gridIndexAt(gridState, position).takeIf { it in itemsOf().indices } ?: -1

    /**
     * [T-1.99-attach-drag-toggle] Every cell the rectangle touches flips once:
     * an already-picked photo gets un-picked, an un-picked one gets picked. The
     * flip is latched per cell in [decisions] the first time it is touched, so
     * sweeping back and forth over the same row does not flicker, and shrinking
     * the rectangle restores the cells it leaves behind.
     */
    fun paint(anchor: Int, focus: Int, decisions: MutableMap<Long, Boolean>) {
        if (anchor < 0 || focus < 0) return
        val list = itemsOf()
        val picked = pickedOf()
        val aRow = anchor / GRID_COLUMNS
        val aCol = anchor % GRID_COLUMNS
        val fRow = focus / GRID_COLUMNS
        val fCol = focus % GRID_COLUMNS
        val target = LinkedHashMap<Long, Int>()
        var badge = picked.size
        for (r in minOf(aRow, fRow)..maxOf(aRow, fRow)) {
            for (c in minOf(aCol, fCol)..maxOf(aCol, fCol)) {
                val entry = list.getOrNull(r * GRID_COLUMNS + c) ?: continue
                val committed = picked.containsKey(entry.uri.toString())
                val want = if (dragToggles) {
                    decisions.getOrPut(entry.id) { !committed }
                } else {
                    true
                }
                if (want) {
                    if (committed) continue
                    if (badge >= maxSelection) continue
                    badge++
                    target[entry.id] = badge
                } else if (committed) {
                    target[entry.id] = 0
                }
            }
        }
        // One snapshot write per move; Compose recomposes only the cells that
        // read this map.
        if (optimistic.keys != target.keys) {
            optimistic.clear()
            optimistic.putAll(target)
        }
    }

    fun commit() {
        if (optimistic.isEmpty()) return
        val list = itemsOf()
        val added = optimistic.entries
            .filter { it.value > 0 }
            .sortedBy { it.value }
            .mapNotNull { e -> list.firstOrNull { it.id == e.key } }
        val removed = optimistic.entries
            .filter { it.value == 0 }
            .mapNotNull { e -> list.firstOrNull { it.id == e.key }?.uri }
        optimistic.clear()
        onCommit(added, removed)
    }

    awaitEachGesture {
        val down = awaitFirstDown(
            requireUnconsumed = false,
            pass = PointerEventPass.Initial,
        )
        val anchor = atIndex(down.position)
        if (anchor < 0) return@awaitEachGesture
        // [T-1.97-attach-select-after-tap] No selection yet → this drag is the
        // grid's scroll (or the cell's tap). Leaving the pointer untouched is
        // what lets the album page normally.
        if (!marqueeEnabled()) return@awaitEachGesture
        // Claiming the DOWN kills the cell's own click, so one press can never
        // both paint and toggle.
        down.consume()
        onDragState(true)
        val entry = itemsOf()[anchor]
        // [T-1.99-attach-drag-toggle] The latch for this gesture: cell → "should
        // end up picked". Filled on first touch, never rewritten, so a photo the
        // finger merely passes over twice keeps the state it got the first time.
        val decisions = HashMap<Long, Boolean>()
        var focus = anchor
        var travelled = 0f
        // [T-1.78-attach-strip-flick] Nothing is painted until the finger has
        // actually travelled a slop: a tap must not flash a badge, and a flick
        // must not flash a column on its way to full screen.
        var painting = false
        // [T-1.78-attach-strip-flick] A drag that leaves the strip through its
        // TOP edge is a pull-up, not a selection: by then the finger is over
        // the blocks row, so arming expand costs nothing.
        var pulledUp = false
        val tracker = androidx.compose.ui.input.pointer.util.VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)

        fun edgeSpeed(position: Offset): Float {
            val height = size.height.toFloat()
            val fromTop = edgeBand - position.y
            val fromBottom = position.y - (height - edgeBand)
            val depth = maxOf(fromTop, fromBottom)
            if (depth <= 0f) return 0f
            val strength = (depth / edgeBand).coerceIn(0f, 1f)
            val step = 14.dp.toPx() * strength
            return if (fromTop > fromBottom) -step else step
        }

        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                // Track the UP sample too: the fling calculator needs two
                // points even for a tap that never moved.
                tracker.addPosition(change.uptimeMillis, change.position)
                if (!change.pressed) break
                travelled += (change.position - change.previousPosition).getDistance()
                if (onSwipeUp != null && !pulledUp &&
                    change.position.y < -24.dp.toPx()
                ) {
                    pulledUp = true
                    optimistic.clear()
                }
                if (pulledUp) continue
                val moved = atIndex(change.position)
                if (moved >= 0) focus = moved
                if (!painting && travelled >= viewConfiguration.touchSlop) painting = true
                if (!painting) continue
                onEdgeSpeed(edgeSpeed(change.position))
                paint(anchor, focus, decisions)
            }
        } finally {
            onEdgeSpeed(0f)
            onDragState(false)
        }
        val fling = tracker.calculateVelocity()
        val flicksUp = fling.y < -900f && -fling.y > kotlin.math.abs(fling.x) * 1.4f
        if (onSwipeUp != null && (flicksUp || pulledUp)) {
            // A quick upward flick — or a pull past the strip's top edge — is
            // the sheet's expand gesture, not a pick.
            optimistic.clear()
            onSwipeUp()
        } else if (travelled < 12.dp.toPx()) {
            // A press that never travelled is a tap, not a one-cell marquee.
            optimistic.clear()
            onTap(entry)
        } else {
            commit()
        }
    }
}

@Composable
private fun PermissionPanel(
    modifier: Modifier = Modifier,
    onGrant: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.media_gallery_permission_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.media_gallery_permission_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onGrant) { Text(stringResource(R.string.media_gallery_grant)) }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onOpenSettings) {
            Text(stringResource(R.string.media_gallery_settings))
        }
    }
}

@Composable
private fun AlbumListPane(
    modifier: Modifier,
    buckets: List<MediaBucket>,
    allCover: Uri?,
    selectedBucket: MediaBucket?,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onSelectAll: () -> Unit,
    onSelectBucket: (MediaBucket) -> Unit,
) {
    Column(modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
            }
            Text(
                text = stringResource(R.string.media_block_album),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
            )
            IconButton(onClick = onClose) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = stringResource(R.string.media_gallery_close),
                )
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(1),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            item(key = "__all__") {
                AlbumRow(
                    name = stringResource(R.string.media_gallery_all_photos),
                    count = null,
                    cover = allCover,
                    selected = selectedBucket == null,
                    onClick = onSelectAll,
                )
            }
            items(buckets, key = { it.id }) { bucket ->
                AlbumRow(
                    name = bucket.name,
                    count = bucket.count,
                    cover = bucket.cover,
                    selected = selectedBucket?.id == bucket.id,
                    onClick = { onSelectBucket(bucket) },
                )
            }
        }
    }
}

@Composable
private fun AlbumRow(
    name: String,
    count: Int?,
    cover: Uri?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (cover != null) {
                AsyncImage(
                    model = cover,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    Icons.Default.PhotoLibrary,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .size(20.dp),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (count != null) {
                Text(
                    stringResource(R.string.media_gallery_album_count, count),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (selected) {
            Icon(
                Icons.Default.Check,
                contentDescription = null,
                tint = SelectAccent,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun MediaCell(
    entry: MediaEntry,
    selectedIndex: Int,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
    ) {
        if (entry.isVideo) {
            VideoThumb(entry)
        } else {
            val ctx = LocalContext.current
            val request = remember(entry.uri) {
                ImageRequest.Builder(ctx)
                    .data(entry.uri)
                    .size(320)
                    .crossfade(false)
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = entry.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (entry.isVideo) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(4.dp),
            ) {
                Icon(
                    Icons.Default.Videocam,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        if (selectedIndex > 0) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x33000000))
                    .border(
                        width = 2.dp,
                        color = SelectAccent,
                        shape = RoundedCornerShape(8.dp),
                    ),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(20.dp)
                    .background(SelectAccent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = selectedIndex.toString(),
                    color = Color(0xFF2A1A00),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(4.dp)
                    .size(18.dp)
                    .border(1.5.dp, Color.White.copy(alpha = 0.9f), CircleShape),
            )
        }
    }
}

/** Video poster frame; Coil needs the separate video decoder, so ask the provider. */
@Composable
private fun VideoThumb(entry: MediaEntry) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = entry.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 29) {
                    context.contentResolver.loadThumbnail(entry.uri, Size(256, 256), null)
                } else {
                    MediaStore.Video.Thumbnails.getThumbnail(
                        context.contentResolver,
                        entry.id,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null,
                    )
                }
            }.getOrNull()
        }
    }
    val frame = bitmap
    if (frame != null) {
        Image(
            bitmap = frame.asImageBitmap(),
            contentDescription = entry.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Icon(
                Icons.Default.Videocam,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
