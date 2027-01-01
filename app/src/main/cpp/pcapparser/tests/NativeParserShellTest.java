package io.github.bszapp.wifitoolbox.pcapparser.test;

import android.os.Debug;
import android.os.SystemClock;
import android.os.StatFs;
import android.util.Base64;
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.NativePcapParser;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public final class NativeParserShellTest {
    private static long maxQueryNanos;
    private static long totalQueryNanos;
    private static long queryCount;

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    static boolean isNotice(String value) {
        return !value.isEmpty() && java.util.Arrays.stream(value.split("\n")).allMatch(line ->
            line.matches("WPA\\*0[12]\\*[0-9a-f]{32}\\*[0-9a-f]{12}\\*[0-9a-f]{12}\\*[0-9a-f]{0,64}\\*[0-9a-f]{0,64}\\*[0-9a-f]{0,512}\\*[0-9a-f]{0,2}"));
    }

    private static JSONObject query(NativePcapParser parser, JSONObject request) throws Exception {
        long started = System.nanoTime();
        String value = parser.queryJson(request.toString());
        long elapsed = System.nanoTime() - started;
        maxQueryNanos = Math.max(maxQueryNanos, elapsed);
        totalQueryNanos += elapsed;
        queryCount++;
        require(value.getBytes(StandardCharsets.UTF_8).length <= 192 * 1024, "Query exceeded response byte limit");
        return new JSONObject(value);
    }

    private static JSONObject health(NativePcapParser parser) throws Exception {
        return query(parser, new JSONObject().put("op", "health"));
    }

    private static JSONObject waitWork(NativePcapParser parser) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 300000;
        for (;;) {
            JSONObject value = health(parser);
            require(value.getString("historyError").isEmpty(), value.toString());
            require(value.getString("contentError").isEmpty(), value.toString());
            require(value.getString("metadataError").isEmpty(), value.toString());
            if (!value.getBoolean("historyPending") && !value.getBoolean("contentPending") && !value.getBoolean("metadataPending")) return value;
            require(SystemClock.elapsedRealtime() < deadline, "Background work timed out: " + value);
            Thread.sleep(10);
        }
    }

    static JSONObject readManifest(String path) throws Exception {
        try (FileInputStream input = new FileInputStream(path); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int size;
            while ((size = input.read(buffer)) >= 0) {
                require(output.size() + size <= 1024 * 1024, "Test manifest too large");
                output.write(buffer, 0, size);
            }
            return new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private static int importWithQueries(NativePcapParser parser, String path, long expectedPackets) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread input = new Thread(() -> {
            try {
                parser.importFile(1, path);
            } catch (Throwable error) {
                failure.set(error);
            }
        }, "pcap-test-input");
        int intermediate = 0;
        input.start();
        try {
            while (input.isAlive()) {
                long packets = health(parser).getLong("packets");
                if (packets > 0 && packets < expectedPackets) intermediate++;
                Thread.sleep(10);
            }
        } finally {
            input.join();
        }
        if (failure.get() != null) throw new AssertionError("Concurrent import failed", failure.get());
        require(intermediate > 0, "Queries did not observe import progress");
        return intermediate;
    }

    private static void credentials(NativePcapParser parser, JSONArray values, String phase) throws Exception {
        for (int index = 0; index < values.length(); index++) {
            JSONObject credential = values.getJSONObject(index);
            if (credential.getString("phase").equals(phase)) {
                parser.updateCredential(credential.getString("ssid").getBytes(StandardCharsets.UTF_8), credential.getString("password"), false);
            }
        }
    }

    private static long records(NativePcapParser parser) throws Exception {
        JSONObject request = new JSONObject().put("op", "records").put("limit", 17).put("includeCount", false);
        long count = 0;
        long previous = 0;
        int pages = 0;
        for (;;) {
            JSONObject page = query(parser, request);
            require(!page.has("count"), "A page-only query calculated an unrequested total");
            JSONArray values = page.getJSONArray("values");
            require(values.length() <= 17, "Record item limit exceeded");
            for (int index = 0; index < values.length(); index++) {
                JSONObject record = values.getJSONObject(index);
                long id = Long.parseLong(record.getString("id"));
                require(id > previous, "Duplicate or unordered record cursor");
                previous = id;
                if (record.getString("kind").equals("wpa_handshake")) {
                    JSONObject display = record.getJSONObject("handshake");
                    require(display.getBoolean("canValidate") && isNotice(display.getString("hc22000")), "Missing communication notice");
                }
                count++;
                if (count <= 8) {
                    JSONObject detail = query(parser, new JSONObject().put("op", "detail").put("id", record.getString("id")).put("limit", 128));
                    require(detail.getLong("nextCursor") - detail.getLong("cursor") <= 128, "Detail item limit exceeded");
                }
            }
            if (page.isNull("nextAfter")) return count;
            require(values.length() > 0 && ++pages < 10000, "Record paging made no progress");
            request.put("after", page.get("nextAfter"));
        }
    }

    private static void entities(NativePcapParser parser) throws Exception {
        JSONObject request = new JSONObject().put("op", "accessPoints").put("limit", 7);
        int points = 0;
        for (;;) {
            JSONObject page = query(parser, request);
            JSONArray values = page.getJSONArray("values");
            for (int index = 0; index < values.length(); index++) {
                String bssid = values.getJSONObject(index).getString("bssid");
                JSONObject devicesRequest = new JSONObject().put("op", "devices").put("bssid", bssid).put("limit", 3);
                int devicePages = 0;
                for (;;) {
                    JSONObject devices = query(parser, devicesRequest);
                    require(devices.getJSONArray("values").length() <= 3, "Device item limit exceeded");
                    if (devices.isNull("nextAfter")) break;
                    require(++devicePages < 10000, "Device paging made no progress");
                    devicesRequest.put("after", devices.get("nextAfter"));
                }
                points++;
            }
            if (page.isNull("nextAfter")) break;
            require(values.length() > 0 && points < 10000, "Access point paging made no progress");
            request.put("after", page.get("nextAfter"));
        }
        require(points > 0, "Missing access points");
    }

    private static void bodies(NativePcapParser parser) throws Exception {
        JSONObject page = query(parser, new JSONObject().put("op", "records").put("kind", "http").put("limit", 10));
        JSONArray values = page.getJSONArray("values");
        require(values.length() > 0, "Generated HTTP records missing");
        for (int index = 0; index < values.length(); index++) {
            query(parser, new JSONObject().put("op", "detail").put("id", values.getJSONObject(index).getString("id")).put("channel", "responseBody").put("limit", 64));
        }
        waitWork(parser);
        for (int index = 0; index < values.length(); index++) {
            String id = values.getJSONObject(index).getString("id");
            JSONObject request = query(parser, new JSONObject().put("op", "detail").put("id", id).put("channel", "requestBody"));
            JSONObject response = query(parser, new JSONObject().put("op", "detail").put("id", id).put("channel", "responseBody"));
            require(!response.getBoolean("loading"), "Compressed body still loading");
            require(request.getString("dataBase64").equals(response.getString("dataBase64")), "Gzip response differs from request fixture");
        }
    }

    private static long little(byte[] bytes, int offset) {
        return (bytes[offset] & 255L) | (bytes[offset + 1] & 255L) << 8 | (bytes[offset + 2] & 255L) << 16 | (bytes[offset + 3] & 255L) << 24;
    }

    private static void inputStream(String directory, String pcap) throws Exception {
        require(!new File(directory).exists(), "Choose a new streaming session directory");
        try (NativePcapParser parser = new NativePcapParser(directory, 8 * 1024 * 1024, 16 * 1024 * 1024);
             DataInputStream input = new DataInputStream(new FileInputStream(pcap))) {
            byte[] header = new byte[24];
            input.readFully(header);
            require(little(header, 0) == 0xa1b2c3d4L, "Test stream expects classic little-endian PCAP");
            int link = (int) little(header, 20);
            for (int index = 0; index < 16; index++) {
                byte[] record = new byte[16];
                input.readFully(record);
                int size = (int) little(record, 8);
                require(size >= 0 && size <= 16 * 1024 * 1024, "Invalid test input length");
                byte[] bytes = new byte[size];
                input.readFully(bytes);
                long timestamp = little(record, 0) * 1000000000L + little(record, 4) * 1000;
                parser.acceptPacket(11, timestamp, link, (int) little(record, 12), bytes);
                parser.acceptPacket(12, timestamp, link, (int) little(record, 12), bytes);
            }
            parser.flushInput();
            require(health(parser).getLong("packets") == 32, "Separate upstream packet inputs were deduplicated");
        }
    }

    private static void compare(Object actual, Object expected, String path) throws Exception {
        if (expected instanceof JSONObject) {
            require(actual instanceof JSONObject, "Missing object: " + path);
            JSONObject value = (JSONObject) actual;
            JSONObject wanted = (JSONObject) expected;
            Iterator<String> keys = wanted.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                require(value.has(key), "Missing field: " + path + "." + key);
                compare(value.get(key), wanted.get(key), path + "." + key);
            }
        } else if (expected instanceof JSONArray) {
            require(actual instanceof JSONArray, "Missing array: " + path);
            JSONArray values = (JSONArray) actual;
            JSONArray wanted = (JSONArray) expected;
            require(values.length() == wanted.length(), "Different array length: " + path);
            for (int index = 0; index < wanted.length(); index++) compare(values.get(index), wanted.get(index), path + "[" + index + "]");
        } else if (expected instanceof Number && actual instanceof Number) {
            require(Double.compare(((Number) actual).doubleValue(), ((Number) expected).doubleValue()) == 0, "Different number: " + path);
        } else {
            require(expected.equals(actual), "Different value: " + path + " actual=" + actual + " expected=" + expected);
        }
    }

    private static void metadata(String[] args) throws Exception {
        JSONObject expected = readManifest(args[4]);
        JSONObject points = expected.getJSONObject("entities");
        require(!new File(args[2]).exists(), "Choose a new metadata session directory");
        NativePcapParser.load(args[0]);
        long started = SystemClock.elapsedRealtime();
        JSONObject state;
        int deviceCount = 0;
        try (NativePcapParser parser = new NativePcapParser(args[2], 32L * 1024 * 1024, 0)) {
            parser.importFile(1, args[3]);
            state = waitWork(parser);
            require(state.getLong("packets") == expected.getLong("packets"), "Metadata input count differs");
            require(state.getLong("accessPointCount") == points.length(), "Metadata access point count differs");
            Iterator<String> keys = points.keys();
            while (keys.hasNext()) {
                String bssid = keys.next();
                JSONObject wanted = new JSONObject(points.getJSONObject(bssid).toString());
                JSONObject devices = (JSONObject) wanted.remove("devices");
                JSONObject point = query(parser, new JSONObject().put("op", "accessPoint").put("bssid", bssid));
                compare(point, wanted, bssid);
                JSONObject request = new JSONObject().put("op", "devices").put("bssid", bssid).put("limit", 1);
                int received = 0;
                for (;;) {
                    JSONObject page = query(parser, request);
                    JSONArray values = page.getJSONArray("values");
                    for (int index = 0; index < values.length(); index++) {
                        JSONObject value = values.getJSONObject(index);
                        String mac = value.getString("mac");
                        require(devices.has(mac), "Unexpected metadata device: " + mac);
                        require(!value.has("namePriority") && !value.has("lastSignal"), "Internal metadata leaked into a device response");
                        compare(value, devices.getJSONObject(mac), bssid + "/" + mac);
                        received++;
                    }
                    if (page.isNull("nextAfter")) break;
                    require(values.length() > 0 && received <= devices.length(), "Metadata paging made no progress");
                    request.put("after", page.get("nextAfter"));
                }
                require(received == devices.length(), "Metadata device count differs");
                deviceCount += received;
                compare(query(parser, new JSONObject().put("op", "accessPoint").put("bssid", bssid)), wanted, bssid + "/unchanged");
            }
            require(health(parser).getLong("revision") == state.getLong("revision"), "Queries changed passive metadata without input");
            JSONObject integrity = query(parser, new JSONObject().put("op", "integrity"));
            require(integrity.getString("integrity").equals("ok") && integrity.getLong("foreignKeyViolations") == 0, "Metadata database integrity failed");
        }
        System.out.println(new JSONObject().put("mode", "metadata").put("status", "passed").put("devices", deviceCount).put("health", state)
            .put("elapsedMillis", SystemClock.elapsedRealtime() - started).put("queryCount", queryCount)
            .put("queryMaxMillis", maxQueryNanos / 1000000.0));
    }

    private static void known(String[] args) throws Exception {
        JSONObject manifest = readManifest(args[4]);
        JSONArray cases = manifest.getJSONArray("cases");
        require(!new File(args[2]).exists(), "Choose a new known-credential session directory");
        NativePcapParser.load(args[0]);
        long started = SystemClock.elapsedRealtime();
        JSONObject state;
        try (NativePcapParser parser = new NativePcapParser(args[2], 64L * 1024 * 1024, 16L * 1024 * 1024)) {
            parser.importFile(1, args[3]); waitWork(parser);
            JSONObject requests = query(parser, new JSONObject().put("op", "credentialRequests").put("limit", 100));
            require(requests.getJSONArray("values").length() > 0, "Missing credential requests");
            require(query(parser, new JSONObject().put("op", "credentialRequests")).getJSONArray("values").length() == 0, "Credential request retry was not rate limited");
            long epoch = requests.getLong("credentialEpoch");
            for (int index = 0; index < cases.length(); index++) {
                JSONObject item = cases.getJSONObject(index);
                parser.updateCredentialResult(Base64.decode(item.getString("ssidBase64"), Base64.DEFAULT), item.getString("password"), false, false, epoch);
            }
            state = waitWork(parser);
            require(state.getLong("packets") == manifest.getLong("packets") && state.getLong("droppedPackets") == 0 && state.getLong("evictedPackets") == 0, "Known fixture input accounting differs");
            for (int index = 0; index < cases.length(); index++) {
                JSONObject item = cases.getJSONObject(index);
                JSONObject value = query(parser, new JSONObject().put("op", "device").put("bssid", item.getString("bssid")).put("mac", item.getString("mac")));
                require(value.getString("protocol").equals(item.getString("protocol")) && value.getString("decryptionStatus").equals(item.getString("status")), "Known protocol/status differs: " + item.getString("name") + " " + value);
                JSONObject displayRequest = new JSONObject().put("op", "handshakes").put("publishedOnly", true).put("bssid", item.getString("bssid")).put("mac", item.getString("mac")).put("limit", 1);
                int displayCount = 0;
                boolean partial = false;
                for (;;) {
                    JSONObject displays = query(parser, displayRequest);
                    JSONArray entries = displays.getJSONArray("values");
                    for (int position = 0; position < entries.length(); position++) {
                        JSONObject entry = entries.getJSONObject(position);
                        require(!entry.has("mic") && !entry.has("nonce") && !entry.has("eapolFrame") && !entry.has("exportPacketCount"), "Display-only metadata included verifier or packet-export fields");
                        require(entry.getBoolean("canValidate") == !entry.isNull("hc22000"), "Notice and action disagree");
                        if (!entry.isNull("hc22000")) require(isNotice(entry.getString("hc22000")), "Unexpected display text");
                        require(!entry.isNull("ssid") && entry.has("captureQuality") && entry.has("capturedSteps"), "Display-only context or stages missing");
                        if (entry.getJSONArray("capturedSteps").toString().contains("eapol2") && entry.getString("status").equals("inProgress")) partial = true;
                        displayCount++;
                    }
                    if (displays.isNull("nextAfter")) break;
                    require(entries.length() > 0 && displayCount < 100, "Display paging made no progress");
                    displayRequest.put("after", displays.get("nextAfter"));
                }
                require(displayCount == value.getInt("handshakeCount"), "Display count disagrees with device metadata");
                if (item.getString("name").equals("partial")) require(partial, "Partial exchange display record missing");
            }
            JSONObject expected = manifest.getJSONObject("recordCounts");
            long total = 0;
            Iterator<String> kinds = expected.keys();
            while (kinds.hasNext()) {
                String kind = kinds.next();
                long count = query(parser, new JSONObject().put("op", "records").put("kind", kind)).getLong("count");
                require(count == expected.getLong(kind), "Known communication count differs for " + kind); total += count;
            }
            total += query(parser, new JSONObject().put("op", "records").put("kind", "wpa_handshake")).getLong("count");
            require(records(parser) == total && state.getLong("recordCount") == total, "Known record pages differ");
            JSONObject failed = cases.getJSONObject(cases.length() - 1);
            byte[] ssid = Base64.decode(failed.getString("ssidBase64"), Base64.DEFAULT);
            parser.updateCredentialResult(ssid, null, false, true, epoch); waitWork(parser);
            require(query(parser, new JSONObject().put("op", "device").put("bssid", failed.getString("bssid")).put("mac", failed.getString("mac"))).getString("decryptionStatus").equals("loading"), "Credential lookup failure did not remain loading");
            parser.invalidateCredentials(); waitWork(parser);
            require(health(parser).getLong("credentialEpoch") == epoch + 1, "Credential invalidation did not advance epoch");
            parser.updateCredentialResult(ssid, "", false, false, epoch); waitWork(parser);
            require(query(parser, new JSONObject().put("op", "device").put("bssid", failed.getString("bssid")).put("mac", failed.getString("mac"))).getString("decryptionStatus").equals("loading"), "Stale credential reply was applied");
            require(query(parser, new JSONObject().put("op", "integrity")).getLong("foreignKeyViolations") == 0, "Known fixture foreign keys failed");
            parser.flushInput();
        }
        System.out.println(new JSONObject().put("mode", "known").put("status", "passed").put("cases", cases.length()).put("health", state)
            .put("elapsedMillis", SystemClock.elapsedRealtime() - started).put("queryCount", queryCount).put("queryMaxMillis", maxQueryNanos / 1000000.0));
    }

    private static JSONObject spaceHealth(NativePcapParser parser, String directory) throws Exception {
        long before = new StatFs(directory).getAvailableBytes();
        JSONObject state = health(parser);
        long after = new StatFs(directory).getAvailableBytes();
        long headroom = state.getLong("diskLimitBytes") - state.getLong("diskBytes");
        require(state.getBoolean("diskLimitDynamic"), "Zero did not enable the dynamic disk limit");
        require(headroom >= Math.min(before, after) && headroom <= Math.max(before, after), "Dynamic allowance differs from current filesystem available bytes: " + state);
        return state;
    }

    private static void space(String[] args) throws Exception {
        require(!new File(args[2]).exists(), "Choose a new dynamic-space session directory");
        File external = new File(args[2] + "-external.bin");
        require(!external.exists(), "Choose an unused external-allocation fixture path");
        NativePcapParser.load(args[0]);
        long started = SystemClock.elapsedRealtime();
        JSONObject initial, allocated, released;
        JSONObject expected = readManifest(args[4]);
        try (NativePcapParser parser = new NativePcapParser(args[2], 0, 0)) {
            initial = spaceHealth(parser, args[2]);
            require(new StatFs(args[2]).getAvailableBytes() >= 64L * 1024 * 1024, "Insufficient headroom for the bounded 16 MiB space fixture");
            try (FileOutputStream output = new FileOutputStream(external)) {
                byte[] buffer = new byte[65536];
                for (int index = 0; index < buffer.length; index++) buffer[index] = 42;
                for (int index = 0; index < 256; index++) output.write(buffer);
                output.getFD().sync();
            }
            allocated = spaceHealth(parser, args[2]);
            require(allocated.getLong("diskLimitBytes") < initial.getLong("diskLimitBytes") - 8L * 1024 * 1024, "External allocation did not reduce the active session allowance");
            parser.importFile(1, args[3]);
            waitWork(parser);
            require(health(parser).getLong("packets") == expected.getLong("packets"), "Dynamic-limit input packet count differs");
            try (FileOutputStream output = new FileOutputStream(external)) { output.getFD().sync(); }
            released = spaceHealth(parser, args[2]);
            require(released.getLong("diskLimitBytes") > allocated.getLong("diskLimitBytes") + 8L * 1024 * 1024, "External release did not expand the active session allowance");
            JSONObject integrity = query(parser, new JSONObject().put("op", "integrity"));
            require(integrity.getString("integrity").equals("ok") && integrity.getLong("foreignKeyViolations") == 0, "Dynamic-limit database integrity failed");
        }
        try (NativePcapParser parser = new NativePcapParser(args[2], 0, 0)) {
            JSONObject reopened = spaceHealth(parser, args[2]);
            require(reopened.getLong("sessionGeneration") == released.getLong("sessionGeneration") && reopened.getLong("packets") == expected.getLong("packets"), "Dynamic-limit reopen changed committed state");
        }
        System.out.println(new JSONObject().put("mode", "space").put("status", "passed").put("initialLimitBytes", initial.getLong("diskLimitBytes"))
            .put("allocatedLimitBytes", allocated.getLong("diskLimitBytes")).put("releasedLimitBytes", released.getLong("diskLimitBytes"))
            .put("health", released).put("elapsedMillis", SystemClock.elapsedRealtime() - started)
            .put("queryCount", queryCount).put("queryMaxMillis", maxQueryNanos / 1000000.0));
    }

    public static void main(String[] args) throws Exception {
        require(args.length >= 5, "LIBRARY MODE SESSION PCAP MANIFEST or LIBRARY reference SESSION PCAP PACKETS RECORDS SSID PASSWORD");
        if (args[1].equals("metadata")) { metadata(args); return; }
        if (args[1].equals("known")) { known(args); return; }
        if (args[1].equals("space")) { space(args); return; }
        boolean random = args[1].equals("random");
        require(random || args[1].equals("reference"), "Unknown test mode");
        require(!new File(args[2]).exists(), "Choose a new test session directory");
        JSONObject manifest = random ? readManifest(args[4]) : null;
        long expectedPackets = random ? manifest.getLong("packets") : Long.parseLong(args[4]);
        long expectedRecords = random ? 0 : Long.parseLong(args[5]);
        if (random) {
            JSONArray values = manifest.getJSONArray("expected");
            for (int index = 0; index < values.length(); index++) expectedRecords += values.getJSONObject(index).getLong("count");
        }
        NativePcapParser.load(args[0]);
        long started = SystemClock.elapsedRealtime();
        JSONObject state;
        int queriesDuringInput;
        try (NativePcapParser parser = new NativePcapParser(args[2], 128L * 1024 * 1024, 32L * 1024 * 1024)) {
            if (random) credentials(parser, manifest.getJSONArray("credentials"), "known");
            waitWork(parser);
            queriesDuringInput = importWithQueries(parser, args[3], expectedPackets);
            JSONObject before = waitWork(parser);
            if (random) {
                long summaries = query(parser, new JSONObject().put("op", "records").put("kind", "wpa_handshake")).getLong("count");
                require(summaries > 0, "Missing captured exchange summaries");
                expectedRecords += summaries;
                credentials(parser, manifest.getJSONArray("credentials"), "delayed");
            }
            else parser.updateCredential(args[6].getBytes(StandardCharsets.UTF_8), args[7], false);
            state = waitWork(parser);
            require(state.getLong("packets") == expectedPackets && before.getLong("packets") == expectedPackets, "History replay changed raw packet count");
            require(state.getLong("recordCount") == expectedRecords, "Unexpected communication count: " + state);
            require(state.getLong("droppedPackets") == 0 && state.getLong("evictedPackets") == 0, "Small fixture dropped packets");
            require(state.getLong("diskBytes") <= state.getLong("diskLimitBytes"), "Disk quota exceeded");
            require(records(parser) == expectedRecords, "On-demand record paging lost items");
            entities(parser);
            if (random) bodies(parser);
            JSONObject integrity = query(parser, new JSONObject().put("op", "integrity"));
            require(integrity.getString("integrity").equals("ok") && integrity.getLong("foreignKeyViolations") == 0, "Database integrity failed");
            parser.flushInput();
        }
        try (NativePcapParser parser = new NativePcapParser(args[2], 128L * 1024 * 1024, 32L * 1024 * 1024)) {
            JSONObject reopened = health(parser);
            require(reopened.getLong("recordCount") == expectedRecords && reopened.getLong("sessionGeneration") == state.getLong("sessionGeneration"), "Restart changed committed state");
            state = reopened;
        }
        inputStream(args[2] + "-stream-\u6d4b\u8bd5", args[3]);
        System.out.println(new JSONObject().put("mode", args[1]).put("health", state).put("elapsedMillis", SystemClock.elapsedRealtime() - started)
            .put("queriesDuringInput", queriesDuringInput)
            .put("queryCount", queryCount).put("queryMeanMillis", totalQueryNanos / 1000000.0 / queryCount)
            .put("queryMaxMillis", maxQueryNanos / 1000000.0).put("nativeHeapBytes", Debug.getNativeHeapAllocatedSize()).put("status", "passed"));
    }
}
