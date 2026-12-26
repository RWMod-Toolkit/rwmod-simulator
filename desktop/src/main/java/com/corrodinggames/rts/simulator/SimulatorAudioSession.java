package com.corrodinggames.rts.simulator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.function.Supplier;

final class SimulatorAudioSession {
    private final ArrayDeque<SimulatorAudio> events = new ArrayDeque<>();
    private int frameTick = -1, capacity;
    private long frameSample, origin, nextId;
    private boolean dropped;
    volatile boolean enabled;

    synchronized void frame(int tick) {
        if (enabled) {
            frameTick = tick;
            frameSample = SimulatorAudioClip.sample(origin);
        }
    }

    synchronized void add(SimulatorAudio event) {
        if (!enabled) return;
        if (events.size() == capacity) {
            events.removeFirst();
            dropped = true;
        }
        event.id = ++nextId;
        event.origin = origin;
        event.payload.addProperty("requestedSample", SimulatorAudioClip.sample(origin));
        if (frameTick >= 0) {
            event.payload.addProperty("frameTick", frameTick);
            event.payload.addProperty("frameSample", frameSample);
        }
        events.add(event);
    }

    // 游戏线程只取快照，混音和编码在请求线程执行。
    synchronized Supplier<JsonElement> query(JsonElement payload, int epoch, int tick) throws SimulatorException {
        JsonObject options = SimulatorProtocol.requireObject(payload, "audio payload");
        String action = SimulatorProtocol.requireString(options, "action", 16);
        int limit = (int) SimulatorProtocol.optionalInteger(options, "limit", 512, 1, 512);
        int from = (int) SimulatorProtocol.optionalInteger(options, "fromTick", 0, 0, Integer.MAX_VALUE);
        int to = (int) SimulatorProtocol.optionalInteger(options, "toTick", Integer.MAX_VALUE, from, Integer.MAX_VALUE);
        switch (action) {
            case "start" -> {
                capacity = limit;
                frameTick = -1;
                events.clear();
                origin = System.nanoTime();
                dropped = false;
                enabled = true;
            }
            case "stop" -> enabled = false;
            case "status", "read", "export" -> {}
            default -> throw new SimulatorException("invalid_payload", "未知声音观测操作");
        }
        JsonObject result = new JsonObject();
        result.addProperty("backend", SimulatorAudio.backend());
        result.addProperty("sessionMixCapture", false);
        result.addProperty("captureReason", "当前游戏输出设备没有可读取的会话混音流");
        result.addProperty("clock", "观测开始后的单调时钟，按每秒 48000 个采样帧换算");
        result.addProperty("epoch", epoch);
        result.addProperty("tick", tick);
        result.addProperty("enabled", enabled);
        result.addProperty("retained", events.size());
        result.addProperty("truncated", dropped);
        if (!action.equals("read") && !action.equals("export")) return () -> result;
        var voices = new ArrayList<SimulatorAudioClip.Voice>();
        JsonArray records = new JsonArray();
        boolean missing = false;
        for (SimulatorAudio event : events) {
            if (event.tick < from || event.tick > to) continue;
            if (records.size() >= limit) {
                result.addProperty("truncated", true);
                break;
            }
            JsonObject record = new JsonObject();
            record.addProperty("id", event.id);
            record.addProperty("tick", event.tick);
            record.add("source", event.source);
            synchronized (event) {
                JsonObject data = event.payload.deepCopy();
                if (event.voice != null) voices.add(event.voice);
                else if (data.has("previewUnavailable") || data.get("outcome").getAsString().equals("pending")) missing = true;
                if (data.has("submittedSample") && data.has("frameSample"))
                    data.addProperty("frameOffsetMs", (data.get("submittedSample").getAsLong()
                            - data.get("frameSample").getAsLong()) * 1000.0 / SimulatorAudioClip.RATE);
                record.add("payload", data);
            }
            records.add(record);
        }
        result.add("events", records);
        boolean incomplete = missing || result.get("truncated").getAsBoolean();
        return action.equals("export") ? () -> SimulatorAudioClip.render(result, voices, incomplete) : () -> result;
    }
}
