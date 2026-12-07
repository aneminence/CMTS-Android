package com.cmts.mobile

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Reader for the UART2 mapping and stty utility of the validated Dingchang firmware. */
internal class A576UartReader : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "cmts-a576-uart2") }
    private val generation = AtomicInteger()

    fun start(opened: () -> Unit, received: (ByteArray) -> Unit, failed: (Exception) -> Unit) {
        val token = generation.incrementAndGet()
        worker.execute {
            if (generation.get() != token) return@execute
            try {
                synchronized(portLock) {
                    if (generation.get() == token) readPort(token, opened, received)
                }
            } catch (error: Exception) {
                if (generation.get() == token) failed(error)
            }
        }
    }

    fun stop() {
        generation.incrementAndGet()
    }

    override fun close() {
        stop()
        worker.shutdown()
    }

    private fun readPort(token: Int, opened: () -> Unit, received: (ByteArray) -> Unit) {
        if (!isAvailable()) throw IOException("当前固件未提供已确认的 A576 UART2 设备节点")
        val closeOnExec = if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0
        val flags = OsConstants.O_RDONLY or OsConstants.O_NOCTTY or OsConstants.O_NONBLOCK or closeOnExec
        val descriptor = Os.open(DEVICE, flags, 0)
        try {
            val original = configure("-g").ifBlank { throw IOException("无法读取 UART2 原始设置") }
            try {
                configure("115200", "raw", "-echo", "cs8", "-parenb", "-cstopb", "-crtscts",
                    "-ixon", "-ixoff", "clocal", "cread", "min", "1", "time", "0")
                if (generation.get() != token) return
                Log.i(TAG, "Opened $DEVICE at 115200 8N1")
                opened()

                val buffer = ByteArray(2048)
                val poll = StructPollfd().apply {
                    fd = descriptor
                    events = OsConstants.POLLIN.toShort()
                }
                val pollSet = arrayOf(poll)
                val disconnect = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
                while (generation.get() == token) {
                    try {
                        if (Os.poll(pollSet, 200) == 0) continue
                        val events = poll.revents.toInt()
                        if ((events and disconnect) != 0) throw IOException("板载串口已断开")
                        if ((events and OsConstants.POLLIN) == 0) continue
                        val bytes = Os.read(descriptor, buffer, 0, buffer.size)
                        if (bytes == 0) throw IOException("板载串口已停止输出")
                        if (generation.get() == token) received(buffer.copyOf(bytes))
                    } catch (error: ErrnoException) {
                        if (error.errno != OsConstants.EINTR && error.errno != OsConstants.EAGAIN) throw error
                    }
                }
            } finally {
                runCatching { configure(original) }.onFailure { Log.w(TAG, "Could not restore UART2 settings", it) }
            }
        } finally {
            Os.close(descriptor)
        }
    }

    private fun configure(vararg settings: String): String {
        val process = ProcessBuilder(STTY, "-F", DEVICE, *settings).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw IOException("配置板载串口超时")
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            if (process.exitValue() != 0) throw IOException(output.ifEmpty { "无法配置板载串口" })
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    companion object {
        const val DEVICE = "/dev/ttyS2"
        const val TAG = "CMTS-A576-UART"
        private const val DEVICE_TARGET = "/dev/ttyDC2"
        private const val STTY = "/system/bin/stty"
        private val portLock = Any()

        fun isAvailable(): Boolean = runCatching {
            File(DEVICE).canonicalPath == DEVICE_TARGET &&
                OsConstants.S_ISCHR(Os.stat(DEVICE_TARGET).st_mode) && File(STTY).canExecute()
        }.getOrDefault(false)
    }
}
