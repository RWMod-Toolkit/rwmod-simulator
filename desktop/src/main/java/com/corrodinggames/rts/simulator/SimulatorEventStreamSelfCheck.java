package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.zip.GZIPInputStream;

public final class SimulatorEventStreamSelfCheck {
    private SimulatorEventStreamSelfCheck() {
    }

    public static void main(String[] args) throws Exception {
        Path temporaryDirectory = Files.createTempDirectory("rwmod-simulator-recording-");
        try {
            verifyTraceGap();
            verifyLogicTrace();
            verifyReliableBackpressure();
            verifyRecording(temporaryDirectory);
            System.out.println("simulator event stream self-check: ok");
        } finally {
            deleteTree(temporaryDirectory);
        }
    }

    private static void verifyLogicTrace() throws SimulatorException {
        try (SimulatorEventStream stream = new SimulatorEventStream()) {
            stream.recordLoadEvent("load.self_check", 0, new JsonObject());
            stream.recordTraceEvent("trace.self_check", 0, new JsonObject());
            JsonObject control = JsonParser.parseString("{\"kind\":\"logic\",\"action\":\"start\"}").getAsJsonObject();
            JsonObject status = stream.logicTrace(control, 0);
            JsonObject source = new JsonObject();
            source.addProperty("kind", "engine");
            var cause = stream.recordLogic(1, "logic.condition", null, null, source, new JsonObject(), null);
            stream.recordLogic(1, "logic.action", null, null, source, new JsonObject(), cause);
            JsonObject query = JsonParser.parseString("{\"kind\":\"events\",\"eventTypes\":[\"logic.action\"]}").getAsJsonObject();
            query.addProperty("cursor", status.get("traceCursor").getAsLong());
            var items = stream.queryTrace(query).getAsJsonArray("items");
            if (status.get("eventsCursor").getAsLong() != 1 || query.get("cursor").getAsLong() != 2 ||
                    items.size() != 1 || !cause.id().equals(items.get(0).getAsJsonObject().get("parentCauseId").getAsString())) {
                throw new IllegalStateException("逻辑跟踪分流游标、过滤或父记录不正确");
            }
            control.addProperty("action", "stop");
            if (stream.logicTrace(control, 1).get("enabled").getAsBoolean()) {
                throw new IllegalStateException("逻辑跟踪未停止");
            }
        }
    }

    private static void verifyReliableBackpressure() throws SimulatorException {
        SimulatorEventStream stream = new SimulatorEventStream(16 * 1024, 16 * 1024, null);
        stream.recordLoadEvent("load.self_check", 0, new JsonObject());
        JsonObject query = new JsonObject();
        query.addProperty("cursor", 0);
        query.addProperty("limit", 100);
        query.addProperty("clientId", "self-check");
        query.addProperty("ackCursor", 0);
        query.addProperty("reliable", true);
        stream.query(query);
        if (stream.isBackpressured()) {
            throw new IllegalStateException("可靠事件未达到容量上限时不应触发背压");
        }
        stream.close();
    }

    private static void verifyTraceGap() throws SimulatorException {
        SimulatorEventStream stream = new SimulatorEventStream(16 * 1024, 1_024, null);
        JsonObject payload = new JsonObject();
        payload.addProperty("blob", "x".repeat(2_000));
        stream.recordTraceEvent("trace.self_check", 0, payload);
        stream.recordTraceEvent("trace.self_check", 0, payload);
        JsonObject events = stream.query(new JsonObject());
        boolean foundGap = false;
        for (var value : events.getAsJsonArray("items")) {
            if ("trace.trace_gap".equals(value.getAsJsonObject().get("eventType").getAsString())) {
                foundGap = true;
                break;
            }
        }
        if (!foundGap) {
            throw new IllegalStateException("trace 覆盖没有生成 trace_gap");
        }
        stream.close();
    }

    private static void verifyRecording(Path directory) throws SimulatorException {
        SimulatorRecording recording = new SimulatorRecording(directory, 512);
        SimulatorEventStream stream = new SimulatorEventStream(16 * 1024, 16 * 1024, recording);
        JsonObject payload = new JsonObject();
        payload.addProperty("blob", "y".repeat(600));
        stream.recordLoadEvent("load.self_check", 0, payload);
        stream.recordTraceEvent("trace.self_check", 0, payload);
        stream.close();

        List<Path> segments;
        try (var paths = Files.list(directory)) {
            segments = paths.filter(path -> path.getFileName().toString().endsWith(".jsonl.gz"))
                    .sorted()
                    .toList();
        } catch (IOException error) {
            throw new IllegalStateException("无法读取录制分段", error);
        }
        if (segments.size() < 2) {
            throw new IllegalStateException("录制没有按大小切分 gzip JSONL 分段");
        }
        long previousSequence = 0;
        int eventCount = 0;
        for (Path segment : segments) {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    new GZIPInputStream(Files.newInputStream(segment)), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    JsonObject event = JsonParser.parseString(line).getAsJsonObject();
                    long sequence = event.get("sequence").getAsLong();
                    if (sequence <= previousSequence) {
                        throw new IllegalStateException("录制 sequence 不单调");
                    }
                    previousSequence = sequence;
                    eventCount += 1;
                }
            } catch (IOException error) {
                throw new IllegalStateException("无法读取 gzip JSONL 分段", error);
            }
        }
        if (eventCount != 2) {
            throw new IllegalStateException("录制事件数量不正确：" + eventCount);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
