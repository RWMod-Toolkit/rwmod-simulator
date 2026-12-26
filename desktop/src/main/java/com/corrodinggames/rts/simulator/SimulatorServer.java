package com.corrodinggames.rts.simulator;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SimulatorServer implements AutoCloseable {
    @FunctionalInterface
    public interface RequestHandler {
        JsonElement handle(String type, JsonElement payload) throws SimulatorException;
    }

    private final String sessionId;
    private final String token;
    private final String engineBuildHash;
    private final RequestHandler handler;
    private final ServerSocket serverSocket;
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Phaser stopReplies = new Phaser(1);
    private Thread acceptThread;

    public SimulatorServer(String sessionId, String token, String engineBuildHash, RequestHandler handler)
            throws IOException {
        this.sessionId = sessionId;
        this.token = token;
        this.engineBuildHash = engineBuildHash;
        this.handler = handler;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(false);
        this.serverSocket.bind(new InetSocketAddress("127.0.0.1", 0), 16);
    }

    public int port() {
        return this.serverSocket.getLocalPort();
    }

    public synchronized void start() {
        if (this.acceptThread != null) {
            return;
        }
        this.acceptThread = new Thread(this::acceptLoop, "SimulatorAccept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    private void acceptLoop() {
        while (!this.closed.get()) {
            try {
                Socket socket = this.serverSocket.accept();
                this.clients.add(socket);
                Thread clientThread = new Thread(() -> handleClient(socket), "SimulatorClient-" + socket.getPort());
                clientThread.setDaemon(true);
                clientThread.start();
            } catch (SocketException e) {
                if (!this.closed.get()) {
                    e.printStackTrace();
                }
                return;
            } catch (IOException e2) {
                if (!this.closed.get()) {
                    e2.printStackTrace();
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try (socket) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(30_000);
            JsonObject handshake = SimulatorProtocol.readObject(socket.getInputStream());
            if (handshake == null) {
                return;
            }
            String handshakeId = requestId(handshake);
            boolean stepStatus, liveStatus, eventStatus;
            try {
                validateRequest(handshake);
                JsonObject features = validateHandshake(handshake);
                stepStatus = feature(features, "stepStatus");
                liveStatus = feature(features, "liveStatus");
                eventStatus = feature(features, "eventStatus") && this.handler instanceof SimulatorRuntime;
                JsonObject result = handshakeResult();
                if (eventStatus) result.addProperty("eventStatus", true);
                SimulatorProtocol.writeObject(socket.getOutputStream(), SimulatorProtocol.success(handshakeId, result));
            } catch (SimulatorException e) {
                SimulatorProtocol.writeObject(socket.getOutputStream(), SimulatorProtocol.error(handshakeId, e));
                return;
            }

            for (;;) {
                JsonObject request;
                try {
                    request = SimulatorProtocol.readObject(socket.getInputStream());
                } catch (SimulatorException e2) {
                    SimulatorProtocol.writeObject(socket.getOutputStream(), SimulatorProtocol.error("unknown", e2));
                    return;
                }
                if (request == null) {
                    return;
                }
                String id = requestId(request);
                boolean stopping = false;
                try {
                    validateRequest(request);
                    if ("handshake".equals(request.get("type").getAsString())) {
                        throw new SimulatorException("invalid_request", "握手只能作为连接的第一帧");
                    }
                    String type = request.get("type").getAsString();
                    JsonElement payload = request.get("payload");
                    if (!eventStatus && "events".equals(type) && payload.isJsonObject()
                            && payload.getAsJsonObject().has("eventStatus")) {
                        throw new SimulatorException("unsupported_request", "未协商事件页状态");
                    }
                    stopping = "control".equals(type) && payload.isJsonObject()
                            && new com.google.gson.JsonPrimitive("stop").equals(payload.getAsJsonObject().get("action"));
                    if (stopping) this.stopReplies.register();
                    JsonElement result = this.handler.handle(type, payload);
                    // 旧客户端严格校验状态字段，扩展观测按连接协商。
                    if ("status".equals(type) || "ping".equals(type) || "control".equals(type) || "guarded_control".equals(type)) {
                        if (!stepStatus) {
                            result.getAsJsonObject().remove("stepRemaining");
                            result.getAsJsonObject().remove("renderedTick");
                        }
                        if (!liveStatus) result.getAsJsonObject().remove("liveGuards");
                    } else if (!liveStatus && "gui".equals(type) && result.getAsJsonObject().has("frame")) {
                        result.getAsJsonObject().getAsJsonObject("frame").remove("camera");
                    }
                    SimulatorProtocol.writeObject(socket.getOutputStream(), SimulatorProtocol.success(id, result));
                } catch (SimulatorException e3) {
                    SimulatorProtocol.writeObject(socket.getOutputStream(), SimulatorProtocol.error(id, e3));
                } catch (RuntimeException e4) {
                    SimulatorProtocol.writeObject(
                            socket.getOutputStream(),
                            SimulatorProtocol.error(id, new SimulatorException("internal_error", "仿真器内部处理失败", e4)));
                } finally {
                    if (stopping) this.stopReplies.arriveAndDeregister();
                }
            }
        } catch (IOException | SimulatorException ignored) {
            // 客户端断开或发送了不可回复的帧时，关闭该连接即可。
        } finally {
            this.clients.remove(socket);
        }
    }

    private void validateRequest(JsonObject request) throws SimulatorException {
        requestId(request);
        String type = SimulatorProtocol.requireString(request, "type", 64);
        if (!type.matches("[a-z][a-z0-9_]{0,63}")) {
            throw new SimulatorException("invalid_request", "type 格式无效");
        }
        String requestSessionId = SimulatorProtocol.requireString(request, "sessionId", 32);
        if (!this.sessionId.equals(requestSessionId)) {
            throw new SimulatorException("session_mismatch", "sessionId 不匹配");
        }
        if (!request.has("payload")) {
            throw new SimulatorException("invalid_request", "缺少 payload");
        }
    }

    private JsonObject validateHandshake(JsonObject request) throws SimulatorException {
        if (!"handshake".equals(request.get("type").getAsString())) {
            throw new SimulatorException("handshake_required", "连接第一帧必须是 handshake");
        }
        JsonObject payload = SimulatorProtocol.requireObject(request.get("payload"), "payload");
        if (!this.token.equals(SimulatorProtocol.requireString(payload, "token", 64))) {
            throw new SimulatorException("unauthorized", "会话令牌无效");
        }
        String protocolVersion = SimulatorProtocol.requireString(payload, "protocolVersion", 16);
        if (!SimulatorProtocol.PROTOCOL_VERSION.equals(protocolVersion)) {
            throw new SimulatorException(
                    "protocol_mismatch",
                    "协议版本不兼容：服务端 " + SimulatorProtocol.PROTOCOL_VERSION + "，客户端 "
                            + protocolVersion + "；请停止旧会话并用同版本模拟器重新启动");
        }
        if (!SimulatorProtocol.SCHEMA_HASH.equals(SimulatorProtocol.requireString(payload, "schemaHash", 64))) {
            throw new SimulatorException("schema_mismatch", "Schema 哈希不匹配");
        }
        if (!this.engineBuildHash.equals(SimulatorProtocol.requireString(payload, "engineBuildHash", 64))) {
            throw new SimulatorException("engine_build_mismatch", "引擎构建哈希不匹配");
        }
        if (!SimulatorProtocol.GAME_VERSION.equals(SimulatorProtocol.requireString(payload, "gameVersion", 16))) {
            throw new SimulatorException("game_version_mismatch", "游戏版本不匹配");
        }
        return payload;
    }

    private static boolean feature(JsonObject payload, String name) throws SimulatorException {
        JsonElement value = payload.get(name);
        if (value == null) return false;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", name + " 必须是布尔值");
        }
        return value.getAsBoolean();
    }

    private JsonObject handshakeResult() {
        JsonObject result = new JsonObject();
        result.addProperty("protocolVersion", SimulatorProtocol.PROTOCOL_VERSION);
        result.addProperty("schemaHash", SimulatorProtocol.SCHEMA_HASH);
        result.addProperty("engineBuildHash", this.engineBuildHash);
        result.addProperty("gameVersion", SimulatorProtocol.GAME_VERSION);
        return result;
    }

    private static String requestId(JsonObject request) {
        JsonElement id = request == null ? null : request.get("id");
        if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) {
            return "unknown";
        }
        String value = id.getAsString();
        return value.isEmpty() || value.length() > 128 ? "unknown" : value;
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        try {
            this.serverSocket.close();
        } catch (IOException ignored) {
        }
        // 引擎可能在网络线程写回应答之前退出。只等正在处理的 stop，客户端失联也不能卡住关停。
        try {
            this.stopReplies.awaitAdvanceInterruptibly(this.stopReplies.arrive(), 1, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException ignored) {
            // 超时仍关闭连接，调用端会记录缺失的应答。
        }
        for (Socket client : this.clients) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
        this.clients.clear();
    }
}
