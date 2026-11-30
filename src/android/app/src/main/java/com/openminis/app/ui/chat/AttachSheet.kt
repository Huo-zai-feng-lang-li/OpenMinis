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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
    onPick: (List<Uri>) -> Unit,
    /** Fired the moment a cell is picked so the composer updates live. */
    onSelect: (MediaEntry) -> Unit,
    /** Fired when the same cell is unpicked inside the sheet. */
    onDeselect: (Uri) -> Unit,
    onTakePhoto: () -> Unit,
    onAddFile: () -> Unit,
    onUseSystemPicker: (() -> Unit)? = null,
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
    var selection by remember { mutableStateOf<List<MediaEntry>>(emptyList()) }
    // id -> 1-based pick order. The collapsed strip and the grid both read it so
    // a tapped photo shows the same amber badge everywhere.
    val selectedIndexById = remember(selection) {
        selection.withIndex().associate { (i, e) -> e.id to i + 1 }
    }

    fun setSelected(entry: MediaEntry, selected: Boolean) {
        val already = selection.any { it.id == entry.id }
        when {
            selected && !already -> {
                if (selection.size >= maxSelection) return
                selection = selection + entry
                onSelect(entry)
            }
            !selected && already -> {
                selection = selection.filterNot { it.id == entry.id }
                onDeselect(entry.uri)
            }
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

    fun toggle(entry: MediaEntry) {
        // Immediate-append model: the composer owns the attachments, the sheet
        // only mirrors which cells are already in it.
        setSelected(entry, !selection.any { it.id == entry.id })
    }

    fun openPane(target: AttachPane) {
        if (!hasAccess) {
            requestAccess()
            return
        }
        pane = target
        scope.launch { sheetState.expand() }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        when (pane) {
            AttachPane.Blocks -> CollapsedPane(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.52f),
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
                selectionCount = selection.size,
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
                selection = selection,
                maxSelection = maxSelection,
                onToggle = { toggle(it) },
                onSetSelected = { entry, selected -> setSelected(entry, selected) },
                onRequestAccess = requestAccess,
                onManagePartial = { permissionLauncher.launch(mediaPermissions()) },
                onClose = onDismiss,
                onSystemPicker = onUseSystemPicker,
                onOpenAlbums = { pane = AttachPane.Albums },
                onClearSelection = {
                    selection.forEach { onDeselect(it.uri) }
                    selection = emptyList()
                },
            )
        }
    }
}

@Composable
private fun CollapsedPane(
    modifier: Modifier,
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
    selectionCount: Int,
    maxSelection: Int,
) {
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

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(GRID_COLUMNS),
                userScrollEnabled = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    // A scrollable child inside a Column gets unbounded height;
                    // square cells plus this ratio keep the strip at exactly
                    // RECENT_ROWS rows without measuring infinity.
                    .aspectRatio(GRID_COLUMNS.toFloat() / RECENT_ROWS),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(items.take(RECENT_ROWS * GRID_COLUMNS), key = { it.id }) { entry ->
                    MediaCell(
                        entry = entry,
                        selectedIndex = selectedIndexById[entry.id] ?: 0,
                        onClick = { onTapEntry(entry) },
                    )
                }
            }
        }

        Spacer(Modifier.weight(1f))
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
    items: List<MediaEntry>,
    loading: Boolean,
    loadingMore: Boolean,
    exhausted: Boolean,
    onLoadMore: () -> Unit,
    hasAccess: Boolean,
    partial: Boolean,
    selection: List<MediaEntry>,
    maxSelection: Int,
    onToggle: (MediaEntry) -> Unit,
    onSetSelected: (MediaEntry, Boolean) -> Unit,
    onRequestAccess: () -> Unit,
    onManagePartial: () -> Unit,
    onClose: () -> Unit,
    onSystemPicker: (() -> Unit)?,
    onOpenAlbums: () -> Unit,
    onClearSelection: () -> Unit,
) {
    val context = LocalContext.current
    val gridState = rememberLazyGridState()
    var showOverflow by remember { mutableStateOf(false) }

    // Drag-to-select reads these through updated-state holders so the gesture
    // coroutine always sees the current list/selection instead of the values
    // captured when the pointer handler was installed.
    val latestItems = androidx.compose.runtime.rememberUpdatedState(items)
    val latestToggle = androidx.compose.runtime.rememberUpdatedState(onSetSelected)
    val latestSelection = androidx.compose.runtime.rememberUpdatedState(selection)
    // id → 1-based badge number; rebuilt only when the selection changes, so a
    // 240-cell grid does not run indexOfFirst on every cell recomposition.
    val selectedIndexById = remember(selection) {
        selection.mapIndexed { index, entry -> entry.id to index + 1 }.toMap()
    }
    // Explicit multi-select. While it is on, the grid stops scrolling so a
    // plain drag belongs to us from the first pixel — the one gesture a bottom
    // sheet, a lazy grid and a ripple can never steal. Long-press + drag still
    // works outside the mode as a shortcut.
    var multiSelect by remember { mutableStateOf(false) }
    val swept = remember { mutableSetOf<Long>() }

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
            TextButton(
                onClick = {
                    multiSelect = !multiSelect
                    swept.clear()
                },
            ) {
                Text(
                    text = stringResource(
                        if (multiSelect) R.string.media_multi_done else R.string.media_multi_select,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (multiSelect) SelectAccent else MaterialTheme.colorScheme.onSurface,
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

        if (multiSelect) {
            Text(
                text = stringResource(R.string.media_multi_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
            )
        }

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

            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(GRID_COLUMNS),
                state = gridState,
                userScrollEnabled = !multiSelect,
                contentPadding = PaddingValues(horizontal = 8.dp),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .pointerInput(multiSelect) {
                        fun hitAt(position: Offset): MediaEntry? {
                            val idx = gridIndexAt(gridState, position)
                            return latestItems.value.getOrNull(idx)
                        }

                        fun isSelected(entry: MediaEntry) =
                            latestSelection.value.any { it.id == entry.id }

                        fun select(entry: MediaEntry?) {
                            if (entry == null) return
                            if (swept.add(entry.id)) latestToggle.value(entry, true)
                        }

                        // One gesture, three ways in, all decided before we
                        // consume anything:
                        //   * drag that starts on an already-picked photo keeps
                        //     sweeping - tap one photo, then just drag the rest
                        //   * hold still for the long-press timeout also sweeps
                        //   * everything else stays a scroll
                        // The press is taken with requireUnconsumed = false
                        // because every cell's clickable eats it, and a stock
                        // drag detector waits for an *unconsumed* down - that
                        // is why 1.70-1.72 never started.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startEntry = hitAt(down.position)
                            val startedSelected =
                                startEntry != null && isSelected(startEntry)

                            if (!multiSelect) {
                                val waitMs = if (startedSelected) {
                                    60_000L
                                } else {
                                    viewConfiguration.longPressTimeoutMillis
                                }
                                val verdict = withTimeoutOrNull(waitMs) {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes
                                            .firstOrNull { it.id == down.id }
                                            ?: return@withTimeoutOrNull 0
                                        if (!change.pressed) return@withTimeoutOrNull 0
                                        if ((change.position - down.position)
                                                .getDistance() > viewConfiguration.touchSlop
                                        ) {
                                            return@withTimeoutOrNull 1
                                        }
                                    }
                                    @Suppress("UNREACHABLE_CODE")
                                    2
                                }
                                when (verdict) {
                                    0 -> return@awaitEachGesture
                                    1 -> if (!startedSelected) return@awaitEachGesture
                                }
                            }

                            swept.clear()
                            if (!startedSelected) select(startEntry)
                            var moved = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                if (!moved &&
                                    (change.position - down.position).getDistance() >
                                    viewConfiguration.touchSlop
                                ) {
                                    moved = true
                                }
                                change.consume()
                                select(hitAt(change.position))
                            }
                            if (!moved && multiSelect && startedSelected && startEntry != null) {
                                latestToggle.value(startEntry, false)
                            }
                            swept.clear()
                        }
                    },
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(items, key = { it.id }) { entry ->
                    MediaCell(
                        entry = entry,
                        selectedIndex = selectedIndexById[entry.id] ?: 0,
                        onClick = { onToggle(entry) },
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
                    selection.size,
                    maxSelection,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (selection.isNotEmpty()) {
                TextButton(onClick = onClearSelection) {
                    Text(
                        stringResource(R.string.media_gallery_clear),
                        color = SelectAccent,
                    )
                }
            }
        }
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
