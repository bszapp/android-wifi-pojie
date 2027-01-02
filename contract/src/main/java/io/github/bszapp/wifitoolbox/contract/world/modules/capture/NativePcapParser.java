package io.github.bszapp.wifitoolbox.contract.world.modules.capture;

import java.util.function.Consumer;
import java.io.FileDescriptor;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public final class NativePcapParser implements AutoCloseable {
    private static boolean loaded;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private long handle;
    private boolean subscribed;

    /** The native event loop parks until mutation or deadline. Consumers only enqueue updates. */
    public synchronized void subscribe(Consumer<String> consumer, Consumer<Throwable> failure) {
        requireOpen();
        if (subscribed) throw new IllegalStateException("Already subscribed");
        subscribed = true;
        Thread bridge = new Thread(() -> {
            lifecycle.readLock().lock();
            try {
                if (handle != 0) listen(handle, consumer);
            } catch (Throwable error) {
                failure.accept(error);
            } finally {
                lifecycle.readLock().unlock();
            }
        }, "pcap-events");
        bridge.setDaemon(true);
        bridge.start();
    }

    public boolean offer(String type, long source, long timestamp, int link, int original, byte[] bytes,
                         int size, FileDescriptor file, long offset, boolean defer) {
        lifecycle.readLock().lock();
        try { return offerFrame(requireOpen(), type, source, timestamp, link, original, bytes, size, file, offset, defer); }
        finally { lifecycle.readLock().unlock(); }
    }

    public static synchronized void load(String absolutePath) {
        if (loaded) return;
        if (absolutePath == null) System.loadLibrary("pcapparser");
        else System.load(absolutePath);
        loaded = true;
    }

    /** A zero disk limit tracks this session's bytes plus current filesystem available space. */
    public NativePcapParser(String directory, long diskLimitBytes, long memoryLimitBytes) {
        load(null);
        handle = open(directory, diskLimitBytes, memoryLimitBytes);
    }

    public void acceptPacket(long source, long timestampNs, int linkType, int originalLength, byte[] bytes) {
        lifecycle.readLock().lock();
        try {
            packet(requireOpen(), source, timestampNs, linkType, originalLength, bytes);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void importFile(long source, String path) {
        lifecycle.readLock().lock();
        try {
            importPcap(requireOpen(), source, path);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void updateCredential(byte[] ssid, String password, boolean rawPsk) {
        lifecycle.readLock().lock();
        try {
            credential(requireOpen(), ssid, password, rawPsk);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void updateCredentialResult(byte[] ssid, String password, boolean rawPsk, boolean lookupFailed, long epoch) {
        lifecycle.readLock().lock();
        try {
            credentialResult(requireOpen(), ssid, password, rawPsk, lookupFailed, epoch);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void invalidateCredentials() {
        lifecycle.readLock().lock();
        try {
            invalidateCredentials(requireOpen());
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public String queryJson(String request) {
        lifecycle.readLock().lock();
        try {
            return query(requireOpen(), request);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void flushInput() {
        lifecycle.readLock().lock();
        try {
            flush(requireOpen());
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void clear(boolean handshakesOnly) {
        lifecycle.readLock().lock();
        try {
            clear(requireOpen(), handshakesOnly);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    public void writePcap(int fd, String filterJson) {
        lifecycle.readLock().lock();
        try {
            exportPcap(requireOpen(), fd, filterJson);
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    @Override
    public synchronized void close() {
        if (handle == 0) return;
        if (subscribed) queryJson("{\"op\":\"stopEvents\"}");
        lifecycle.writeLock().lock();
        try {
            if (handle == 0) return;
            long previous = handle;
            handle = 0;
            close(previous);
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    private long requireOpen() {
        if (handle == 0) throw new IllegalStateException("Parser session is closed");
        return handle;
    }

    private static native void listen(long handle, Consumer<String> consumer);
    private static native boolean offerFrame(long handle, String type, long source, long timestamp, int link,
        int original, byte[] bytes, int size, FileDescriptor file, long offset, boolean defer);
    private static native long open(String directory, long disk, long memory);
    private static native void packet(long handle, long source, long timestamp, int link, int original, byte[] bytes);
    private static native void importPcap(long handle, long source, String path);
    private static native void credential(long handle, byte[] ssid, String password, boolean raw);
    private static native void credentialResult(long handle, byte[] ssid, String password, boolean raw, boolean failed, long epoch);
    private static native void invalidateCredentials(long handle);
    private static native String query(long handle, String request);
    private static native void flush(long handle);
    private static native void clear(long handle, boolean handshakesOnly);
    private static native void exportPcap(long handle, int fd, String filter);
    private static native void close(long handle);
}
