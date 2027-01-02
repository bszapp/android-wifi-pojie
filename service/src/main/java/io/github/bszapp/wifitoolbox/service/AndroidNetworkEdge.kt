package io.github.bszapp.wifitoolbox.service

import android.net.LinkProperties
import android.net.Network
import android.net.LocalServerSocket
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor
import java.util.UUID
import android.os.IBinder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// 只从系统安装记录指定的 APK 提取。父目录及可执行文件均不能由应用或 shell 替换。
internal fun <T> withNetworkEdgeBinary(serviceApk: File, start: (String) -> T): T {
    check(android.os.Process.myUid() == 0) { "Android网络控制需要root服务" }
    val directory = File("/data/local")
    val stat = Os.lstat(directory.path)
    check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == 0 &&
        stat.st_mode and (OsConstants.S_IWGRP or OsConstants.S_IWOTH) == 0) {
        "网络组件运行目录权限异常"
    }
    val path = File(directory, "wft-edge-${UUID.randomUUID()}").path
    val fd = Os.open(path, OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or
        OsConstants.O_WRONLY or OsConstants.O_CLOEXEC, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
    try {
        FileOutputStream(fd).use { out ->
            ZipFile(serviceApk).use { apk ->
                val entry = requireNotNull(apk.getEntry("assets/service/android-edge")) {
                    "缺少Android网络组件"
                }
                apk.getInputStream(entry).use { it.copyTo(out) }
            }
            Os.fchmod(fd, OsConstants.S_IRUSR or OsConstants.S_IXUSR)
        }
        if (fd.valid()) Os.close(fd)
        return start(path)
    } finally {
        if (fd.valid()) runCatching { Os.close(fd) }
        runCatching { Os.remove(path) }
    }
}

/** 每份实际供给对应一个可撤销的租约。自动阀复制的流仍追溯到这同一份租约。 */
internal class AndroidControlFlow : WorldFlow {
    private var edge: AndroidNetworkEdge? = null
    private var revoked = false

    @Synchronized
    fun open(session: AndroidNetworkEdge) {
        check(!revoked && edge == null) { "Android网络控制接口已释放或占用" }
        edge = session
        try {
            session.start()
            session.registerNetwork()
        } catch (e: Exception) {
            edge = null
            session.close()
            throw e
        }
    }

    @Synchronized
    fun release(session: AndroidNetworkEdge) {
        if (edge === session) {
            edge = null
            session.close()
        }
    }

    @Synchronized
    fun revoke() {
        revoked = true
        edge?.let(::release)
    }
}

internal data class ApplicationLink(val network: Network?, val dns: List<String>)

/** 目标UID必须真实存在且不是root/保留身份；应用UID查包管理器，系统UID查/etc/passwd。 */
internal fun requireExistingUid(uid: Int): Int {
    require(uid >= 1000) { "目标UID无效：$uid，不能小于1000" }
    val installed = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java).invoke(null, "package") as? IBinder
            ?: error("PackageManager服务不可用")
        val manager = Class.forName("android.content.pm.IPackageManager\$Stub")
            .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        val packages = Class.forName("android.content.pm.IPackageManager")
            .getMethod("getPackagesForUid", Int::class.javaPrimitiveType)
            .invoke(manager, uid) as? Array<*> ?: emptyArray<Any?>()
        packages.isNotEmpty()
    }.getOrDefault(false)
    if (installed) return uid
    val systemAccount = File("/etc/passwd").useLines { lines ->
        lines.any { line ->
            val fields = line.split(':')
            fields.size >= 3 && fields[2].trim().toIntOrNull() == uid
        }
    }
    check(systemAccount) { "目标UID不存在：$uid" }
    return uid
}

internal fun applicationLink(uid: Int): ApplicationLink {
    val binder = Class.forName("android.os.ServiceManager")
        .getMethod("getService", String::class.java).invoke(null, "connectivity") as IBinder
    val type = Class.forName("android.net.IConnectivityManager")
    val service = Class.forName("android.net.IConnectivityManager\$Stub")
        .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    val network = type.getMethod("getActiveNetworkForUid", Integer.TYPE, java.lang.Boolean.TYPE)
        .invoke(service, uid, false) as? Network ?: return ApplicationLink(null, emptyList())
    val link = type.getMethod("getLinkProperties", Network::class.java)
        .invoke(service, network) as? LinkProperties
    return ApplicationLink(network, link?.dnsServers.orEmpty().mapNotNull { it.hostAddress?.substringBefore('%') })
}

/** 每帧前置两字节大端长度。零长帧表示初始化完成。 */
internal class AndroidNetworkEdge(
    private val serviceApk: File,
    private val uid: Int,
    private val access: NetworkFlow?,
    private val router: NetworkRouter,
    private val interfaceName: String = io.github.bszapp.wifitoolbox.contract.world.DEFAULT_NETWORK_ACCESS_INTERFACE,
    private val failure: (String) -> Unit,
) : AutoCloseable {
    private var agent: AndroidLanAgent? = null

    fun registerNetwork() {
        val flow = access ?: return
        agent = AndroidLanAgent.connect(flow, interfaceName)
    }

    fun refreshNetwork() {
        agent?.updateDns()
    }

    private val queue = ArrayBlockingQueue<ByteArray>(512)
    private val closed = AtomicBoolean()
    private val ready = CountDownLatch(1)
    private val writerReady = CountDownLatch(1)
    @Volatile private var reason: String? = null
    private var child: Process? = null
    private var tun: FileDescriptor? = null
    private var writer: Thread? = null

    fun offer(data: ByteArray) = !closed.get() && data.size in 1..65535 && queue.offer(data)

    private fun launch(vararg args: String, mergeErrors: Boolean = false) =
        withNetworkEdgeBinary(serviceApk) { path ->
            ProcessBuilder(path, *args).redirectErrorStream(mergeErrors).start()
        }

    private fun startAccess(flow: NetworkFlow) {
        val validName = io.github.bszapp.wifitoolbox.contract.world.validateNetworkInterfaceName(interfaceName)
        val exists = runCatching { java.net.NetworkInterface.getByName(validName) != null }.getOrDefault(false)
        check(!exists) { "接口名已存在：$validName" }
        val name = "world-tun-" + UUID.randomUUID()
        val descriptor = LocalServerSocket(name).use { server ->
            val process = launch("access", validName, flow.cidr(false), flow.cidr(true), name, mergeErrors = true)
            child = process
            check(process.waitFor(6, TimeUnit.SECONDS)) { "创建虚拟网卡超时" }
            check(process.exitValue() == 0) { process.inputStream.bufferedReader().use { it.readText().trim().take(250) } }
            child = null
            server.accept().use { socket ->
                check(socket.peerCredentials.uid == 0)
                socket.soTimeout = 2000
                check(socket.inputStream.read() == 1)
                requireNotNull(socket.ancillaryFileDescriptors?.singleOrNull()) { "未收到虚拟网卡" }
            }
        }
        tun = descriptor
        Os.fcntlInt(descriptor, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
        flow.receive = { packet ->
            !closed.get() && runCatching { Os.write(descriptor, packet, 0, packet.size) == packet.size }.getOrDefault(false)
        }
        thread(isDaemon = true, name = "android-lan-read") {
            val poll = arrayOf(StructPollfd().also { it.fd = descriptor; it.events = OsConstants.POLLIN.toShort() })
            val buffer = ByteArray(2048)
            try {
                while (!closed.get()) {
                    if (Os.poll(poll, 100) == 0) continue
                    val n = Os.read(descriptor, buffer, 0, buffer.size)
                    check(n > 0) { "虚拟网卡已断开" }
                    flow.send(buffer.copyOf(n))
                }
            } catch (e: Exception) {
                if (!closed.get()) failure(e.message ?: "读取虚拟网卡失败")
            }
        }
    }

    fun start() {
        if (access != null) return startAccess(access)
        val process = launch("convert", uid.toString())
        child = process
        val errors = thread(isDaemon = true, name = "android-edge-errors") {
            runCatching { process.errorStream.bufferedReader().useLines { lines ->
                lines.forEach { if (it.isNotBlank()) reason = it.take(250) }
            } }
        }
        thread(isDaemon = true, name = "android-edge-read") {
            try {
                val source = DataInputStream(process.inputStream.buffered())
                check(source.readUnsignedShort() == 0)
                ready.countDown()
                writerReady.await()
                while (!closed.get()) {
                    val frame = ByteArray(source.readUnsignedShort())
                    source.readFully(frame)
                    router.inbound(frame)
                }
            } catch (e: Exception) {
                errors.join(250)
                if (!closed.get()) {
                    val msg = reason ?: e.message ?: "Android网络进程已退出"
                    reason = msg
                    if (ready.count == 0L) failure(msg)
                }
            } finally {
                ready.countDown()
            }
        }
        check(ready.await(6, TimeUnit.SECONDS)) { "Android网络组件启动超时" }
        reason?.let { error(it) }
        writer = thread(isDaemon = true, name = "android-edge-write") {
            try {
                val sink = DataOutputStream(process.outputStream.buffered(65536))
                while (!closed.get()) {
                    var packet = queue.take()
                    var batch = 0
                    while (true) {
                        sink.writeShort(packet.size)
                        sink.write(packet)
                        if (++batch >= 16) break
                        packet = queue.poll() ?: break
                    }
                    sink.flush()
                }
            } catch (e: Exception) {
                if (!closed.get()) failure(e.message ?: "Android网络写入失败")
            }
        }
        writerReady.countDown()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { agent?.close() }
        agent = null
        access?.receive = null
        tun?.let { runCatching { Os.close(it) } }
        tun = null
        writerReady.countDown()
        writer?.interrupt()
        val process = child ?: return
        process.destroy()
        if (android.os.Build.VERSION.SDK_INT >= 26 && !process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
        }
    }
}
