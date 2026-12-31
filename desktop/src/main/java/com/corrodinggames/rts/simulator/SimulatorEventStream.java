package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.custom.UnitEventType;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class SimulatorEventStream implements AutoCloseable {
    public static final long DEFAULT_LIMIT_BYTES = 64L * 1024L * 1024L;
    public static final long DEFAULT_TRACE_LIMIT_BYTES = 16L * 1024L * 1024L;
    public static final long MIN_LIMIT_BYTES = 1024L;
    public static final long MAX_LIMIT_BYTES = 1024L * 1024L * 1024L;

    private final long limitBytes;
    private final long traceLimitBytes;
    private final EventBuffer events = new EventBuffer();
    private final EventBuffer traceEvents = new EventBuffer();
    private final ArrayList<PendingEvent> transaction = new ArrayList<>();
    // 以对象身份区分同名客户端注销前后的两次订阅。
    static final class Subscription {
        private long cursor;
    }
    private final Map<String, Subscription> reliableAcks = new HashMap<>();
    private SimulatorRecording recording;
    private long nextSequence = 1;
    private long latestReliableSequence;
    private long minimumReliableCursor;
    private long latestTraceSequence;
    private long minimumTraceCursor;
    private long retainedBytes;
    private long traceRetainedBytes;
    private long transactionBytes;
    final SimulatorLogicTrace logic = new SimulatorLogicTrace(this);
    private int epoch;
    private boolean transactionActive;

    public SimulatorEventStream() {
        this(DEFAULT_LIMIT_BYTES);
    }

    SimulatorEventStream(long limitBytes) {
        this(limitBytes, DEFAULT_TRACE_LIMIT_BYTES, null);
    }

    SimulatorEventStream(long limitBytes, SimulatorRecording recording) {
        this(limitBytes, DEFAULT_TRACE_LIMIT_BYTES, recording);
    }

    SimulatorEventStream(long limitBytes, long traceLimitBytes, SimulatorRecording recording) {
        validateLimit(limitBytes, "事件");
        validateLimit(traceLimitBytes, "trace");
        this.limitBytes = limitBytes;
        this.traceLimitBytes = traceLimitBytes;
        this.recording = recording;
    }

    private static void validateLimit(long limitBytes, String name) {
        if (limitBytes < MIN_LIMIT_BYTES || limitBytes > MAX_LIMIT_BYTES) {
            throw new IllegalArgumentException(name + " 缓冲区大小超出范围");
        }
    }

    public synchronized SimulatorLogicTrace.Cause recordUnitEvent(UnitEventType type, BaseUnit actor, BaseUnit target) {
        GameEngine engine = GameEngine.getInstance();
        if (type == UnitEventType.newMessage) {
            SimulatorLogicTrace.Cause sent = runtimeEvent("message.sent", target, actor, new JsonObject(), this.logic.current);
            return runtimeEvent("message.received", actor, target, new JsonObject(), sent);
        }
        JsonObject event = event(engine == null ? 0 : engine.currentTick, "world", "unit." + type.name());
        event.add("actor", unitReference(actor));
        event.add("target", unitReference(target));
        JsonObject payload = new JsonObject();
        payload.addProperty("unitEventType", type.name());
        event.add("payload", payload);
        return appendRuntime(event, this.logic.current);
    }

    public synchronized SimulatorLogicTrace.Cause recordRuntimeEvent(
            String eventType, BaseUnit actor, BaseUnit target, JsonObject payload) {
        return runtimeEvent(eventType, actor, target, payload, this.logic.current);
    }

    private SimulatorLogicTrace.Cause runtimeEvent(String eventType, BaseUnit actor, BaseUnit target,
            JsonObject payload, SimulatorLogicTrace.Cause parent) {
        GameEngine engine = GameEngine.getInstance();
        JsonObject event = event(engine == null ? 0 : engine.currentTick, "logic", eventType);
        event.add("actor", unitReference(actor));
        event.add("target", unitReference(target));
        event.add("payload", payload.deepCopy());
        return appendRuntime(event, parent);
    }

    private SimulatorLogicTrace.Cause appendRuntime(JsonObject event, SimulatorLogicTrace.Cause parent) {
        SimulatorLogicTrace.Cause cause = null;
        if (parent != null || (this.logic.enabled && this.logic.activeAt(event.get("tick").getAsInt()))) cause = link(event, parent);
        appendReliable(event);
        return cause;
    }

    private SimulatorLogicTrace.Cause link(JsonObject event, SimulatorLogicTrace.Cause parent) {
        String id = SimulatorRecordIds.event(this.epoch, this.nextSequence);
        String root = parent == null ? id : parent.root();
        event.addProperty("rootCauseId", root);
        if (parent != null) event.addProperty("parentCauseId", parent.id());
        return new SimulatorLogicTrace.Cause(root, id);
    }

    synchronized JsonObject logicTrace(JsonObject request, int tick) throws SimulatorException {
        return this.logic.configure(request, tick, this.latestReliableSequence, this.latestTraceSequence);
    }

    synchronized SimulatorLogicTrace.Cause recordLogic(int tick, String type, BaseUnit actor, BaseUnit target,
            JsonObject source, JsonObject payload, SimulatorLogicTrace.Cause parent) {
        JsonObject event = event(tick, "logic", type);
        event.add("actor", unitReference(actor));
        event.add("target", unitReference(target));
        event.add("source", source);
        event.add("payload", payload);
        SimulatorLogicTrace.Cause cause = link(event, parent);
        appendTrace(event);
        return cause;
    }

    public synchronized void recordCommandEvent(String eventType, int tick, String commandId, JsonObject payload) {
        JsonObject event = event(tick, "command", eventType);
        event.addProperty("rootCauseId", commandId);
        event.addProperty("commandId", commandId);
        event.add("payload", payload.deepCopy());
        appendReliable(event);
    }

    public synchronized void setEpoch(int epoch) {
        if (epoch < 0) {
            throw new IllegalArgumentException("epoch 不能为负数");
        }
        if (this.epoch != epoch) this.logic.stop();
        this.epoch = epoch;
    }

    public synchronized void recordLoadEvent(String eventType, int tick, JsonObject payload) {
        JsonObject event = event(tick, "load", eventType);
        event.add("payload", payload.deepCopy());
        appendReliable(event);
    }

    synchronized void recordSessionEvent(String eventType, int tick, JsonObject payload) {
        JsonObject event = event(tick, "session", eventType);
        event.add("payload", payload.deepCopy());
        appendReliable(event);
    }

    public synchronized void recordStateEvent(int tick, JsonObject payload) {
        JsonObject event = event(tick, "state", "state.delta");
        event.add("payload", payload.deepCopy());
        appendReliable(event);
    }

    synchronized void recordTraceEvent(String eventType, int tick, JsonObject payload) {
        JsonObject event = event(tick, "trace", eventType);
        event.add("payload", payload.deepCopy());
        appendTrace(event);
    }

    synchronized void beginTransaction() {
        if (this.transactionActive) {
            throw new IllegalStateException("事件事务已经开始");
        }
        this.transactionActive = true;
        this.transactionBytes = 0;
        this.transaction.clear();
    }

    synchronized void commitTransaction() {
        if (!this.transactionActive) {
            throw new IllegalStateException("事件事务尚未开始");
        }
        ArrayList<JsonObject> recorded = this.recording == null ? null : new ArrayList<>(this.transaction.size());
        for (PendingEvent pending : this.transaction) {
            if (pending.reliable()) {
                this.events.addLast(pending.event());
                this.latestReliableSequence = pending.event().sequence();
            }
            if (recorded != null) {
                recorded.add(pending.event().value());
            }
        }
        this.retainedBytes += this.transactionBytes;
        if (this.transactionBytes > 0) notifyAll();
        clearTransaction();
        trimRetained();
        if (recorded != null) {
            this.recording.write(recorded);
        }
    }

    synchronized void recordOverflow(EventOverflow overflow) {
        if (!this.transactionActive) {
            throw new IllegalStateException("事件溢出时没有活动事务");
        }
        int discardedEventCount = 0;
        for (PendingEvent pending : this.transaction) {
            if (pending.reliable()) {
                discardedEventCount += 1;
            }
        }
        long discardedBytes = this.transactionBytes;
        clearTransaction();

        JsonObject payload = new JsonObject();
        payload.addProperty("limitBytes", this.limitBytes);
        payload.addProperty("discardedEventCount", discardedEventCount);
        payload.addProperty("discardedBytes", discardedBytes);
        payload.addProperty("attemptedBytes", overflow.attemptedBytes());
        payload.addProperty("attemptedEventType", overflow.eventType());
        JsonObject evidence = event(overflow.tick(), "session", "session.event_overflow");
        evidence.add("payload", payload);
        appendEvidence(evidence, true);
    }

    synchronized void recordRecordingFailure(int tick, SimulatorRecording.Failure failure) {
        int discardedEventCount = 0;
        long discardedBytes = this.transactionBytes;
        if (this.transactionActive) {
            for (PendingEvent pending : this.transaction) {
                if (pending.reliable()) {
                    discardedEventCount += 1;
                }
            }
            clearTransaction();
        }
        SimulatorRecording failed = this.recording;
        this.recording = null;
        if (failed != null) {
            try {
                failed.close();
            } catch (SimulatorRecording.Failure ignored) {
            }
        }

        JsonObject payload = new JsonObject();
        payload.addProperty("code", "recording_failed");
        payload.addProperty("directory", failure.directory().toString());
        Throwable cause = failure.getCause();
        String message = cause == null || cause.getMessage() == null ? "recording_failed" : cause.getMessage();
        payload.addProperty("message", message.length() <= 2048 ? message : message.substring(0, 2048));
        payload.addProperty("discardedEventCount", discardedEventCount);
        payload.addProperty("discardedBytes", discardedBytes);
        JsonObject evidence = event(tick, "session", "session.recording_failed");
        evidence.add("payload", payload);
        appendEvidence(evidence, false);
    }

    synchronized boolean isBackpressured() {
        // 未确认事件本身不是背压；只有可靠缓冲达到容量上限时才暂停新的写事务。
        if (this.reliableAcks.isEmpty() || this.retainedBytes < this.limitBytes) {
            return false;
        }
        for (Subscription ack : this.reliableAcks.values()) {
            if (ack.cursor < this.latestReliableSequence) {
                return true;
            }
        }
        return false;
    }

    synchronized boolean isRecording() {
        return this.recording != null;
    }

    synchronized String recordingDirectory() {
        return this.recording == null ? null : this.recording.directory().toString();
    }

    synchronized long traceRetainedBytes() {
        return this.traceRetainedBytes;
    }

    // 仅网络线程合并连续的 Tick。达到目标、积压一页或逼近背压就立即交给引擎取快照。
    synchronized Subscription awaitEvents(JsonObject request, long cursor, long target, long waitMs)
            throws InterruptedException, SimulatorException {
        Subscription subscription = null;
        if (request.has("clientId")) {
            subscription = this.reliableAcks.get(SimulatorProtocol.requireString(request, "clientId", 128));
            // 首次登记和注销直接排入引擎队列，不能让后续请求越过。
            if (subscription == null || !optionalBoolean(request, "reliable", true)) return null;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        while (cursor >= this.minimumReliableCursor && cursor <= this.latestReliableSequence
                && this.latestReliableSequence - cursor < 64 && this.retainedBytes < this.limitBytes * 3 / 4) {
            StoredEvent last = this.events.peekLast();
            if (last != null && last.value().get("tick").getAsLong() >= target) break;
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) break;
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        return subscription;
    }

    public JsonObject query(JsonElement payload) throws SimulatorException {
        return query(payload, null);
    }

    synchronized JsonObject query(JsonElement payload, Subscription subscription) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "events payload");
        int limit = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", 100, 1, 1_000));
        long cursor = SimulatorProtocol.optionalInteger(
                object, "cursor", this.minimumReliableCursor, 0, Long.MAX_VALUE);
        validateCursor(cursor, this.minimumReliableCursor, this.latestReliableSequence, "事件");

        boolean hasClientId = object.has("clientId");
        if (!hasClientId && (object.has("ackCursor") || object.has("reliable"))) {
            throw new SimulatorException("invalid_payload", "ackCursor 和 reliable 必须与 clientId 一起使用");
        }
        String clientId = null;
        long ackCursor = 0;
        boolean reliable = false;
        if (hasClientId) {
            clientId = SimulatorProtocol.requireString(object, "clientId", 128);
            if (subscription != null && this.reliableAcks.get(clientId) != subscription) {
                throw new SimulatorException("subscription_changed", "等待期间可靠事件订阅已注销或重新登记");
            }
            if (!clientId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")) {
                throw new SimulatorException("invalid_payload", "clientId 格式无效");
            }
            ackCursor = SimulatorProtocol.requireInteger(object, "ackCursor", 0, this.latestReliableSequence);
            if (ackCursor > cursor) {
                throw new SimulatorException("invalid_ack", "ackCursor 不能超过请求 cursor");
            }
            validateCursor(ackCursor, this.minimumReliableCursor, this.latestReliableSequence, "事件");
            reliable = optionalBoolean(object, "reliable", true);
        }

        JsonArray items = new JsonArray();
        long nextCursor = this.events.read(object, cursor, limit, items);
        if (clientId != null) {
            if (reliable) {
                Subscription current = this.reliableAcks.computeIfAbsent(clientId, ignored -> new Subscription());
                current.cursor = Math.max(current.cursor, ackCursor);
            } else {
                this.reliableAcks.remove(clientId);
            }
            trimRetained();
        }
        JsonObject result = new JsonObject();
        result.addProperty("cursor", cursor);
        result.addProperty("nextCursor", nextCursor);
        result.addProperty("hasMore", nextCursor < this.latestReliableSequence);
        if (object.has("eventStatus")) result.addProperty("availableCursor", this.latestReliableSequence);
        result.addProperty("retainedBytes", this.retainedBytes);
        result.add("items", items);
        return result;
    }

    synchronized JsonObject queryTrace(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "trace payload");
        String kind = SimulatorProtocol.requireString(object, "kind", 64);
        if (!"events".equals(kind)) {
            throw new SimulatorException("unsupported_trace", "不支持的 trace 类型：" + kind);
        }
        int limit = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", 100, 1, 1_000));
        long cursor = SimulatorProtocol.optionalInteger(object, "cursor", this.minimumTraceCursor, 0, Long.MAX_VALUE);
        validateCursor(cursor, this.minimumTraceCursor, this.latestTraceSequence, "trace");

        JsonArray items = new JsonArray();
        long nextCursor = this.traceEvents.read(object, cursor, limit, items);
        JsonObject result = new JsonObject();
        result.addProperty("kind", "events");
        result.addProperty("cursor", cursor);
        result.addProperty("nextCursor", nextCursor);
        result.addProperty("hasMore", nextCursor < this.latestTraceSequence);
        result.addProperty("retainedBytes", this.traceRetainedBytes);
        result.add("items", items);
        return result;
    }

    private JsonObject event(int tick, String phase, String eventType) {
        JsonObject event = new JsonObject();
        event.addProperty("sequence", 0);
        event.addProperty("epoch", this.epoch);
        event.addProperty("tick", tick);
        event.addProperty("phase", phase);
        event.addProperty("eventType", eventType);
        event.add("rootCauseId", JsonNull.INSTANCE);
        event.add("parentCauseId", JsonNull.INSTANCE);
        event.add("commandId", JsonNull.INSTANCE);
        event.add("actor", JsonNull.INSTANCE);
        event.add("target", JsonNull.INSTANCE);
        JsonObject source = new JsonObject();
        source.addProperty("kind", "engine");
        event.add("source", source);
        event.add("payload", new JsonObject());
        return event;
    }

    private void appendReliable(JsonObject event) {
        boolean implicitTransaction = !this.transactionActive;
        if (implicitTransaction) {
            beginTransaction();
        }
        StoredEvent stored = stored(event);
        if (this.transactionBytes > this.limitBytes - stored.bytes()) {
            throw new EventOverflow(
                    event.get("tick").getAsInt(),
                    event.get("eventType").getAsString(),
                    stored.bytes());
        }
        this.transaction.add(new PendingEvent(stored, true));
        this.transactionBytes += stored.bytes();
        if (implicitTransaction) {
            commitTransaction();
        }
    }

    private void appendTrace(JsonObject event) {
        boolean implicitTransaction = !this.transactionActive;
        if (implicitTransaction) {
            beginTransaction();
        }
        StoredEvent stored = stored(event);
        this.transaction.add(new PendingEvent(stored, false));
        this.latestTraceSequence = stored.sequence();
        this.traceEvents.addLast(stored);
        this.traceRetainedBytes += stored.bytes();
        trimTrace(event.get("tick").getAsInt());
        if (implicitTransaction) {
            commitTransaction();
        }
    }

    private void trimTrace(int tick) {
        long firstSequence = 0;
        long lastSequence = 0;
        long discardedBytes = 0;
        int discardedEventCount = 0;
        while (this.traceRetainedBytes > this.traceLimitBytes && !this.traceEvents.isEmpty()) {
            StoredEvent discarded = this.traceEvents.removeFirst();
            if (discardedEventCount == 0) {
                firstSequence = discarded.sequence();
            }
            lastSequence = discarded.sequence();
            discardedEventCount += 1;
            discardedBytes += discarded.bytes();
            this.traceRetainedBytes -= discarded.bytes();
            this.minimumTraceCursor = discarded.sequence();
        }
        if (discardedEventCount == 0 || this.recording != null) {
            return;
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("code", "trace_gap");
        payload.addProperty("limitBytes", this.traceLimitBytes);
        payload.addProperty("firstSequence", firstSequence);
        payload.addProperty("lastSequence", lastSequence);
        payload.addProperty("discardedEventCount", discardedEventCount);
        payload.addProperty("discardedBytes", discardedBytes);
        JsonObject gap = event(tick, "trace", "trace.trace_gap");
        gap.add("payload", payload);
        appendReliable(gap);
    }

    private void appendEvidence(JsonObject event, boolean record) {
        StoredEvent stored = stored(event);
        this.events.addLast(stored);
        this.latestReliableSequence = stored.sequence();
        notifyAll();
        this.retainedBytes += stored.bytes();
        trimRetained();
        if (record && this.recording != null) {
            this.recording.write(List.of(stored.value()));
        }
    }

    private StoredEvent stored(JsonObject event) {
        long sequence = this.nextSequence;
        this.nextSequence += 1;
        event.addProperty("sequence", sequence);
        event.addProperty("recordId", SimulatorRecordIds.event(event.get("epoch").getAsInt(), sequence));
        long bytes = SimulatorProtocol.GSON.toJson(event).getBytes(StandardCharsets.UTF_8).length + 1L;
        return new StoredEvent(event, bytes, sequence);
    }

    private static void validateCursor(long cursor, long minimumCursor, long latest, String name)
            throws SimulatorException {
        if (cursor > latest) {
            throw new SimulatorException("invalid_cursor", name + " 游标超过最新 sequence");
        }
        if (cursor < minimumCursor) {
            throw new SimulatorException("cursor_expired", name + " 游标已过期，最早可用游标：" + minimumCursor);
        }
    }

    private void trimRetained() {
        if (this.reliableAcks.isEmpty()) {
            while (this.retainedBytes > this.limitBytes && this.events.size() > 1) {
                StoredEvent discarded = this.events.removeFirst();
                this.retainedBytes -= discarded.bytes();
                this.minimumReliableCursor = discarded.sequence();
            }
            return;
        }
        long minimumAck = Long.MAX_VALUE;
        for (Subscription ack : this.reliableAcks.values()) {
            minimumAck = Math.min(minimumAck, ack.cursor);
        }
        while (!this.events.isEmpty() && this.events.peekFirst().sequence() <= minimumAck) {
            StoredEvent discarded = this.events.removeFirst();
            this.retainedBytes -= discarded.bytes();
            this.minimumReliableCursor = discarded.sequence();
        }
    }

    private void clearTransaction() {
        this.transaction.clear();
        this.transactionBytes = 0;
        this.transactionActive = false;
    }

    private static boolean optionalBoolean(JsonObject object, String name, boolean fallback)
            throws SimulatorException {
        if (!object.has(name)) {
            return fallback;
        }
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", name + " 必须是布尔值");
        }
        return value.getAsBoolean();
    }

    // 两条流共享 sequence，可能有跳号。只按序号定位，不能按 Tick 二分（重载会重置 Tick）。
    private static final class EventBuffer {
        private final ArrayList<StoredEvent> rows = new ArrayList<>();
        private int head;

        void addLast(StoredEvent event) { rows.add(event); }
        int size() { return rows.size() - head; }
        boolean isEmpty() { return size() == 0; }
        StoredEvent peekFirst() { return isEmpty() ? null : rows.get(head); }
        StoredEvent peekLast() { return isEmpty() ? null : rows.get(rows.size() - 1); }

        StoredEvent removeFirst() {
            StoredEvent discarded = rows.set(head++, null);
            // 立即释放事件对象，批量回收前缀位置，避免每次淘汰都搬移整段。
            if (head >= size()) {
                rows.subList(0, head).clear();
                head = 0;
            }
            return discarded;
        }

        long read(JsonObject request, long cursor, int limit, JsonArray items) throws SimulatorException {
            EventFilter filter = new EventFilter(request);
            int lo = head, hi = rows.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (rows.get(mid).sequence() <= cursor) lo = mid + 1;
                else hi = mid;
            }
            long pageBytes = 0;
            for (int i = lo; i < rows.size(); i++) {
                StoredEvent stored = rows.get(i);
                if (filter.matches(stored.value())) {
                    // 预留响应封套和同刻状态。单条超限由协议层明确拒绝，不能悄悄跳过。
                    if (items.size() > 0 && pageBytes + stored.bytes() > SimulatorProtocol.MAX_FRAME_BYTES - 4096) break;
                    pageBytes += stored.bytes();
                    items.add(stored.value().deepCopy());
                }
                cursor = stored.sequence();
                if (items.size() >= limit) break;
            }
            return cursor;
        }
    }

    private static final class EventFilter {
        private final long from, to;
        private final Set<String> records, types, phases, actors, targets;

        EventFilter(JsonObject request) throws SimulatorException {
            from = SimulatorProtocol.optionalInteger(request, "fromTick", 0, 0, Integer.MAX_VALUE);
            to = SimulatorProtocol.optionalInteger(request, "toTick", Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
            records = strings(request, "recordIds", 1_000, 2_048);
            types = strings(request, "eventTypes", 256, 256);
            phases = strings(request, "phases", 16, 32);
            actors = unitIds(request, "actorIds");
            targets = unitIds(request, "targetIds");
        }

        boolean matches(JsonObject event) {
            int tick = event.get("tick").getAsInt();
            return tick >= from && tick <= to
                    && (records == null || records.contains(event.get("recordId").getAsString()))
                    && (types == null || types.contains(event.get("eventType").getAsString()))
                    && (phases == null || phases.contains(event.get("phase").getAsString()))
                    && (actors == null || includes(actors, event.get("actor")))
                    && (targets == null || includes(targets, event.get("target")));
        }

        private static boolean includes(Set<String> ids, JsonElement ref) {
            return ref != null && !ref.isJsonNull() && ids.contains(ref.getAsJsonObject().get("id").getAsString());
        }

        private static Set<String> unitIds(JsonObject input, String name) throws SimulatorException {
            Set<String> ids = strings(input, name, 10_000, Integer.MAX_VALUE);
            if (ids != null) {
                for (String id : ids) {
                    for (int i = 0; i < id.length(); i++) {
                        if (id.charAt(i) < '0' || id.charAt(i) > '9') {
                            throw new SimulatorException("invalid_payload", name + " 包含无效 unitId");
                        }
                    }
                }
            }
            return ids;
        }

        private static Set<String> strings(JsonObject input, String name, int count, int length) throws SimulatorException {
            if (!input.has(name)) return null;
            JsonElement value = input.get(name);
            if (!value.isJsonArray() || value.getAsJsonArray().size() > count) {
                throw new SimulatorException("invalid_payload", name + " 必须是最多 " + count + " 项的字符串数组");
            }
            Set<String> values = new HashSet<>();
            for (JsonElement item : value.getAsJsonArray()) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()
                        || item.getAsString().isEmpty() || item.getAsString().length() > length) {
                    throw new SimulatorException("invalid_payload", name + " 包含无效字符串");
                }
                values.add(item.getAsString());
            }
            return values;
        }
    }

    private static JsonElement unitReference(BaseUnit unit) {
        if (unit == null) {
            return JsonNull.INSTANCE;
        }
        JsonObject reference = new JsonObject();
        reference.addProperty("id", Long.toUnsignedString(unit.objectId));
        reference.addProperty("recordId", SimulatorRecordIds.unit(unit));
        reference.addProperty(
                "type", unit.r() == null ? unit.getClass().getSimpleName() : unit.r().getUnitTypeDescriptionShort());
        reference.addProperty("teamId", unit.team == null ? -1 : unit.team.teamId);
        return reference;
    }

    @Override
    public synchronized void close() {
        SimulatorRecording current = this.recording;
        this.recording = null;
        if (current != null) {
            current.close();
        }
    }

    static final class EventOverflow extends RuntimeException {
        private final int tick;
        private final String eventType;
        private final long attemptedBytes;

        private EventOverflow(int tick, String eventType, long attemptedBytes) {
            super("event_overflow");
            this.tick = tick;
            this.eventType = eventType;
            this.attemptedBytes = attemptedBytes;
        }

        int tick() {
            return this.tick;
        }

        String eventType() {
            return this.eventType;
        }

        long attemptedBytes() {
            return this.attemptedBytes;
        }
    }

    private record StoredEvent(JsonObject value, long bytes, long sequence) {
    }

    private record PendingEvent(StoredEvent event, boolean reliable) {
    }
}
