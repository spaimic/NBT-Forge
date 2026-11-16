package com.spaimic.nbttool.chunk

/** Read/write access to raw LevelDB values; lets the editing engines be tested without a database. */
interface KeyStore : KeyReader {
    fun write(entries: Collection<Pair<ByteArray, ByteArray>>)
    fun delete(key: ByteArray)
}
