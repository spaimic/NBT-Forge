package com.spaimic.nbttool.chunk

import com.spaimic.nbttool.nbt.NbtIO
import com.spaimic.nbttool.nbt.NbtTag

/** Moves or deletes a single entity (actor), keeping the per-chunk digp index in step. */
object EntityEditor {
    class Outcome(val ok: Boolean, val message: String)

    private fun floorInt(v: Double) = Math.floor(v).toInt()

    /** Finds the chunk whose digp list contains [actorId], starting at (nearCx, nearCz). */
    private fun findDigpChunk(db: KeyStore, dim: Int, actorId: ByteArray, nearCx: Int, nearCz: Int): Triple<Int, Int, ByteArray>? {
        val order = ArrayList<Pair<Int, Int>>()
        order.add(nearCx to nearCz)
        for (dx in -1..1) for (dz in -1..1) if (dx != 0 || dz != 0) order.add((nearCx + dx) to (nearCz + dz))
        for ((cx, cz) in order) {
            val digp = db.read(EntityKeys.digpKey(cx, cz, dim)) ?: continue
            if (EntityKeys.splitActorIds(digp).any { it.contentEquals(actorId) }) return Triple(cx, cz, digp)
        }
        return null
    }

    private fun withoutId(digp: ByteArray, id: ByteArray): ByteArray {
        val keep = EntityKeys.splitActorIds(digp).filter { !it.contentEquals(id) }
        val out = ByteArray(keep.size * 8)
        keep.forEachIndexed { i, b -> System.arraycopy(b, 0, out, i * 8, 8) }
        return out
    }

    private fun writeDigp(db: KeyStore, key: ByteArray, value: ByteArray) {
        if (value.isEmpty()) db.delete(key) else db.write(listOf(key to value))
    }

    /** Moves the entity to an absolute position (it may land in a different chunk). */
    fun move(
        db: KeyStore, dim: Int, actorKey: ByteArray, newX: Double, newY: Double, newZ: Double,
        history: HistoryStore.EntryWriter?
    ): Outcome {
        val raw = db.read(actorKey) ?: return Outcome(false, "That entity is no longer in the database.")
        val actor = NbtIO.readRootCompoundNoHeader(raw)
        if (actor.entries.containsKey("TileX") || actor.entries.containsKey("TileY") || actor.entries.containsKey("TileZ")) {
            return Outcome(false, "This entity is attached to a block (painting / item frame) and can't be moved this way.")
        }
        val pos = actor.entries["Pos"] as? NbtTag.ListTag ?: return Outcome(false, "This entity has no position.")
        val oldX = (pos.items.getOrNull(0) as? NbtTag.Float)?.value?.toDouble() ?: (pos.items.getOrNull(0) as? NbtTag.Double)?.value
        val oldZ = (pos.items.getOrNull(2) as? NbtTag.Float)?.value?.toDouble() ?: (pos.items.getOrNull(2) as? NbtTag.Double)?.value
        if (oldX == null || oldZ == null) return Outcome(false, "Unsupported position format.")
        val useDouble = pos.items.firstOrNull() is NbtTag.Double
        fun num(v: Double): NbtTag = if (useDouble) NbtTag.Double(v) else NbtTag.Float(v.toFloat())
        val newPos = NbtTag.ListTag(pos.elementTypeId, arrayListOf(num(newX), num(newY), num(newZ)))
        val newEntries = LinkedHashMap<String, NbtTag>(actor.entries)
        newEntries["Pos"] = newPos
        val newRaw = NbtIO.writeRootCompoundNoHeader(NbtTag.Compound(newEntries))

        val actorId = actorKey.copyOfRange(actorKey.size - 8, actorKey.size)
        val oldChunk = findDigpChunk(db, dim, actorId, floorInt(oldX / 16.0), floorInt(oldZ / 16.0))
        val newCx = floorInt(newX / 16.0)
        val newCz = floorInt(newZ / 16.0)

        history?.add(KeyChange(actorKey, raw, newRaw))
        db.write(listOf(actorKey to newRaw))
        history?.addChunk(floorInt(oldX / 16.0), floorInt(oldZ / 16.0))
        history?.addChunk(newCx, newCz)

        val sameChunk = oldChunk != null && oldChunk.first == newCx && oldChunk.second == newCz
        if (!sameChunk) {
            if (oldChunk != null) {
                val oldKey = EntityKeys.digpKey(oldChunk.first, oldChunk.second, dim)
                val updated = withoutId(oldChunk.third, actorId)
                history?.add(KeyChange(oldKey, oldChunk.third, if (updated.isEmpty()) null else updated))
                writeDigp(db, oldKey, updated)
            }
            val newKey = EntityKeys.digpKey(newCx, newCz, dim)
            val existing = db.read(newKey)
            val merged = (existing ?: ByteArray(0)) + actorId
            history?.add(KeyChange(newKey, existing, merged))
            db.write(listOf(newKey to merged))
        }
        return Outcome(true, "Moved.")
    }

    fun delete(
        db: KeyStore, dim: Int, actorKey: ByteArray, nearX: Int, nearZ: Int, history: HistoryStore.EntryWriter?
    ): Outcome {
        val raw = db.read(actorKey) ?: return Outcome(false, "That entity is no longer in the database.")
        val actorId = actorKey.copyOfRange(actorKey.size - 8, actorKey.size)
        val chunk = findDigpChunk(db, dim, actorId, Math.floorDiv(nearX, 16), Math.floorDiv(nearZ, 16))
        history?.add(KeyChange(actorKey, raw, null))
        db.delete(actorKey)
        history?.addChunk(Math.floorDiv(nearX, 16), Math.floorDiv(nearZ, 16))
        if (chunk != null) {
            val key = EntityKeys.digpKey(chunk.first, chunk.second, dim)
            val updated = withoutId(chunk.third, actorId)
            history?.add(KeyChange(key, chunk.third, if (updated.isEmpty()) null else updated))
            writeDigp(db, key, updated)
        }
        return Outcome(true, "Deleted.")
    }
}
