package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitCommand;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.units.buildings.FactoryQueueInterface;
import com.corrodinggames.rts.game.units.custom.CustomProjectileTemplate;
import com.corrodinggames.rts.game.units.custom.CustomUnit;
import com.corrodinggames.rts.game.units.custom.hooks.AttachmentManagerHook;
import com.corrodinggames.rts.game.units.custom.hooks.AttachmentSlotDefinition;
import com.corrodinggames.rts.game.units.g.SpecialActionBlockEffect;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.corrodinggames.rts.gameFramework.effects.Effect;
import com.corrodinggames.rts.gameFramework.effects.EffectManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Simulator 1.1 的只读运行态与观察查询。观察 ID 不写回引擎，也不进入状态哈希。 */
final class SimulatorRuntimeQueries {
    private SimulatorRuntimeQueries() {
    }

    static JsonObject inspect(JsonElement payload, int epoch, int tick) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "inspect payload");
        JsonObject result = new JsonObject();
        result.add("unit", SimulatorUnitQueries.unit(object));
        result.add("runtime", unitRuntime(object, epoch, tick));
        JsonArray fields = new JsonArray();
        for (String kind : List.of("resource", "memory")) {
            JsonElement names = object.get(kind.equals("memory") ? "memory" : "resources");
            if (names == null) continue;
            if (!names.isJsonArray() || names.getAsJsonArray().size() > 128) {
                throw new SimulatorException("invalid_payload", "每类字段名最多 128 项");
            }
            JsonObject read = new JsonObject();
            read.addProperty("kind", kind);
            read.add("unitId", object.get("unitId"));
            read.addProperty("operation", "read");
            for (JsonElement name : names.getAsJsonArray()) {
                read.add(kind + "Name", name);
                try {
                    fields.add(SimulatorMutations.apply(read));
                } catch (SimulatorException error) {
                    switch (error.code()) {
                        case "resource_not_found", "memory_not_found", "unsupported_memory_type", "custom_unit_required" -> {
                            JsonObject missing = new JsonObject();
                            missing.addProperty("kind", kind);
                            missing.add("name", name);
                            missing.addProperty("unavailable", error.code());
                            fields.add(missing);
                        }
                        default -> throw error;
                    }
                }
            }
        }
        result.add("fields", fields);
        return result;
    }

    static JsonArray attachmentSlots(BaseUnit unit) {
        JsonArray slots = new JsonArray();
        if (unit instanceof CustomUnit custom) {
            for (Object raw : custom.unitConfig.energyCanTransferToOtherUnits) {
                AttachmentSlotDefinition slot = (AttachmentSlotDefinition) raw;
                JsonObject item = new JsonObject();
                item.addProperty("slot", slot.a());
                item.addProperty("name", slot.b());
                addUnitId(item, "unitId", AttachmentManagerHook.a(custom, slot));
                slots.add(item);
            }
        }
        return slots;
    }

    static JsonObject unitRuntime(JsonElement payload, int epoch, int tick) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "unit_runtime payload");
        BaseUnit unit = findUnit(SimulatorProtocol.requireString(object, "unitId", 20));
        JsonObject result = new JsonObject();
        result.addProperty("epoch", epoch);
        result.addProperty("tick", tick);
        result.addProperty("unitId", unitId(unit));
        result.addProperty("recordId", SimulatorRecordIds.unit(unit));
        addUnitId(result, "parentUnitId", unit.parentEntity);
        addUnitId(result, "customTarget1UnitId", unit.unitTarget2);
        addUnitId(result, "customTarget2UnitId", unit.unitTarget3);

        OrderableUnit orderable = unit instanceof OrderableUnit ? (OrderableUnit) unit : null;
        addUnitId(result, "attackTargetUnitId", orderable == null ? null : orderable.attackTarget);
        addUnitId(result, "lastDamagedByUnitId", orderable == null ? null : orderable.lastDamagedBy);

        JsonArray transportUnitIds = new JsonArray();
        if (unit instanceof CustomUnit custom) {
            for (BaseUnit transported : custom.transportedUnits) transportUnitIds.add(unitId(transported));
        }
        result.add("attachmentSlots", attachmentSlots(unit));
        result.add("transportUnitIds", transportUnitIds);

        JsonArray waypoints = new JsonArray();
        if (orderable != null) {
            for (int index = 0; index < orderable.getWaypointCount(); index++) {
                UnitCommand waypoint = orderable.getWaypointAt(index);
                if (waypoint == null) continue;
                JsonObject item = new JsonObject();
                item.addProperty("index", index);
                item.addProperty("type", waypoint.getCommandType().name());
                item.addProperty("x", waypoint.getTargetX());
                item.addProperty("y", waypoint.getTargetY());
                addUnitId(item, "targetUnitId", waypoint.getTargetUnit());
                waypoints.add(item);
            }
        }
        result.add("waypoints", waypoints);

        JsonArray actionQueue = new JsonArray();
        if (unit instanceof FactoryQueueInterface) {
            FactoryQueueInterface queue = (FactoryQueueInterface) unit;
            int index = 0;
            for (Object raw : queue.dx()) {
                com.corrodinggames.rts.game.units.buildings.Projectile queued =
                        (com.corrodinggames.rts.game.units.buildings.Projectile) raw;
                JsonObject item = new JsonObject();
                item.addProperty("index", index++);
                item.addProperty("actionId", queued.j == null ? null : queued.j.getId());
                item.addProperty("recordId", SimulatorRecordIds.queue(
                        unit, queued.j == null ? "<unknown>" : queued.j.getId(), index - 1));
                item.addProperty("progress", Math.max(0.0f, queued.m));
                actionQueue.add(item);
            }
        }
        result.add("actionQueue", actionQueue);

        JsonArray cooldowns = new JsonArray();
        if (orderable != null) {
            for (AbstractUnitAction action : orderable.getAvailableActions()) {
                int remaining = SpecialActionBlockEffect.a(unit, action.getActionId());
                if (remaining <= 0) continue;
                JsonObject item = new JsonObject();
                item.addProperty("actionId", action.getActionIdString());
                item.addProperty("remainingTicks", remaining);
                cooldowns.add(item);
            }
        }
        result.add("actionCooldowns", cooldowns);

        JsonObject animation = new JsonObject();
        if (unit instanceof CustomUnit) {
            CustomUnit custom = (CustomUnit) unit;
            animation.addProperty("name", custom.animationController.currentAnimation == null
                    ? null : custom.animationController.currentAnimation.animationName);
            animation.addProperty("time", custom.animationController.simulatorCurrentTime());
            animation.addProperty("speed", custom.animationController.simulatorSpeedMultiplier());
            animation.addProperty("active", custom.animationController.simulatorAnimationActive());
        } else {
            animation.add("name", JsonNull.INSTANCE);
            animation.addProperty("time", 0.0f);
            animation.addProperty("speed", 0.0f);
            animation.addProperty("active", false);
        }
        result.add("animation", animation);
        return result;
    }

    static JsonObject projectiles(JsonElement payload, int epoch, int tick) throws SimulatorException {
        JsonObject filter = SimulatorProtocol.requireObject(payload, "projectiles payload");
        List<Projectile> matches = new ArrayList<>();
        for (int index = 0; index < Projectile.a.size; index++) {
            Projectile projectile = Projectile.a.get(index);
            if (matchesProjectile(projectile, filter, epoch)) matches.add(projectile);
        }
        matches.sort(Comparator.comparingLong(item -> item.objectId));
        return projectilePage(matches, filter, epoch, tick);
    }

    static JsonObject effects(JsonElement payload, int epoch, int tick) throws SimulatorException {
        JsonObject filter = SimulatorProtocol.requireObject(payload, "effects payload");
        List<Integer> matches = new ArrayList<>();
        for (int index = 0; index < EffectManager.effects.length; index++) {
            Effect effect = EffectManager.effects[index];
            if (effect != null && matchesEffect(effect, filter, epoch, index)) matches.add(index);
        }
        int cursor = pageCursor(filter);
        int limit = pageLimit(filter);
        JsonArray items = new JsonArray();
        int end = Math.min(matches.size(), cursor + limit);
        for (int position = Math.min(cursor, matches.size()); position < end; position++) {
            int index = matches.get(position);
            Effect effect = EffectManager.effects[index];
            JsonObject item = new JsonObject();
            item.addProperty("observationId", epoch + ":effect:" + index);
            item.addProperty("recordId", SimulatorRecordIds.effect(epoch, index));
            addUnitId(item, "sourceUnitId", null);
            addUnitId(item, "targetUnitId", null);
            addUnitId(item, "attachedUnitId", effect.b instanceof BaseUnit ? (BaseUnit) effect.b : null);
            item.addProperty("name", effect.a == null ? null : effect.a.name);
            item.add("tags", new JsonArray());
            float parentX = effect.b == null ? 0.0f : effect.b.posX;
            float parentY = effect.b == null ? 0.0f : effect.b.posY;
            float parentZ = effect.b == null ? 0.0f : effect.b.posZ;
            item.addProperty("x", effect.I + parentX);
            item.addProperty("y", effect.J + parentY);
            item.addProperty("z", effect.K + parentZ);
            item.addProperty("active", effect.o);
            items.add(item);
        }
        return page(epoch, tick, cursor, matches.size(), end, items);
    }

    private static JsonObject projectilePage(
            List<Projectile> matches, JsonObject filter, int epoch, int tick) throws SimulatorException {
        int cursor = pageCursor(filter);
        int limit = pageLimit(filter);
        int end = Math.min(matches.size(), cursor + limit);
        JsonArray items = new JsonArray();
        for (int position = Math.min(cursor, matches.size()); position < end; position++) {
            Projectile projectile = matches.get(position);
            JsonObject item = projectileIdentity(projectile, projectile.l);
            item.addProperty("observationId", epoch + ":projectile:" + Long.toUnsignedString(projectile.objectId));
            item.addProperty("recordId", SimulatorRecordIds.projectile(epoch, projectile));
            addUnitId(item, "attachedUnitId", projectile.au instanceof BaseUnit ? (BaseUnit) projectile.au : null);
            item.add("tags", SimulatorMutations.tags(projectile.g.tags));
            item.addProperty("x", projectile.posX);
            item.addProperty("y", projectile.posY);
            item.addProperty("z", projectile.posZ);
            item.addProperty("active", !projectile.isDestroyed);
            items.add(item);
        }
        return page(epoch, tick, cursor, matches.size(), end, items);
    }

    static JsonObject projectileIdentity(Projectile projectile, BaseUnit target) {
        JsonObject item = new JsonObject();
        addUnitId(item, "sourceUnitId", projectile.j);
        addUnitId(item, "targetUnitId", target);
        item.addProperty("name", projectile.g instanceof CustomProjectileTemplate
                ? ((CustomProjectileTemplate) projectile.g).projectileName : null);
        return item;
    }

    private static JsonObject page(int epoch, int tick, int cursor, int total, int end, JsonArray items) {
        JsonObject result = new JsonObject();
        result.addProperty("epoch", epoch);
        result.addProperty("tick", tick);
        result.addProperty("cursor", cursor);
        result.addProperty("nextCursor", end);
        result.addProperty("hasMore", end < total);
        result.addProperty("total", total);
        result.add("items", items);
        return result;
    }

    private static boolean matchesProjectile(Projectile item, JsonObject filter, int epoch) throws SimulatorException {
        return stringFilter(filter, "recordId", SimulatorRecordIds.projectile(epoch, item))
                && unitFilter(filter, "sourceUnitId", item.j)
                && unitFilter(filter, "targetUnitId", item.l)
                && unitFilter(filter, "attachedUnitId", item.au instanceof BaseUnit ? (BaseUnit) item.au : null)
                && booleanFilter(filter, "active", !item.isDestroyed)
                && stringFilter(filter, "name", item.g instanceof CustomProjectileTemplate
                        ? ((CustomProjectileTemplate) item.g).projectileName : null)
                && tagFilter(filter, SimulatorMutations.tags(item.g.tags));
    }

    private static boolean matchesEffect(Effect item, JsonObject filter, int epoch, int index) throws SimulatorException {
        return stringFilter(filter, "recordId", SimulatorRecordIds.effect(epoch, index))
                && unitFilter(filter, "sourceUnitId", null)
                && unitFilter(filter, "targetUnitId", null)
                && unitFilter(filter, "attachedUnitId", item.b instanceof BaseUnit ? (BaseUnit) item.b : null)
                && booleanFilter(filter, "active", item.o)
                && stringFilter(filter, "name", item.a == null ? null : item.a.name)
                && !filter.has("tag");
    }

    private static boolean unitFilter(JsonObject filter, String name, BaseUnit actual) throws SimulatorException {
        if (!filter.has(name)) return true;
        return SimulatorProtocol.requireString(filter, name, 20).equals(unitId(actual));
    }

    private static boolean stringFilter(JsonObject filter, String name, String actual) throws SimulatorException {
        if (!filter.has(name)) return true;
        return actual != null && actual.equalsIgnoreCase(SimulatorProtocol.requireString(filter, name, 512));
    }

    private static boolean booleanFilter(JsonObject filter, String name, boolean actual) throws SimulatorException {
        if (!filter.has(name)) return true;
        JsonElement value = filter.get(name);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", name + " 必须是布尔值");
        }
        return value.getAsBoolean() == actual;
    }

    private static boolean tagFilter(JsonObject filter, JsonArray tags) throws SimulatorException {
        if (!filter.has("tag")) return true;
        String expected = SimulatorProtocol.requireString(filter, "tag", 128);
        for (JsonElement tag : tags) if (expected.equalsIgnoreCase(tag.getAsString())) return true;
        return false;
    }

    private static int pageCursor(JsonObject object) throws SimulatorException {
        return Math.toIntExact(SimulatorProtocol.optionalInteger(object, "cursor", 0, 0, Integer.MAX_VALUE));
    }

    private static int pageLimit(JsonObject object) throws SimulatorException {
        return Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", 100, 1, 1_000));
    }

    private static BaseUnit findUnit(String unitId) throws SimulatorException {
        long id;
        try {
            id = Long.parseUnsignedLong(unitId);
        } catch (NumberFormatException error) {
            throw new SimulatorException("invalid_payload", "unitId 必须是十进制对象 ID", error);
        }
        GameObject object = GameObject.a(id, false);
        if (!(object instanceof BaseUnit)) throw new SimulatorException("unit_not_found", "找不到单位：" + unitId);
        return (BaseUnit) object;
    }

    private static String unitId(BaseUnit unit) {
        return unit == null ? null : Long.toUnsignedString(unit.objectId);
    }

    private static void addUnitId(JsonObject result, String name, BaseUnit unit) {
        if (unit == null) result.add(name, JsonNull.INSTANCE);
        else result.addProperty(name, unitId(unit));
    }
}
