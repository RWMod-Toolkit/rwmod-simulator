package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitCommand;
import com.corrodinggames.rts.game.units.custom.price.UnitPrice;
import com.google.gson.JsonArray;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.game.units.custom.logic.CustomAction;
import com.corrodinggames.rts.game.units.custom.logic.CustomActionDef;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.utility.IniFile;
import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/** 只接收原引擎已求出的值。作用域随同步调用栈恢复，延后执行的事件显式传递父记录。 */
public final class SimulatorLogicTrace {
    private record Declaration(String section, String prefix, String require, String reset, String also,
            Map<String, String> checks) {}
    private static final Map<CustomActionDef, Declaration> declarations =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final SimulatorEventStream events;
    private final Map<Object, Cause> delayed = new WeakHashMap<>();
    private final Map<BaseUnit, Cause> attachments = new WeakHashMap<>();
    private final Map<BaseUnit, Cause> passengers = new WeakHashMap<>();
    private final Map<UnitCommand, Cause> waypoints = new WeakHashMap<>();
    private int limit = 512, emitted, fromTick, toTick = Integer.MAX_VALUE;
    private String unitId, actionId;
    private long eventsCursor, traceCursor;
    boolean enabled;
    Cause current;

    SimulatorLogicTrace(SimulatorEventStream events) {
        this.events = events;
    }

    public static void declare(CustomActionDef action, String section, String prefix,
            String require, String reset, String also, IniFile ini) {
        // 只保留声明文本，不持有整个配置文件或再次执行条件。
        Map<String, String> checks = new java.util.HashMap<>();
        for (String key : new String[]{"isActive", "isVisible", "isLocked", "isLockedAlt", "isLockedAlt2"}) {
            String expression = ini.getStringRaw(section, prefix + key, null);
            if (expression != null) checks.put(key, expression);
        }
        declarations.put(action, new Declaration(section, prefix, require, reset, also, Map.copyOf(checks)));
    }

    JsonObject configure(JsonObject request, int tick, long reliable, long trace) throws SimulatorException {
        String action = SimulatorProtocol.requireString(request, "action", 16);
        switch (action) {
            case "start" -> {
                String unit = request.has("unitId") ? SimulatorProtocol.requireString(request, "unitId", 20) : null;
                String id = request.has("actionId") ? SimulatorProtocol.requireString(request, "actionId", 512) : null;
                int count = (int) SimulatorProtocol.optionalInteger(request, "limit", 512, 1, 4096);
                int start = (int) SimulatorProtocol.optionalInteger(request, "fromTick", 0, 0, Integer.MAX_VALUE);
                int end = (int) SimulatorProtocol.optionalInteger(request, "toTick", Integer.MAX_VALUE, 0, Integer.MAX_VALUE);
                if (unit != null && !unit.matches("[0-9]+") || start > end) {
                    throw new SimulatorException("invalid_payload", "逻辑跟踪的单位 ID 或 Tick 范围无效");
                }
                unitId = unit;
                actionId = id;
                limit = count;
                emitted = 0;
                stop();
                fromTick = start;
                toTick = end;
                eventsCursor = reliable;
                traceCursor = trace;
                enabled = true;
            }
            case "stop" -> stop();
            case "status" -> { }
            default -> throw new SimulatorException("invalid_payload", "未知逻辑跟踪操作");
        }
        if (tick > toTick) stop();
        JsonObject result = new JsonObject();
        result.addProperty("kind", "logic");
        result.addProperty("enabled", enabled);
        result.addProperty("limit", limit);
        result.addProperty("emitted", emitted);
        result.addProperty("exhausted", emitted >= limit);
        result.addProperty("eventsCursor", eventsCursor);
        result.addProperty("traceCursor", traceCursor);
        result.addProperty("fromTick", fromTick);
        result.addProperty("toTick", toTick);
        if (unitId != null) result.addProperty("unitId", unitId);
        if (actionId != null) result.addProperty("actionId", actionId);
        return result;
    }

    void stop() {
        enabled = false;
        delayed.clear();
        attachments.clear();
        passengers.clear();
        waypoints.clear();
    }

    boolean activeAt(int tick) {
        if (tick > toTick) stop();
        return enabled && tick >= fromTick;
    }

    public record Cause(String root, String id) {}

    // 只在本次跟踪内按实际入队对象关联，避免同一行动被多次入队时串链。
    public static void defer(Object item, Cause cause) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || item == null) return;
        Cause parent = cause != null ? cause : trace.current;
        if (parent != null) trace.delayed.put(item, parent);
    }

    public static Scope resume(Object item) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null) return null;
        Cause cause = trace.delayed.remove(item);
        return cause == null ? null : trace.new Scope(cause, null, null, null, null);
    }

    private Cause point(String type, BaseUnit actor, BaseUnit target, JsonObject data) {
        if (!enabled || !observes(actor, null)) return null;
        JsonObject source = new JsonObject();
        source.addProperty("kind", "engine");
        return emit(type, actor, target, source, data, current);
    }

    public static void mark(String type, BaseUnit actor, BaseUnit target) {
        var trace = SimulatorHooks.logicTrace();
        if (trace != null) trace.point(type, actor, target, new JsonObject());
    }

    private Scope enter(Cause cause) {
        return new Scope(cause, null, null, null, null);
    }

    public static Scope queued(BaseUnit actor, com.corrodinggames.rts.game.units.buildings.Projectile item, String stage) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null || !trace.activeAt(GameEngine.getInstance().currentTick)) return null;
        JsonObject data = new JsonObject();
        data.addProperty("actionId", item.j.getId());
        if (!stage.equals("added")) {
            Cause parent = stage.equals("completed") && item.a > 0 ? trace.delayed.get(item) : trace.delayed.remove(item);
            if (parent == null) return null;
            data.addProperty("queueLifecycleId", parent.id());
            JsonObject source = new JsonObject();
            source.addProperty("kind", "engine");
            return trace.enter(trace.emit("logic.queue." + stage, actor, item.i, source, data, parent));
        }
        Cause cause = trace.point("logic.queue.added", actor, item.i, data);
        if (cause != null) trace.delayed.put(item, cause);
        return null;
    }

    public static Scope related(Object item) {
        var trace = SimulatorHooks.logicTrace();
        return trace == null ? null : trace.enter(trace.delayed.get(item));
    }

    public static void projectileStage(String type, Projectile projectile, BaseUnit target) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null) return;
        JsonObject data = SimulatorHooks.projectileData(projectile, target);
        Cause cause = trace.point(type, projectile.j, target, data);
        if (type.equals("logic.projectile.impact") && cause != null) trace.current = cause;
        if (type.equals("logic.projectile.fired")) {
            if (cause == null) trace.delayed.remove(projectile);
            else trace.delayed.put(projectile, cause);
        }
    }

    public static void effect(com.corrodinggames.rts.gameFramework.effects.Effect effect) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null) return;
        trace.delayed.remove(effect);
        if (trace.current == null) return;
        JsonObject data = new JsonObject();
        var slots = com.corrodinggames.rts.gameFramework.effects.EffectManager.effects;
        for (int slot = 0; slot < slots.length; slot++) {
            if (slots[slot] == effect) {
                data.addProperty("slot", slot);
                break;
            }
        }
        // 本次分配事件的 recordId 标识生命周期，槽号只用于定位当前画面。
        Cause cause = trace.point("logic.effect.allocated", null, null, data);
        if (cause != null && trace.enabled) trace.delayed.put(effect, cause);
    }

    public static void attachment(BaseUnit parent, BaseUnit unit, JsonObject data, boolean added) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null) return;
        Cause previous = trace.attachments.remove(unit);
        if (previous != null) data.addProperty("attachmentLifecycleId", previous.id());
        Cause cause = trace.point(added ? "logic.attachment.bound" : "logic.attachment.unbound", parent, unit, data);
        if (added && cause != null) trace.attachments.put(unit, cause);
    }

    public static Scope transport(String type, BaseUnit parent, BaseUnit unit) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null) return null;
        JsonObject data = new JsonObject();
        Cause previous = trace.passengers.get(unit);
        if (previous != null) data.addProperty("transportLifecycleId", previous.id());
        Cause cause = trace.point(type, parent, unit, data);
        if (type.equals("logic.transport.loaded") && cause != null) trace.passengers.put(unit, cause);
        if (type.equals("logic.transport.unloaded")) trace.passengers.remove(unit);
        return cause == null ? null : trace.enter(cause);
    }

    public static void waypoint(OrderableUnit unit, UnitCommand command, String operation) {
        var trace = SimulatorHooks.logicTrace();
        if (trace == null || command == null || operation.equals("append") && unit.getLastWaypoint() != command) return;
        JsonObject data = new JsonObject();
        data.addProperty("operation", operation);
        data.addProperty("type", command.getCommandType().name());
        data.addProperty("count", unit.getWaypointCount());
        Cause previous = trace.waypoints.remove(command);
        if (previous != null && !operation.equals("append") && !operation.equals("prepend"))
            data.addProperty("waypointLifecycleId", previous.id());
        Cause cause = trace.point("logic.waypoint", unit, command.getTargetUnit(), data);
        if (cause != null && (operation.equals("append") || operation.equals("prepend"))) trace.waypoints.put(command, cause);
    }

    public static Map<String, Double> beforePrice(BaseUnit unit, UnitPrice price) {
        var trace = SimulatorHooks.logicTrace();
        return trace != null && trace.current != null && trace.observes(unit, null)
                ? SimulatorMutations.resourceValues(unit, price) : null;
    }

    public static void afterPrice(BaseUnit unit, UnitPrice price, Map<String, Double> before) {
        var trace = SimulatorHooks.logicTrace();
        if (before == null || before.isEmpty() || trace == null) return;
        JsonArray changes = new JsonArray();
        SimulatorMutations.resourceValues(unit, price).forEach((key, value) -> {
            Double old = before.get(key);
            if (old == null || !Double.isFinite(old) || !Double.isFinite(value) || old.equals(value)) return;
            JsonObject change = new JsonObject();
            change.addProperty("resourceName", key);
            change.addProperty("before", old);
            change.addProperty("after", value);
            change.addProperty("delta", value - old);
            changes.add(change);
        });
        if (changes.size() == 0) return;
        JsonObject data = new JsonObject();
        data.add("resourceChanges", changes);
        data.addProperty("scope", "unitPrice");
        trace.point("logic.resource.write", unit, null, data);
    }

    public final class Scope implements AutoCloseable {
        private final Cause previous;
        private final CustomAction previousCheck = checking;
        private final BaseUnit previousUnit = checkingUnit;
        private final Scope enclosing;
        private final BaseUnit actor;
        private final CustomAction action;
        private final JsonObject source;
        private final JsonObject payload;
        private boolean finished;
        private boolean handled;
        private String reason;

        private Scope(Cause cause, BaseUnit actor, CustomAction action, JsonObject source, JsonObject payload) {
            this.previous = current;
            this.enclosing = activeAction;
            if (action != null) activeAction = this;
            current = cause;
            this.actor = actor;
            this.action = action;
            this.source = source;
            this.payload = payload;
        }

        public boolean result(boolean value) {
            handled = value;
            finished = true;
            return value;
        }

        @Override public void close() {
            Cause parent = current;
            current = previous;
            checking = previousCheck;
            checkingUnit = previousUnit;
            activeAction = enclosing;
            if (action == null || !enabled) return;
            JsonObject end = payload.deepCopy();
            if (finished) end.addProperty("handled", handled);
            if (!finished || reason != null) end.addProperty("reason", finished ? reason : "exception");
            emit("logic.action.end", actor, null, source, end, parent);
        }
    }

    private Scope activeAction;

    Cause emit(String type, BaseUnit actor, BaseUnit target, JsonObject source, JsonObject payload, Cause parent) {
        if (++emitted == limit) stop();
        return events.recordLogic(GameEngine.getInstance().currentTick, type, actor, target, source, payload, parent);
    }

    private boolean matches(BaseUnit unit, CustomAction action) {
        if (!enabled || action == null) return false;
        int tick = GameEngine.getInstance().currentTick;
        if (!activeAt(tick)) return false;
        return (unitId == null || unitId.equals(Long.toUnsignedString(unit.objectId)))
                && (current != null || actionId == null || actionId.equals(action.getActionIdString())
                    || actionId.equals(action.actionDef.displayName));
    }

    boolean observes(BaseUnit actor, CustomAction action) {
        if (!activeAt(GameEngine.getInstance().currentTick)) return false;
        if (unitId != null && (actor == null ? current == null : !unitId.equals(Long.toUnsignedString(actor.objectId)))) return false;
        return current != null || actionId == null || action != null && matches(actor, action);
    }

    static String section(CustomAction action) {
        if (action == null) return null;
        Declaration declaration = declarations.get(action.actionDef);
        return declaration == null ? action.getActionIdString() : declaration.section;
    }

    static JsonObject source(CustomAction action, String key) {
        JsonObject source = new JsonObject();
        source.addProperty("kind", "mod");
        String name = action.actionDef.displayName;
        if (name != null && !name.isEmpty() && name.length() <= 512) source.addProperty("action", name);
        Declaration d = declarations.get(action.actionDef);
        if (d != null && d.section.length() <= 512) source.addProperty("section", d.section);
        if (key != null) source.addProperty("key", (d == null ? "" : d.prefix) + key);
        return source;
    }

    static JsonObject payload(BaseUnit unit, CustomAction action) {
        JsonObject payload = new JsonObject();
        if (unit.r() != null) payload.addProperty("unitType", unit.r().getUnitTypeDescriptionShort());
        if (action != null) payload.addProperty("actionId", action.getActionIdString());
        // 只标出叶单位，继承后的属性实际来源由工具包结合有效配置定位。
        if (unit.r() instanceof CustomUnitConfig config) unitSource(payload, config);
        return payload;
    }

    static void unitSource(JsonObject payload, CustomUnitConfig config) {
        payload.remove("unitPath");
        if (config != null && config.modInfo != null &&
                config.modInfo.sourceFolder != null && config.configPath != null) {
            String root = config.modInfo.sourceFolder.replace('\\', '/').replaceFirst("/+$", "") + "/";
            String path = config.configPath.replace('\\', '/');
            if (path.startsWith(root)) {
                String relative = path.substring(root.length());
                if (!relative.isBlank() && !relative.startsWith("/") && !relative.contains(":") && !relative.contains("../"))
                    payload.addProperty("unitPath", relative);
            }
        }
    }

    // 只归因于当前菜单查询或队列请求，避免把 UI 刷新或其他单位的检查误记成行动触发。
    private CustomAction checking;
    private BaseUnit checkingUnit;

    static Scope inspect(BaseUnit unit, AbstractUnitAction action, String operation) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || !(action instanceof CustomAction custom) || !trace.matches(unit, custom)) return null;
        JsonObject payload = payload(unit, custom);
        payload.addProperty("operation", operation);
        Cause cause = trace.emit("logic.check", unit, null, source(custom, null), payload, trace.current);
        Scope scope = trace.new Scope(cause, unit, null, null, null);
        trace.checking = custom;
        trace.checkingUnit = unit;
        return scope;
    }

    // 只收集本次扣费检查实际走过的判断，关闭事件追踪时也不能把其他拒绝误报为余额不足。
    private static final ThreadLocal<PaymentCheck> payment = new ThreadLocal<>();
    private static final class PaymentCheck {
        final BaseUnit unit;
        final AbstractUnitAction action;
        String reason = "action_rejected";
        PaymentCheck(BaseUnit unit, AbstractUnitAction action) { this.unit = unit; this.action = action; }
    }

    static String paymentRejection(BaseUnit unit, AbstractUnitAction action) {
        PaymentCheck check = new PaymentCheck(unit, action);
        payment.set(check);
        try {
            return action.canAfford(unit, true) ? null : check.reason;
        } finally {
            payment.remove();
        }
    }

    public static boolean gate(BaseUnit unit, AbstractUnitAction action, String key, boolean result, String failure) {
        boolean blocked = key.startsWith("isLocked") ? result : !result;
        if (blocked) {
            PaymentCheck check = payment.get();
            if (check != null && unit == check.unit && action == check.action) {
                check.reason = switch (failure) {
                    case "alreadyQueued" -> "action_already_queued";
                    case "inactive" -> "action_inactive";
                    case "cooldown" -> "action_cooldown";
                    case "insufficientResources" -> "insufficient_resources";
                    case "locked" -> "action_locked";
                    default -> "action_rejected";
                };
            }
        }
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || unit != trace.checkingUnit || action != trace.checking || !(action instanceof CustomAction custom)) return result;
        // 限制效果属于运行时状态，没有对应的 INI 键。锁条件为真才阻止行动。
        String property = key.equals("actionCooldown") ? null : key;
        Declaration d = declarations.get(custom.actionDef);
        String expression = d == null ? null : d.checks.get(key);
        trace.condition(unit, custom, property, expression, result, blocked ? failure : null, null, trace.current, key);
        return result;
    }

    static void queueResult(BaseUnit unit, AbstractUnitAction action, JsonObject result) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || unit != trace.checkingUnit || action != trace.checking || !(action instanceof CustomAction custom)) return;
        JsonObject data = payload(unit, custom);
        // 保留外层响应原值，内部未通过的具体条件由同一根事件的 logic.condition 表示。
        for (String key : new String[]{"operation", "accepted", "failureReason", "queueCountBefore", "queueCountAfter", "queueItemId", "resourceChanges"})
            data.add(key, result.get(key));
        data.addProperty("resourceScope", "netOnly");
        trace.emit("logic.queue.result", unit, null, source(custom, null), data, trace.current);
    }

    public static Scope action(BaseUnit unit, AbstractUnitAction action, BaseUnit target, int depth) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || !(action instanceof CustomAction custom) || !trace.matches(unit, custom)) return null;
        JsonObject payload = payload(unit, custom);
        payload.addProperty("depth", depth);
        JsonObject source = source(custom, null);
        Cause cause = trace.emit("logic.action", unit, target, source, payload, trace.current);
        Scope scope = trace.new Scope(cause, unit, custom, source, payload);
        if (depth > 10) scope.reason = "recursionLimit";
        return scope;
    }

    public static Scope branch(BaseUnit unit, CustomAction action, boolean value, String branch) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || !trace.matches(unit, action)) return null;
        Declaration d = declarations.get(action.actionDef);
        Cause cause = trace.condition(unit, action, "alsoTriggerOrQueueActionConditional",
                d == null ? null : d.also, value, value ? null : "conditionFalse", null, trace.current, branch);
        return value ? trace.new Scope(cause, unit, null, null, null) : null;
    }

    public static boolean test(BaseUnit unit, CustomAction action, String key, boolean value) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace != null && trace.matches(unit, action)) {
            Declaration d = declarations.get(action.actionDef);
            String expression = d == null ? null : key.equals("requireConditional") ? d.require : d.reset;
            if (!value && key.equals("requireConditional") && trace.activeAction != null)
                trace.activeAction.reason = "requireConditionalFalse";
            trace.condition(unit, action, key, expression, value, value ? null : "conditionFalse", null, trace.current, null);
        }
        return value;
    }

    public static Scope trigger(BaseUnit unit, CustomAction action, String expression, Boolean value,
            String reason, String frequency, Object queuedEvent) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        if (trace == null || !trace.matches(unit, action)) return null;
        String key = frequency == null ? "autoTriggerOnEvent" : "autoTrigger";
        Cause cause = queuedEvent == null ? null : queuedEvent instanceof Cause direct ? direct : trace.delayed.remove(queuedEvent);
        Cause id = trace.condition(unit, action, key, expression, value, reason, frequency,
                cause == null ? trace.current : cause, null);
        return Boolean.TRUE.equals(value) ? trace.new Scope(id, unit, null, null, null) : null;
    }

    private Cause condition(BaseUnit unit, CustomAction action, String key, String expression,
            Boolean result, String reason, String frequency, Cause parent, String branch) {
        JsonObject payload = payload(unit, action);
        if (expression != null) {
            payload.addProperty("condition", expression.substring(0, Math.min(expression.length(), 1024)));
            if (expression.length() > 1024) payload.addProperty("truncated", true);
        }
        if (branch != null) payload.addProperty("branch", branch);
        if (result != null) payload.addProperty("result", result);
        if (reason != null) payload.addProperty("reason", reason);
        if (frequency != null) payload.addProperty("frequency", frequency);
        return emit("logic.condition", unit, null, source(action, key), payload, parent);
    }
}
