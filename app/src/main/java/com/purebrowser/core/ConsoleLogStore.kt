package com.purebrowser.core

import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicLong

enum class ConsoleLogLevel { LOG, INFO, DEBUG, WARNING, ERROR, TIP }

data class ConsoleLogEntry(
    val id: Long,
    val level: ConsoleLogLevel,
    val message: String,
    val sourceId: String,
    val lineNumber: Int,
    val timestampMs: Long,
)

/** Keeps the browser's real WebChromeClient console stream bounded and observable per WebView. */
class ConsoleLogStore(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {

    private object DefaultOwner

    private val lock = Any()
    private val buffers = LinkedHashMap<Any?, BufferedLog<ConsoleLogEntry>>()
    private val nextId = AtomicLong(1L)

    val entries: StateFlow<List<ConsoleLogEntry>> get() = defaultBuffer().entries

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    fun entriesFor(owner: Any?): StateFlow<List<ConsoleLogEntry>> = bufferFor(owner).entries

    fun setVisible(value: Boolean) {
        val targets = synchronized(lock) {
            val default = defaultBuffer()
            (listOf(default) + buffers.values.filter { it !== default }).toList()
        }
        targets.forEach { it.setVisible(value) }
    }

    fun setVisible(owner: Any?, value: Boolean) = bufferFor(owner).setVisible(value)

    fun snapshot(): List<ConsoleLogEntry> = defaultBuffer().snapshot()

    fun snapshot(owner: Any?): List<ConsoleLogEntry> = bufferFor(owner).snapshot()

    fun add(
        level: ConsoleLogLevel,
        message: String?,
        sourceId: String?,
        lineNumber: Int,
    ) = add(DefaultOwner, level, message, sourceId, lineNumber)

    fun add(
        owner: Any?,
        level: ConsoleLogLevel,
        message: String?,
        sourceId: String?,
        lineNumber: Int,
    ) {
        val text = message?.trim()?.take(MAX_MESSAGE_LENGTH)
            ?.takeIf { it.isNotBlank() } ?: ""
        bufferFor(owner).edit { ring ->
            val entry = ConsoleLogEntry(
                id = nextId.getAndIncrement(),
                level = level,
                message = text,
                sourceId = sourceId.orEmpty().take(MAX_SOURCE_LENGTH),
                lineNumber = lineNumber.coerceAtLeast(0),
                timestampMs = System.currentTimeMillis(),
            )
            ring.add(entry)
        }
    }

    /** Clears only one owner's lines; used for that WebView's real navigation or manual clear. */
    fun clear(owner: Any?) = bufferFor(owner).clear()

    /** Clears every owner's lines; used on mode switches so private output never crosses modes. */
    fun clear() {
        val targets = synchronized(lock) { buffers.values.toList() }
        targets.forEach { it.clear() }
    }

    /** Drops an owner's buffer and pending publish callbacks when its WebView is closed. */
    fun release(owner: Any?) {
        val removed = synchronized(lock) { buffers.remove(owner) }
        removed?.clear()
    }

    private fun defaultBuffer(): BufferedLog<ConsoleLogEntry> = bufferFor(DefaultOwner)

    private fun bufferFor(owner: Any?): BufferedLog<ConsoleLogEntry> = synchronized(lock) {
        buffers.getOrPut(owner) { BufferedLog(maxEntries) }
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 300
        const val MAX_MESSAGE_LENGTH = 4_096
        const val MAX_SOURCE_LENGTH = 1_024
    }
}
