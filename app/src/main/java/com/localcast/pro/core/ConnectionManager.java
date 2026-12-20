package com.localcast.pro.core;

import com.localcast.pro.utils.CodecUtils;
import com.localcast.pro.utils.Logger;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 连接管理器 - TCP连接管理 + 流式传输
 *
 * 架构（参考Scrcpy）：
 * - 接收端启动TCP Server，监听端口
 * - 发送端作为TCP Client连接
 * - TCP握手：JSON交换设备信息和编码参数
 * - 数据传输：同一个Socket上发送二进制帧
 */
public class ConnectionManager {

    private static final String TAG = "ConnectionManager";
    public static final int TCP_PORT = 8889;
    /** 协议版本 2：支持安全的双向 HEVC 协商与运行期编解码回退同步 */
    public static final int PROTOCOL_VERSION = 2;

    private static final long HEARTBEAT_INTERVAL_MS = 1000;
    private static final long HEARTBEAT_TIMEOUT_MS = 20000;
    private static final int MAX_HANDSHAKE_CHARS = 16 * 1024;
    private static final int LOW_LATENCY_SNDBUF = 256 * 1024;
    private static final int LOW_LATENCY_RCVBUF = 512 * 1024;

    public enum ConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    private DeviceInfo localDevice;
    private DeviceInfo remoteDevice;

    private ServerSocket serverSocket;
    private Socket dataSocket;
    private Thread acceptThread;
    private Thread connectThread;

    private StreamTransport streamTransport;

    private ScheduledExecutorService heartbeatExecutor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicLong lastHeartbeatReceived = new AtomicLong(0);
    private final AtomicLong estimatedLatencyMs = new AtomicLong(0);

    private volatile String negotiatedCodec = "avc";
    private int negotiatedWidth = 1920;
    private int negotiatedHeight = 1080;
    private int negotiatedBitrate = 6_500_000;
    private int negotiatedFps = 60;
    private int senderWidth = 0;
    private int senderHeight = 0;
    private int receiverMaxWidth = 3840;
    private int receiverMaxHeight = 2160;
    private int receiverMaxBlocksPerSec = 0;
    private int receiverAvcMaxWidth = 3840;
    private int receiverAvcMaxHeight = 2160;
    private int receiverAvcMaxBlocksPerSec = 0;
    private int requestedFps = 60;
    private String requestedResolution = "auto";
    private String requestedBitrate = "auto";
    private String requestedCodec = "auto";
    private volatile String localCodecPreference = "auto";
    private volatile String activeSessionCodecOverride = null;
    private int tcpPort = TCP_PORT;

    public interface CodecPreferenceProvider {
        String getCodecPreference();
    }

    private CodecPreferenceProvider localCodecPreferenceProvider;

    private final AtomicBoolean disconnecting = new AtomicBoolean(false);
    /** 客户端已连接或正在连接 */
    private final AtomicBoolean clientActive = new AtomicBoolean(false);
    /** TCP Server 正在监听 */
    private final AtomicBoolean serverRunning = new AtomicBoolean(false);
    /** 握手完成但尚未通知 listener（接收端 Surface 未就绪） */
    private volatile boolean pendingConnectedNotification = false;

    private OnConnectionStateListener stateListener;

    public interface OnConnectionStateListener {
        void onDeviceConnected(DeviceInfo remoteDevice);
        void onDeviceDisconnected(String reason);
    }

    public void init(DeviceInfo localDevice) {
        this.localDevice = localDevice;
        Logger.i(TAG, "ConnectionManager initialized, device: " + localDevice.getDeviceName());
    }

    // ==================== 服务端（接收端） ====================

    public void startAsServer() {
        if (serverRunning.get()) {
            Logger.w(TAG, "Server already running");
            return;
        }
        serverRunning.set(true);
        running.set(true);

        acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(tcpPort));
                Logger.i(TAG, "TCP server listening on port " + tcpPort);

                while (serverRunning.get()) {
                    try {
                        Socket client = serverSocket.accept();
                        Logger.i(TAG, "Client connected from " + client.getRemoteSocketAddress());
                        handleIncomingClient(client);
                    } catch (IOException e) {
                        if (serverRunning.get()) {
                            Logger.e(TAG, "Accept error", e);
                        }
                    }
                }
            } catch (IOException e) {
                Logger.e(TAG, "Server socket error", e);
                serverRunning.set(false);
                if (!clientActive.get()) {
                    running.set(false);
                }
            }
        }, "TcpAcceptThread");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleIncomingClient(Socket client) {
        try {
            // 新连接到来时先清理旧会话，避免首次失败后无法重连
            if (streamTransport != null || dataSocket != null) {
                Logger.i(TAG, "Closing previous client session for new connection");
                resetClientSession();
            }

            configureLowLatencySocket(client);
            client.setSoTimeout(10000);

            // 直接按字节读取原始 InputStream，避免 BufferedReader 预读吞掉后续二进制帧字节
            InputStream rawIn = client.getInputStream();
            PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true);

            String requestJson = readLimitedLine(rawIn);
            if (requestJson == null) { client.close(); return; }

            JSONObject request = new JSONObject(requestJson);
            if (!"CONNECT_REQUEST".equals(request.optString("command", ""))) {
                client.close(); return;
            }

            DeviceInfo senderInfo = DeviceInfo.fromJson(request.getJSONObject("deviceInfo"));
            this.remoteDevice = senderInfo;

            negotiateCodecParams(request);

            JSONObject response = new JSONObject();
            response.put("command", "CONNECT_RESPONSE");
            response.put("status", "OK");
            response.put("protocolVersion", PROTOCOL_VERSION);
            response.put("deviceInfo", localDevice.toJson());
            response.put("codec", negotiatedCodec);
            response.put("width", negotiatedWidth);
            response.put("height", negotiatedHeight);
            response.put("bitrate", negotiatedBitrate);
            response.put("fps", negotiatedFps);
            response.put("maxDecoderWidth", receiverMaxWidth);
            response.put("maxDecoderHeight", receiverMaxHeight);
            response.put("maxDecoderBlocksPerSec", receiverMaxBlocksPerSec);
            response.put("avcMaxDecoderWidth", receiverAvcMaxWidth);
            response.put("avcMaxDecoderHeight", receiverAvcMaxHeight);
            response.put("avcMaxDecoderBlocksPerSec", receiverAvcMaxBlocksPerSec);
            writer.println(response.toString());

            client.setSoTimeout(0);

            this.dataSocket = client;
            this.streamTransport = new StreamTransport();
            this.streamTransport.attach(client);
            disconnecting.set(false);

            Logger.i(TAG, "Handshake OK (server). Codec=" + negotiatedCodec +
                    " " + negotiatedWidth + "x" + negotiatedHeight);

            setState(ConnectionState.CONNECTED);
            notifyDeviceConnected();
        } catch (Exception e) {
            Logger.e(TAG, "Server handshake failed", e);
            try { client.close(); } catch (IOException ignored) {}
        }
    }

    private void notifyDeviceConnected() {
        if (stateListener != null) {
            pendingConnectedNotification = false;
            stateListener.onDeviceConnected(remoteDevice);
        } else {
            pendingConnectedNotification = true;
            Logger.i(TAG, "Connection ready, waiting for listener registration");
        }
    }

    // ==================== 客户端（发送端） ====================

    public void connectTo(String host) {
        if (clientActive.get()) {
            Logger.w(TAG, "Client connection already active");
            return;
        }
        clientActive.set(true);
        // A newly requested connection is a new failure-reporting session.
        // Keep the guard set after a transport error so the read and write
        // sides of the same broken socket cannot tear the cast down twice.
        disconnecting.set(false);
        running.set(true);
        setState(ConnectionState.CONNECTING);

        connectThread = new Thread(() -> {
            Exception lastError = null;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    if (attempt > 1) {
                        Logger.i(TAG, "Retry connect attempt " + attempt + "/3 to " + host);
                        Thread.sleep(800L * (attempt - 1));
                    }
                    if (connectOnce(host)) {
                        return;
                    }
                } catch (Exception e) {
                    lastError = e;
                    Logger.w(TAG, "Connect attempt " + attempt + " failed: " + e.getMessage());
                    clearSession(false);
                }
            }
            Logger.e(TAG, "Connection failed after retries", lastError);
            clientActive.set(false);
            if (!serverRunning.get()) {
                running.set(false);
            }
            setState(ConnectionState.DISCONNECTED);
            if (stateListener != null) {
                String msg = lastError != null ? lastError.getMessage() : "未知错误";
                stateListener.onDeviceDisconnected("连接失败: " + msg);
            }
        }, "TcpConnectThread");
        connectThread.setDaemon(true);
        connectThread.start();
    }

    private boolean connectOnce(String host) throws Exception {
        Socket socket = new Socket();
        boolean handshaked = false;
        try {
            socket.connect(new InetSocketAddress(host, tcpPort), 5000);
            configureLowLatencySocket(socket);
            socket.setSoTimeout(10000);

            // 直接按字节读取原始 InputStream，避免 BufferedReader 预读吞掉后续二进制帧字节
            InputStream rawIn = socket.getInputStream();
            PrintWriter writer = new PrintWriter(
                    new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);

            // 严格按发送端硬件编码能力上报支持列表（不混用解码能力），重连复用活跃会话时锁定当前编码格式
            String codecOverride = activeSessionCodecOverride;
            boolean canEncodeHevc = CodecUtils.isHevcEncoderSupported();
            String effectiveRequestedCodec = codecOverride != null ? codecOverride : requestedCodec;
            String supportedCodecs;
            if ("avc".equalsIgnoreCase(effectiveRequestedCodec) || !canEncodeHevc) {
                supportedCodecs = "avc";
            } else {
                supportedCodecs = "hevc,avc";
            }

            JSONObject request = new JSONObject();
            request.put("command", "CONNECT_REQUEST");
            request.put("protocolVersion", PROTOCOL_VERSION);
            request.put("deviceInfo", localDevice.toJson());
            request.put("supportedCodecs", supportedCodecs);
            request.put("requestedCodec", effectiveRequestedCodec);
            request.put("screenWidth", localDevice.getScreenWidth());
            request.put("screenHeight", localDevice.getScreenHeight());
            request.put("requestedFps", requestedFps);
            request.put("requestedResolution", requestedResolution);
            request.put("requestedBitrate", requestedBitrate);
            writer.println(request.toString());

            String responseJson = readLimitedLine(rawIn);
            if (responseJson == null) throw new IOException("No response");

            JSONObject response = new JSONObject(responseJson);
            if (!"OK".equals(response.optString("status", ""))) {
                throw new IOException("Rejected: " + response.optString("status"));
            }

            this.remoteDevice = DeviceInfo.fromJson(response.getJSONObject("deviceInfo"));
            this.negotiatedCodec = sanitizeCodecKey(response.optString("codec", "avc"));
            this.negotiatedWidth = response.optInt("width", localDevice.getScreenWidth());
            this.negotiatedHeight = response.optInt("height", localDevice.getScreenHeight());
            this.negotiatedBitrate = response.optInt("bitrate", 6_500_000);
            this.negotiatedFps = response.optInt("fps", 60);
            this.senderWidth = localDevice.getScreenWidth();
            this.senderHeight = localDevice.getScreenHeight();
            this.receiverMaxWidth = response.optInt("maxDecoderWidth", 3840);
            this.receiverMaxHeight = response.optInt("maxDecoderHeight", 2160);
            this.receiverMaxBlocksPerSec = response.optInt("maxDecoderBlocksPerSec", 0);
            this.receiverAvcMaxWidth = response.optInt("avcMaxDecoderWidth", receiverMaxWidth);
            this.receiverAvcMaxHeight = response.optInt("avcMaxDecoderHeight", receiverMaxHeight);
            this.receiverAvcMaxBlocksPerSec = response.optInt("avcMaxDecoderBlocksPerSec", receiverMaxBlocksPerSec);

            socket.setSoTimeout(0);

            this.dataSocket = socket;
            this.streamTransport = new StreamTransport();
            this.streamTransport.attach(socket);
            handshaked = true;
            disconnecting.set(false);

            Logger.i(TAG, "Handshake OK (client). Codec=" + negotiatedCodec +
                    " " + negotiatedWidth + "x" + negotiatedHeight);

            setState(ConnectionState.CONNECTED);
            notifyDeviceConnected();
            return true;
        } finally {
            if (!handshaked) {
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** Reject oversized or unterminated peer handshakes before parsing JSON (raw stream safe). */
    static String readLimitedLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int next;
        while ((next = in.read()) != -1) {
            if (next == '\n') {
                return buffer.toString(StandardCharsets.UTF_8.name());
            }
            if (buffer.size() >= MAX_HANDSHAKE_CHARS) {
                throw new IOException("Handshake too large");
            }
            if (next != '\r') {
                buffer.write(next);
            }
        }
        if (buffer.size() == 0) return null;
        throw new IOException("Unterminated handshake");
    }

    /** Reject oversized or unterminated peer handshakes before parsing JSON. */
    static String readLimitedLine(BufferedReader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        int next;
        while ((next = reader.read()) != -1) {
            if (next == '\n') return line.toString();
            if (line.length() >= MAX_HANDSHAKE_CHARS) {
                throw new IOException("Handshake too large");
            }
            if (next != '\r') line.append((char) next);
        }
        if (line.length() == 0) return null;
        throw new IOException("Unterminated handshake");
    }

    /** 仅清理客户端会话，接收端 TCP Server 继续监听以便重连 */
    public synchronized void resetClientSession() {
        clearSession(true);
    }

    private synchronized void clearSession(boolean clearClientActive) {
        if (heartbeatExecutor != null) {
            heartbeatExecutor.shutdownNow();
            heartbeatExecutor = null;
        }
        if (streamTransport != null) {
            streamTransport.close();
            streamTransport = null;
        }
        if (dataSocket != null) {
            try {
                dataSocket.close();
            } catch (IOException ignored) {}
            dataSocket = null;
        }
        remoteDevice = null;
        estimatedLatencyMs.set(0);
        pendingConnectedNotification = false;
        if (clearClientActive) {
            clientActive.set(false);
        }
        if (state == ConnectionState.CONNECTED || state == ConnectionState.CONNECTING) {
            setState(ConnectionState.DISCONNECTED);
        }
    }

    /**
     * Handle a broken stream without tearing down a receiver's listening
     * socket. This is the common path for Wi-Fi drops and sender restarts.
     */
    public void onTransportFailure(String reason) {
        if (!disconnecting.compareAndSet(false, true)) {
            Logger.i(TAG, "Ignoring duplicate transport failure: " + reason);
            return;
        }
        Logger.w(TAG, "Transport failure: " + reason);
        boolean keepServerListening = serverRunning.get();
        resetClientSession();
        running.set(keepServerListening);
        setState(ConnectionState.DISCONNECTED);
        if (stateListener != null) {
            stateListener.onDeviceDisconnected(reason);
        }
    }

    // ==================== 协商 ====================

    private void negotiateCodecParams(JSONObject request) {
        int peerProtocolVersion = request.optInt("protocolVersion", 1);
        String senderSupportedCodecs = request.optString("supportedCodecs", "avc");
        String senderRequestedCodec = request.optString("requestedCodec", "auto");
        String receiverPref = localCodecPreferenceProvider != null
                ? localCodecPreferenceProvider.getCodecPreference()
                : localCodecPreference;
        boolean receiverHevcOk = CodecUtils.isHevcDecoderSupported();

        negotiatedCodec = resolveNegotiatedCodec(
                peerProtocolVersion,
                senderSupportedCodecs,
                senderRequestedCodec,
                receiverPref,
                receiverHevcOk);

        // 始终查询 AVC 硬件解码上限，用于向发送端提供运行期 HEVC->AVC 回退时的分辨率保护基线
        int[] avcLimits = CodecUtils.getHardwareDecoderLimits(CodecUtils.MIME_AVC);
        if (avcLimits != null) {
            receiverAvcMaxWidth = Math.max(1280, avcLimits[0]);
            receiverAvcMaxHeight = Math.max(720, avcLimits[1]);
            receiverAvcMaxBlocksPerSec = Math.max(0, avcLimits[2]);
        } else {
            receiverAvcMaxWidth = 3840;
            receiverAvcMaxHeight = 2160;
            receiverAvcMaxBlocksPerSec = 0;
        }

        String negotiatedMime = "hevc".equals(negotiatedCodec)
                ? CodecUtils.MIME_HEVC : CodecUtils.MIME_AVC;
        int[] hwLimits = "hevc".equals(negotiatedCodec)
                ? CodecUtils.getHardwareDecoderLimits(CodecUtils.MIME_HEVC)
                : avcLimits;
        if (hwLimits != null) {
            receiverMaxWidth = Math.max(1280, hwLimits[0]);
            receiverMaxHeight = Math.max(720, hwLimits[1]);
            receiverMaxBlocksPerSec = Math.max(0, hwLimits[2]);
        } else {
            receiverMaxWidth = receiverAvcMaxWidth;
            receiverMaxHeight = receiverAvcMaxHeight;
            receiverMaxBlocksPerSec = receiverAvcMaxBlocksPerSec;
        }

        senderWidth = request.optInt("screenWidth", 1920);
        senderHeight = request.optInt("screenHeight", 1080);
        negotiatedFps = sanitizeFps(request.optInt("requestedFps", 60));
        String resolutionPref = request.optString("requestedResolution", "auto");
        int[] negotiatedSize = calculateNegotiatedSize(
                senderWidth, senderHeight,
                localDevice.getScreenWidth(), localDevice.getScreenHeight(),
                resolutionPref,
                receiverMaxWidth, receiverMaxHeight, receiverMaxBlocksPerSec, negotiatedFps);
        negotiatedWidth = negotiatedSize[0];
        negotiatedHeight = negotiatedSize[1];

        int defaultBitrate = CodecUtils.calculateRecommendedBitrate(
                negotiatedWidth, negotiatedHeight, negotiatedFps, negotiatedMime);
        String bitratePref = request.optString("requestedBitrate", "auto");
        negotiatedBitrate = resolveBitratePreference(bitratePref, defaultBitrate);

        Logger.i(TAG, "Negotiated: " + negotiatedCodec + " (proto=" + peerProtocolVersion
                + ", senderPref=" + senderRequestedCodec + ", receiverPref=" + receiverPref + ") "
                + negotiatedWidth + "x" + negotiatedHeight + "@" + negotiatedFps + "fps "
                + (negotiatedBitrate / 1000) + "kbps (sender=" + senderWidth + "x" + senderHeight
                + ", hwMax=" + receiverMaxWidth + "x" + receiverMaxHeight
                + ", mb/s=" + receiverMaxBlocksPerSec + ")");
    }

    /**
     * 双向编解码协商：
     * 1. 仅对协议版本 >= 2（具备双向运行期降级同步能力）的发送端开放 HEVC，兼容旧版本零黑屏；
     * 2. 任意一端锁定 avc 时强制回退 H.264；
     * 3. 双端均支持硬件 HEVC 时优先 H.265，避开部分电视盒子老 H.264 驱动缺陷并显著降低码率。
     */
    static String resolveNegotiatedCodec(int peerProtocolVersion,
                                         String senderSupportedCodecs,
                                         String senderRequestedCodec,
                                         String receiverLocalCodecPref,
                                         boolean receiverHevcDecoderSupported) {
        if (peerProtocolVersion < PROTOCOL_VERSION) {
            return "avc";
        }
        if ("avc".equalsIgnoreCase(senderRequestedCodec)
                || "avc".equalsIgnoreCase(receiverLocalCodecPref)) {
            return "avc";
        }
        boolean senderSupportsHevc = false;
        if (senderSupportedCodecs != null) {
            for (String token : senderSupportedCodecs.split(",")) {
                if ("hevc".equalsIgnoreCase(token.trim())) {
                    senderSupportsHevc = true;
                    break;
                }
            }
        }
        return (senderSupportsHevc && receiverHevcDecoderSupported) ? "hevc" : "avc";
    }

    private static String sanitizeCodecKey(String codec) {
        return "hevc".equalsIgnoreCase(codec) ? "hevc" : "avc";
    }

    /**
     * 等比计算协商分辨率（兼容旧 5 参签名）。
     */
    static int[] calculateNegotiatedSize(int senderW, int senderH,
                                         int receiverW, int receiverH,
                                         String resolutionPref) {
        return calculateNegotiatedSize(senderW, senderH, receiverW, receiverH,
                resolutionPref, 3840, 2160, 0, 60);
    }

    /**
     * 等比计算协商分辨率（方向无关，不误压竖屏设备，并受接收端硬件解码上限与宏块吞吐约束）。
     */
    static int[] calculateNegotiatedSize(int senderW, int senderH,
                                         int receiverW, int receiverH,
                                         String resolutionPref,
                                         int maxDecoderW, int maxDecoderH,
                                         int maxDecoderBlocksPerSec, int targetFps) {
        int safeSenderW = senderW > 0 ? senderW : 1920;
        int safeSenderH = senderH > 0 ? senderH : 1080;
        int safeRecvW = receiverW > 0 ? receiverW : 1920;
        int safeRecvH = receiverH > 0 ? receiverH : 1080;

        int hwMaxW = maxDecoderW > 0 ? maxDecoderW : 3840;
        int hwMaxH = maxDecoderH > 0 ? maxDecoderH : 2160;
        double scaleToHwAxes = Math.min(1.0,
                Math.min((double) hwMaxW / safeSenderW, (double) hwMaxH / safeSenderH));

        int recvLong = Math.max(safeRecvW, safeRecvH);
        int recvShort = Math.min(safeRecvW, safeRecvH);
        int senderLong = Math.max(safeSenderW, safeSenderH);
        int senderShort = Math.min(safeSenderW, safeSenderH);

        int maxLongEdge;
        int maxShortEdge;
        String pref = resolutionPref != null ? resolutionPref : "auto";
        switch (pref) {
            case "360p":
                maxLongEdge = 640; maxShortEdge = 360; break;
            case "720p":
                maxLongEdge = 1280; maxShortEdge = 720; break;
            case "1080p":
                maxLongEdge = 1920; maxShortEdge = 1080; break;
            case "1440p":
                maxLongEdge = 2560; maxShortEdge = 1440; break;
            case "4k":
                maxLongEdge = 3840; maxShortEdge = 2160; break;
            case "native":
                maxLongEdge = senderLong; maxShortEdge = senderShort; break;
            case "auto":
            default:
                // 方向无关匹配接收端物理显示长短边：避免竖屏手机被横屏 1920x1080 压成 496x1080，
                // 同时避免在 1080p 电视上默认超采样越过 1920x1088 像素阈值触发盒子 4K 多 Slice 硬解卡顿；
                // 4K 电视下 recvLong=3840 自动解锁最高清晰度，或可通过设置选 "原生分辨率"
                maxLongEdge = recvLong;
                maxShortEdge = recvShort;
                break;
        }

        double scaleToPref = Math.min(1.0,
                Math.min((double) maxLongEdge / senderLong, (double) maxShortEdge / senderShort));
        double scale = Math.min(scaleToHwAxes, scaleToPref);

        // 若接收端上报了硬件宏块吞吐上限（如 972,000 mb/s），确保目标帧率下不超出解码器实时上限
        if (maxDecoderBlocksPerSec > 0 && targetFps > 0) {
            double maxMbPerFrame = (maxDecoderBlocksPerSec / (double) targetFps) * 0.92;
            double currentMbs = ((safeSenderW * scale + 15.0) / 16.0)
                    * ((safeSenderH * scale + 15.0) / 16.0);
            if (currentMbs > maxMbPerFrame && maxMbPerFrame > 0) {
                scale *= Math.sqrt(maxMbPerFrame / currentMbs);
            }
        }

        int width = Math.max(240, (int) Math.round(safeSenderW * scale));
        int height = Math.max(240, (int) Math.round(safeSenderH * scale));
        // 宽度按 16 字节对齐（匹配 H.264 宏块与电视硬件解码器 stride），高度按偶数对齐
        width = Math.max(240, (width / 16) * 16);
        height = (height % 2 == 0) ? height : height - 1;
        return new int[]{width, height};
    }

    private static void configureLowLatencySocket(Socket socket) {
        try { socket.setTcpNoDelay(true); } catch (Exception ignored) {}
        try { socket.setSendBufferSize(LOW_LATENCY_SNDBUF); } catch (Exception ignored) {}
        try { socket.setReceiveBufferSize(LOW_LATENCY_RCVBUF); } catch (Exception ignored) {}
        try {
            // DSCP EF (0xB8) 提示路由器/Wi-Fi WMM 走低延迟实时视频/语音队列
            socket.setTrafficClass(0xB8);
        } catch (Exception e) {
            try { socket.setTrafficClass(0x10); } catch (Exception ignored) {}
        }
    }

    static int resolveBitratePreference(String bitratePref, int recommendedBitrate) {
        if (bitratePref == null || "auto".equals(bitratePref)) {
            return recommendedBitrate;
        }
        switch (bitratePref) {
            case "low":     return 1_500_000;
            case "medium":  return 4_000_000;
            case "high":    return 10_000_000;
            case "extreme": return 20_000_000;
            default:        return recommendedBitrate;
        }
    }

    // ==================== 心跳 ====================

    public void startHeartbeat() {
        lastHeartbeatReceived.set(System.currentTimeMillis());
        if (heartbeatExecutor != null) heartbeatExecutor.shutdownNow();

        heartbeatExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HeartbeatThread");
            t.setDaemon(true);
            return t;
        });

        heartbeatExecutor.scheduleWithFixedDelay(() -> {
            if (!running.get() || streamTransport == null) return;

            // 先检查超时（在发送之前，避免send阻塞导致误判）
            long elapsed = System.currentTimeMillis() - lastHeartbeatReceived.get();
            if (elapsed > HEARTBEAT_TIMEOUT_MS) {
                Logger.w(TAG, "Heartbeat timeout: " + elapsed + "ms");
                onTransportFailure("心跳超时");
                return;
            }

            // 发送心跳（使用safe方法，失败不关闭传输层）
            streamTransport.sendHeartbeatSafe();
        }, HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public void updateHeartbeat() {
        lastHeartbeatReceived.set(System.currentTimeMillis());
    }

    /** 处理心跳 PING/PONG，实时估算单向网络延迟（RTT/2） */
    public void handleHeartbeatFrame(long timestampNanos, byte flags) {
        updateHeartbeat();
        StreamTransport transport = this.streamTransport;
        if ((flags & StreamTransport.FLAG_HEARTBEAT_ACK) != 0) {
            long rttNs = System.nanoTime() - timestampNanos;
            if (rttNs >= 0 && rttNs < 10_000_000_000L) {
                long oneWayMs = Math.max(1L, Math.round(rttNs / 2_000_000.0));
                long prev = estimatedLatencyMs.get();
                long smoothed = (prev <= 0) ? oneWayMs : Math.round(prev * 0.6 + oneWayMs * 0.4);
                estimatedLatencyMs.set(Math.max(1L, smoothed));
            }
        } else if (transport != null && transport.isRunning()) {
            transport.sendHeartbeatSafe(timestampNanos, StreamTransport.FLAG_HEARTBEAT_ACK);
        }
    }

    public long getEstimatedLatencyMs() {
        return estimatedLatencyMs.get();
    }

    // ==================== 断开 ====================

    public void disconnectSilently() {
        if (!disconnecting.compareAndSet(false, true)) return;
        try { doDisconnect(); } finally { disconnecting.set(false); }
    }

    public void disconnect(String reason) {
        if (!disconnecting.compareAndSet(false, true)) return;
        try {
            doDisconnect();
            if (stateListener != null) stateListener.onDeviceDisconnected(reason);
        } finally { disconnecting.set(false); }
    }

    private void doDisconnect() {
        // A full stop ends the sender session. Leaving clientActive set here
        // causes every later manual connection to be silently rejected.
        clearSession(true);
        serverRunning.set(false);
        running.set(false);
        pendingConnectedNotification = false;
        setState(ConnectionState.DISCONNECTED);

        if (acceptThread != null) {
            acceptThread.interrupt();
            acceptThread = null;
        }
        try {
            if (serverSocket != null && !serverSocket.isClosed()) serverSocket.close();
        } catch (IOException ignored) {}
        serverSocket = null;
        Logger.i(TAG, "Disconnected (server stopped)");
    }

    public void release() {
        disconnectSilently();
        remoteDevice = null;
    }

    // ==================== 状态 ====================

    private void setState(ConnectionState s) {
        if (state != s) { state = s; Logger.i(TAG, "State: " + s); }
    }

    // ==================== Getters ====================

    public ConnectionState getState() { return state; }
    public DeviceInfo getRemoteDevice() { return remoteDevice; }
    public StreamTransport getStreamTransport() { return streamTransport; }
    public String getNegotiatedCodec() { return negotiatedCodec; }
    public String getNegotiatedMimeType() {
        return "hevc".equalsIgnoreCase(negotiatedCodec) ? CodecUtils.MIME_HEVC : CodecUtils.MIME_AVC;
    }
    public void setNegotiatedCodec(String codec) {
        this.negotiatedCodec = sanitizeCodecKey(codec);
    }
    public int getNegotiatedWidth() { return negotiatedWidth; }
    public int getNegotiatedHeight() { return negotiatedHeight; }
    public int getNegotiatedBitrate() { return negotiatedBitrate; }
    public int getNegotiatedFps() { return negotiatedFps; }
    public int getSenderWidth() { return senderWidth; }
    public int getSenderHeight() { return senderHeight; }
    public String getRequestedResolution() { return requestedResolution; }
    public String getRequestedBitrate() { return requestedBitrate; }
    public String getRequestedCodec() { return requestedCodec; }
    public int getReceiverMaxWidth() { return receiverMaxWidth; }
    public int getReceiverMaxHeight() { return receiverMaxHeight; }
    public int getReceiverMaxBlocksPerSec() { return receiverMaxBlocksPerSec; }
    public int getReceiverAvcMaxWidth() { return receiverAvcMaxWidth; }
    public int getReceiverAvcMaxHeight() { return receiverAvcMaxHeight; }
    public int getReceiverAvcMaxBlocksPerSec() { return receiverAvcMaxBlocksPerSec; }
    public void setSenderDimensions(int w, int h) {
        if (w > 0 && h > 0) {
            this.senderWidth = w;
            this.senderHeight = h;
        }
    }
    public void setNegotiatedDimensions(int w, int h) {
        if (w > 0 && h > 0) {
            this.negotiatedWidth = w;
            this.negotiatedHeight = h;
        }
    }
    public void setRequestedFps(int fps) { requestedFps = sanitizeFps(fps); }
    public void setNegotiatedFps(int fps) { negotiatedFps = sanitizeFps(fps); }
    public void setRequestedResolution(String res) {
        requestedResolution = (res != null && !res.isEmpty()) ? res : "auto";
    }
    public void setRequestedBitrate(String br) {
        requestedBitrate = (br != null && !br.isEmpty()) ? br : "auto";
    }
    public void setRequestedCodec(String codec) {
        requestedCodec = (codec != null && !codec.isEmpty()) ? codec : "auto";
    }
    public void setLocalCodecPreference(String codec) {
        localCodecPreference = (codec != null && !codec.isEmpty()) ? codec : "auto";
    }
    public void setLocalCodecPreferenceProvider(CodecPreferenceProvider provider) {
        this.localCodecPreferenceProvider = provider;
    }
    public void setActiveSessionCodecOverride(String codec) {
        this.activeSessionCodecOverride = (codec != null && !codec.isEmpty()) ? sanitizeCodecKey(codec) : null;
    }
    public int getTcpPort() { return tcpPort; }
    public void setTcpPort(int port) {
        if (port >= 1024 && port <= 65535) {
            this.tcpPort = port;
        }
    }

    private static int sanitizeFps(int fps) {
        return fps >= 120 ? 120 : (fps >= 60 ? 60 : 30);
    }
    public void setOnConnectionStateListener(OnConnectionStateListener l) {
        this.stateListener = l;
        if (l != null && pendingConnectedNotification
                && state == ConnectionState.CONNECTED && remoteDevice != null) {
            pendingConnectedNotification = false;
            l.onDeviceConnected(remoteDevice);
        }
    }

    public boolean isServerRunning() { return serverRunning.get(); }
}
