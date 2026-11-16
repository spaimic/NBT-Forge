package com.spaimic.nbttool.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.spaimic.nbttool.selection.WorldSelection
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.spaimic.nbttool.R
import com.spaimic.nbttool.chunk.BlockColors
import com.spaimic.nbttool.chunk.Biomes
import com.spaimic.nbttool.chunk.SlimeChunks
import com.spaimic.nbttool.chunk.ColumnInfo
import com.spaimic.nbttool.chunk.MapViewerRenderStyle
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A camera-based, lazy map. The View never assumes that all world chunks are loaded.
 * It asks the owner for the small rectangle currently visible on screen and renders
 * only the chunks that have arrived.
 */
class MapView(context: Context) : View(context) {

    class MarkerDraw(
        val worldX: Int, val worldZ: Int, val iconRes: Int,
        val worldY: Int = 0,
        /** 0 = entity, 1 = tile entity (block entity). */
        val kind: Int = 0,
        val label: String = "",
        val actorKey: ByteArray? = null
    )

    /** Tapped marker icons (top-most first); only used below the per-block-grid zoom. */
    var onMarkerTap: ((List<MarkerDraw>) -> Unit)? = null
    /** Long-pressed marker icons (top-most first). */
    var onMarkerLongPress: ((List<MarkerDraw>) -> Unit)? = null
    /** Turn off to let taps fall through to the map (used while choosing a move destination). */
    var markerTapsEnabled: Boolean = true

    /** A search result drawn as a ring on the map. */
    class FinderMark(val x: Int, val y: Int, val z: Int, val kind: Int)
    var finderHits: List<FinderMark> = emptyList()
        set(value) { field = value; invalidate() }
    private val finderRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4f; color = Color.rgb(255, 40, 40)
    }
    private val finderHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.WHITE
    }
    private val longPressRunnable = Runnable {
        if (!dragging && !pinching && !hadMultiTouch && markerTapsEnabled && zoom < blockGridZoom) {
            val hits = markersAt(downX, downY)
            if (hits.isNotEmpty() && onMarkerLongPress != null) {
                longPressFired = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onMarkerLongPress?.invoke(hits)
            }
        }
    }
    private var longPressFired = false

    fun zoomToLevel(level: Float) { changeZoom(level.coerceIn(minZoom, maxZoom), width / 2f, height / 2f) }
    fun requestVisibleAgain() { requestVisible(force = true) }
    fun dropChunks(list: Collection<Pair<Int, Int>>) {
        for (pos in list) {
            chunks.remove(pos); chunkLayers.remove(pos); chunkBiomes.remove(pos)
            chunkBitmaps.remove(pos)?.let { old ->
                val prev = staleBitmaps.put(pos, old)
                if (prev != null && prev !== old && !prev.isRecycled) prev.recycle()
            }
            bitmapAccessOrder.remove(pos)
            markMegaDirty(pos)
        }
        requestVisible(force = true)
    }

    var onVisibleChunksChanged: ((Set<Pair<Int, Int>>) -> Unit)? = null
    var onTap: ((worldX: Int, worldY: Int, worldZ: Int) -> Unit)? = null
    var selection: WorldSelection? = null
        private set
    var onSelectionChanged: ((WorldSelection?) -> Unit)? = null
    private var selectionHandle = 0 // 0 none, 1 top, 2 bottom, 3 left, 4 right
    private var selectionDragStartX = 0
    private var selectionDragStartZ = 0
    private val selectionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 40, 140, 255)
        style = Paint.Style.FILL
    }
    private val selectionBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(40, 140, 255)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val selectionHandlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val selectionHandleOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(30, 100, 220)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }

    var preferredCenterBlock: Pair<Int, Int>? = null
        set(value) { field = value; centered = false; requestVisible() }

    private val chunks = ConcurrentHashMap<Pair<Int, Int>, Array<Array<ColumnInfo>>>()
    // Full non-air vertical stacks, sorted from highest Y downward, are retained
    // for the optional underground layer view.
    // Each entry packs ARGB color (upper 32 bits) and signed world Y (lower 16
    // bits, biased by 32768) to keep the vertical cache compact on mobile.
    private val chunkLayers = ConcurrentHashMap<Pair<Int, Int>, Array<Array<LongArray>>>()
    private val chunkBitmaps = ConcurrentHashMap<Pair<Int, Int>, Bitmap>()
    private var layerDepth = 0

    private var viewY: Int? = null

    fun stepDownLayer() {
        val vy = viewY
        if (vy != null) viewY = (vy - 1).coerceAtLeast(-64) else layerDepth++
        invalidateAllChunkBitmaps(); invalidate()
    }
    fun stepUpLayer() {
        val vy = viewY
        if (vy != null) viewY = (vy + 1).coerceAtMost(320) else if (layerDepth > 0) layerDepth--
        invalidateAllChunkBitmaps(); invalidate()
    }
    fun resetToSurface() { layerDepth = 0; viewY = null; invalidateAllChunkBitmaps(); invalidate() }
    /** Show, for every column, the highest block at or below [y]. Null returns to the surface view. */
    fun setViewY(y: Int?) {
        viewY = y?.coerceIn(-64, 320); layerDepth = 0
        invalidateAllChunkBitmaps(); invalidate()
    }
    fun currentViewY(): Int? = viewY
    fun layerModeActive(): Boolean = layerDepth > 0 || viewY != null
    fun currentLayerDepth(): Int = layerDepth
    fun loadedChunkGrids(): Map<Pair<Int, Int>, Array<Array<ColumnInfo>>> = HashMap(chunks)
    fun loadedChunkCount(): Int = chunks.size

    private fun invalidateAllChunkBitmaps() = refreshAllChunkBitmaps()

    fun hasLayerData(pos: Pair<Int, Int>): Boolean = chunkLayers.containsKey(pos)
    fun hasBiomeData(pos: Pair<Int, Int>): Boolean = chunkBiomes.containsKey(pos)
    fun gridAt(pos: Pair<Int, Int>): Array<Array<ColumnInfo>>? = chunks[pos]

    fun setChunkBiomes(pos: Pair<Int, Int>, ids: ShortArray) {
        chunkBiomes[pos] = ids
        if (biomeMode) {
            chunkBitmaps.remove(pos)?.let { old ->
                val prev = staleBitmaps.put(pos, old)
                if (prev != null && prev !== old && !prev.isRecycled) prev.recycle()
            }
            bitmapAccessOrder.remove(pos)
        }
        invalidate()
    }

    /** Biome id at a world column, or null when that chunk's biome data is not loaded. */
    fun biomeIdAt(worldX: Int, worldZ: Int): Int? {
        val ids = chunkBiomes[Math.floorDiv(worldX, 16) to Math.floorDiv(worldZ, 16)] ?: return null
        val v = ids[((worldZ and 15) shl 4) or (worldX and 15)].toInt()
        return if (v >= 0) v else null
    }
    fun currentZoom(): Float = zoom

    private val maxLayerChunks = 2800

    fun setChunkLayerData(pos: Pair<Int, Int>, layers: Array<Array<LongArray>>) {
        chunkLayers[pos] = layers
        // Layers only change what is drawn while a layer/Y view is active. In the
        // normal surface view a late-arriving layer must not touch the tile at all.
        if (layerModeActive()) {
            chunkBitmaps.remove(pos)?.let { old ->
                val prev = staleBitmaps.put(pos, old)
                if (prev != null && prev !== old && !prev.isRecycled) prev.recycle()
            }
            bitmapAccessOrder.remove(pos)
        }
        if (chunkLayers.size > maxLayerChunks) {
            val cx = cameraX / 16f
            val cz = cameraZ / 16f
            val far = chunkLayers.keys.sortedByDescending {
                val dx = it.first - cx; val dz = it.second - cz; dx * dx + dz * dz
            }
            for (k in far.take(chunkLayers.size - maxLayerChunks + 200)) chunkLayers.remove(k)
        }
        invalidate()
    }
    // Build 108: LevelDB loading state belongs to MapViewerActivity.
    // This view tracks only background bitmap renders, so database loading
    // can never block a render request.
    private val rendering = ConcurrentHashMap.newKeySet<Pair<Int, Int>>()

    // Build 107: expensive 512x512 chunk rendering must never run from onDraw().
    // A small pool keeps the UI thread responsive while still rendering a couple
    // of visible chunks in parallel.
    private val renderExecutor = Executors.newFixedThreadPool(4)
    private val renderGeneration = AtomicInteger(0)

    var entityMarkers: List<MarkerDraw> = emptyList()
        set(value) { field = value; invalidate() }
    var blockEntityMarkers: List<MarkerDraw> = emptyList()
        set(value) { field = value; invalidate() }
    var showEntityIcons = true
        set(value) { field = value; invalidate() }
    var showTileEntityIcons = true
        set(value) { field = value; invalidate() }
    /** Colors every column by its biome (when biome data has loaded for the chunk). */
    var biomeMode: Boolean = false
        set(value) { if (field != value) { field = value; refreshAllChunkBitmaps(); invalidate() } }
    /** Overworld slime chunks: slime chunks green, everything else black. */
    var slimeMode: Boolean = false
        set(value) { if (field != value) { field = value; invalidate() } }
    private val chunkBiomes = ConcurrentHashMap<Pair<Int, Int>, ShortArray>()
    private val slimePaint = Paint().apply { color = Color.rgb(50, 200, 50) }
    private val slimeOffPaint = Paint().apply { color = Color.BLACK }
    private val slimeGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val blockGridPaint = Paint().apply {
        color = Color.argb(110, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private var blockGridLines = FloatArray(0)
    fun isBlockGridZoom(): Boolean = zoom >= blockGridZoom
    private val readoutBgPaint = Paint().apply { color = Color.argb(190, 255, 255, 255) }
    var dimensionLabel: String = ""
        set(value) { field = value; invalidate() }
    var locators: List<Locator> = emptyList()
        set(value) { field = value; invalidate() }
    var onLocatorTap: ((Locator) -> Unit)? = null
    private val locatorPaint = Paint().apply { isFilterBitmap = true; isAntiAlias = true }
    var showGrid = true
        set(value) { field = value; invalidate() }

    private val markerBitmapCache = HashMap<Int, Bitmap>()
    private fun bitmapFor(resId: Int): Bitmap =
        markerBitmapCache.getOrPut(resId) { BitmapFactory.decodeResource(resources, resId) }

    private val steveBitmap: Bitmap by lazy { BitmapFactory.decodeResource(resources, R.drawable.steve) }
    private val tilePaint = Paint().apply {
        // Build 112: map tiles must stay crisp and pixel-aligned. Do not let
        // Android texture-filter the 12 px/block source bitmap while scaling it.
        isAntiAlias = false
        isFilterBitmap = false
        isDither = false
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(80, 20, 20, 20)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val unloadedPaint = Paint().apply { color = BlockColors.fallbackUnloaded }
    private val coordinatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 24f
    }

    /** pixels per block. Chunk size on screen is zoom * 16. */
    // Keep the whole-world overview useful: at the minimum zoom a tablet-sized
    // viewport shows roughly a few hundred blocks, not thousands. This also keeps
    // the initial visible-chunk set around the same scale as MineTuner.
    // Camera scale is pixels per world block.  These values are chosen from the
    // measured MineTuner viewport on the target tablet: roughly 235x350 blocks
    // at the widest view and roughly 46x70 blocks at the closest view.
    private var zoom = 3.85f
    private val minZoom = 1f
    private val maxZoom = 42f
    /** From this zoom on every block gets its own grid cell (tap a cell to edit it). */
    private val blockGridZoom = 34f

    // Build 111: use a 12x12 source-pixel footprint per world block. This keeps
    // the Blocktopograph-style visual detail while cutting per-chunk pixel work
    // by about 7.1x compared with the previous 32x32 renderer. Zoom changes only
    // the camera transform; the source resolution stays fixed at every zoom.
    // Source resolution now depends on zoom tier: far zoom-outs show thousands of
    // chunks, so their tiles use fewer pixels per block to keep memory bounded.
    private fun tierFor(z: Float): Int = if (z < 2f) 2 else if (z < 3.2f) 4 else if (z < 6f) 8 else 12
    private var blockPixels = tierFor(3.85f)
    private val chunkPixels: Int get() = 16 * blockPixels

    // A bounded cache prevents a large world viewport from retaining hundreds
    // of 512x512 bitmaps at once. The underlying chunk data remains available,
    // so evicted bitmaps are cheap to regenerate when they become visible again.
    private val bitmapAccessOrder = LinkedHashMap<Pair<Int, Int>, Unit>(32, 0.75f, true)
    // Positions currently inside the viewport. Updated before drawing so visible
    // bitmaps are protected from eviction during the same frame.
    private var visibleChunkPositions: Set<Pair<Int, Int>> = emptySet()
    private var cachedMinCx = Int.MIN_VALUE
    private var cachedMaxCx = Int.MIN_VALUE
    private var cachedMinCz = Int.MIN_VALUE
    private var cachedMaxCz = Int.MIN_VALUE
    private var cachedVisiblePairs: List<Pair<Int, Int>> = emptyList()
    private var cachedVisibleSet: Set<Pair<Int, Int>> = emptySet()
    private val tileRect = RectF()

    // ------------------------------------------------------------------
    // Large composite tiles for far zoom (like Blocktopograph's 256px tiles).
    // At 1x-3x thousands of 16x16-chunk tiles are on screen; drawing each as its own
    // bitmap costs thousands of draw calls and GPU textures per frame. Instead the chunk
    // tiles are copied (on a background thread) into 256px super-tiles, so a screen needs
    // only a couple of hundred draws. Chunk tiles stay the source of truth.
    // ------------------------------------------------------------------
    private val megaBitmaps = ConcurrentHashMap<Long, Bitmap>()
    private val megaDirty: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val megaExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "MapMegaTiles").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private var megaComposeScheduled = false
    private val megaPaint = Paint().apply { isFilterBitmap = true }
    private var lastTrimMs = 0L

    private fun megaKey(tx: Int, tz: Int): Long = (tx.toLong() shl 32) or (tz.toLong() and 0xffffffffL)
    private fun megaChunks(): Int = 256 / (16 * blockPixels)

    private fun markMegaDirty(pos: Pair<Int, Int>) {
        if (blockPixels > 4) return
        val s = megaChunks()
        megaDirty.add(megaKey(Math.floorDiv(pos.first, s), Math.floorDiv(pos.second, s)))
        if (!megaComposeScheduled) {
            megaComposeScheduled = true
            postDelayed({
                megaComposeScheduled = false
                composeDirtyMegas()
            }, 120)
        }
    }

    private fun composeDirtyMegas() {
        if (megaDirty.isEmpty() || blockPixels > 4) return
        val keys = ArrayList<Long>(megaDirty)
        megaDirty.removeAll(keys.toSet())
        val tier = blockPixels
        val s = megaChunks()
        megaExecutor.execute {
            for (key in keys) {
                if (tier != blockPixels) return@execute
                try {
                    composeMega(key, s, tier)
                } catch (_: Throwable) {
                    // Falls back to per-chunk drawing for this tile.
                }
            }
        }
    }

    private fun composeMega(key: Long, s: Int, tier: Int) {
        val tx = (key shr 32).toInt()
        val tz = key.toInt()
        // Skip tiles that have scrolled well away since they were marked.
        if (tx < Math.floorDiv(cachedMinCx, s) - 1 || tx > Math.floorDiv(cachedMaxCx, s) + 1 ||
            tz < Math.floorDiv(cachedMinCz, s) - 1 || tz > Math.floorDiv(cachedMaxCz, s) + 1) return
        val chunkPx = 16 * tier
        val size = s * chunkPx
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val canvas = Canvas(bmp)
        canvas.drawColor(BlockColors.fallbackUnloaded)
        val dst = RectF()
        for (dx in 0 until s) for (dz in 0 until s) {
            val pos = (tx * s + dx) to (tz * s + dz)
            val src = chunkBitmaps[pos] ?: staleBitmaps[pos] ?: continue
            try {
                if (src.isRecycled) continue
                dst.set((dx * chunkPx).toFloat(), (dz * chunkPx).toFloat(),
                    ((dx + 1) * chunkPx).toFloat(), ((dz + 1) * chunkPx).toFloat())
                canvas.drawBitmap(src, null, dst, null)
            } catch (_: Throwable) {
                // A tile recycled underneath us: leave this chunk as the background color.
            }
        }
        post {
            if (tier == blockPixels) {
                megaBitmaps.put(key, bmp)?.let { if (!it.isRecycled) it.recycle() }
                invalidate()
            } else {
                bmp.recycle()
            }
        }
    }

    private fun clearMegas() {
        megaDirty.clear()
        val old = ArrayList(megaBitmaps.values)
        megaBitmaps.clear()
        old.forEach { if (!it.isRecycled) it.recycle() }
    }

    private fun trimMegas(minTx: Int, maxTx: Int, minTz: Int, maxTz: Int) {
        val it = megaBitmaps.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val tx = (e.key shr 32).toInt()
            val tz = e.key.toInt()
            if (tx < minTx - 1 || tx > maxTx + 1 || tz < minTz - 1 || tz > maxTz + 1) {
                it.remove()
                if (!e.value.isRecycled) e.value.recycle()
            }
        }
    }
    // Keep a modest number of recently used off-screen bitmaps in addition to all
    // visible bitmaps. This avoids unbounded memory use without evicting visible tiles.
    private val maxCachedOffscreenBitmaps = 24

    /** World block coordinate at the center of the viewport. */
    private var cameraX = 0f
    private var cameraZ = 0f
    private var centered = false

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var pinching = false
    private var hadMultiTouch = false
    // Build 112: after the second finger is lifted, the first one can remain
    // down for a frame. Ignore that first one-finger MOVE so its coordinate jump
    // cannot be interpreted as a pan.
    private var ignoreNextSinglePointerMove = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinching = true
            hadMultiTouch = true
            dragging = false
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val oldZoom = zoom
            val newZoom = (zoom * detector.scaleFactor).coerceIn(minZoom, maxZoom)
            if (newZoom == oldZoom) return true
            invalidateBitmapResolutionIfNeeded(oldZoom, newZoom)

            // Keep the point under the fingers fixed while zooming.
            val focusWorldX = cameraX + (detector.focusX - width / 2f) / oldZoom
            val focusWorldZ = cameraZ + (detector.focusY - height / 2f) / oldZoom
            zoom = newZoom
            cameraX = focusWorldX - (detector.focusX - width / 2f) / zoom
            cameraZ = focusWorldZ - (detector.focusY - height / 2f) / zoom
            requestVisible()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            // Do not synthesize a tap when the pinch ends. The camera position
            // calculated in onScale is already the final pinch position.
            pinching = false
            dragging = false
            // The next ACTION_MOVE may contain the surviving finger at a very
            // different screen coordinate. Ignore that first delta completely.
            ignoreNextSinglePointerMove = true
            requestVisible()
        }
    })

    fun setChunkData(newData: Map<Pair<Int, Int>, Array<Array<ColumnInfo>>>) {
        for ((pos, grid) in newData) {
            val previous = chunks.put(pos, grid)
            // Only invalidate the rendered tile when the actual grid object changed.
            // Repeated world-loading callbacks can otherwise recycle a perfectly good
            // bitmap on every callback and make chunks visibly disappear.
            if (previous !== grid) {
                chunkBitmaps.remove(pos)?.let { if (!it.isRecycled) it.recycle() }
                bitmapAccessOrder.remove(pos)
            }
        }
        invalidate()
    }

    fun clearChunkData() {
        renderGeneration.incrementAndGet()
        layerDepth = 0
        viewY = null
        chunkBiomes.clear()
        clearMegas()
        chunks.clear()
        chunkLayers.clear()
        chunkBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        chunkBitmaps.clear()
        clearStaleBitmaps()
        invalidate()
    }

    fun zoomIn() { changeZoom(zoom * 1.5f, width / 2f, height / 2f) }
    fun zoomOut() { changeZoom(zoom / 1.5f, width / 2f, height / 2f) }

    private fun changeZoom(target: Float, focusX: Float, focusZ: Float) {
        val old = zoom
        val newZoom = target.coerceIn(minZoom, maxZoom)
        invalidateBitmapResolutionIfNeeded(old, newZoom)
        zoom = newZoom
        val wx = cameraX + (focusX - width / 2f) / old
        val wz = cameraZ + (focusZ - height / 2f) / old
        cameraX = wx - (focusX - width / 2f) / zoom
        cameraZ = wz - (focusZ - height / 2f) / zoom
        requestVisible()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!centered) centerOnPreferred()
        requestVisible()
    }

    private fun centerOnPreferred() {
        val p = preferredCenterBlock
        if (p != null) {
            cameraX = p.first + 0.5f
            cameraZ = p.second + 0.5f
        }
        centered = true
    }

    private var lastMinCx = Int.MIN_VALUE
    private var lastMaxCx = Int.MIN_VALUE
    private var lastMinCz = Int.MIN_VALUE
    private var lastMaxCz = Int.MIN_VALUE

    private fun requestVisible(force: Boolean = false) {
        if (width <= 0 || height <= 0) return
        if (!centered) centerOnPreferred()
        val halfWorldW = width / zoom / 2f
        val halfWorldH = height / zoom / 2f
        // Request exactly the viewport. Unlike the old renderer, we don't pre-load
        // an extra ring of chunks at startup; newly visible chunks are requested
        // immediately as the camera moves.
        val minCx = floor((cameraX - halfWorldW) / 16f).toInt()
        val maxCx = floor((cameraX + halfWorldW) / 16f).toInt()
        val minCz = floor((cameraZ - halfWorldH) / 16f).toInt()
        val maxCz = floor((cameraZ + halfWorldH) / 16f).toInt()
        // Panning inside the same set of chunks must not rebuild and re-scan the
        // whole visible set on every touch event (thousands of chunks at 2x zoom).
        if (!force && minCx == lastMinCx && maxCx == lastMaxCx && minCz == lastMinCz && maxCz == lastMaxCz) {
            invalidate()
            return
        }
        lastMinCx = minCx; lastMaxCx = maxCx; lastMinCz = minCz; lastMaxCz = maxCz
        val requested = HashSet<Pair<Int, Int>>()
        for (cx in minCx..maxCx) for (cz in minCz..maxCz) requested.add(cx to cz)

        // A small one-chunk border makes fast panning feel continuous without
        // turning a 7,000-chunk world into a startup scan.
        // At 1x thousands of chunks fit on screen. Only the nearest ones are loaded so
        // memory and CPU stay bounded; the rest stay as empty tiles.
        val maxRequested = 6000
        val toRequest = if (requested.size > maxRequested) {
            // Keep the nearest chunks without sorting boxed pairs (this runs every time the
            // visible rectangle changes while panning): find the cut-off distance on a
            // primitive array, then filter.
            val cxF = cameraX / 16f
            val czF = cameraZ / 16f
            val dist = FloatArray(requested.size)
            var di = 0
            for (p in requested) {
                val dx = p.first - cxF
                val dz = p.second - czF
                dist[di++] = dx * dx + dz * dz
            }
            dist.sort()
            val cutoff = dist[maxRequested - 1]
            val kept = HashSet<Pair<Int, Int>>(maxRequested * 2)
            for (p in requested) {
                val dx = p.first - cxF
                val dz = p.second - czF
                if (dx * dx + dz * dz <= cutoff) kept.add(p)
            }
            kept
        } else {
            requested
        }
        onVisibleChunksChanged?.invoke(toRequest)
        invalidate()
    }

    /** Forget one chunk's data (after an edit) and load it again; its old tile stays visible meanwhile. */
    fun dropChunkData(pos: Pair<Int, Int>) {
        chunks.remove(pos)
        chunkLayers.remove(pos)
        chunkBiomes.remove(pos)
        chunkBitmaps.remove(pos)?.let { old ->
            val prev = staleBitmaps.put(pos, old)
            if (prev != null && prev !== old && !prev.isRecycled) prev.recycle()
        }
        bitmapAccessOrder.remove(pos)
        markMegaDirty(pos)
        requestVisible(force = true)
    }

    private fun screenX(worldX: Float): Float = width / 2f + (worldX - cameraX) * zoom
    private fun screenZ(worldZ: Float): Float = height / 2f + (worldZ - cameraZ) * zoom

    private fun invalidateBitmapResolutionIfNeeded(oldZoom: Float, newZoom: Float) {
        val tier = tierFor(newZoom)
        if (tier != blockPixels) {
            blockPixels = tier
            clearMegas()
            refreshAllChunkBitmaps()
        }
    }

    /** Tiles of the previous look stay on screen until their replacement has rendered. */
    private val staleBitmaps = ConcurrentHashMap<Pair<Int, Int>, Bitmap>()

    private fun refreshAllChunkBitmaps() {
        renderGeneration.incrementAndGet()
        for ((pos, bmp) in chunkBitmaps.entries.toList()) {
            if (bmp.isRecycled) continue
            val old = staleBitmaps.put(pos, bmp)
            if (old != null && old !== bmp && !old.isRecycled) old.recycle()
        }
        chunkBitmaps.clear()
        bitmapAccessOrder.clear()
    }

    private fun clearStaleBitmaps() {
        staleBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        staleBitmaps.clear()
    }

    private fun touchBitmap(pos: Pair<Int, Int>) {
        bitmapAccessOrder[pos] = Unit
    }

    /**
     * Evict only off-screen bitmaps. Never recycle a bitmap that belongs to the
     * current viewport; otherwise the next draw can see a missing/recycled tile
     * and schedule it again, producing the Build 107/108 disappearing-chunk loop.
     */
    private fun trimOffscreenBitmaps() {
        if (staleBitmaps.isNotEmpty()) {
            val it = staleBitmaps.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (!visibleChunkPositions.contains(e.key)) {
                    it.remove()
                    if (!e.value.isRecycled) e.value.recycle()
                }
            }
        }
        // Scanning every cached bitmap each frame is O(n) with thousands of tiles at 1x.
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastTrimMs < 400) return
        lastTrimMs = nowMs
        var offscreenCount = bitmapAccessOrder.keys.count { pos ->
            !visibleChunkPositions.contains(pos) &&
                chunkBitmaps[pos]?.isRecycled == false
        }
        if (offscreenCount <= maxCachedOffscreenBitmaps) return

        val iterator = bitmapAccessOrder.entries.iterator()
        while (iterator.hasNext() && offscreenCount > maxCachedOffscreenBitmaps) {
            val pos = iterator.next().key
            if (visibleChunkPositions.contains(pos)) continue

            iterator.remove()
            chunkBitmaps.remove(pos)?.let { bitmap ->
                if (!bitmap.isRecycled) bitmap.recycle()
            }
            offscreenCount--
        }
    }

    /**
     * Build a 192x192 map tile for every chunk (12 px/block). This method performs
     * the expensive work and MUST run off the UI thread.
     *
     * Build 112 intentionally uses clean, flat map pixels. Earlier builds added
     * per-pixel noise to imitate texture, which made large surfaces look like
     * concrete powder. Instead, each block gets a small deterministic palette of
     * solid shades arranged in clean 3x3 pixel cells. This keeps the richer
     * Blocktopograph-like variation without texture grain or filtering artifacts.
     */
    /**
     * Build a 192x192 map tile (12 px/block). Build 114 deliberately uses
     * clean map colors: a flat world must look flat. Elevation is the only
     * source of terrain shading, and neighboring chunks are consulted at
     * borders so a hill does not suddenly change shading at a chunk edge.
     */
    private fun renderChunkBitmap(pos: Pair<Int, Int>, grid: Array<Array<ColumnInfo>>): Bitmap {
        val existing = chunkBitmaps[pos]
        if (existing != null && !existing.isRecycled && existing.width == chunkPixels) {
            return existing
        }

        val bitmap = Bitmap.createBitmap(chunkPixels, chunkPixels, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(chunkPixels * chunkPixels) { Color.TRANSPARENT }
        val layers = chunkLayers[pos]
        val biomes = if (biomeMode) chunkBiomes[pos] else null
        fun infoAt(x: Int, z: Int): ColumnInfo? {
            if (layers == null) return grid[x][z]
            val vy = viewY
            if (vy != null) return layerInfoAtY(layers[x][z], vy)
            if (layerDepth == 0) return grid[x][z]
            return layerInfoAtDepth(layers[x][z], layerDepth)
        }
        val westGrid = chunks[pos.first - 1 to pos.second]
        val eastGrid = chunks[pos.first + 1 to pos.second]
        val northGrid = chunks[pos.first to pos.second - 1]
        val southGrid = chunks[pos.first to pos.second + 1]

        for (x in 0 until 16) for (z in 0 until 16) {
            var info = infoAt(x, z) ?: continue
            if (biomes != null) {
                val biomeId = biomes[(z shl 4) or x].toInt()
                if (biomeId >= 0) info = info.copy(color = Biomes.color(biomeId))
            }
            val westInfo = if (x > 0) infoAt(x - 1, z) else westGrid?.get(15)?.get(z)
            val eastInfo = if (x < 15) infoAt(x + 1, z) else eastGrid?.get(0)?.get(z)
            val northInfo = if (z > 0) infoAt(x, z - 1) else northGrid?.get(x)?.get(15)
            val southInfo = if (z < 15) infoAt(x, z + 1) else southGrid?.get(x)?.get(0)
            val west = westInfo?.surfaceY ?: info.surfaceY
            val east = eastInfo?.surfaceY ?: info.surfaceY
            val north = northInfo?.surfaceY ?: info.surfaceY
            val south = southInfo?.surfaceY ?: info.surfaceY

            // Keep the on-screen map and exported map pixels on one renderer.
            // This must stay the exact same shading function used by the export
            // path so screenshots cannot drift visually from the 2D Map Viewer.
            val color = MapViewerRenderStyle.shadeColumn(
                info, west, east, north, south
            )

            for (py in 0 until blockPixels) {
                val row = (z * blockPixels + py) * chunkPixels + x * blockPixels
                java.util.Arrays.fill(pixels, row, row + blockPixels, color)
            }
        }

        bitmap.setPixels(pixels, 0, chunkPixels, 0, 0, chunkPixels, chunkPixels)
        return bitmap
    }


    private fun runTop(p: Long): Int = (p and 0xffffL).toInt() - 32768
    private fun runColor(p: Long): Int = (p shr 16).toInt()

    /** Highest block at or below [vy] in a run-length column (see ChunkScanner.buildLayerRuns). */
    private fun layerInfoAtY(runs: LongArray, vy: Int): ColumnInfo? {
        if (runs.isEmpty()) return null
        var i = -1
        var k = 0
        while (k < runs.size && runTop(runs[k]) >= vy) { i = k; k++ }
        if (i < 0) {
            val c = runColor(runs[0])
            return if (c != 0) ColumnInfo(c, runTop(runs[0])) else null
        }
        val c = runColor(runs[i])
        if (c != 0) return ColumnInfo(c, vy)
        val next = i + 1
        if (next >= runs.size) return null
        return ColumnInfo(runColor(runs[next]), runTop(runs[next]))
    }

    /** The [depth]-th non-air block counting down from the top of the column. */
    private fun layerInfoAtDepth(runs: LongArray, depth: Int): ColumnInfo? {
        var remaining = depth
        for (k in runs.indices) {
            val c = runColor(runs[k])
            if (c == 0) continue
            val top = runTop(runs[k])
            val below = if (k + 1 < runs.size) runTop(runs[k + 1]) else -65
            val len = top - below
            if (remaining < len) return ColumnInfo(c, top - remaining)
            remaining -= len
        }
        return null
    }

    /** Schedule a render if the visible chunk has no ready bitmap. UI-thread safe. */
    private fun requestChunkBitmap(pos: Pair<Int, Int>, grid: Array<Array<ColumnInfo>>) {
        val existing = chunkBitmaps[pos]
        if (existing != null && !existing.isRecycled && existing.width == chunkPixels) {
            touchBitmap(pos)
            return
        }
        if (!rendering.add(pos)) return

        val generation = renderGeneration.get()
        renderExecutor.execute {
            var rendered: Bitmap? = null
            try {
                rendered = renderChunkBitmap(pos, grid)
                if (generation != renderGeneration.get() || chunks[pos] !== grid) {
                    rendered?.recycle()
                    return@execute
                }
                val old = chunkBitmaps.put(pos, rendered!!)
                if (old != null && old !== rendered && !old.isRecycled) old.recycle()
                rendered = null
                post {
                    if (generation == renderGeneration.get()) {
                        staleBitmaps.remove(pos)?.let { if (!it.isRecycled) it.recycle() }
                        touchBitmap(pos)
                        markMegaDirty(pos)
                        invalidate()
                    }
                }
            } catch (_: Throwable) {
                rendered?.let { if (!it.isRecycled) it.recycle() }
            } finally {
                rendering.remove(pos)
                // A layer-depth change can invalidate a render already in flight.
                // Schedule another frame after that stale task releases its slot.
                if (generation != renderGeneration.get()) postInvalidate()
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!centered) centerOnPreferred()

        canvas.drawColor(BlockColors.fallbackUnloaded)
        val halfWorldW = width / zoom / 2f
        val halfWorldH = height / zoom / 2f
        // Request exactly the viewport. Unlike the old renderer, we don't pre-load
        // an extra ring of chunks at startup; newly visible chunks are requested
        // immediately as the camera moves.
        val minCx = floor((cameraX - halfWorldW) / 16f).toInt()
        val maxCx = floor((cameraX + halfWorldW) / 16f).toInt()
        val minCz = floor((cameraZ - halfWorldH) / 16f).toInt()
        val maxCz = floor((cameraZ + halfWorldH) / 16f).toInt()

        // Protect the entire viewport BEFORE drawing. The previous Build 109
        // implementation updated this only after drawing, allowing trimOffscreenBitmaps()
        // to evict a bitmap that was about to be drawn.
        // The visible chunk positions only change when the visible rectangle does, so the
        // Pair objects are built once per rectangle instead of on every frame (10k+ chunks
        // are on screen at 1x). The rectangle is a slight superset of what is truly visible.
        var rectChanged = false
        if (minCx != cachedMinCx || maxCx != cachedMaxCx || minCz != cachedMinCz || maxCz != cachedMaxCz) {
            rectChanged = true
            cachedMinCx = minCx; cachedMaxCx = maxCx; cachedMinCz = minCz; cachedMaxCz = maxCz
            val list = ArrayList<Pair<Int, Int>>(maxOf(0, (maxCx - minCx + 1) * (maxCz - minCz + 1)))
            for (cx in minCx..maxCx) for (cz in minCz..maxCz) list.add(cx to cz)
            cachedVisiblePairs = list
            cachedVisibleSet = HashSet(list)
        }
        visibleChunkPositions = cachedVisibleSet

        // Far zoom: draw large composite tiles instead of thousands of chunk tiles.
        val megaMode = blockPixels <= 4 && !slimeMode
        val megaS = if (megaMode) megaChunks() else 1
        var tMinX = 0
        var tMinZ = 0
        var tRows = 1
        var covered: BooleanArray? = null
        if (megaMode) {
            tMinX = Math.floorDiv(minCx, megaS)
            val tMaxX = Math.floorDiv(maxCx, megaS)
            tMinZ = Math.floorDiv(minCz, megaS)
            val tMaxZ = Math.floorDiv(maxCz, megaS)
            tRows = tMaxZ - tMinZ + 1
            val flags = BooleanArray((tMaxX - tMinX + 1) * tRows)
            for (tx in tMinX..tMaxX) for (tz in tMinZ..tMaxZ) {
                val mb = megaBitmaps[megaKey(tx, tz)]
                if (mb != null && !mb.isRecycled) {
                    tileRect.set(
                        screenX(tx * megaS * 16f), screenZ(tz * megaS * 16f),
                        screenX((tx + 1) * megaS * 16f), screenZ((tz + 1) * megaS * 16f)
                    )
                    canvas.drawBitmap(mb, null, tileRect, megaPaint)
                    flags[(tx - tMinX) * tRows + (tz - tMinZ)] = true
                }
            }
            covered = flags
            if (rectChanged) trimMegas(tMinX, tMaxX, tMinZ, tMaxZ)
        }

        val visiblePairs = cachedVisiblePairs
        for (i in visiblePairs.indices) {
            val pos = visiblePairs[i]
            val cx = pos.first
            val cz = pos.second

            // Chunks inside a drawn composite tile only need their own tile kept up to date.
            if (covered != null &&
                covered[(Math.floorDiv(cx, megaS) - tMinX) * tRows + (Math.floorDiv(cz, megaS) - tMinZ)]
            ) {
                val coveredGrid = chunks[pos]
                if (coveredGrid != null) {
                    val coveredBitmap = chunkBitmaps[pos]
                    if (coveredBitmap == null || coveredBitmap.isRecycled) requestChunkBitmap(pos, coveredGrid)
                    else if (rectChanged) touchBitmap(pos)
                }
                continue
            }

            val left = screenX(cx * 16f)
            val top = screenZ(cz * 16f)
            val right = screenX((cx + 1) * 16f)
            val bottom = screenZ((cz + 1) * 16f)
            if (right < 0 || left > width || bottom < 0 || top > height) continue

            if (slimeMode) {
                canvas.drawRect(left, top, right, bottom,
                    if (SlimeChunks.isSlime(cx, cz)) slimePaint else slimeOffPaint)
                if (showGrid && zoom >= 6f) canvas.drawRect(left, top, right, bottom, slimeGridPaint)
                continue
            }
            // Unloaded chunks need no draw call: the canvas was already cleared to the
            // unloaded color, which saves thousands of rect draws at far zoom.
            val grid = chunks[pos]
            if (grid != null) {
                val bitmap = chunkBitmaps[pos]
                if (bitmap != null && !bitmap.isRecycled) {
                    if (rectChanged) touchBitmap(pos)
                    tileRect.set(left, top, right, bottom)
                    canvas.drawBitmap(bitmap, null, tileRect, tilePaint)
                    if (megaMode) markMegaDirty(pos)
                } else {
                    requestChunkBitmap(pos, grid)
                    val stale = staleBitmaps[pos]
                    if (stale != null && !stale.isRecycled) {
                        tileRect.set(left, top, right, bottom)
                        canvas.drawBitmap(stale, null, tileRect, tilePaint)
                    }
                }
                // Chunk borders can be hidden from the Map Options drawer.
                if (showGrid && zoom >= 6f) {
                    canvas.drawRect(left, top, right, bottom, gridPaint)
                }
            } else {
                val stale = staleBitmaps[pos]
                if (stale != null && !stale.isRecycled) {
                    tileRect.set(left, top, right, bottom)
                    canvas.drawBitmap(stale, null, tileRect, tilePaint)
                }
            }
        }

        trimOffscreenBitmaps()

        // At the widest zoom MineTuner visually merges 4x4 chunks.  We keep the
        // underlying 16x16 terrain data, but suppress individual chunk borders and
        // draw a 64x64-block grid instead.  This makes the overview read as large
        // terrain tiles while preserving the exact terrain underneath.
        if (showGrid && zoom < 6f) {
            val regionMinX = floor((cameraX - halfWorldW) / 64f).toInt() * 64
            val regionMaxX = floor((cameraX + halfWorldW) / 64f).toInt() * 64
            val regionMinZ = floor((cameraZ - halfWorldH) / 64f).toInt() * 64
            val regionMaxZ = floor((cameraZ + halfWorldH) / 64f).toInt() * 64
            for (wx in regionMinX..regionMaxX step 64) {
                val sx = screenX(wx.toFloat())
                if (sx >= -1f && sx <= width + 1f) canvas.drawLine(sx, 0f, sx, height.toFloat(), gridPaint)
            }
            for (wz in regionMinZ..regionMaxZ step 64) {
                val sz = screenZ(wz.toFloat())
                if (sz >= -1f && sz <= height + 1f) canvas.drawLine(0f, sz, width.toFloat(), sz, gridPaint)
            }
        }

        // Per-block grid once zoomed in far enough to edit single blocks.
        if (zoom >= blockGridZoom && !slimeMode) {
            val gl = floor(cameraX - width / 2f / zoom).toInt()
            val gr = floor(cameraX + width / 2f / zoom).toInt() + 1
            val gt = floor(cameraZ - height / 2f / zoom).toInt()
            val gb = floor(cameraZ + height / 2f / zoom).toInt() + 1
            val needed = ((gr - gl + 1) + (gb - gt + 1)) * 4
            if (blockGridLines.size < needed) blockGridLines = FloatArray(needed)
            val lines = blockGridLines
            var li = 0
            val y0 = screenZ(gt.toFloat())
            val y1 = screenZ(gb.toFloat())
            val x0 = screenX(gl.toFloat())
            val x1 = screenX(gr.toFloat())
            for (bx in gl..gr) {
                val sx = screenX(bx.toFloat())
                lines[li++] = sx; lines[li++] = y0; lines[li++] = sx; lines[li++] = y1
            }
            for (bz in gt..gb) {
                val sz = screenZ(bz.toFloat())
                lines[li++] = x0; lines[li++] = sz; lines[li++] = x1; lines[li++] = sz
            }
            canvas.drawLines(lines, 0, li, blockGridPaint)
        }

        // Search results: a ring around each hit.
        if (finderHits.isNotEmpty()) {
            val ringRadius = (zoom * 0.5f).coerceIn(8f, 28f)
            for (h in finderHits) {
                val fx = screenX(h.x + 0.5f)
                val fz = screenZ(h.z + 0.5f)
                if (fx < -30f || fx > width + 30f || fz < -30f || fz > height + 30f) continue
                canvas.drawCircle(fx, fz, ringRadius, finderHaloPaint)
                canvas.drawCircle(fx, fz, ringRadius, finderRingPaint)
            }
        }

        fun drawMarker(m: MarkerDraw, size: Int) {
            val sx = screenX(m.worldX + 0.5f)
            val sz = screenZ(m.worldZ + 0.5f)
            if (sx < -size || sx > width + size || sz < -size || sz > height + size) return
            val half = size / 2f
            canvas.drawBitmap(bitmapFor(m.iconRes), null,
                RectF(sx - half, sz - size, sx + half, sz), null)
        }

        if (showTileEntityIcons) blockEntityMarkers.forEach { drawMarker(it, 32) }
        if (showEntityIcons) entityMarkers.forEach { drawMarker(it, 32) }

        for (l in locators) {
            val lx = screenX(l.x + 0.5f)
            val lz = screenZ(l.z + 0.5f)
            if (lx < -48f || lx > width + 48f || lz < -48f || lz > height + 48f) continue
            canvas.drawBitmap(bitmapFor(Locators.iconFor(l.color)), null,
                RectF(lx - 22f, lz - 44f, lx + 22f, lz), locatorPaint)
        }

        preferredCenterBlock?.let { (px, pz) ->
            val sx = screenX(px + 0.5f)
            val sz = screenZ(pz + 0.5f)
            val size = 48f
            canvas.drawBitmap(steveBitmap, null, RectF(sx - size / 2, sz - size, sx + size / 2, sz), null)
        }

        selection?.let { s ->
            val left = screenX(s.minX.toFloat())
            val top = screenZ(s.minZ.toFloat())
            val right = screenX((s.maxX + 1).toFloat())
            val bottom = screenZ((s.maxZ + 1).toFloat())
            canvas.drawRect(left, top, right, bottom, selectionPaint)
            canvas.drawRect(left, top, right, bottom, selectionBorderPaint)
            val r = 22f
            val points = arrayOf(
                left + (right-left)/2f to top,
                left + (right-left)/2f to bottom,
                left to top + (bottom-top)/2f,
                right to top + (bottom-top)/2f
            )
            for ((x,y) in points) {
                canvas.drawCircle(x,y,r,selectionHandlePaint)
                canvas.drawCircle(x,y,r,selectionHandleOutlinePaint)
            }
        }

        // A lightweight coordinate readout is useful even before tapping.
        val cx = floor(cameraX).toInt()
        val cz = floor(cameraZ).toInt()
        val prefix = if (dimensionLabel.isEmpty()) "" else "$dimensionLabel • "
        val line1 = "${prefix}X: $cx  Z: $cz   Zoom: ${"%.2f".format(zoom)}×"
        // Second line: the biome (or slime status) under the map centre, updated as you pan.
        val line2: String? = when {
            slimeMode -> if (SlimeChunks.isSlime(Math.floorDiv(cx, 16), Math.floorDiv(cz, 16))) "Slime chunk" else "Not a slime chunk"
            biomeMode -> biomeIdAt(cx, cz)?.let { Biomes.name(it) } ?: "Biome: …"
            else -> null
        }
        val baseY = height - 24f
        var textWidth = coordinatePaint.measureText(line1)
        if (line2 != null) textWidth = maxOf(textWidth, coordinatePaint.measureText(line2))
        val boxTop = (if (line2 != null) baseY - 32f else baseY) - 26f
        canvas.drawRect(10f, boxTop, 30f + textWidth, baseY + 10f, readoutBgPaint)
        canvas.drawText(line1, 20f, baseY, coordinatePaint)
        if (line2 != null) canvas.drawText(line2, 20f, baseY - 32f, coordinatePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX=event.x; downY=event.y
                lastX=event.x; lastY=event.y
                dragging=false; pinching=false; hadMultiTouch=false
                longPressFired=false
                removeCallbacks(longPressRunnable)
                selectionHandle = if (selection != null) hitSelectionHandle(event.x,event.y) else 0
                if (selectionHandle == 0) postDelayed(longPressRunnable, android.view.ViewConfiguration.getLongPressTimeout().toLong())
                if (selectionHandle != 0) {
                    val s=selection!!
                    selectionDragStartX = when(selectionHandle) {
                        3,4 -> if (selectionHandle==3) s.maxX else s.minX
                        else -> s.minX
                    }
                    selectionDragStartZ = when(selectionHandle) {
                        1,2 -> if (selectionHandle==1) s.maxZ else s.minZ
                        else -> s.minZ
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hadMultiTouch=true; pinching=true; dragging=false
                removeCallbacks(longPressRunnable)
                selectionHandle=0
                ignoreNextSinglePointerMove=true
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (selectionHandle != 0 && event.pointerCount==1 && !scaleDetector.isInProgress) {
                    val wx=floor(cameraX+(event.x-width/2f)/zoom).toInt()
                    val wz=floor(cameraZ+(event.y-height/2f)/zoom).toInt()
                    val s=selection!!
                    selection = when(selectionHandle) {
                        1 -> { // top: move minZ, keep maxZ fixed
                            val newMin=minOf(s.maxZ, maxOf(s.maxZ-WorldSelection.MAX_SIZE+1, wz))
                            WorldSelection(s.minX,newMin,s.maxX,s.maxZ)
                        }
                        2 -> { // bottom: move maxZ, keep minZ fixed
                            val newMax=maxOf(s.minZ, minOf(s.minZ+WorldSelection.MAX_SIZE-1, wz))
                            WorldSelection(s.minX,s.minZ,s.maxX,newMax)
                        }
                        3 -> { // left: move minX, keep maxX fixed
                            val newMin=minOf(s.maxX, maxOf(s.maxX-WorldSelection.MAX_SIZE+1, wx))
                            WorldSelection(newMin,s.minZ,s.maxX,s.maxZ)
                        }
                        4 -> { // right: move maxX, keep minX fixed
                            val newMax=maxOf(s.minX, minOf(s.minX+WorldSelection.MAX_SIZE-1, wx))
                            WorldSelection(s.minX,s.minZ,newMax,s.maxZ)
                        }
                        else -> s
                    }
                    onSelectionChanged?.invoke(selection)
                    invalidate()
                    return true
                }
                if (!pinching && !scaleDetector.isInProgress && event.pointerCount==1) {
                    if(ignoreNextSinglePointerMove){lastX=event.x;lastY=event.y;ignoreNextSinglePointerMove=false;return true}
                    val dx=event.x-lastX; val dz=event.y-lastY
                    if(kotlin.math.abs(event.x-downX)>12 || kotlin.math.abs(event.y-downY)>12) { dragging=true; removeCallbacks(longPressRunnable) }
                    if (longPressFired) return true
                    cameraX-=dx/zoom; cameraZ-=dz/zoom
                    lastX=event.x;lastY=event.y;requestVisible()
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                hadMultiTouch=true; pinching=true; ignoreNextSinglePointerMove=true; selectionHandle=0; return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val wasGesture=hadMultiTouch||pinching
                pinching=false; ignoreNextSinglePointerMove=false
                if(selectionHandle!=0){ selectionHandle=0; return true }
                if(!wasGesture && !dragging && !longPressFired) handleTap(event.x,event.y)
                longPressFired=false
                hadMultiTouch=false
                return true
            }
            MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPressRunnable); longPressFired=false; selectionHandle=0;pinching=false;hadMultiTouch=false;ignoreNextSinglePointerMove=false;return true }
        }
        return true
    }

    private fun hitSelectionHandle(x:Float,y:Float):Int {
        val s=selection ?: return 0
        val left=screenX(s.minX.toFloat()); val top=screenZ(s.minZ.toFloat())
        val right=screenX((s.maxX+1).toFloat()); val bottom=screenZ((s.maxZ+1).toFloat())
        val pts=arrayOf(
            left+(right-left)/2f to top, left+(right-left)/2f to bottom,
            left to top+(bottom-top)/2f, right to top+(bottom-top)/2f
        )
        val r=36f
        for(i in pts.indices) {
            val dx=x-pts[i].first; val dy=y-pts[i].second
            if(dx*dx+dy*dy<=r*r) return i+1
        }
        return 0
    }

    fun startSelection(worldX:Int, worldZ:Int) {
        if(selection!=null) return
        selection=WorldSelection.centeredAt(worldX,worldZ)
        onSelectionChanged?.invoke(selection)
        invalidate()
    }

    fun clearSelection() {
        selection=null
        onSelectionChanged?.invoke(null)
        invalidate()
    }

    fun centerOnBlock(x: Int, z: Int) {
        centered = true
        cameraX = x + 0.5f
        cameraZ = z + 0.5f
        requestVisible(force = true)
    }

    fun currentCameraBlockX(): Int = floor(cameraX).toInt()
    fun currentCameraBlockZ(): Int = floor(cameraZ).toInt()

    fun captureChunkPreviewPng(chunkX: Int, chunkZ: Int): ByteArray? {
        val grid = chunks[chunkX to chunkZ] ?: return null
        val pos = chunkX to chunkZ
        val source = chunkBitmaps[pos] ?: renderChunkBitmap(pos, grid).also {
            val old = chunkBitmaps.put(pos, it)
            if (old != null && old !== it && !old.isRecycled) old.recycle()
        }
        val preview = Bitmap.createScaledBitmap(source, 128, 128, false)
        return java.io.ByteArrayOutputStream().use { out ->
            preview.compress(Bitmap.CompressFormat.PNG, 100, out)
            preview.recycle()
            out.toByteArray()
        }
    }

    fun refreshVisibleChunks() {
        renderGeneration.incrementAndGet()
        chunkBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        chunkBitmaps.clear()
        bitmapAccessOrder.clear()
        requestVisible(force = true)
    }

    /** Marker icons under a screen point, top-most (entities) first, at most 12. */
    private fun markersAt(tapX: Float, tapY: Float): List<MarkerDraw> {
        val hits = ArrayList<MarkerDraw>()
        fun collect(list: List<MarkerDraw>) {
            for (mk in list) {
                val sx = screenX(mk.worldX + 0.5f)
                val sz = screenZ(mk.worldZ + 0.5f)
                if (tapX in (sx - 22f)..(sx + 22f) && tapY in (sz - 38f)..(sz + 8f)) hits.add(mk)
            }
        }
        if (showTileEntityIcons) collect(blockEntityMarkers)
        if (showEntityIcons) collect(entityMarkers)
        return hits.asReversed().take(12)
    }

    private fun handleTap(tapX: Float, tapY: Float) {
        val hit = locators.lastOrNull { l ->
            val lx = screenX(l.x + 0.5f)
            val lz = screenZ(l.z + 0.5f)
            tapX in (lx - 30f)..(lx + 30f) && tapY in (lz - 52f)..(lz + 8f)
        }
        if (hit != null && onLocatorTap != null) { onLocatorTap?.invoke(hit); return }
        // Entity / tile-entity icons: tapping one opens its LevelDB record. At the per-block
        // grid zoom the block dialog handles this instead.
        if (onMarkerTap != null && markerTapsEnabled && zoom < blockGridZoom) {
            val hits = markersAt(tapX, tapY)
            if (hits.isNotEmpty()) {
                onMarkerTap?.invoke(hits)
                return
            }
        }
        val worldX = floor(cameraX + (tapX - width / 2f) / zoom).toInt()
        val worldZ = floor(cameraZ + (tapY - height / 2f) / zoom).toInt()
        onTap?.invoke(worldX, 0, worldZ)
    }

    override fun onDetachedFromWindow() {
        renderGeneration.incrementAndGet()
        renderExecutor.shutdownNow()
        megaExecutor.shutdownNow()
        clearMegas()
        super.onDetachedFromWindow()
        chunkBitmaps.values.forEach { if (!it.isRecycled) it.recycle() }
        chunkBitmaps.clear()
        clearStaleBitmaps()
        bitmapAccessOrder.clear()
    }
}
