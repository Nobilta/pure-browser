package com.purebrowser.network

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.CancelledKeyException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One selector for all idle/streaming tunnels; no thread or unbounded buffer per website. */
internal class TunnelRelay(private val halfCloseIdleMs: Long = 300_000, private val onFailure: () -> Unit) : Closeable {
    private class End(val channel: SocketChannel, val exchange: ProxyHttpExchange?, val client: Boolean) {
        lateinit var peer: End
        lateinit var key: SelectionKey
        val pending = ArrayDeque<ByteBuffer>()
        var eof = false
        var outputClosed = false
        var lastActivity = System.nanoTime()
    }

    private val selector = Selector.open()
    private data class Incoming(val client: SocketChannel, val upstream: SocketChannel,
        val exchange: ProxyHttpExchange?, val eager: ByteArray)
    private val incoming = ConcurrentLinkedQueue<Incoming>()
    // A half-closed tunnel or ordinary HTTP exchange needs an idle deadline. Owned by the selector thread.
    private val idleTracked = mutableSetOf<End>()
    // All channels share one read buffer. Only backpressured bytes get an owned copy.
    private val scratch = ByteBuffer.allocateDirect(16 * 1024)
    @Volatile private var running = true
    private val worker = thread(name = "browser-tunnels", isDaemon = true) { loop() }

    fun add(client: SocketChannel, upstream: SocketChannel, exchange: ProxyHttpExchange? = null, eager: ByteArray = byteArrayOf()) {
        synchronized(incoming) {
            if (!running) { closeChannel(client); closeChannel(upstream); return }
            incoming.add(Incoming(client, upstream, exchange, eager))
            selector.wakeup()
        }
    }

    private fun loop() {
        try {
            while (running && !Thread.currentThread().isInterrupted) {
                while (true) {
                    val pair = incoming.poll() ?: break
                    try {
                        val a = End(pair.client, pair.exchange, client = true)
                        val b = End(pair.upstream, pair.exchange, client = false)
                        a.peer = b; b.peer = a
                        for (end in listOf(a, b)) {
                            end.channel.configureBlocking(false)
                            end.key = end.channel.register(selector, 0, end)
                        }
                        receive(a, ByteBuffer.wrap(pair.eager))
                        update(a); update(b)
                        if (pair.exchange != null) idleTracked.add(a)
                    } catch (_: IOException) {
                        closeChannel(pair.client); closeChannel(pair.upstream)
                    }
                }
                val now = System.nanoTime()
                var wait: Long? = null
                val idle = idleTracked.iterator()
                while (idle.hasNext()) {
                    val end = idle.next()
                    if (end.exchange?.upgraded == true && !end.eof && !end.peer.eof) { idle.remove(); continue }
                    val remaining = halfCloseIdleMs - TimeUnit.NANOSECONDS.toMillis(now - end.lastActivity)
                    if (remaining <= 0) {
                        idle.remove()
                        close(end)
                    } else wait = minOf(wait ?: remaining, remaining)
                }
                if (wait == null) selector.select() else selector.select(wait)
                val keys = selector.selectedKeys().iterator()
                while (keys.hasNext()) {
                    val key = keys.next(); keys.remove()
                    if (!key.isValid) continue
                    val end = key.attachment() as End
                    try {
                        if (key.isReadable) {
                            scratch.clear()
                            val count = end.channel.read(scratch)
                            if (count < 0) {
                                end.eof = true
                                end.lastActivity = System.nanoTime()
                                if (!end.client) end.exchange?.serverEof()
                                // An upgraded connection stops using the HTTP idle timeout,
                                // but a half-close must restore the deadline on either end.
                                val client = if (end.client) end else end.peer
                                client.lastActivity = end.lastActivity
                                idleTracked.add(client)
                            } else {
                                if (count > 0) { end.lastActivity = System.nanoTime(); end.peer.lastActivity = end.lastActivity }
                                scratch.flip()
                                receive(end, scratch)
                            }
                        }
                        if (key.isValid && key.isWritable) {
                            while (end.pending.isNotEmpty()) {
                                val buffer = end.pending.first()
                                if (end.channel.write(buffer) > 0) { end.lastActivity = System.nanoTime(); end.peer.lastActivity = end.lastActivity }
                                if (buffer.hasRemaining()) break
                                end.pending.removeFirst()
                            }
                        }
                        val client = if (end.client) end else end.peer
                        if (end.exchange?.complete == true && client.pending.isEmpty() ||
                            end.eof && end.peer.eof && end.pending.isEmpty() && end.peer.pending.isEmpty()) close(end)
                        else { update(end); update(end.peer) }
                    } catch (_: IOException) { close(end) }
                    catch (_: CancelledKeyException) { close(end) }
                }
            }
        } catch (_: IOException) {
            // A failed selector cannot accept new tunnels; finally retires it atomically.
        } finally {
            val failed = synchronized(incoming) {
                val wasRunning = running
                running = false
                wasRunning
            }
            selector.keys().toList().forEach { closeChannel(it.channel()) }
            while (true) {
                val pair = incoming.poll() ?: break
                closeChannel(pair.client); closeChannel(pair.upstream)
            }
            closeChannel(selector)
            if (failed) onFailure()
        }
    }

    private fun receive(end: End, bytes: ByteBuffer) {
        val exchange = end.exchange
        if (exchange == null) send(end.peer, bytes)
        else if (end.client) exchange.clientBytes(bytes) { send(end.peer, it) }
        else {
            exchange.serverBytes(bytes) { send(end.peer, it) }
            exchange.takeUpgradeBytes()?.let { send(end, it) }
        }
    }

    private fun send(end: End, bytes: ByteBuffer) {
        if (!bytes.hasRemaining()) return
        if (end.pending.isEmpty()) end.channel.write(bytes)
        if (bytes.hasRemaining()) {
            end.pending.addLast(ByteBuffer.wrap(ByteArray(bytes.remaining()).also(bytes::get)))
        }
    }

    private fun update(end: End) {
        if (end.peer.eof && end.pending.isEmpty() && !end.outputClosed) {
            end.channel.socket().shutdownOutput()
            end.outputClosed = true
        }
        val exchange = end.exchange
        val canRead = exchange == null || !exchange.complete && (!end.client || exchange.canReadRequest)
        var interest = if (!end.eof && end.peer.pending.isEmpty() && canRead) SelectionKey.OP_READ else 0
        if (end.pending.isNotEmpty()) interest = interest or SelectionKey.OP_WRITE
        end.key.interestOps(interest)
    }

    private fun close(end: End) {
        idleTracked.remove(if (end.client) end else end.peer)
        end.key.cancel(); end.peer.key.cancel()
        closeChannel(end.channel); closeChannel(end.peer.channel)
    }

    private fun closeChannel(channel: Closeable) {
        try { channel.close() } catch (_: IOException) { /* Keep releasing the remaining channels. */ }
    }

    fun shutdown(awaitTermination: Boolean) {
        synchronized(incoming) {
            if (running) {
                running = false
                selector.wakeup()
            }
        }
        if (awaitTermination) worker.join(2_000)
    }

    override fun close() = shutdown(awaitTermination = true)
}
