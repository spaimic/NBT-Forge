package com.spaimic.nbttool.chunk

import com.spaimic.nbttool.nbt.NbtIO
import com.spaimic.nbttool.nbt.NbtTag

/** One search result. [kind]: 0 = block, 1 = entity, 2 = tile entity. */
class SearchHit(val kind: Int, val x: Int, val y: Int, val z: Int, val label: String)

/**
 * Finds blocks, entities or tile entities in a range of chunks. Terms are comma separated and
 * matched case-insensitively as substrings ("spawner", "diamond_ore, ancient_debris").
 * For entities and tile entities the term is also looked for in every text value of their data,
 * so "diamond" finds chests that contain diamonds and "Bob" finds an entity named Bob.
 */
object WorldSearch {
    fun parseTerms(query: String): List<String> =
        query.split(',').map { it.trim().lowercase().removePrefix("minecraft:") }.filter { it.isNotEmpty() }

    private fun matches(text: String, terms: List<String>): Boolean {
        val t = text.lowercase().removePrefix("minecraft:")
        return terms.any { t.contains(it) }
    }

    private fun anyStringMatches(tag: NbtTag?, terms: List<String>): Boolean = when (tag) {
        is NbtTag.Str -> tag.value.lowercase().let { v -> terms.any { v.contains(it) } }
        is NbtTag.Compound -> tag.entries.values.any { anyStringMatches(it, terms) }
        is NbtTag.ListTag -> tag.items.any { anyStringMatches(it, terms) }
        else -> false
    }

    /** Blocks in chunk (cx, cz) between minY..maxY. Returns false when [maxHits] was reached. */
    fun searchBlocksInChunk(
        reader: KeyReader, dim: Int, cx: Int, cz: Int, minY: Int, maxY: Int,
        terms: List<String>, remaining: () -> Int, onHit: (SearchHit) -> Unit
    ) {
        val minSy = Math.floorDiv(minY, 16)
        val maxSy = Math.floorDiv(maxY, 16)
        for (sy in minSy..maxSy) {
            if (remaining() <= 0) return
            val bytes = reader.read(ChunkKeys.subChunkKey(cx, cz, sy, dim)) ?: continue
            val sub = try { SubChunkParser.parseCompact(bytes) } catch (_: Throwable) { null } ?: continue
            for (layer in sub.layers) {
                val wanted = BooleanArray(layer.palette.size) { matches(layer.palette[it], terms) }
                if (wanted.none { it }) continue
                for (li in 0 until 4096) {
                    val p = layer.indexAt(li)
                    if (p < 0 || p >= wanted.size || !wanted[p]) continue
                    val y = sy * 16 + (li and 15)
                    if (y < minY || y > maxY) continue
                    if (remaining() <= 0) return
                    onHit(
                        SearchHit(
                            0, cx * 16 + (li shr 8), y, cz * 16 + ((li shr 4) and 15),
                            layer.palette[p].removePrefix("minecraft:")
                        )
                    )
                }
            }
        }
    }

    fun searchEntitiesInChunk(
        reader: KeyReader, dim: Int, cx: Int, cz: Int, terms: List<String>,
        remaining: () -> Int, onHit: (SearchHit) -> Unit
    ) {
        val digp = reader.read(EntityKeys.digpKey(cx, cz, dim)) ?: return
        for (id in EntityKeys.splitActorIds(digp)) {
            if (remaining() <= 0) return
            try {
                val raw = reader.read(EntityKeys.actorPrefixKey(id)) ?: continue
                val actor = NbtIO.readRootCompoundNoHeader(raw)
                val ident = (actor.entries["identifier"] as? NbtTag.Str)?.value ?: continue
                if (!matches(ident, terms) && !anyStringMatches(actor, terms)) continue
                val pos = actor.entries["Pos"] as? NbtTag.ListTag ?: continue
                fun num(i: Int): Double? = when (val t = pos.items.getOrNull(i)) {
                    is NbtTag.Float -> t.value.toDouble()
                    is NbtTag.Double -> t.value
                    else -> null
                }
                val x = num(0) ?: continue
                val y = num(1) ?: continue
                val z = num(2) ?: continue
                onHit(SearchHit(1, Math.floor(x).toInt(), Math.floor(y).toInt(), Math.floor(z).toInt(), ident.removePrefix("minecraft:")))
            } catch (_: Throwable) {
            }
        }
    }

    fun searchTileEntitiesInChunk(
        reader: KeyReader, dim: Int, cx: Int, cz: Int, terms: List<String>,
        remaining: () -> Int, onHit: (SearchHit) -> Unit
    ) {
        val raw = reader.read(ChunkKeys.blockEntityKey(cx, cz, dim)) ?: return
        val compounds = try { NbtIO.readConcatenatedCompounds(raw) } catch (_: Throwable) { return }
        for (c in compounds) {
            if (remaining() <= 0) return
            val id = (c.entries["id"] as? NbtTag.Str)?.value ?: continue
            if (!matches(id, terms) && !anyStringMatches(c, terms)) continue
            val x = (c.entries["x"] as? NbtTag.Int)?.value ?: continue
            val y = (c.entries["y"] as? NbtTag.Int)?.value ?: continue
            val z = (c.entries["z"] as? NbtTag.Int)?.value ?: continue
            onHit(SearchHit(2, x, y, z, id))
        }
    }
}
