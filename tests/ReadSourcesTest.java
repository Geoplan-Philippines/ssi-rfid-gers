package com.geoplan.rfid.agent.scan;

import com.geoplan.rfid.agent.config.AgentConfig;
import com.geoplan.rfid.agent.middleware.AppendOutcome;
import com.geoplan.rfid.agent.middleware.MiddlewareClient;
import com.geoplan.rfid.agent.middleware.TagRead;
import com.geoplan.rfid.agent.reader.EpcListener;
import com.geoplan.rfid.agent.reader.SimulatedTagReader;
import com.geoplan.rfid.agent.reader.TagReader;
import com.geoplan.rfid.agent.util.Json;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests for read source propagation, SEND_READ_SOURCES payload gating,
 * port-0 -> null mapping, pending port-0 upgrade before vs after flush,
 * EPC dedupe, once-per-new-EPC logging, and SimulatedTagReader port cycling.
 */
public final class ReadSourcesTest {

    private static final String READER_UUID = "3f6c2a10-8b1e-4c55-9d2a-7e4b1f0c9a21";
    private static final String EPC_1 = "E28011700000020F1A2B3C4D";
    private static final String EPC_2 = "E28011700000020F1A2B3C4E";
    private static final String EPC_3 = "E28011700000020F1A2B3C4F";
    private static final Instant T1 = Instant.parse("2026-11-26T04:15:02.123Z");
    private static final Instant T2 = Instant.parse("2026-11-26T04:15:03.456Z");
    private static final Instant T3 = Instant.parse("2026-11-26T04:15:04.789Z");

    public static void main(String[] args) throws Exception {
        testFlagOffSendsOldBodyByteForByte();
        testFlagOnSendsEpcsAndReads();
        testPortZeroBecomesNull();
        testPendingPortZeroUpgradeBeforeFlushAndNotAfter();
        testCoordinatorPortZeroUpgradeAndDedupeEndToEnd();
        testSimulatorEmitsPorts1To4();
        testSimulatorEndToEndReadsPayloadHasPorts1To4();
        System.out.println("ALL ReadSourcesTest PASSED");
    }

    private static void testFlagOffSendsOldBodyByteForByte() throws Exception {
        clearProps();
        try (CaptureServer server = new CaptureServer()) {
            System.setProperty("MIDDLEWARE_BASE_URL", server.baseUrl());
            System.setProperty("MIDDLEWARE_API_KEY", "secret-key");
            System.setProperty("READER_ID", READER_UUID);

            // Default (unset) must be false.
            AgentConfig defaultConfig = AgentConfig.load();
            assertEquals(false, defaultConfig.sendReadSources, "SEND_READ_SOURCES default must be false");

            List<TagRead> batch = List.of(
                    TagRead.of(EPC_1, READER_UUID, 2, T1),
                    TagRead.of(EPC_2, READER_UUID, 4, T2)
            );
            AppendOutcome outcome = new MiddlewareClient(defaultConfig).appendTagReads("sess-off-default", batch);
            assertEquals(AppendOutcome.SENT, outcome, "Expected SENT with flag unset");

            byte[] expectedBytes = Json.stringArrayBody("epcs", List.of(EPC_1, EPC_2))
                    .getBytes(StandardCharsets.UTF_8);
            assertEquals(1, server.bodies.size(), "Expected 1 request");
            if (!Arrays.equals(expectedBytes, server.rawBodies.get(0))) {
                throw new AssertionError("Flag unset body mismatch: expected="
                        + new String(expectedBytes, StandardCharsets.UTF_8)
                        + " actual=" + server.bodies.get(0));
            }
            assertEquals("secret-key", server.apiKeys.get(0), "x-api-key header must be preserved");
            assertEquals("/api/v1/epc-scan-processing/sessions/sess-off-default/reads",
                    server.paths.get(0), "Endpoint path must be unchanged");

            // Explicit false must also match byte-for-byte.
            System.setProperty("SEND_READ_SOURCES", "false");
            AgentConfig explicitFalse = AgentConfig.load();
            assertEquals(false, explicitFalse.sendReadSources, "SEND_READ_SOURCES=false must be false");
            new MiddlewareClient(explicitFalse).appendTagReads("sess-off-explicit", batch);
            if (!Arrays.equals(expectedBytes, server.rawBodies.get(1))) {
                throw new AssertionError("Flag false body mismatch: " + server.bodies.get(1));
            }

            // Preserve 400 -> DROPPED and 503 -> RETRY behavior.
            server.nextStatus.set(400);
            assertEquals(AppendOutcome.DROPPED,
                    new MiddlewareClient(explicitFalse).appendTagReads("sess-400", batch),
                    "HTTP 400 must still return DROPPED");
            server.nextStatus.set(503);
            assertEquals(AppendOutcome.RETRY,
                    new MiddlewareClient(explicitFalse).appendTagReads("sess-503", batch),
                    "HTTP 503 must still return RETRY");
        } finally {
            clearProps();
        }
        System.out.println("PASS: flag off sends old body byte for byte");
    }

    private static void testFlagOnSendsEpcsAndReads() throws Exception {
        clearProps();
        try (CaptureServer server = new CaptureServer()) {
            System.setProperty("MIDDLEWARE_BASE_URL", server.baseUrl());
            System.setProperty("MIDDLEWARE_API_KEY", "secret-key");
            System.setProperty("READER_ID", READER_UUID);
            System.setProperty("SEND_READ_SOURCES", "true");

            AgentConfig config = AgentConfig.load();
            assertEquals(true, config.sendReadSources, "SEND_READ_SOURCES=true must be true");

            List<TagRead> batch = List.of(TagRead.of(EPC_1, READER_UUID, 2, T1));
            AppendOutcome outcome = new MiddlewareClient(config).appendTagReads("sess-on", batch);
            assertEquals(AppendOutcome.SENT, outcome, "Expected SENT with flag on");

            String expected = "{\"epcs\":[\"" + EPC_1 + "\"],"
                    + "\"reads\":[{\"epc\":\"" + EPC_1 + "\","
                    + "\"readerId\":\"" + READER_UUID + "\","
                    + "\"antennaPort\":2,"
                    + "\"seenAt\":\"2026-11-26T04:15:02.123Z\"}]}";
            assertEquals(expected, server.bodies.get(0), "Flag on payload mismatch");
            assertEquals("secret-key", server.apiKeys.get(0), "x-api-key header must be preserved");
        } finally {
            clearProps();
        }
        System.out.println("PASS: flag on sends epcs plus reads with readerId, antennaPort and seenAt");
    }

    private static void testPortZeroBecomesNull() throws Exception {
        clearProps();
        try (CaptureServer server = new CaptureServer()) {
            System.setProperty("MIDDLEWARE_BASE_URL", server.baseUrl());
            System.setProperty("READER_ID", READER_UUID);
            System.setProperty("SEND_READ_SOURCES", "true");

            AgentConfig config = AgentConfig.load();
            TagRead zeroPort = TagRead.of(EPC_1, READER_UUID, 0, T1);
            assertEquals(null, zeroPort.antennaPort(), "Port 0 must normalize to null");

            new MiddlewareClient(config).appendTagReads("sess-zero", List.of(zeroPort));
            String expected = "{\"epcs\":[\"" + EPC_1 + "\"],"
                    + "\"reads\":[{\"epc\":\"" + EPC_1 + "\","
                    + "\"readerId\":\"" + READER_UUID + "\","
                    + "\"antennaPort\":null,"
                    + "\"seenAt\":\"2026-11-26T04:15:02.123Z\"}]}";
            assertEquals(expected, server.bodies.get(0), "Port 0 must serialize as antennaPort:null");
        } finally {
            clearProps();
        }
        System.out.println("PASS: port 0 becomes null");
    }

    private static void testPendingPortZeroUpgradeBeforeFlushAndNotAfter() {
        ScanSession session = new ScanSession("sess-upgrade", READER_UUID);

        // 1) Upgrade before flush: port 0 -> port 2, then port 3 ignored, first-seen T1 kept.
        assertEquals(true, session.offer(EPC_1, 0, T1, 100), "First read of EPC_1 is new");
        assertEquals(false, session.offer(EPC_1, 2, T2, 100), "Upgrade read must not count as new EPC");
        assertEquals(false, session.offer(EPC_1, 3, T3, 100), "Subsequent real port must be ignored");
        assertEquals(1L, session.unique(), "Unique count must stay 1");
        assertEquals(1, session.pending(), "Pending count must stay 1");

        // 2) First read with real port 1 is never overwritten by port 4 or port 0.
        assertEquals(true, session.offer(EPC_2, 1, T1, 100), "First read of EPC_2 is new");
        assertEquals(false, session.offer(EPC_2, 4, T2, 100), "Later real port must be ignored");
        assertEquals(false, session.offer(EPC_2, 0, T3, 100), "Later port 0 must be ignored");

        // 3) Port 0 flushed first -> later port 4 AFTER flush must NOT upgrade or requeue.
        assertEquals(true, session.offer(EPC_3, 0, T1, 100), "First read of EPC_3 is new");

        List<TagRead> drained = session.drain(10);
        assertEquals(3, drained.size(), "Expected 3 drained reads");
        assertEquals(EPC_1, drained.get(0).epc(), "Order preserved EPC_1");
        assertEquals(Integer.valueOf(2), drained.get(0).antennaPort(), "EPC_1 upgraded to port 2 before flush");
        assertEquals(T1, drained.get(0).seenAt(), "EPC_1 keeps original first-seen time");

        assertEquals(EPC_2, drained.get(1).epc(), "Order preserved EPC_2");
        assertEquals(Integer.valueOf(1), drained.get(1).antennaPort(), "EPC_2 keeps first port 1");
        assertEquals(T1, drained.get(1).seenAt(), "EPC_2 keeps original first-seen time");

        assertEquals(EPC_3, drained.get(2).epc(), "Order preserved EPC_3");
        assertEquals(null, drained.get(2).antennaPort(), "EPC_3 drained with null port");

        // Simulate EPC_3 already posted; now port 4 arrives after flush.
        assertEquals(false, session.offer(EPC_3, 4, T2, 100), "Post-flush read must be ignored");
        assertEquals(0, session.pending(), "Post-flush read must not re-queue");
        assertEquals(3L, session.unique(), "Unique count must remain 3");
        assertEquals(0, session.drain(10).size(), "Nothing new to drain after flush");

        System.out.println("PASS: pending port 0 upgrade works before flush and not after");
    }

    private static void testCoordinatorPortZeroUpgradeAndDedupeEndToEnd() throws Exception {
        clearProps();
        PrintStream originalOut = System.out;
        ByteArrayOutputStream capturedOut = new ByteArrayOutputStream();
        try (CaptureServer server = new CaptureServer()) {
            System.setProperty("MIDDLEWARE_BASE_URL", server.baseUrl());
            System.setProperty("READER_ID", READER_UUID);
            System.setProperty("SEND_READ_SOURCES", "true");
            System.setProperty("EPC_BATCH_SIZE", "200");
            System.setProperty("EPC_FLUSH_INTERVAL_MS", "60000");

            AgentConfig config = AgentConfig.load();
            StubTagReader reader = new StubTagReader();
            MiddlewareClient client = new MiddlewareClient(config);
            ScanCoordinator coordinator = new ScanCoordinator(config, config.primaryReader(), reader, client);

            System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
            try {
                ScanCoordinator.StartResult start = coordinator.start("sess-coord");
                assertEquals(ScanCoordinator.StartStatus.STARTED, start.status(), "Session must start");

                // EPC_1: port 0 then upgraded to port 2 before stop flush, then repeat on port 4.
                reader.emit(EPC_1, 0, T1);
                reader.emit(EPC_1, 2, T2);
                reader.emit(EPC_1, 4, T3);

                // EPC_2: port 3 first, then repeats on port 1 and port 2.
                reader.emit(EPC_2, 3, T1);
                reader.emit(EPC_2, 1, T2);
                reader.emit(EPC_2, 2, T3);

                // EPC_3: port 0 only -> stays null on flush.
                reader.emit(EPC_3, 0, T1);

                ScanCoordinator.Health healthBeforeStop = coordinator.health();
                assertEquals(3L, healthBeforeStop.unique(), "Dedupe must count 3 unique EPCs");
                assertEquals(3, healthBeforeStop.pending(), "3 pending before flush");

                // Stop flushes all pending entries to server.
                ScanCoordinator.StopResult stop = coordinator.stop("sess-coord");
                assertEquals(ScanCoordinator.StopStatus.STOPPED, stop.status(), "Session must stop");
                assertEquals(3L, stop.unique(), "Unique must be 3");
                assertEquals(3L, stop.sent(), "Sent must be 3");
                assertEquals(0, stop.pending(), "Pending must be 0");

                // Emit EPC_3 with port 4 after stop/flush -> ignored.
                reader.emit(EPC_3, 4, T2);
                coordinator.stopAll();
            } finally {
                System.setOut(originalOut);
            }

            assertEquals(1, server.bodies.size(), "Expected 1 flushed batch");
            String body = server.bodies.get(0);
            String expected = "{\"epcs\":[\"" + EPC_1 + "\",\"" + EPC_2 + "\",\"" + EPC_3 + "\"],"
                    + "\"reads\":["
                    + "{\"epc\":\"" + EPC_1 + "\",\"readerId\":\"" + READER_UUID + "\",\"antennaPort\":2,\"seenAt\":\"2026-11-26T04:15:02.123Z\"},"
                    + "{\"epc\":\"" + EPC_2 + "\",\"readerId\":\"" + READER_UUID + "\",\"antennaPort\":3,\"seenAt\":\"2026-11-26T04:15:02.123Z\"},"
                    + "{\"epc\":\"" + EPC_3 + "\",\"readerId\":\"" + READER_UUID + "\",\"antennaPort\":null,\"seenAt\":\"2026-11-26T04:15:02.123Z\"}"
                    + "]}";
            assertEquals(expected, body, "Coordinator flushed JSON mismatch");

            // Check once-per-new-EPC logging (3 unique EPCs across 7 emissions -> exactly 3 New EPC log lines).
            String logs = capturedOut.toString(StandardCharsets.UTF_8);
            int epc1Logs = countOccurrences(logs, "New EPC " + EPC_1);
            int epc2Logs = countOccurrences(logs, "New EPC " + EPC_2);
            int epc3Logs = countOccurrences(logs, "New EPC " + EPC_3);
            assertEquals(1, epc1Logs, "EPC_1 must be logged once, not on repeats");
            assertEquals(1, epc2Logs, "EPC_2 must be logged once, not on repeats");
            assertEquals(1, epc3Logs, "EPC_3 must be logged once, not on repeats");
            if (!logs.contains("readerId=" + READER_UUID) || !logs.contains("antennaPort=3")) {
                throw new AssertionError("New EPC logs must include readerId and antennaPort. Logs:\n" + logs);
            }
        } finally {
            System.setOut(originalOut);
            clearProps();
        }
        System.out.println("PASS: dedupe counts each EPC once, logs once per new EPC, upgrades port 0 before flush");
    }

    private static void testSimulatorEmitsPorts1To4() throws Exception {
        clearProps();
        try {
            System.setProperty("READER_MODE", "simulator");
            System.setProperty("SIMULATOR_TAG_COUNT", "5");
            System.setProperty("SIMULATOR_INTERVAL_MS", "15");
            System.setProperty("READER_ID", READER_UUID);

            AgentConfig config = AgentConfig.load();
            SimulatedTagReader simulator = new SimulatedTagReader(config.primaryReader());
            List<Integer> ports = Collections.synchronizedList(new ArrayList<>());
            List<Instant> times = Collections.synchronizedList(new ArrayList<>());
            CountDownLatch latch = new CountDownLatch(8);

            simulator.setListener((epc, antennaPort, seenAt) -> {
                if (ports.size() < 8) {
                    ports.add(antennaPort);
                    times.add(seenAt);
                    latch.countDown();
                }
            });

            try {
                assertEquals(true, simulator.startInventory(), "Simulator inventory must start");
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting for 8 simulated reads; got " + ports.size());
                }
            } finally {
                simulator.close();
            }

            assertEquals(List.of(1, 2, 3, 4, 1, 2, 3, 4), ports, "Simulator must cycle antenna ports 1..4");
            for (Instant t : times) {
                if (t == null) {
                    throw new AssertionError("Simulator must provide non-null UTC seenAt");
                }
            }
        } finally {
            clearProps();
        }
        System.out.println("PASS: simulator emits ports 1 to 4");
    }

    private static void testSimulatorEndToEndReadsPayloadHasPorts1To4() throws Exception {
        clearProps();
        try (CaptureServer server = new CaptureServer()) {
            System.setProperty("MIDDLEWARE_BASE_URL", server.baseUrl());
            System.setProperty("READER_MODE", "simulator");
            System.setProperty("SIMULATOR_TAG_COUNT", "5");
            System.setProperty("SIMULATOR_INTERVAL_MS", "20");
            System.setProperty("EPC_FLUSH_INTERVAL_MS", "100");
            System.setProperty("READER_ID", READER_UUID);
            System.setProperty("SEND_READ_SOURCES", "true");

            AgentConfig config = AgentConfig.load();
            SimulatedTagReader simulator = new SimulatedTagReader(config.primaryReader());
            MiddlewareClient client = new MiddlewareClient(config);
            ScanCoordinator coordinator = new ScanCoordinator(config, config.primaryReader(), simulator, client);
            coordinator.startBackgroundWork();

            try {
                coordinator.start("sess-sim-e2e");
                long deadline = System.currentTimeMillis() + 5000;
                while (coordinator.health().unique() < 5 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(25);
                }
                ScanCoordinator.StopResult stop = coordinator.stop("sess-sim-e2e");
                assertEquals(5L, stop.unique(), "Simulator should produce 5 unique tags");
                assertEquals(5L, stop.sent(), "All 5 unique tags must be sent");
            } finally {
                coordinator.stopAll();
                simulator.close();
            }

            String combinedBodies = String.join("\n", server.bodies);
            Set<Integer> observedPorts = new HashSet<>();
            for (int port = 1; port <= 4; port++) {
                if (combinedBodies.contains("\"antennaPort\":" + port)) {
                    observedPorts.add(port);
                }
            }
            assertEquals(Set.of(1, 2, 3, 4), observedPorts,
                    "Simulator E2E reads payload must contain antenna ports 1..4. Bodies:\n" + combinedBodies);
            if (!combinedBodies.contains("\"readerId\":\"" + READER_UUID + "\"")
                    || !combinedBodies.contains("\"reads\":[")) {
                throw new AssertionError("Missing readerId or reads array in E2E payload: " + combinedBodies);
            }
        } finally {
            clearProps();
        }
        System.out.println("PASS: simulator end-to-end reads payload contains ports 1 to 4");
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    private static void clearProps() {
        for (String key : List.of(
                "MIDDLEWARE_BASE_URL", "MIDDLEWARE_API_KEY", "READER_ID",
                "SEND_READ_SOURCES", "READER_MODE", "SIMULATOR_TAG_COUNT",
                "SIMULATOR_INTERVAL_MS", "EPC_BATCH_SIZE", "EPC_FLUSH_INTERVAL_MS"
        )) {
            System.clearProperty(key);
        }
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(message + " | expected=" + expected + " actual=" + actual);
        }
    }

    private static final class StubTagReader implements TagReader {
        private volatile EpcListener listener;
        private volatile boolean running;

        @Override
        public void setListener(EpcListener listener) {
            this.listener = listener;
        }

        @Override
        public boolean connect() {
            return true;
        }

        @Override
        public boolean startInventory() {
            running = true;
            return true;
        }

        @Override
        public void stopInventory() {
            running = false;
        }

        @Override
        public boolean isConnected() {
            return true;
        }

        @Override
        public boolean isInventoryRunning() {
            return running;
        }

        @Override
        public void close() {
            running = false;
        }

        @Override
        public String describe() {
            return "stub-reader";
        }

        void emit(String epc, int antennaPort, Instant seenAt) {
            EpcListener target = listener;
            if (target != null) {
                target.onEpc(epc, antennaPort, seenAt);
            }
        }
    }

    private static final class CaptureServer implements AutoCloseable {
        final HttpServer server;
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final List<byte[]> rawBodies = new CopyOnWriteArrayList<>();
        final List<String> apiKeys = new CopyOnWriteArrayList<>();
        final List<String> paths = new CopyOnWriteArrayList<>();
        final AtomicInteger nextStatus = new AtomicInteger(200);

        CaptureServer() throws Exception {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", exchange -> {
                byte[] raw = exchange.getRequestBody().readAllBytes();
                rawBodies.add(raw);
                bodies.add(new String(raw, StandardCharsets.UTF_8));
                apiKeys.add(exchange.getRequestHeaders().getFirst("x-api-key"));
                paths.add(exchange.getRequestURI().getPath());
                int status = nextStatus.getAndSet(200);
                byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, response.length);
                try (var out = exchange.getResponseBody()) {
                    out.write(response);
                }
            });
            this.server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
