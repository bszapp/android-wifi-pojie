package io.github.bszapp.wifitoolbox.pcapparser.test;

import android.os.ParcelFileDescriptor;
import android.util.Base64;
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.NativePcapParser;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shell-only JNI benchmark for the fixed-size UDP output of stress_test.py generate. */
public final class NativePlaintextShellTest {
    private static void check(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }

    private static int read32(DataInputStream in) throws Exception {
        return Integer.reverseBytes(in.readInt());
    }

    private static void checkExport(NativePcapParser parser, File fixture, int count, int frameSize) throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        FutureTask<Void> writer = new FutureTask<>(() -> {
            try (ParcelFileDescriptor output = pipe[1]) {
                parser.writePcap(output.getFd(), "{}");
            }
            return null;
        });
        new Thread(writer, "plain-pcap-export").start();
        try (DataInputStream source = new DataInputStream(new BufferedInputStream(new FileInputStream(fixture)));
             DataInputStream copy = new DataInputStream(new BufferedInputStream(new ParcelFileDescriptor.AutoCloseInputStream(pipe[0])))) {
            check(read32(source) == 0xa1b2c3d4 && read32(copy) == 0xa1b23c4d, "Unexpected timestamp units");
            source.readFully(new byte[16]);
            copy.readFully(new byte[16]);
            check(read32(source) == 105 && read32(copy) == 105, "Wrong link type");
            byte[] original = new byte[frameSize], saved = new byte[frameSize];
            for (int i = 0; i < count; ++i) {
                check(read32(source) == read32(copy) && read32(source) * 1000 == read32(copy), "Frame timestamp changed");
                check(read32(source) == frameSize && read32(copy) == frameSize && read32(source) == read32(copy), "Frame size changed");
                source.readFully(original);
                copy.readFully(saved);
                check(Arrays.equals(original, saved), "Frame payload changed");
            }
            check(source.read() == -1 && copy.read() == -1, "Unexpected packet count");
        } finally {
            writer.get();
        }
    }

    private static double measureTail(NativePcapParser parser, File fixture, int count, int frameSize,
                                      int devices, JSONObject record) throws Exception {
        check(record.getString("deviceMac").equals("02:f1:00:00:00:01"), "Unexpected first fixture device");
        int last = (count - 1) / devices * devices;
        int limit = Math.min(256, frameSize - 60);
        byte[] expected = new byte[limit];
        try (RandomAccessFile source = new RandomAccessFile(fixture, "r")) {
            source.seek(24L + (last + 1L) * (frameSize + 16L) - limit);
            source.readFully(expected);
        }
        long total = record.getLong("uploadBytes");
        String request = new JSONObject().put("op", "detail").put("id", record.getString("id"))
            .put("channel", "rawUpload").put("cursor", total - limit).put("limit", limit).toString();
        long[] times = new long[100];
        for (int i = 0; i < times.length; ++i) {
            long before = System.nanoTime();
            String response = parser.queryJson(request);
            times[i] = System.nanoTime() - before;
            JSONObject value = new JSONObject(response);
            check(value.getBoolean("complete") && value.getLong("nextCursor") == total &&
                value.getLong("cursor") == total - limit, "Invalid tail cursor");
            check(Arrays.equals(expected, Base64.decode(value.getString("dataBase64"), Base64.DEFAULT)), "Raw tail changed");
        }
        Arrays.sort(times);
        return times[94] * 1.0e-6;
    }

    private static JSONObject measureBridge(NativePcapParser parser, JSONObject page) throws Exception {
        JSONArray records = page.getJSONArray("values"), ids = new JSONArray();
        for (int i = 0; i < Math.min(20, records.length()); ++i) ids.put(records.getJSONObject(i).getLong("id"));
        long cursor = new JSONObject(parser.queryJson("{\"op\":\"recordUpdates\",\"after\":-1}")).getLong("cursor");
        String byId = new JSONObject().put("op", "communicationRecords").put("ids", ids).put("keyword", "")
            .put("sessionGeneration", page.getLong("sessionGeneration")).toString();
        String updates = new JSONObject().put("op", "recordUpdates").put("after", cursor).toString();
        long[] pageTimes = new long[100], updateTimes = new long[100];
        for (int i = 0; i < pageTimes.length; ++i) {
            long before = System.nanoTime();
            String rows = parser.queryJson(byId);
            pageTimes[i] = System.nanoTime() - before;
            before = System.nanoTime();
            String changes = parser.queryJson(updates);
            updateTimes[i] = System.nanoTime() - before;
            JSONObject result = new JSONObject(rows), update = new JSONObject(changes);
            check(!result.getBoolean("reset") && ids.toString().equals(result.getJSONArray("processedIds").toString()), "Wrong processed IDs");
            JSONArray values = result.getJSONArray("records");
            check(values.length() == ids.length(), "Wrong bridge page size");
            for (int j = 0; j < ids.length(); ++j) {
                JSONObject row = values.getJSONObject(j);
                check(row.getLong("id") == ids.getLong(j) && row.getBoolean("matchesSearch") &&
                      row.getLong("uploadBytes") == records.getJSONObject(j).getLong("uploadBytes"), "Bridge record changed");
            }
            check(!update.getBoolean("reset") && update.getLong("cursor") == cursor && update.getJSONArray("ids").length() == 0,
                "Update cursor changed without new data");
        }
        Arrays.sort(pageTimes);
        Arrays.sort(updateTimes);
        return new JSONObject().put("recordsP95Ms", pageTimes[94] * 1.0e-6).put("updatesP95Ms", updateTimes[94] * 1.0e-6);
    }

    private static JSONObject measureSearch(NativePcapParser parser, long generation) throws Exception {
        JSONObject metrics = new JSONObject();
        long through = new JSONObject(parser.queryJson("{\"op\":\"communicationRange\"}")).getLong("latestId");
        for (String keyword : new String[]{"noSuchFixtureWord", "block-1", "payload"}) {
            String filter = new JSONObject().put("op", "records").put("keyword", keyword).put("limit", 100)
                .put("includeCount", false).toString();
            JSONArray expected = new JSONObject(parser.queryJson(filter)).getJSONArray("values");
            String request = new JSONObject().put("op", "communicationSearch").put("keyword", keyword)
                .put("after", 0).put("through", through).put("sessionGeneration", generation).toString();
            long[] times = new long[20];
            for (int i = 0; i < times.length; ++i) {
                long before = System.nanoTime();
                String response = parser.queryJson(request);
                times[i] = System.nanoTime() - before;
                JSONObject result = new JSONObject(response);
                JSONArray hits = result.getJSONArray("hits");
                check(!result.getBoolean("reset") && hits.length() == expected.length(), "Search count changed");
                long end = hits.length() == 100 ? hits.getJSONObject(99).getLong("id") : through;
                check(result.getLong("nextId") == end && result.getLong("throughId") == through, "Search cursor changed");
                for (int j = 0; j < hits.length(); ++j) {
                    JSONObject hit = hits.getJSONObject(j), row = expected.getJSONObject(j);
                    check(hit.getLong("id") == row.getLong("id") && hit.getLong("version") == row.getLong("revision"),
                          "Search hit or version changed");
                }
            }
            Arrays.sort(times);
            metrics.put(keyword, new JSONObject().put("hits", expected.length()).put("p95Ms", times[18] * 1.0e-6));
        }
        return metrics;
    }

    private static JSONObject measure(NativePcapParser parser, File fixture, int count, int frameSize, int devices) throws Exception {
        FutureTask<Void> input = new FutureTask<>(() -> {
            parser.importFile(1, fixture.getAbsolutePath());
            return null;
        });
        Thread worker = new Thread(input, "plain-pcap-input");
        long[] during = new long[2048];
        int samples = 0;
        long start = System.nanoTime();
        worker.start();
        while (worker.isAlive()) {
            worker.join(60);
            if (!worker.isAlive()) break;
            long before = System.nanoTime();
            String result = parser.queryJson("{\"op\":\"health\"}");
            if (samples < during.length) during[samples++] = System.nanoTime() - before;
            JSONObject state = new JSONObject(result);
            check(state.getLong("retainedCaptureBytes") == state.getLong("retainedPackets") * (frameSize + 16L), "Wrong concurrent PCAP size");
        }
        input.get();
        long elapsed = System.nanoTime() - start;
        JSONObject state = new JSONObject(parser.queryJson("{\"op\":\"health\"}"));
        check(state.getLong("packets") == count && state.getLong("retainedPackets") == count && state.getLong("recordCount") == devices, "Incomplete import");
        check(state.getLong("droppedPackets") == 0 && state.getLong("evictedPackets") == 0, "Unexpected rolling");
        check(state.getLong("nonHandshakeBytes") == fixture.length() - 24 && state.getLong("retainedCaptureBytes") == fixture.length() - 24, "Wrong PCAP size");
        check(state.getLong("diskBytes") <= state.getLong("diskLimitBytes"), "Exceeded quota");
        long[] idle = new long[100];
        for (int i = 0; i < idle.length; ++i) {
            long before = System.nanoTime();
            parser.queryJson("{\"op\":\"health\"}");
            idle[i] = System.nanoTime() - before;
        }
        Arrays.sort(idle);
        Arrays.sort(during, 0, samples);
        JSONObject page = new JSONObject(parser.queryJson("{\"op\":\"records\",\"kind\":\"udp\",\"limit\":100}"));
        check(page.getInt("count") == devices && page.getJSONArray("values").length() == devices, "Wrong device count");
        long bytes = 0;
        for (int i = 0; i < devices; ++i) bytes += page.getJSONArray("values").getJSONObject(i).getLong("uploadBytes");
        check(bytes == (frameSize - 60L) * count, "Wrong UDP byte count");
        double tail = measureTail(parser, fixture, count, frameSize, devices, page.getJSONArray("values").getJSONObject(0));
        JSONObject bridge = measureBridge(parser, page);
        bridge.put("search", measureSearch(parser, page.getLong("sessionGeneration")));
        checkExport(parser, fixture, count, frameSize);
        JSONObject integrity = new JSONObject(parser.queryJson("{\"op\":\"integrity\"}"));
        check(integrity.getString("integrity").equals("ok") && integrity.getLong("foreignKeyViolations") == 0, "Integrity failed");
        return bridge.put("status", "passed").put("packets", count).put("records", devices)
            .put("packetsPerSecond", count * 1.0e9 / elapsed).put("diskBytes", state.getLong("diskBytes"))
            .put("idleP95Ms", idle[94] * 1.0e-6).put("tailP95Ms", tail).put("samples", samples)
            .put("importP95Ms", samples == 0 ? JSONObject.NULL : during[(int)Math.ceil(samples * .95) - 1] * 1.0e-6);
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 6, "LIBRARY NEW_DIRECTORY FIXTURE PACKETS FRAME_BYTES DEVICES");
        int count = Integer.parseInt(args[3]), size = Integer.parseInt(args[4]), devices = Integer.parseInt(args[5]);
        File fixture = new File(args[2]);
        check(size >= 68 && size <= 32060 && devices > 0 && devices <= 100 && count >= devices &&
                fixture.length() == 24 + (size + 16L) * count, "Expected a generated, fixed-size UDP fixture");
        NativePcapParser.load(args[0]);
        check(new File(args[1]).mkdir(), "Choose a new benchmark directory");
        long start = System.nanoTime();
        try (NativePcapParser parser = new NativePcapParser(args[1], 256L << 20, 32L << 20)) {
            double open = (System.nanoTime() - start) * 1.0e-6;
            for (int round = 0; round < 3; ++round) {
                if (round > 0) parser.clear(false);
                JSONObject result = measure(parser, fixture, count, size, devices).put("round", round + 1);
                if (round == 0) result.put("openMs", open);
                System.out.println(result);
            }
        }
    }
}
