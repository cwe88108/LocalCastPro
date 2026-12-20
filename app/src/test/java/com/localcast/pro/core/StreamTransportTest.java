package com.localcast.pro.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class StreamTransportTest {

    @Test
    public void sendsAndReceivesVideoFrameWithOffsetAndFlags() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            CountDownLatch receivedLatch = new CountDownLatch(1);
            AtomicReference<Byte> gotType = new AtomicReference<>();
            AtomicReference<Long> gotPts = new AtomicReference<>();
            AtomicReference<Byte> gotFlags = new AtomicReference<>();
            AtomicReference<byte[]> gotData = new AtomicReference<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    StreamTransport rx = new StreamTransport();
                    rx.attach(client);
                    rx.setOnFrameReceivedListener((type, timestamp, flags, data, length) -> {
                        if (type == StreamTransport.TYPE_VIDEO) {
                            gotType.set(type);
                            gotPts.set(timestamp);
                            gotFlags.set(flags);
                            byte[] copy = new byte[length];
                            System.arraycopy(data, 0, copy, 0, length);
                            gotData.set(copy);
                            receivedLatch.countDown();
                            rx.close();
                        }
                    });
                    rx.startReading();
                    receivedLatch.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            serverThread.start();

            try (Socket txSocket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                StreamTransport tx = new StreamTransport();
                tx.attach(txSocket);
                byte[] paddedPayload = new byte[]{99, 0, 0, 0, 1, 0x65, 88};
                boolean ok = tx.sendFrame(
                        StreamTransport.TYPE_VIDEO,
                        123456789L,
                        (byte) (StreamTransport.FLAG_KEYFRAME | StreamTransport.FLAG_CONFIG),
                        paddedPayload,
                        1,
                        5);
                assertTrue(ok);
                assertTrue(receivedLatch.await(3, TimeUnit.SECONDS));
                tx.close();
            }

            assertEquals(Byte.valueOf(StreamTransport.TYPE_VIDEO), gotType.get());
            assertEquals(Long.valueOf(123456789L), gotPts.get());
            assertEquals(Byte.valueOf((byte) (StreamTransport.FLAG_KEYFRAME | StreamTransport.FLAG_CONFIG)),
                    gotFlags.get());
            assertArrayEquals(new byte[]{0, 0, 0, 1, 0x65}, gotData.get());
        }
    }

    @Test
    public void notifiesErrorOnOversizedFrameLength() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            CountDownLatch errorLatch = new CountDownLatch(1);
            AtomicReference<String> errorMsg = new AtomicReference<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    StreamTransport rx = new StreamTransport();
                    rx.attach(client);
                    rx.setOnErrorListener(err -> {
                        errorMsg.set(err);
                        errorLatch.countDown();
                    });
                    rx.startReading();
                    errorLatch.await(3, TimeUnit.SECONDS);
                    rx.close();
                } catch (Exception ignored) {}
            });
            serverThread.start();

            try (Socket txSocket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                StreamTransport tx = new StreamTransport();
                tx.attach(txSocket);
                // 伪造超过 10MB 的帧头长度，触发非法长度保护
                java.io.DataOutputStream dos = new java.io.DataOutputStream(txSocket.getOutputStream());
                dos.writeByte(StreamTransport.TYPE_VIDEO);
                dos.writeLong(1L);
                dos.writeByte(StreamTransport.FLAG_NONE);
                dos.writeInt(50 * 1024 * 1024);
                dos.flush();

                assertTrue(errorLatch.await(3, TimeUnit.SECONDS));
                assertTrue(errorMsg.get() != null && errorMsg.get().contains("无效帧长度"));
                tx.close();
            }
        }
    }

    @Test
    public void roundTripsHeartbeatPingAndAckPreservingTimestamp() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            CountDownLatch ackLatch = new CountDownLatch(1);
            AtomicReference<Long> ackTs = new AtomicReference<>();
            AtomicReference<Byte> ackFlags = new AtomicReference<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    StreamTransport rx = new StreamTransport();
                    rx.attach(client);
                    rx.setOnFrameReceivedListener((type, timestamp, flags, data, length) -> {
                        if (type == StreamTransport.TYPE_HEARTBEAT
                                && (flags & StreamTransport.FLAG_HEARTBEAT_ACK) == 0) {
                            rx.sendHeartbeatSafe(timestamp, StreamTransport.FLAG_HEARTBEAT_ACK);
                        }
                    });
                    rx.startReading();
                    ackLatch.await(3, TimeUnit.SECONDS);
                    rx.close();
                } catch (Exception ignored) {}
            });
            serverThread.start();

            try (Socket txSocket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                StreamTransport tx = new StreamTransport();
                tx.attach(txSocket);
                tx.setOnFrameReceivedListener((type, timestamp, flags, data, length) -> {
                    if (type == StreamTransport.TYPE_HEARTBEAT
                            && (flags & StreamTransport.FLAG_HEARTBEAT_ACK) != 0) {
                        ackTs.set(timestamp);
                        ackFlags.set(flags);
                        ackLatch.countDown();
                    }
                });
                tx.startReading();

                long sentTs = 9876543210123L;
                assertTrue(tx.sendHeartbeatSafe(sentTs, StreamTransport.FLAG_NONE));
                assertTrue(ackLatch.await(3, TimeUnit.SECONDS));
                assertEquals(Long.valueOf(sentTs), ackTs.get());
                assertEquals(Byte.valueOf(StreamTransport.FLAG_HEARTBEAT_ACK), ackFlags.get());
                tx.close();
            }
        }
    }

    @Test
    public void sendsAsyncVideoFrameNonBlocking() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            CountDownLatch receivedLatch = new CountDownLatch(1);
            AtomicReference<byte[]> gotData = new AtomicReference<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    StreamTransport rx = new StreamTransport();
                    rx.attach(client);
                    rx.setOnFrameReceivedListener((type, timestamp, flags, data, length) -> {
                        if (type == StreamTransport.TYPE_VIDEO) {
                            byte[] copy = new byte[length];
                            System.arraycopy(data, 0, copy, 0, length);
                            gotData.set(copy);
                            receivedLatch.countDown();
                            rx.close();
                        }
                    });
                    rx.startReading();
                    receivedLatch.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            serverThread.start();

            try (Socket txSocket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                StreamTransport tx = new StreamTransport();
                tx.attach(txSocket);
                byte[] payload = new byte[]{0, 0, 0, 1, 0x67, 0x42};
                assertTrue(tx.sendVideoFrameAsync(
                        123456L, StreamTransport.FLAG_CONFIG, payload, 0, payload.length, null));
                assertTrue(receivedLatch.await(3, TimeUnit.SECONDS));
                assertArrayEquals(payload, gotData.get());
                tx.close();
            }
        }
    }

    @Test
    public void clearPendingVideoFramesKeepsControlAndSubsequentFramesIntact() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            int port = server.getLocalPort();
            CountDownLatch controlLatch = new CountDownLatch(1);
            AtomicReference<byte[]> gotControl = new AtomicReference<>();

            Thread serverThread = new Thread(() -> {
                try (Socket client = server.accept()) {
                    StreamTransport rx = new StreamTransport();
                    rx.attach(client);
                    rx.setOnFrameReceivedListener((type, timestamp, flags, data, length) -> {
                        if (type == StreamTransport.TYPE_CONTROL) {
                            byte[] copy = new byte[length];
                            System.arraycopy(data, 0, copy, 0, length);
                            gotControl.set(copy);
                            controlLatch.countDown();
                            rx.close();
                        }
                    });
                    rx.startReading();
                    controlLatch.await(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {}
            });
            serverThread.start();

            try (Socket txSocket = new Socket(InetAddress.getLoopbackAddress(), port)) {
                StreamTransport tx = new StreamTransport();
                tx.attach(txSocket);
                tx.clearPendingVideoFrames();
                byte[] cmd = new byte[]{StreamTransport.COMMAND_CODEC_FALLBACK_AVC};
                assertTrue(tx.sendFrame(StreamTransport.TYPE_CONTROL, 1L,
                        StreamTransport.FLAG_NONE, cmd, cmd.length));
                assertTrue(controlLatch.await(3, TimeUnit.SECONDS));
                assertArrayEquals(cmd, gotControl.get());
                tx.close();
            }
        }
    }
}
