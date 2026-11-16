package com.spaimic.nbttool.chunk

import com.spaimic.nbttool.nbt.NbtTag

/**
 * Replaces / fills blocks across a rectangular area (block layer 0 of every subchunk).
 * Block states are not matched or preserved: the new block gets its default states, the
 * same as the single-block editor.
 */
object AreaEditor {
    enum class Mode { REPLACE_BLOCK, REPLACE_NON_AIR, FILL_AIR, FILL_ALL }

    class Result(val matched: Long, val changed: Long, val chunksChanged: Int, val subchunksChanged: Int)

    private fun isAir(name: String?): Boolean =
        name == "minecraft:air" || name == "air" || name == "minecraft:cave_air" || name == "minecraft:void_air"

    private fun nameOf(c: NbtTag.Compound): String = (c.entries["name"] as? NbtTag.Str)?.value ?: ""

    fun normalizeName(raw: String): String {
        val n = raw.trim().lowercase()
        return if (n.contains(':')) n else "minecraft:$n"
    }

    /**
     * Counts (writer == null && !apply) or performs the edit. When [apply] is true every change
     * is first appended to [history] (if given) and then written to [db].
     */
    fun run(
        db: KeyStore,
        dimension: Int,
        minX: Int, maxX: Int,
        minZ: Int, maxZ: Int,
        minY: Int, maxY: Int,
        mode: Mode,
        findName: String?,
        newName: String,
        apply: Boolean,
        history: HistoryStore.EntryWriter?,
        isCancelled: () -> Boolean = { false },
        progress: ((done: Int, total: Int) -> Unit)? = null
    ): Result {
        val find = findName?.let { normalizeName(it) }
        val replacement = normalizeName(newName)
        val replacementIsAir = isAir(replacement)
        val predicate: (String) -> Boolean = when (mode) {
            Mode.REPLACE_BLOCK -> { n -> n == find }
            Mode.REPLACE_NON_AIR -> { n -> !isAir(n) }
            Mode.FILL_AIR -> { n -> isAir(n) }
            Mode.FILL_ALL -> { _ -> true }
        }
        val matchesAir = predicate("minecraft:air")
        // The stored height map only depends on which blocks are air.
        val airnessMayChange = dimension == 0 &&
            (mode != Mode.REPLACE_BLOCK || isAir(find) || replacementIsAir)

        val minSy = Math.floorDiv(minY, 16)
        val maxSy = Math.floorDiv(maxY, 16)
        val minCx = Math.floorDiv(minX, 16)
        val maxCx = Math.floorDiv(maxX, 16)
        val minCz = Math.floorDiv(minZ, 16)
        val maxCz = Math.floorDiv(maxZ, 16)
        val chunkTotal = (maxCx - minCx + 1) * (maxCz - minCz + 1)
        var chunkDone = 0
        var matched = 0L
        var changed = 0L
        var chunksChanged = 0
        var subsChanged = 0

        for (cx in minCx..maxCx) for (cz in minCz..maxCz) {
            if (isCancelled()) return Result(matched, changed, chunksChanged, subsChanged)
            val x0 = maxOf(minX, cx * 16)
            val x1 = minOf(maxX, cx * 16 + 15)
            val z0 = maxOf(minZ, cz * 16)
            val z1 = minOf(maxZ, cz * 16 + 15)
            val newSubs = HashMap<Int, ByteArray>()
            val oldSubs = HashMap<Int, ByteArray?>()
            val changedColumns = BooleanArray(256)
            var chunkChanged = false

            for (sy in minSy..maxSy) {
                val key = ChunkKeys.subChunkKey(cx, cz, sy, dimension)
                val original = db.read(key)
                val decoded: SubChunkEditor.Decoded
                if (original == null) {
                    // Missing subchunks are all air: they only matter when air is being filled.
                    if (!matchesAir || replacementIsAir) {
                        if (matchesAir) matched += countCells(x0, x1, z0, z1, sy, minY, maxY)
                        continue
                    }
                    decoded = try { SubChunkEditor.decode(SubChunkEditor.emptySubChunk(sy)) } catch (_: Throwable) { continue }
                } else {
                    decoded = try { SubChunkEditor.decode(original) } catch (_: Throwable) { continue }
                }
                if (decoded.layers.isEmpty()) continue
                val layer = decoded.layers[0]
                val flags = BooleanArray(layer.palette.size) { predicate(nameOf(layer.palette[it])) }
                if (flags.none { it }) continue

                val y0 = maxOf(minY, sy * 16)
                val y1 = minOf(maxY, sy * 16 + 15)
                var newIndex = -1
                var cellsChanged = 0
                for (x in x0..x1) for (z in z0..z1) for (y in y0..y1) {
                    val li = ((x - cx * 16) shl 8) or ((z - cz * 16) shl 4) or (y - sy * 16)
                    val p = layer.indices[li]
                    if (p < 0 || p >= flags.size || !flags[p]) continue
                    matched++
                    if (!apply) continue
                    if (newIndex < 0) newIndex = SubChunkEditor.findOrAddPalette(layer.palette, replacement)
                    if (p != newIndex) {
                        layer.indices[li] = newIndex
                        cellsChanged++
                        changedColumns[((z - cz * 16) shl 4) or (x - cx * 16)] = true
                    }
                }
                if (apply && cellsChanged > 0) {
                    newSubs[sy] = SubChunkEditor.encode(decoded)
                    oldSubs[sy] = original
                    changed += cellsChanged
                    subsChanged++
                    chunkChanged = true
                }
            }

            if (apply && chunkChanged) {
                val writes = ArrayList<Pair<ByteArray, ByteArray>>()
                for ((sy, bytes) in newSubs) {
                    val key = ChunkKeys.subChunkKey(cx, cz, sy, dimension)
                    history?.add(KeyChange(key, oldSubs[sy], bytes))
                    writes.add(key to bytes)
                }
                if (airnessMayChange) {
                    recomputeHeights(db, dimension, cx, cz, newSubs, changedColumns, history)?.let { writes.add(it) }
                }
                db.write(writes)
                history?.addChunk(cx, cz)
                chunksChanged++
            }
            chunkDone++
            progress?.invoke(chunkDone, chunkTotal)
        }
        return Result(matched, changed, chunksChanged, subsChanged)
    }

    private fun countCells(x0: Int, x1: Int, z0: Int, z1: Int, sy: Int, minY: Int, maxY: Int): Long {
        val y0 = maxOf(minY, sy * 16)
        val y1 = minOf(maxY, sy * 16 + 15)
        return if (y1 < y0) 0 else (x1 - x0 + 1).toLong() * (z1 - z0 + 1) * (y1 - y0 + 1)
    }

    /**
     * Updates the Overworld height map (Data3D, little-endian shorts of firstAirY + 64) for the
     * columns that changed. Returns the (key, new value) to write, and logs the change to history.
     */
    private fun recomputeHeights(
        db: KeyStore, dimension: Int, cx: Int, cz: Int,
        newSubs: Map<Int, ByteArray>, changedColumns: BooleanArray,
        history: HistoryStore.EntryWriter?
    ): Pair<ByteArray, ByteArray>? {
        if (dimension != 0) return null
        val dataKey = ChunkKeys.data3DKey(cx, cz, dimension)
        val raw3d = db.read(dataKey) ?: return null
        if (raw3d.size < 512) return null
        val copy = raw3d.copyOf()
        val cache = HashMap<Int, SubChunkEditor.Decoded?>()
        fun subAt(sy: Int): SubChunkEditor.Decoded? = cache.getOrPut(sy) {
            val bytes = newSubs[sy] ?: db.read(ChunkKeys.subChunkKey(cx, cz, sy, dimension))
            if (bytes == null) null else try { SubChunkEditor.decode(bytes) } catch (_: Throwable) { null }
        }
        var any = false
        for (col in 0 until 256) {
            if (!changedColumns[col]) continue
            val x = col and 15
            val z = col ushr 4
            var top: Int? = null
            search@ for (sy in 19 downTo -4) {
                val dec = subAt(sy) ?: continue
                val layer = dec.layers.firstOrNull() ?: continue
                for (y in 15 downTo 0) {
                    val li = (x shl 8) or (z shl 4) or y
                    val p = layer.indices[li]
                    if (p in layer.palette.indices && !isAir(nameOf(layer.palette[p]))) {
                        top = sy * 16 + y
                        break@search
                    }
                }
            }
            val newHeight = if (top == null) -64 else top + 1
            val stored = (newHeight + 64) and 0xFFFF
            val off = col shl 1
            val lo = (stored and 0xFF).toByte()
            val hi = ((stored shr 8) and 0xFF).toByte()
            if (copy[off] != lo || copy[off + 1] != hi) {
                copy[off] = lo; copy[off + 1] = hi
                any = true
            }
        }
        if (!any) return null
        history?.add(KeyChange(dataKey, raw3d, copy))
        return dataKey to copy
    }
}
