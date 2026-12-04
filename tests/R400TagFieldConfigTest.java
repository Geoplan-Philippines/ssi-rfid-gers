package com.geoplan.rfid.agent.reader;

import JavaAPI.Core.IHostMessage;
import JavaAPI.Entities.ConnectResponse;
import JavaAPI.Entities.RxdTagData;
import JavaAPI.Protocol.VRP.Msg6CTagFieldConfig;
import JavaAPI.Protocol.VRP.MsgAntennaConfig;
import JavaAPI.Protocol.VRP.MsgTagInventory;
import JavaAPI.Protocol.VRP.Reader;

import com.geoplan.rfid.agent.config.AgentConfig;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies R400TagReader sends Msg6CTagFieldConfig(true, true) after connect,
 * does not stop scanning when Msg6CTagFieldConfig fails or throws, and forwards
 * unsigned antenna ports from RxdTagData.getAntenna().
 */
public final class R400TagFieldConfigTest {

    public static void main(String[] args) {
        testTagFieldConfigSentOnConnect();
        testTagFieldConfigFailureDoesNotStopScanning();
        testTagFieldConfigExceptionDoesNotStopScanning();
        testInventoryCallbackForwardsAntennaPort();
        System.out.println("ALL R400TagFieldConfigTest PASSED");
    }

    private static AgentConfig.ReaderConfig testReaderConfig() {
        return new AgentConfig.ReaderConfig(
                1,
                "3f6c2a10-8b1e-4c55-9d2a-7e4b1f0c9a21",
                "127.0.0.1",
                9090,
                "Device1",
                false,
                5,
                500,
                0,
                5000,
                "1,2",
                15000
        );
    }

    private static void testTagFieldConfigSentOnConnect() {
        FakeReader fake = new FakeReader(SendBehavior.SUCCEED);
        R400TagReader reader = new R400TagReader(testReaderConfig(), () -> fake);

        assertTrue(reader.connect(), "connect() must succeed");

        Msg6CTagFieldConfig fieldConfig = null;
        boolean sawAntennaConfig = false;
        for (IHostMessage msg : fake.sentMessages) {
            if (msg instanceof MsgAntennaConfig) {
                sawAntennaConfig = true;
            } else if (msg instanceof Msg6CTagFieldConfig cfg) {
                fieldConfig = cfg;
            }
        }

        assertTrue(sawAntennaConfig, "MsgAntennaConfig must be sent on connect");
        assertTrue(fieldConfig != null, "Msg6CTagFieldConfig must be sent on connect");

        Msg6CTagFieldConfig.ReceivedInfo info = fieldConfig.getReceivedMessage();
        assertTrue(info != null, "Msg6CTagFieldConfig msgBody must be initialized");
        assertTrue(info.getIsEnableAntenna(), "Msg6CTagFieldConfig must enable antenna");
        assertTrue(info.getIsEnableRSSI(), "Msg6CTagFieldConfig must enable RSSI");

        reader.close();
        System.out.println("PASS: Msg6CTagFieldConfig(true, true) is sent on connect");
    }

    private static void testTagFieldConfigFailureDoesNotStopScanning() {
        FakeReader fake = new FakeReader(SendBehavior.FAIL_TAG_FIELD);
        R400TagReader reader = new R400TagReader(testReaderConfig(), () -> fake);

        assertTrue(reader.connect(), "connect() must succeed even when Msg6CTagFieldConfig returns false");
        assertTrue(reader.startInventory(), "startInventory() must still succeed after tag field config failure");
        assertTrue(fake.sentMessages.stream().anyMatch(m -> m instanceof Msg6CTagFieldConfig),
                "Msg6CTagFieldConfig must have been attempted");
        assertTrue(fake.sentMessages.stream().anyMatch(m -> m instanceof MsgTagInventory),
                "MsgTagInventory must still be sent");

        reader.close();
        System.out.println("PASS: Msg6CTagFieldConfig failure does not stop scanning");
    }

    private static void testTagFieldConfigExceptionDoesNotStopScanning() {
        FakeReader fake = new FakeReader(SendBehavior.THROW_TAG_FIELD);
        R400TagReader reader = new R400TagReader(testReaderConfig(), () -> fake);

        assertTrue(reader.connect(), "connect() must succeed even when Msg6CTagFieldConfig throws");
        assertTrue(reader.startInventory(), "startInventory() must still succeed after tag field config exception");
        assertTrue(fake.sentMessages.stream().anyMatch(m -> m instanceof MsgTagInventory),
                "MsgTagInventory must still be sent");

        reader.close();
        System.out.println("PASS: Msg6CTagFieldConfig exception does not stop scanning");
    }

    private static void testInventoryCallbackForwardsAntennaPort() {
        FakeReader fake = new FakeReader(SendBehavior.SUCCEED);
        R400TagReader reader = new R400TagReader(testReaderConfig(), () -> fake);

        AtomicReference<String> receivedEpc = new AtomicReference<>();
        AtomicReference<Integer> receivedPort = new AtomicReference<>();
        AtomicReference<Instant> receivedSeenAt = new AtomicReference<>();

        reader.setListener((epc, port, seenAt) -> {
            receivedEpc.set(epc);
            receivedPort.set(port);
            receivedSeenAt.set(seenAt);
        });

        RxdTagData tagWithPort = new RxdTagData();
        tagWithPort.setEPC(new byte[]{(byte) 0xE2, (byte) 0x80, 0x11, 0x70});
        tagWithPort.setAntenna((byte) 3);
        reader.Reader_OnInventoryReceived(fake, tagWithPort);

        assertTrue("E2801170".equals(receivedEpc.get()), "Expected EPC E2801170, got " + receivedEpc.get());
        assertTrue(Integer.valueOf(3).equals(receivedPort.get()), "Expected port 3, got " + receivedPort.get());
        assertTrue(receivedSeenAt.get() != null, "Expected non-null seenAt");

        RxdTagData tagWithPortZero = new RxdTagData();
        tagWithPortZero.setEPC(new byte[]{(byte) 0xE2, (byte) 0x80, 0x11, 0x71});
        tagWithPortZero.setAntenna((byte) 0);
        reader.Reader_OnInventoryReceived(fake, tagWithPortZero);

        assertTrue("E2801171".equals(receivedEpc.get()), "Expected EPC E2801171, got " + receivedEpc.get());
        assertTrue(Integer.valueOf(0).equals(receivedPort.get()), "Expected port 0, got " + receivedPort.get());

        System.out.println("PASS: Reader_OnInventoryReceived forwards normalized EPC, antennaPort and seenAt");
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private enum SendBehavior {
        SUCCEED,
        FAIL_TAG_FIELD,
        THROW_TAG_FIELD
    }

    private static final class FakeReader extends Reader {
        final List<IHostMessage> sentMessages = new ArrayList<>();
        private final SendBehavior behavior;
        private boolean connected;

        FakeReader(SendBehavior behavior) {
            super("Device1", null);
            this.behavior = behavior;
        }

        @Override
        public ConnectResponse Connect() {
            connected = true;
            ConnectResponse response = new ConnectResponse();
            response.IsSucessed = true;
            return response;
        }

        @Override
        public Boolean getIsConnected() {
            return connected;
        }

        @Override
        public String getModelNumber() {
            return "R400-TEST";
        }

        @Override
        public String getSoftwareVersion() {
            return "1.0.0-test";
        }

        @Override
        public boolean Send(IHostMessage message) {
            sentMessages.add(message);
            if (message instanceof Msg6CTagFieldConfig) {
                if (behavior == SendBehavior.FAIL_TAG_FIELD) {
                    return false;
                }
                if (behavior == SendBehavior.THROW_TAG_FIELD) {
                    throw new RuntimeException("simulated SDK failure");
                }
            }
            return true;
        }

        @Override
        public void Disconnect() {
            connected = false;
        }

        @Override
        @SuppressWarnings("deprecation")
        protected void finalize() {
            // Avoid AbstractReader.finalize() dereferencing null iComm in test subclass.
        }
    }
}
