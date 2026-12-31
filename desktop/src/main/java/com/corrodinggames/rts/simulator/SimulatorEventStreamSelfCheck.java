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
            verifyCursorPages();
            verifyTracePageBudget();
            verifyTraceGap();
            verifyLogicTrace();
            verifyReliableBackpressure();
            verifyRecording(temporaryDirectory);
            verifyAbortedRecording(temporaryDirectory.resolve("overflow"));
            System.out.println("simulator event stream self-check: ok");
        } finally {
            deleteTree(temporaryDirectory);
        }
    }

    private static void verifyCursorPages() throws SimulatorException {
        try (SimulatorEventStream stream = new SimulatorEventStream(32 * 1024, 16 * 1024, null)) {
            JsonObject payload = new JsonObject();
            // 两条流共享序号，交错写入并触发裁剪，不能把序号当数组下标。
            for (int i = 0; i < 2_000; i++) {
                stream.recordLoadEvent("load.check", i, payload);
                stream.recordTraceEvent("trace.check", i, payload);
            }
            for (boolean trace : new boolean[] {false, true}) {
                JsonObject request = JsonParser.parseString(
                        "{\"kind\":\"events\",\"limit\":1,\"fromTick\":1998,\"toTick\":1999}").getAsJsonObject();
                request.add("eventTypes", JsonParser.parseString("[\"load.check\",\"trace.check\"]"));
                long cursor = 0;
                for (int i = 1998; i < 2000; i++) {
                    JsonObject page = trace ? stream.queryTrace(request) : stream.query(request);
                    JsonObject item = page.getAsJsonArray("items").get(0).getAsJsonObject();
                    cursor = page.get("nextCursor").getAsLong();
                    if (item.get("tick").getAsInt() != i || cursor != item.get("sequence").getAsLong()) {
                        throw new IllegalStateException("裁剪或交错序号导致翻页错误");
                    }
                    request.addProperty("cursor", cursor);
                }
                cursor = (trace ? stream.queryTrace(request) : stream.query(request)).get("nextCursor").getAsLong();
                request.addProperty("cursor", cursor);
                request.add("actorIds", JsonParser.parseString("[\"2\",false]"));
                try {
                    if (trace) stream.queryTrace(request); else stream.query(request);
                    throw new IllegalStateException("空页未校验筛选条件");
                } catch (SimulatorException error) {
                    if (!"invalid_payload".equals(error.code())) throw error;
                }
                request.remove("actorIds");
                request.addProperty("cursor", cursor - 2);
                request.add("eventTypes", JsonParser.parseString("[]"));
                JsonObject empty = trace ? stream.queryTrace(request) : stream.query(request);
                if (empty.get("nextCursor").getAsLong() != cursor || empty.getAsJsonArray("items").size() != 0) {
                    throw new IllegalStateException("未命中的筛选没有推进游标");
                }
            }
        }
    }

    private static void verifyTracePageBudget() throws SimulatorException {
        try (SimulatorEventStream stream = new SimulatorEventStream()) {
            JsonObject payload = new JsonObject();
            payload.addProperty("text", "测".repeat(400_000));
            for (int tick = 0; tick < 8; tick++) stream.recordTraceEvent("trace.large", tick, payload);
            JsonObject query = JsonParser.parseString("{\"kind\":\"events\"}").getAsJsonObject();
            JsonObject page = stream.queryTrace(query);
            if (!page.get("hasMore").getAsBoolean()) throw new IllegalStateException("追踪分页超过协议帧上限");
            query.add("cursor", page.get("nextCursor"));
            JsonObject next = stream.queryTrace(query);
            if (page.getAsJsonArray("items").size() + next.getAsJsonArray("items").size() != 8
                    || next.getAsJsonArray("items").get(0).getAsJsonObject().get("tick").getAsInt()
                    != page.getAsJsonArray("items").size()) throw new IllegalStateException("跨页遗漏追踪事件");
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

    private static void verifyAbortedRecording(Path directory) throws Exception {
        try (SimulatorEventStream stream = new SimulatorEventStream(1024, new SimulatorRecording(directory))) {
            JsonObject payload = new JsonObject();
            stream.beginTransaction();
            stream.recordLoadEvent("load.discard", 1, payload);
            stream.recordTraceEvent("trace.discard", 1, payload);
            payload.addProperty("text", "超限".repeat(1024));
            try {
                stream.recordLoadEvent("load.large", 1, payload);
                throw new IllegalStateException("超限事务没有中止");
            } catch (SimulatorEventStream.EventOverflow overflow) {
                stream.recordOverflow(overflow);
            }
            payload.addProperty("text", "跨行\n中文");
            stream.recordLoadEvent("load.next", 2, payload);
        }
        try (var reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(directory.resolve("events-000001.jsonl.gz"))),
                StandardCharsets.UTF_8))) {
            JsonObject evidence = JsonParser.parseString(reader.readLine()).getAsJsonObject();
            JsonObject next = JsonParser.parseString(reader.readLine()).getAsJsonObject();
            if (!"session.event_overflow".equals(evidence.get("eventType").getAsString())
                    || evidence.getAsJsonObject("payload").get("discardedEventCount").getAsInt() != 1
                    || !"跨行\n中文".equals(next.getAsJsonObject("payload").get("text").getAsString())
                    || reader.readLine() != null) {
                throw new IllegalStateException("中止事务污染录制或丢失后续事件");
            }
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
