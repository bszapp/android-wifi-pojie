package io.github.bszapp.wifitoolbox.pcapparser.test;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.net.Uri;
import android.content.ContextWrapper;
import android.os.Parcel;
import android.os.SystemClock;
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport;
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport;
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*;
import io.github.bszapp.wifitoolbox.service.world.modules.capture.NativeCaptureQueries;
import io.github.bszapp.wifitoolbox.service.world.modules.capture.NativeWorldCaptureRecorder;
import android.net.wifi.WifiConfiguration;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.Unit;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.EmptyCoroutineContext;
import org.json.JSONArray;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.json.JSONObject;

public final class NativeCaptureBridgeShellTest {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static final class TestContext extends ContextWrapper {
        private final File directory;
        TestContext(File directory) { super(null); this.directory = directory; }
        @Override public File getCacheDir() { return directory; }
        @Override public Context getApplicationContext() { return this; }
        @Override public String getPackageName() { return "io.github.bszapp.wifitoolbox.pcapparser.test"; }
        @Override public String getOpPackageName() { return getPackageName(); }
        @Override public ApplicationInfo getApplicationInfo() { return new ApplicationInfo(); }
        @Override public ContentResolver getContentResolver() {
            // Only file URIs in this new shell fixture are used. No provider or activity is required.
            return new ContentResolver(this) {};
        }
    }

    private static void settled(NativePcapParser parser) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        for (;;) {
            JSONObject state = new JSONObject(parser.queryJson("{\"op\":\"health\"}"));
            require(state.getString("metadataError").isEmpty(), state.toString());
            require(state.getString("historyError").isEmpty(), state.toString());
            if (!state.getBoolean("metadataPending") && !state.getBoolean("historyPending")) return;
            require(SystemClock.elapsedRealtime() < deadline, "Native metadata did not settle");
            Thread.sleep(2);
        }
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return bytes;
    }

    private static void identity(String directory) throws Exception {
        require(!new File(directory).exists(), "Choose a new identity fixture directory");
        try (NativePcapParser parser = new NativePcapParser(directory, 0, 0)) {
            NativeCaptureQueries queries = new NativeCaptureQueries(parser);
            byte[] ordinary = hex("0801000002ff0000000102ff0000000202ff000000030000aaaa0300000088b5010203");
            parser.acceptPacket(1, 1000000000L, 105, ordinary.length, ordinary);
            parser.flushInput();
            MonitorCommunicationRange range = queries.range();
            MonitorCommunicationRecord original = queries.records(range.getSessionGeneration(), new long[]{1, 1}, "").getRecords().get(0);
            require(original.getDeviceName().isEmpty() && original.getSsid().isEmpty(), "Identity fixture began with an unexpected name");
            long cursor = queries.updates(-1).getCursor();
            byte[] ssid = "bridge-network".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream beacon = new ByteArrayOutputStream();
            beacon.write(hex("80000000ffffffffffff02ff0000000102ff000000010000"));
            beacon.write(new byte[12]); beacon.write(0); beacon.write(ssid.length); beacon.write(ssid);
            byte[] packet = beacon.toByteArray();
            parser.acceptPacket(1, 2000000000L, 105, packet.length, packet);
            byte[] name = "bridge-device".getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream probe = new ByteArrayOutputStream();
            probe.write(hex("40000000ffffffffffff02ff00000002ffffffffffff0000"));
            probe.write(221); probe.write(8 + name.length); probe.write(hex("0050f204101100")); probe.write(name.length); probe.write(name);
            packet = probe.toByteArray();
            parser.acceptPacket(1, 3000000000L, 105, packet.length, packet);
            parser.flushInput(); settled(parser);
            boolean notified = false;
            for (int i = 0; i < 100; i++) {
                WorldRecordUpdates update = queries.updates(cursor);
                require(!update.getReset(), "Small identity update lost its change window");
                for (long id : update.getIds()) if (id == 1) notified = true;
                if (cursor == update.getCursor()) break;
                cursor = update.getCursor();
            }
            MonitorCommunicationRecord current = queries.records(range.getSessionGeneration(), new long[]{1, 1}, "").getRecords().get(0);
            require(notified && current.getRevision() > original.getRevision(), "Late identity did not notify the existing record");
            require(current.getSsid().equals("bridge-network") && current.getDeviceName().equals("bridge-device"), "Typed identity projection is stale");
            require(queries.search(range.getSessionGeneration(), "bridge-device", 0, 1).getHits().size() == 1, "Late device name is not searchable");
            MonitorCommunicationRecord detail = queries.detail(range.getSessionGeneration(), current.getBssid(), current.getDeviceMac(), "1", 0, "DETAIL").getRecord();
            require(detail.getSsid().equals(current.getSsid()) && detail.getDeviceName().equals(current.getDeviceName()), "Typed detail identity differs from the list");
        }
    }

    private static MonitorCommunicationPage parcel(MonitorCommunicationPage page) {
        byte[] bytes = PagedDataTransport.INSTANCE.bytes(page);
        require(bytes.length <= PagedDataTransport.MAX_PAGE_BYTES, "Typed page exceeds transport limit");
        Parcel value = Parcel.obtain();
        try {
            value.unmarshall(bytes, 0, bytes.length);
            value.setDataPosition(0);
            return value.readParcelable(MonitorCommunicationPage.class.getClassLoader());
        } finally { value.recycle(); }
    }

    private static void cache(Context context, NativeCaptureQueries queries, MonitorCommunicationRange range) throws Exception {
        File path = new File(context.getCacheDir(), "communication-index.db");
        require(!path.exists(), "Choose an unused mirror fixture path");
        MonitorCommunicationIndex index = new MonitorCommunicationIndex(context, path);
        index.announce(1, range, new long[0]);
        for (int attempt = 0; attempt < 100; attempt++) {
            MonitorCommunicationIndex.Request request = index.request();
            if (request == null) break;
            require(index.apply(request, parcel(queries.records(range.getSessionGeneration(), request.ranges(), request.getKeyword()))), "Mirror rejected an ordinary record page");
        }
        require(index.request() == null, "Small mirror did not finish its bounded requests");
        MonitorCommunicationQuery filter = new MonitorCommunicationQuery();
        MonitorCommunicationWindow initial = index.window(1, filter, 0, 20);
        require(initial.getCount() > 0 && !initial.getRows().isEmpty(), "Typed mirror has no records");
        long previous = Long.MAX_VALUE;
        for (MonitorCommunicationRecord row : initial.getRows().values()) {
            long current = Long.parseLong(row.getId());
            require(current < previous, "Mirror must show newest IDs first");
            previous = current;
        }
        MonitorCommunicationRecord removed = initial.getRows().get(initial.getRows().size() / 2);
        long id = Long.parseLong(removed.getId());
        require(!index.markViewed(range.getSessionGeneration() ^ 1L, removed.getId()), "Stale session changed viewed flags");
        require(index.markViewed(range.getSessionGeneration(), removed.getId()) &&
            index.window(1, filter, 0, 20).getViewed().contains(removed.getId()), "Viewed state was not returned for the visible row");
        index.announce(1, range, new long[]{id});
        MonitorCommunicationIndex.Request request = index.request();
        require(request != null && request.getIds().contains(id), "Removal ID was not requested from the service");
        index.announce(1, range, new long[]{id});
        require(index.apply(request, parcel(queries.records(range.getSessionGeneration(), request.ranges(), request.getKeyword()))), "Older response failed");
        request = index.request();
        require(request != null && request.getIds().contains(id), "Older response consumed a newer update");
        MonitorCommunicationPage tombstone = new MonitorCommunicationPage(range, new long[]{id}, Collections.emptyList(), "");
        require(index.apply(request, parcel(tombstone)), "Mirror rejected a processed-but-absent record");
        MonitorCommunicationWindow after = index.window(1, filter, 0, 20);
        require(after.getCount() == initial.getCount() - 1, "Rolling tombstone left a stale mirror record");
        require(!after.getViewed().contains(removed.getId()) && index.request() == null, "Rolling removal left stale state");
        int position = 0;
        for (MonitorCommunicationRecord row : initial.getRows().values()) {
            if (row.getId().equals(removed.getId())) continue;
            require(after.getRows().get(position++).getId().equals(row.getId()), "Mirror filled or renumbered an ID gap");
        }
    }

    private static void preview(MonitorCommunicationDetailCache cache, long session, MonitorCommunicationRecord record) {
        byte[] valid = new byte[65540];
        java.util.Arrays.fill(valid, (byte)'x');
        byte[] label = "中文".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(label, 0, valid, 65534, label.length);
        byte[] invalid = valid.clone();
        invalid[65539] = (byte)0xff;
        byte[] incomplete = java.util.Arrays.copyOf(valid, 65536);
        for (byte[] down : new byte[][]{invalid, incomplete}) {
            Object token = cache.prepare(session, record.getId(), () -> true, (id, cursor, channel) -> {
                byte[] data = channel == MonitorCommunicationChannel.RAW_UPLOAD ? valid :
                        channel == MonitorCommunicationChannel.RAW_DOWNLOAD ? down : new byte[0];
                int start = cursor.intValue(), end = Math.min(start + 65536, data.length);
                return new MonitorCommunicationDetailPage(session, id, start, start == 0 ? -1 : 0,
                        end == data.length ? -1 : end, java.util.Arrays.copyOfRange(data, start, end), data.length,
                        true, channel, record, 1, false);
            }, (done, total) -> Unit.INSTANCE, new Continuation<String>() {
                public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
                public void resumeWith(Object result) { throw new AssertionError("Unexpected async preview read"); }
            });
            require(token instanceof String, "Preview cache did not finish");
            require(!cache.read((String)token, 0, MonitorCommunicationChannel.RAW_UPLOAD).getBinary(), "Split UTF-8 classified as binary");
            require(cache.read((String)token, 0, MonitorCommunicationChannel.RAW_DOWNLOAD).getBinary(), "Invalid UTF-8 missed past the preview boundary");
            cache.release((String)token);
        }
    }

    private static void binary(Context context, NativeCaptureQueries queries, MonitorCommunicationPage page) throws Exception {
        long session = page.getRange().getSessionGeneration();
        MonitorCommunicationDetailCache cache = new MonitorCommunicationDetailCache(context, "binary-details");
        int tcp = 0, dhcp = 0;
        for (MonitorCommunicationRecord record : page.getRecords()) {
            if (record.getType() == MonitorCommunicationType.DHCP) {
                ++dhcp;
                require(record.getSummary().contains("事务0xf123cdef"), "Missing DHCP transaction label");
                MonitorCommunicationDetailPage detail = queries.detail(session, record.getBssid(), record.getDeviceMac(), record.getId(), 0, "DETAIL");
                JSONObject data = new JSONObject(new String(detail.getBytes(), StandardCharsets.UTF_8));
                JSONArray exchange = data.getJSONArray("exchange");
                require(exchange.length() == 4 && exchange.getJSONObject(2).getInt("type") == 3 &&
                        exchange.getJSONObject(2).getInt("count") == 2, "DHCP stages or retry count differ");
                if (data.getInt("messageType") == 5) require(record.getSummary().contains("服务器确认配置") &&
                        data.getLong("leaseSeconds") == 7200, "DHCP ACK details differ");
            } else if (record.getType() == MonitorCommunicationType.TCP) {
                ++tcp;
                preview(cache, session, record);
                Object token = cache.prepare(session, record.getId(), () -> true,
                    (id, cursor, channel) -> queries.detail(session, record.getBssid(), record.getDeviceMac(), id, cursor, channel.name()),
                    (done, total) -> Unit.INSTANCE, new Continuation<String>() {
                        public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
                        public void resumeWith(Object result) { throw new AssertionError("Unexpected async read"); }
                    });
                require(token instanceof String, "Cache preparation did not finish");
                for (boolean up : new boolean[]{true, false}) {
                    MonitorCommunicationChannel channel = up ? MonitorCommunicationChannel.RAW_UPLOAD : MonitorCommunicationChannel.RAW_DOWNLOAD;
                    int size = up ? 79875 : 73476;
                    File file = new File(context.getCacheDir(), channel.name() + ".bin");
                    require(!file.exists(), "Choose a new raw export path");
                    Object saved = cache.save((String)token, channel, Uri.fromFile(file), new Continuation<Unit>() {
                        public CoroutineContext getContext() { return EmptyCoroutineContext.INSTANCE; }
                        public void resumeWith(Object result) { throw new AssertionError("Unexpected async write"); }
                    });
                    require(saved == Unit.INSTANCE && file.length() == size, "Saved TCP length differs");
                    long cursor = 0;
                    int offset = 0;
                    try (BufferedInputStream exported = new BufferedInputStream(new FileInputStream(file))) {
                        do {
                            MonitorCommunicationDetailPage part = cache.read((String)token, cursor, channel);
                            require(part.getBinary(), "Raw binary stream was classified as text");
                            require(part.getTotalBytes() == size && part.getCursor() == offset, "Local byte page size differs");
                            for (byte b : part.getBytes()) {
                                int expected = up ? (offset < 79872 ? offset : new int[]{0,255,128}[offset-79872]) :
                                    (offset < 4 ? new int[]{128,254,0,10}[offset] : 255 - (offset - 4));
                                require(b == (byte)expected, "Binary stream differs in the local cache");
                                require(exported.read() == (expected & 255), "Saved binary stream differs from the fixture");
                                ++offset;
                            }
                            cursor = part.getNextCursor();
                        } while (cursor >= 0);
                        require(exported.read() == -1, "Extra bytes at end of saved TCP stream");
                    }
                    require(offset == size, "Binary stream ended early");
                }
                cache.release((String)token);
            }
        }
        require(tcp == 1 && dhcp == 5, "Binary or DHCP record count differs");
        long through = page.getRange().getLatestId();
        require(queries.search(session, "事务0xf123cdef", 0, through).getHits().size() == 5, "Transaction label did not match its stages");
        require(queries.search(session, "服务器确认配置 0xf123cdef", 0, through).getHits().size() == 1, "Stage label did not match the ACK");
    }

    // Supply the generator's offline frames to the same radiotap input used by the service.
    private static void stream(NativeWorldCaptureRecorder recorder, String path) throws Exception {
        try (DataInputStream source = new DataInputStream(new FileInputStream(path))) {
            byte[] header = new byte[24]; source.readFully(header);
            ByteBuffer fields = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
            require(fields.getInt(0) == 0xa1b2c3d4 && fields.getInt(20) == 105, "Expected classic 802.11 PCAP");
            while (source.available() > 0) {
                source.readFully(header, 0, 16);
                int size = fields.getInt(8);
                require(size > 0 && size <= 65535, "Bad fixture frame size");
                byte[] frame = new byte[size + 8]; frame[2] = 8;
                source.readFully(frame, 8, size);
                fields.putInt(8, frame.length); fields.putInt(12, fields.getInt(12) + 8);
                recorder.acceptFrame(1, header, frame, 0, frame.length);
            }
        }
        recorder.flush();
    }

    private static void comparePcap(NativeWorldCaptureRecorder recorder, String fixture, File file, int skip) throws Exception {
        require(!file.exists(), "Choose a new PCAP export path");
        try (FileOutputStream out = new FileOutputStream(file)) {
            WorldTransport.INSTANCE.copyPcap(recorder.export(), () -> out);
        }
        require(recorder.bytes() == file.length() - 24, "Reported recording size differs from exported records");
        try (DataInputStream source = new DataInputStream(new BufferedInputStream(new FileInputStream(fixture)));
             DataInputStream result = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            byte[] before = new byte[24], after = new byte[24];
            source.readFully(before); result.readFully(after);
            ByteBuffer a = ByteBuffer.wrap(before).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer b = ByteBuffer.wrap(after).order(ByteOrder.LITTLE_ENDIAN);
            require(b.getInt(0) == 0xa1b23c4d && b.getInt(20) == 127, "Expected nanosecond radiotap export");
            int frames = 0;
            while (source.available() > 0) {
                source.readFully(before, 0, 16);
                byte[] expected = new byte[a.getInt(8) + 8]; expected[2] = 8;
                source.readFully(expected, 8, expected.length - 8);
                if (frames++ < skip) continue;
                result.readFully(after, 0, 16);
                require(b.getInt(0) == a.getInt(0) && b.getInt(4) == a.getInt(4) * 1000, "PCAP timestamp differs");
                require(b.getInt(8) == expected.length && b.getInt(12) == a.getInt(12) + 8, "PCAP length differs");
                byte[] actual = new byte[expected.length]; result.readFully(actual);
                require(java.util.Arrays.equals(expected, actual), "PCAP bytes differ at frame " + frames);
            }
            require(frames == 144 && result.read() == -1, "PCAP frame count differs");
        }
    }

    private static void binaryExport(String[] args) throws Exception {
        File root = new File(args[1] + "-binary-export");
        require(root.mkdir(), "Choose a new PCAP export directory");
        AtomicReference<Throwable> error = new AtomicReference<>();
        try (NativeWorldCaptureRecorder recorder = new NativeWorldCaptureRecorder(2L, new File(args[0]), root,
             Collections::emptyList, (op, failure) -> { error.compareAndSet(null, failure); return Unit.INSTANCE; }, () -> Unit.INSTANCE)) {
            recorder.start(); stream(recorder, args[2]); recorder.stop();
            comparePcap(recorder, args[2], new File(root, "binary.pcap"), 0);
            long previous = recorder.range().getSessionGeneration();
            long expectedBytes = recorder.bytes() - recorder.nonHandshakeBytes();
            recorder.clear(true);
            long deadline = SystemClock.elapsedRealtime() + 10000;
            while (recorder.clearProgress() != null && recorder.clearProgress().isRunning()) {
                require(SystemClock.elapsedRealtime() < deadline, "Binary clear timed out"); Thread.sleep(10);
            }
            MonitorCommunicationRange range = recorder.range();
            require(range.getSessionGeneration() != previous && range.getOldestAvailableId() > range.getLatestId(),
                    "Retained DHCP rows are still visible");
            require(recorder.nonHandshakeBytes() == 0 && recorder.bytes() == expectedBytes, "Reported clear size differs");
            comparePcap(recorder, args[2], new File(root, "dhcp.pcap"), 139);
            recorder.start();
            recorder.clear(false);
            stream(recorder, args[2]);
            recorder.stop();
            require(recorder.range().getSessionGeneration() != range.getSessionGeneration(), "New data preceded the clear");
            comparePcap(recorder, args[2], new File(root, "during-clear.pcap"), 0);
            if (error.get() != null) throw new AssertionError("Export callback failed", error.get());
        }
        System.out.println(new JSONObject().put("mode", "pcap-export").put("verifiedFrames", 144).put("hiddenDhcpFrames", 5).put("duringClear", 144));
    }

    private static void service(String[] args) throws Exception {
        JSONObject manifest = NativeParserShellTest.readManifest(args[4]);
        JSONArray credentials = manifest.getJSONArray("credentials"), expected = manifest.getJSONArray("expected");
        int ordinary = 0;
        for (int i = 0; i < expected.length(); i++) ordinary += expected.getJSONObject(i).getInt("count");
        List<WifiConfiguration> saved = new ArrayList<>();
        for (int i = 0; i < credentials.length(); i++) {
            JSONObject row = credentials.getJSONObject(i);
            WifiConfiguration config = new WifiConfiguration();
            config.SSID = "\"" + row.getString("ssid") + "\"";
            config.preSharedKey = "\"" + row.getString("password") + "\"";
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            saved.add(config);
        }
        File root = new File(args[1] + "-service");
        require(root.mkdir(), "Choose a new recorder directory");
        AtomicReference<List<WifiConfiguration>> configurations = new AtomicReference<>(Collections.emptyList());
        AtomicReference<Throwable> error = new AtomicReference<>();
        try (NativeWorldCaptureRecorder recorder = new NativeWorldCaptureRecorder(1L, new File(args[0]), root,
             configurations::get, (op, failure) -> { error.compareAndSet(null, failure); return Unit.INSTANCE; }, () -> Unit.INSTANCE)) {
            recorder.start(); stream(recorder, args[3]); recorder.stop();
            MonitorCommunicationRange range = recorder.range();
            long session = range.getSessionGeneration();
            int notices = 0;
            MonitorCommunicationRecord sample = null;
            for (long from = 1; from <= range.getLatestId();) {
                MonitorCommunicationPage page = parcel(recorder.records(session, new long[]{from, Math.min(from + 19, range.getLatestId())}, ""));
                require(page.getProcessedIds().length > 0, "Recorder page stalled");
                for (MonitorCommunicationRecord record : page.getRecords()) {
                    if (record.getType() != MonitorCommunicationType.WPA_HANDSHAKE) continue;
                    MonitorHandshakeRecord h = record.getHandshake();
                    require(h != null && h.getCanValidate() && NativeParserShellTest.isNotice(h.getHc22000()), "Parcel lost the timestamped notice");
                    if (sample == null) sample = record;
                    ++notices;
                }
                from += page.getProcessedIds().length;
            }
            require(sample != null && notices > 0, "Missing timeline records");
            String point = sample.getBssid(), mac = sample.getDeviceMac();
            String notice = sample.getHandshake().getHc22000();
            MonitorHandshakeRecord detail = recorder.detail(session, point, mac, sample.getId(), 0, "DETAIL").getRecord().getHandshake();
            require(notice.equals(detail.getHc22000()), "Detail and communication notices disagree");
            boolean found = false;
            for (MonitorHandshakeRecord h : recorder.handshakes(session, point, mac, null).getValues()) {
                if (h.getId().equals(detail.getId()) && notice.equals(h.getHc22000())) found = true;
            }
            require(found, "Device page lost the notice");
            require(range.getLatestId() < ordinary + notices, "Delayed fixture was already complete");
            configurations.set(saved);
            long deadline = SystemClock.elapsedRealtime() + 120000;
            while (recorder.range().getLatestId() < ordinary + notices && error.get() == null && recorder.getAnalysisError() == null) {
                require(SystemClock.elapsedRealtime() < deadline, "Credential refresh timed out");
                Thread.sleep(40);
            }
            if (error.get() != null) throw new AssertionError("Recorder callback failed", error.get());
            require(recorder.getAnalysisError() == null && recorder.range().getLatestId() == ordinary + notices, "Replay total differs from manifest");
            recorder.clear(true);
            while (recorder.clearProgress() != null && recorder.clearProgress().isRunning()) {
                require(SystemClock.elapsedRealtime() < deadline, "Recorder clear timed out"); Thread.sleep(10);
            }
            MonitorCommunicationRange cleared = recorder.range();
            require(cleared.getSessionGeneration() != session && cleared.getOldestAvailableId() > cleared.getLatestId(), "Old communication rows survived clear");
            require(!recorder.handshakes(cleared.getSessionGeneration(), point, mac, null).getValues().isEmpty(), "Clear lost device timeline");
            recorder.start(); stream(recorder, args[2]); recorder.stop();
            MonitorCommunicationRange fresh = recorder.range();
            require(fresh.getOldestAvailableId() == cleared.getLatestId() + 1 && fresh.getLatestId() == cleared.getLatestId() + 6, "New input renumbered or exposed old rows");
            System.out.println(new JSONObject().put("mode", "production-recorder").put("status", "passed").put("ordinary", ordinary)
                .put("timestampedNotices", notices).put("lateRefresh", true).put("afterClear", 6));
        }
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 3 || args.length == 5, "LIBRARY NEW_SESSION PCAP [ENVIRONMENT MANIFEST]");
        require(!new File(args[1]).exists(), "Choose a new bridge session directory");
        if (args.length == 5) {
            service(args);
            binaryExport(args);
        }
        NativePcapParser.load(args[0]);
        long started = SystemClock.elapsedRealtime();
        long records;
        int points = 0, devices = 0;
        try (NativePcapParser parser = new NativePcapParser(args[1], 0, 0)) {
            parser.importFile(1, args[2]);
            settled(parser);
            NativeCaptureQueries queries = new NativeCaptureQueries(parser);
            MonitorCommunicationRange range = queries.range();
            records = range.getLatestId();
            require(records > 0, "Bridge fixture has no ordinary records");
            MonitorCommunicationPage page = parcel(queries.records(range.getSessionGeneration(), new long[]{1, records}, ""));
            require(page.getProcessedIds().length == records && page.getRecords().size() == records, "Typed record page differs from the native range");
            MonitorCommunicationPage absent = queries.records(range.getSessionGeneration(), new long[]{records + 1, records + 1}, "");
            require(absent.getProcessedIds().length == 1 && absent.getRecords().isEmpty(), "Absent ID did not produce a tombstone");
            MonitorCommunicationPage stale = queries.records(range.getSessionGeneration() ^ 1, new long[]{1, 1}, "");
            require(stale.getProcessedIds().length == 0 && stale.getRecords().isEmpty(), "Stale typed query returned another session's record");
            WorldRecordUpdates initial = queries.updates(-1);
            WorldRecordUpdates idle = queries.updates(initial.getCursor());
            require(initial.getReset() && !idle.getReset() && idle.getIds().length == 0, "Typed update cursor was not stable");
            MonitorAccessPointPage access = queries.accessPoints(range.getSessionGeneration(), null);
            require(!access.getReset() && access.getNextAfter() == null && !access.getValues().isEmpty(), "Typed access-point page is incomplete");
            for (MonitorAccessPointSummary point : access.getValues()) {
                MonitorDevicePage clients = queries.devices(range.getSessionGeneration(), point.getBssid(), null);
                require(clients.getValues().size() == point.getDeviceCount() && clients.getNextAfter() == null, "Typed device count differs from its access point");
                points++; devices += clients.getValues().size();
            }
            require(queries.accessPoints(range.getSessionGeneration() ^ 1, null).getReset(), "Stale entity page did not request a reset");
            for (MonitorCommunicationRecord record : page.getRecords()) {
                MonitorCommunicationDetailPage detail = queries.detail(range.getSessionGeneration(), record.getBssid(), record.getDeviceMac(), record.getId(), 0, "DETAIL");
                require(detail.getRecord().getId().equals(record.getId()) && detail.getBytes().length <= 65536, "Typed detail record or byte limit differs");
                require(detail.getTotalBytes() > detail.getBytes().length || detail.getNextCursor() == -1, "Typed detail tail cursor is not terminal");
                boolean rejected = false;
                try { queries.detail(range.getSessionGeneration(), record.getBssid(), "02:ff:ff:ff:ff:ff", record.getId(), 0, "DETAIL"); }
                catch (RuntimeException expected) { rejected = true; }
                require(rejected, "Detail query accepted a different device");
            }
            MonitorCommunicationRecord first = page.getRecords().get(0);
            String keyword = first.getSummary().split(" ")[0];
            MonitorCommunicationSearchPage search = queries.search(range.getSessionGeneration(), keyword, 0, records);
            require(search.getNextId() > 0 && !search.getHits().isEmpty(), "Typed search did not return an expected ordinary record");
            File appCache = new File(args[1] + "-app-cache");
            require(appCache.mkdir(), "Choose a new app-cache fixture directory");
            cache(new TestContext(appCache), queries, range);
            if (args.length == 5) {
                binary(new TestContext(appCache), queries, page);
                System.out.println(new JSONObject().put("mode", "tcp-file-export").put("verifiedUpload", 79875).put("verifiedDownload", 73476).put("streamPreview", "passed"));
            }
            JSONObject integrity = new JSONObject(parser.queryJson("{\"op\":\"integrity\"}"));
            require(integrity.getString("integrity").equals("ok") && integrity.getLong("foreignKeyViolations") == 0, "Bridge fixture database integrity failed");
        }
        identity(args[1] + "-identity");
        System.out.println(new JSONObject().put("mode", "typed-service-bridge").put("status", "passed")
            .put("ordinaryRecords", records).put("accessPoints", points).put("devices", devices)
            .put("lateIdentityUpdates", true)
            .put("elapsedMillis", SystemClock.elapsedRealtime() - started));
    }
}
