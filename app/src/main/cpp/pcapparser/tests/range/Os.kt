package android.system

import java.io.FileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** Linux JVM adapter for the three android.system.Os operations used by DeferredPcapInput. */
object Os {
    private val number = FileDescriptor::class.java.getDeclaredField("fd").apply { isAccessible = true }
    private val inputs = ConcurrentHashMap<FileDescriptor, FileInputStream>()

    fun dup(fd: FileDescriptor): FileDescriptor {
        val input = FileInputStream("/proc/self/fd/${number.getInt(fd)}")
        inputs[input.fd] = input
        return input.fd
    }

    fun pread(fd: FileDescriptor, buffer: ByteArray, offset: Int, size: Int, position: Long): Int =
        inputs.getValue(fd).channel.read(ByteBuffer.wrap(buffer, offset, size), position)

    fun close(fd: FileDescriptor) = inputs.remove(fd)!!.close()
}
