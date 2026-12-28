package com.cammouse.app

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends compact 32-byte little-endian UDP mouse packets:
 *   magic (u16 = 0x434D)
 *   version (u8 = 1)
 *   buttons (u8: bit0=LMB, bit1=RMB, bit2=MMB)
 *   seq (u32)
 *   dx (f32)
 *   dy (f32)
 *   wheel (f32)
 *   confidence (f32)
 *   timestamp_ns (u64)
 */
class UdpMouseSender {
    companion object {
        private const val TAG = "CamMouse"
        const val MAGIC: Short = 0x434D
        const val VERSION: Byte = 1
        const val PACKET_SIZE = 32

        const val BTN_LMB = 1 shl 0
        const val BTN_RMB = 1 shl 1
        const val BTN_MMB = 1 shl 2
    }

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CamMouse-UDP").apply { isDaemon = true }
    }

    @Volatile private var running = false
    @Volatile private var targetAddr: InetAddress? = null
    @Volatile private var targetPort: Int = 9000
    @Volatile private var socket: DatagramSocket? = null

    private val seq = AtomicInteger(0)
    private val packetsSent = AtomicLong(0)
    private val buttonsMask = AtomicInteger(0)

    fun getPacketCount(): Long = packetsSent.get()
    fun isRunning(): Boolean = running
    fun getButtonsMask(): Int = buttonsMask.get()

    fun start(host: String, port: Int, onResult: (Boolean, String) -> Unit) {
        executor.execute {
            stopInternal()
            try {
                val addr = InetAddress.getByName(host.trim())
                val sock = DatagramSocket()
                targetAddr = addr
                targetPort = port
                socket = sock
                seq.set(0)
                packetsSent.set(0)
                running = true
                Log.i(TAG, "UDP streaming started -> ${addr.hostAddress}:$port")
                onResult(true, "Streaming -> ${addr.hostAddress}:$port")
            } catch (e: Exception) {
                Log.e(TAG, "UDP start failed: ${e.message}")
                onResult(false, "UDP error: ${e.message}")
            }
        }
    }

    fun stop() {
        executor.execute { stopInternal() }
    }

    private fun stopInternal() {
        if (running) {
            // Release any held buttons before closing
            if (buttonsMask.getAndSet(0) != 0) {
                sendNow(0f, 0f, 0f, 1f, System.nanoTime())
            }
            Log.i(TAG, "UDP streaming stopped (sent=${packetsSent.get()})")
        }
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        targetAddr = null
    }

    fun setButton(mask: Int, pressed: Boolean) {
        val updated = if (pressed) {
            buttonsMask.updateAndGet { it or mask }
        } else {
            buttonsMask.updateAndGet { it and mask.inv() }
        }
        if (!running) return
        val ts = System.nanoTime()
        executor.execute {
            sendNow(0f, 0f, 0f, 1f, ts, updated)
        }
    }

    fun sendScroll(wheel: Float) {
        if (!running || wheel == 0f) return
        val ts = System.nanoTime()
        executor.execute {
            sendNow(0f, 0f, wheel, 1f, ts)
        }
    }

    fun sendMotion(dx: Float, dy: Float, confidence: Float, timestampNs: Long) {
        if (!running) return
        executor.execute {
            sendNow(dx, dy, 0f, confidence, timestampNs)
        }
    }

    private fun sendNow(
        dx: Float,
        dy: Float,
        wheel: Float,
        confidence: Float,
        timestampNs: Long,
        buttonsOverride: Int? = null,
    ) {
        val sock = socket ?: return
        val addr = targetAddr ?: return
        if (!running) return

        val buttons = buttonsOverride ?: buttonsMask.get()
        val s = seq.incrementAndGet()

        val buf = ByteBuffer.allocate(PACKET_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(MAGIC)
        buf.put(VERSION)
        buf.put((buttons and 0xFF).toByte())
        buf.putInt(s)
        buf.putFloat(dx)
        buf.putFloat(dy)
        buf.putFloat(wheel)
        buf.putFloat(confidence)
        buf.putLong(timestampNs)

        val arr = buf.array()
        try {
            sock.send(DatagramPacket(arr, arr.size, addr, targetPort))
            packetsSent.incrementAndGet()
        } catch (e: Exception) {
            Log.w(TAG, "UDP send failed: ${e.message}")
        }
    }

    fun shutdown() {
        executor.execute { stopInternal() }
        executor.shutdown()
    }
}
