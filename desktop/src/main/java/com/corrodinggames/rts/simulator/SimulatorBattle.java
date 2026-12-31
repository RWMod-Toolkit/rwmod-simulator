package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.units.custom.condition.resources.Resource;
import com.corrodinggames.rts.game.units.custom.logic.CustomAction;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;

// 只在无头会话的游戏线程、指定步进区间内采样，不向游戏状态写入调试字段。
public final class SimulatorBattle {
    private static SimulatorBattle active;
    private final Thread owner = Thread.currentThread();
    final String id;
    final String mode;
    private final int epoch, startTick, limit;
    private final String unitId, selector;
    private final BaseUnit watched;
    private final Resource resource;
    private final double initial;
    private final Fighter left, right;
    private final Map<Key, Timing> timings = new LinkedHashMap<>();
    private boolean truncated;
    private JsonObject hit;
    private long updateNanos;
    private String reason;
    private int executedOrders;

    SimulatorBattle(JsonObject input, int epoch, int tick) throws SimulatorException {
        id = SimulatorProtocol.requireString(input, "id", 64);
        mode = SimulatorProtocol.requireString(input, "mode", 32);
        this.epoch = epoch;
        startTick = tick;
        limit = (int) SimulatorProtocol.optionalInteger(input, "limit", 10, 1, 100);
        unitId = input.has("unitId") ? SimulatorProtocol.requireString(input, "unitId", 20) : null;
        watched = unitId == null ? null : live(unitId);
        selector = switch (mode) {
            case "action", "event", "resource" -> SimulatorProtocol.requireString(input, "selector", 512);
            case "profile", "death", "duel" -> null;
            default -> throw new SimulatorException("invalid_payload", "未知战斗观测模式");
        };
        if (("resource".equals(mode) || "death".equals(mode)) && watched == null) {
            throw new SimulatorException("invalid_payload", "资源和死亡断点需要单位 ID");
        }
        resource = "resource".equals(mode) ? SimulatorMutations.resolveResource(watched, selector) : null;
        initial = resource == null ? 0 : resource.a(watched);
        if (!Double.isFinite(initial)) throw new SimulatorException("invalid_payload", "资源初始值无效");
        if ("duel".equals(mode)) {
            left = new Fighter(live(SimulatorProtocol.requireString(input, "leftId", 20)));
            right = new Fighter(live(SimulatorProtocol.requireString(input, "rightId", 20)));
            if (left.unit.team == right.unit.team) throw new SimulatorException("invalid_payload", "对战单位不能同队");
        } else {
            left = right = null;
        }
    }

    private static BaseUnit live(String id) throws SimulatorException {
        BaseUnit unit = SimulatorUnitQueries.findUnit(id);
        if (!SimulatorUnitQueries.isAlive(unit)) throw new SimulatorException("unit_not_found", "目标已经死亡：" + id);
        return unit;
    }

    static void activate(SimulatorBattle probe) { active = probe; }

    public static SimulatorBattle current() {
        SimulatorBattle probe = active;
        return probe != null && probe.owner == Thread.currentThread() ? probe : null;
    }

    private record Key(String kind, String unitId, String type, String section) {}
    private static final class Timing {
        long calls, matched, nanos, maxNanos;
    }

    public long start(BaseUnit unit) {
        return mode.equals("profile") && (watched == null || watched == unit) ? System.nanoTime() : 0;
    }

    public void update(GameObject object, float delta) {
        if (!(object instanceof BaseUnit unit)) {
            object.update(delta);
            return;
        }
        long start = start(unit);
        object.update(delta);
        if (start != 0) timed(unit, "unit", null, true, System.nanoTime() - start);
    }

    private void timed(BaseUnit unit, String kind, String section, boolean matched, long elapsed) {
        Key key = new Key(kind, Long.toUnsignedString(unit.objectId),
                unit.r() == null ? unit.getClass().getSimpleName() : unit.r().getUnitTypeDescriptionShort(), section);
        Timing timing = timings.get(key);
        if (timing == null) {
            if (timings.size() >= 16384) {
                truncated = true;
                return;
            }
            timing = new Timing();
            timings.put(key, timing);
        }
        timing.calls++;
        if (matched) timing.matched++;
        timing.nanos += elapsed;
        timing.maxNanos = Math.max(timing.maxNanos, elapsed);
    }

    public void trigger(BaseUnit unit, CustomAction action, long start, boolean matched) {
        if (start != 0) timed(unit, "autoTrigger", SimulatorLogicTrace.section(action), matched, System.nanoTime() - start);
    }

    public void actionTime(BaseUnit unit, AbstractUnitAction action, long start, boolean handled) {
        if (!(action instanceof CustomAction custom)) return;
        if (start != 0) timed(unit, "action", SimulatorLogicTrace.section(custom), handled, System.nanoTime() - start);
    }

    public void executing(BaseUnit unit, CustomAction custom) {
        if (!mode.equals("action") || hit != null || (watched != null && watched != unit)) return;
        String section = SimulatorLogicTrace.section(custom);
        if (selector.equals(section) || selector.equals(custom.getActionIdString())) {
            hit = new JsonObject();
            hit.addProperty("unitId", Long.toUnsignedString(unit.objectId));
            hit.addProperty("section", section);
            hit.addProperty("actionId", custom.getActionIdString());
        }
    }

    void event(JsonObject event) {
        if (left != null && "command.executed".equals(event.get("eventType").getAsString())) executedOrders++;
        if (hit != null || !mode.equals("event") || !selector.equals(event.get("eventType").getAsString())) return;
        if (unitId != null && !involves(event, "actor") && !involves(event, "target")) return;
        hit = new JsonObject();
        hit.addProperty("eventType", selector);
        hit.add("recordId", event.get("recordId"));
        hit.add("actor", event.get("actor"));
        hit.add("target", event.get("target"));
    }

    private boolean involves(JsonObject event, String key) {
        return event.get(key).isJsonObject() && unitId.equals(event.getAsJsonObject(key).get("id").getAsString());
    }

    private static final class Fighter {
        final BaseUnit unit;
        final JsonObject price;
        final PlayerTeam team;
        final double initialCredits;
        double damage, incoming;
        Fighter(BaseUnit unit) {
            this.unit = unit;
            price = SimulatorMutations.actionPrice(unit.getBuildPrice());
            team = unit.team;
            initialCredits = team.credits;
        }
        JsonObject report() {
            JsonObject row = new JsonObject();
            row.addProperty("unitId", Long.toUnsignedString(unit.objectId));
            row.addProperty("alive", SimulatorUnitQueries.isAlive(unit));
            row.addProperty("health", unit.currentHealth);
            row.addProperty("shield", unit.shield);
            row.addProperty("damage", damage);
            row.addProperty("incoming", incoming);
            row.add("price", price);
            row.addProperty("teamCreditDelta", team.credits - initialCredits);
            return row;
        }
    }

    public void damage(BaseUnit source, BaseUnit target, float hp, float shield) {
        if (left == null || (target != left.unit && target != right.unit)) return;
        double amount = Math.max(0, hp - Math.max(0, target.currentHealth)) + Math.max(0, shield - Math.max(0, target.shield));
        Fighter attacker = target == left.unit ? right : left;
        Fighter defender = target == left.unit ? left : right;
        defender.incoming += amount;
        if (source == attacker.unit) attacker.damage += amount;
    }

    boolean finished() { return reason != null; }
    void cancel() { reason = "cancelled"; }

    void finishTick(int remaining, long elapsed) {
        updateNanos += elapsed;
        if (resource != null) {
            double now = resource.a(watched);
            if (!Double.isFinite(now)) reason = "invalidResource";
            else if (initial != now) {
                hit = new JsonObject();
                hit.addProperty("resource", selector);
                hit.addProperty("before", initial);
                hit.addProperty("after", now);
            } else if (!SimulatorUnitQueries.isAlive(watched)) reason = "unitLost";
        }
        if (mode.equals("death") && !SimulatorUnitQueries.isAlive(watched)) {
            hit = new JsonObject();
            hit.addProperty("unitId", unitId);
            hit.addProperty("dead", watched.isDead);
        }
        if (left != null && (!SimulatorUnitQueries.isAlive(left.unit) || !SimulatorUnitQueries.isAlive(right.unit))) reason = "elimination";
        if (hit != null) reason = "hit";
        if (remaining == 0 && reason == null) reason = "limit";
    }

    JsonObject report(int tick) {
        JsonObject result = new JsonObject();
        result.addProperty("id", id);
        result.addProperty("mode", mode);
        result.addProperty("epoch", epoch);
        result.addProperty("startTick", startTick);
        result.addProperty("tick", tick);
        result.addProperty("done", finished());
        if (!finished()) return result;
        result.addProperty("reason", reason);
        if (hit != null) result.add("hit", hit);
        if (mode.equals("profile")) {
            result.addProperty("updateNanos", updateNanos);
            result.addProperty("truncated", truncated);
            for (String kind : new String[]{"unit", "autoTrigger", "action", "frequentActions"}) {
                boolean byCalls = kind.equals("frequentActions");
                JsonArray rows = new JsonArray();
                timings.entrySet().stream().filter(e -> e.getKey().kind.equals(byCalls ? "action" : kind))
                        .sorted(Comparator.comparingLong((Map.Entry<Key, Timing> e) -> byCalls ? e.getValue().calls : e.getValue().nanos).reversed())
                        .limit(limit).forEach(e -> {
                            Key key = e.getKey();
                            Timing time = e.getValue();
                            JsonObject row = new JsonObject();
                            row.addProperty("unitId", key.unitId);
                            row.addProperty("type", key.type);
                            if (key.section != null) row.addProperty("section", key.section);
                            row.addProperty("calls", time.calls);
                            row.addProperty("matched", time.matched);
                            row.addProperty("nanos", time.nanos);
                            row.addProperty("maxNanos", time.maxNanos);
                            rows.add(row);
                        });
                result.add(kind, rows);
            }
        }
        if (left != null) {
            result.addProperty("executedOrders", executedOrders);
            result.add("left", left.report());
            result.add("right", right.report());
        }
        return result;
    }
}
