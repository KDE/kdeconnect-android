/*
 * SPDX-FileCopyrightText: 2027 Albert Vaca Cintora <albertvaka@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.backends.bluetooth

import android.bluetooth.BluetoothSocket
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

class ConnectionMultiplexerTest {

    /** One direction of a socket. Like in a real one, writing blocks while the other end doesn't read. */
    private class Pipe(private val capacity: Int) {
        private val monitor = Object()
        private val buffer = ArrayDeque<Byte>()
        private var closed = false

        fun close() = synchronized(monitor) {
            closed = true
            monitor.notifyAll()
        }

        val input = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(monitor) {
                while (buffer.isEmpty() && !closed) monitor.wait()
                if (closed) throw IOException("Closed")
                val amount = minOf(len, buffer.size)
                for (i in 0 until amount) b[off + i] = buffer.removeFirst()
                monitor.notifyAll()
                amount
            }
        }

        val output = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int): Unit = synchronized(monitor) {
                for (i in off until off + len) {
                    while (buffer.size >= capacity && !closed) monitor.wait()
                    if (closed) throw IOException("Closed")
                    buffer.addLast(b[i])
                    monitor.notifyAll()
                }
            }
        }
    }

    private val aToB = Pipe(SOCKET_BUFFER)
    private val bToA = Pipe(SOCKET_BUFFER)
    private val a = ConnectionMultiplexer(mockSocket(bToA, aToB))
    private val b = ConnectionMultiplexer(mockSocket(aToB, bToA))
    private val executor = Executors.newCachedThreadPool()

    private fun mockSocket(incoming: Pipe, outgoing: Pipe) = mockk<BluetoothSocket> {
        every { inputStream } returns incoming.input
        every { outputStream } returns outgoing.output
        every { isConnected } returns true
        every { close() } answers {
            incoming.close()
            outgoing.close()
        }
    }

    @After
    fun tearDown() {
        aToB.close()
        bToA.close()
        executor.shutdownNow()
    }

    private fun send(from: ConnectionMultiplexer, channel: UUID, data: ByteArray) = executor.submit {
        from.getChannelOutputStream(channel).use { output ->
            for (offset in data.indices step 1024) {
                output.write(data, offset, minOf(1024, data.size - offset))
            }
        }
    }

    private fun receive(to: ConnectionMultiplexer, channel: UUID) = executor.submit(Callable {
        openInput(to, channel).readBytes()
    })

    private fun openInput(to: ConnectionMultiplexer, channel: UUID): InputStream {
        while (true) {
            try {
                return to.getChannelInputStream(channel)
            } catch (_: IOException) {
                Thread.sleep(1) // The other end hasn't processed the open message yet
            }
        }
    }

    @Test
    fun transfersPayload() {
        val data = Random(1).nextBytes(500_000)
        val channel = a.newChannel()
        val received = receive(b, channel)
        send(a, channel, data)
        assertArrayEquals(data, received.get(TIMEOUT, TimeUnit.SECONDS))
    }

    @Test
    fun transfersPayloadsInBothDirectionsAtOnce() {
        val dataFromA = Random(1).nextBytes(500_000)
        val dataFromB = Random(2).nextBytes(500_000)
        val channelFromA = a.newChannel()
        val channelFromB = b.newChannel()
        val receivedByB = receive(b, channelFromA)
        val receivedByA = receive(a, channelFromB)
        send(a, channelFromA, dataFromA)
        send(b, channelFromB, dataFromB)
        assertArrayEquals(dataFromA, receivedByB.get(TIMEOUT, TimeUnit.SECONDS))
        assertArrayEquals(dataFromB, receivedByA.get(TIMEOUT, TimeUnit.SECONDS))
    }

    companion object {
        private const val SOCKET_BUFFER = 2048
        private const val TIMEOUT = 20L
    }
}
