package com.spaimic.nbttool.chunk

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** One database value before and after an edit (null = the key did not exist). */
class KeyChange(val key: ByteArray, val old: ByteArray?, val new: ByteArray?)

class HistoryMeta(
    val id: Long,
    val description: String,
    val bytes: Long,
    /** Chunks the edit touched (empty together with [refreshAll] = too many to list). */
    val chunks: List<Pair<Int, Int>>,
    val refreshAll: Boolean,
    /** True when entities were changed, so map icons need reloading. */
    val touchesEntities: Boolean
)

internal fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean =
    (a == null && b == null) || (a != null && b != null && a.contentEquals(b))

/**
 * Undo/redo history kept on disk (one file per edit plus a small index), so it survives
 * closing the map and the app. Each edit is a list of [KeyChange]s, which makes block edits,
 * area fills and entity edits all undoable the same way.
 */
class HistoryStore(
    private val dir: File,
    private val maxEntries: Int = 100,
    private val maxBytes: Long = 512L shl 20
) {
    private val undo = ArrayList<HistoryMeta>()
    private val redo = ArrayList<HistoryMeta>()
    private var nextId = System.currentTimeMillis()

    init {
        dir.mkdirs()
        loadIndex()
    }

    @Synchronized fun undoCount(): Int = undo.size
    @Synchronized fun redoCount(): Int = redo.size
    @Synchronized fun peekUndo(): HistoryMeta? = undo.lastOrNull()
    @Synchronized fun peekRedo(): HistoryMeta? = redo.lastOrNull()

    @Synchronized fun clear() {
        (undo + redo).forEach { fileFor(it.id).delete() }
        undo.clear(); redo.clear()
        saveIndexLocked()
    }

    @Synchronized private fun newId(): Long = nextId++

    fun beginEntry(description: String, touchesEntities: Boolean = false): EntryWriter =
        EntryWriter(newId(), description, touchesEntities)

    inner class EntryWriter internal constructor(
        private val id: Long,
        private val description: String,
        private val touchesEntities: Boolean
    ) {
        private val tmp = File(dir, "$id.tmp")
        private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 1 shl 16))
        private val chunks = LinkedHashSet<Pair<Int, Int>>()
        private var bytes = 0L
        private var refreshAll = false

        fun addChunk(cx: Int, cz: Int) {
            if (chunks.size >= MAX_LISTED_CHUNKS) { refreshAll = true; return }
            chunks.add(cx to cz)
        }

        fun add(change: KeyChange) {
            if (sameBytes(change.old, change.new)) return
            out.writeByte(1)
            out.writeInt(change.key.size); out.write(change.key)
            writeOptional(change.old)
            writeOptional(change.new)
            bytes += change.key.size + (change.old?.size ?: 0) + (change.new?.size ?: 0) + 16
        }

        private fun writeOptional(b: ByteArray?) {
            if (b == null) { out.writeInt(-1) } else { out.writeInt(b.size); out.write(b) }
        }

        /** Finishes the entry; returns null (and records nothing) when nothing changed. */
        fun commit(): HistoryMeta? {
            out.writeByte(0)
            out.close()
            if (bytes == 0L) { tmp.delete(); return null }
            if (!tmp.renameTo(fileFor(id))) { tmp.delete(); return null }
            val meta = HistoryMeta(id, description, bytes, chunks.toList(), refreshAll, touchesEntities)
            synchronized(this@HistoryStore) {
                redo.forEach { fileFor(it.id).delete() }
                redo.clear()
                undo.add(meta)
                trimLocked()
                saveIndexLocked()
            }
            return meta
        }

        fun abort() {
            try { out.close() } catch (_: Throwable) {}
            tmp.delete()
        }
    }

    /** Streams the changes of one entry from disk. */
    fun forEachChange(meta: HistoryMeta, block: (KeyChange) -> Unit) {
        DataInputStream(BufferedInputStream(FileInputStream(fileFor(meta.id)), 1 shl 16)).use { input ->
            while (true) {
                val marker = input.readByte().toInt()
                if (marker == 0) break
                val key = ByteArray(input.readInt()).also { input.readFully(it) }
                val old = readOptional(input)
                val new = readOptional(input)
                block(KeyChange(key, old, new))
            }
        }
    }

    private fun readOptional(input: DataInputStream): ByteArray? {
        val n = input.readInt()
        if (n < 0) return null
        return ByteArray(n).also { input.readFully(it) }
    }

    @Synchronized fun markUndone(meta: HistoryMeta) {
        undo.remove(meta); redo.add(meta); saveIndexLocked()
    }

    @Synchronized fun markRedone(meta: HistoryMeta) {
        redo.remove(meta); undo.add(meta); saveIndexLocked()
    }

    private fun fileFor(id: Long) = File(dir, "$id.hist")

    private fun trimLocked() {
        fun total() = (undo + redo).sumOf { it.bytes }
        while (undo.size > maxEntries || (total() > maxBytes && undo.size > 1)) {
            val oldest = undo.removeAt(0)
            fileFor(oldest.id).delete()
        }
    }

    private fun indexFile() = File(dir, "index.bin")

    private fun saveIndexLocked() {
        try {
            val tmp = File(dir, "index.tmp")
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { out ->
                out.writeInt(1)
                for (list in listOf(undo, redo)) {
                    out.writeInt(list.size)
                    for (m in list) {
                        out.writeLong(m.id)
                        out.writeUTF(m.description.take(500))
                        out.writeLong(m.bytes)
                        out.writeBoolean(m.refreshAll)
                        out.writeBoolean(m.touchesEntities)
                        out.writeInt(m.chunks.size)
                        for ((cx, cz) in m.chunks) { out.writeInt(cx); out.writeInt(cz) }
                    }
                }
            }
            tmp.renameTo(indexFile())
        } catch (_: Throwable) {
        }
    }

    private fun loadIndex() {
        val f = indexFile()
        if (!f.exists()) return
        try {
            DataInputStream(BufferedInputStream(FileInputStream(f))).use { input ->
                if (input.readInt() != 1) return
                for (list in listOf(undo, redo)) {
                    val n = input.readInt()
                    repeat(n) {
                        val id = input.readLong()
                        val desc = input.readUTF()
                        val bytes = input.readLong()
                        val refreshAll = input.readBoolean()
                        val entities = input.readBoolean()
                        val cc = input.readInt()
                        val chunks = ArrayList<Pair<Int, Int>>(cc)
                        repeat(cc) { chunks.add(input.readInt() to input.readInt()) }
                        if (fileFor(id).exists()) {
                            list.add(HistoryMeta(id, desc, bytes, chunks, refreshAll, entities))
                        }
                        if (id >= nextId) nextId = id + 1
                    }
                }
            }
        } catch (_: Throwable) {
            undo.clear(); redo.clear()
        }
    }

    private companion object {
        const val MAX_LISTED_CHUNKS = 4096
    }
}

object HistoryApplier {
    /** True when the database still holds exactly the state this entry expects to find. */
    fun isConsistent(history: HistoryStore, meta: HistoryMeta, undo: Boolean, db: KeyStore): Boolean {
        var ok = true
        history.forEachChange(meta) { c ->
            if (ok) {
                val expected = if (undo) c.new else c.old
                if (!sameBytes(db.read(c.key), expected)) ok = false
            }
        }
        return ok
    }

    /** Writes the before (undo) or after (redo) state of every key in the entry. */
    fun apply(history: HistoryStore, meta: HistoryMeta, undo: Boolean, db: KeyStore) {
        val writes = ArrayList<Pair<ByteArray, ByteArray>>()
        var pending = 0
        history.forEachChange(meta) { c ->
            val target = if (undo) c.old else c.new
            if (target != null) {
                writes.add(c.key to target)
                pending += target.size
                if (pending > (8 shl 20)) { db.write(writes.toList()); writes.clear(); pending = 0 }
            } else {
                db.delete(c.key)
            }
        }
        if (writes.isNotEmpty()) db.write(writes)
        if (undo) history.markUndone(meta) else history.markRedone(meta)
    }
}
