package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitType;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.units.custom.CustomProjectileTemplate;
import com.corrodinggames.rts.game.units.custom.CustomUnit;
import com.corrodinggames.rts.game.units.custom.logic.CustomAction;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class SimulatorUnitQueries {
    private SimulatorUnitQueries() {
    }

    static JsonObject units(GameLogic engine, JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "units payload");
        Set<String> unitIds = stringSet(object, "unitIds", 20);
        Set<String> recordIds = stringSet(object, "recordIds", 2_048);
        Set<String> names = stringSet(object, "names", 512);
        Set<String> types = stringSet(object, "types", 512);
        Set<String> tags = stringSet(object, "tags", 128);
        Set<Integer> teamIds = integerSet(object, "teamIds", -1, 99);
        Boolean alive = optionalBoolean(object, "alive");
        Boolean selected = optionalBoolean(object, "selected");
        Boolean custom = optionalBoolean(object, "custom");
        int limit = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", 100, 1, 10_000));
        int offset = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "offset", 0, 0, Integer.MAX_VALUE));

        ArrayList<BaseUnit> matches = new ArrayList<>();
        for (BaseUnit unit : BaseUnit.getGlobalUnitList()) {
            if (matches(unit, unitIds, recordIds, names, types, tags, teamIds, alive, selected, custom)) {
                matches.add(unit);
            }
        }
        matches.sort((left, right) -> Long.compareUnsigned(left.objectId, right.objectId));

        JsonArray details = new JsonArray();
        for (int i = offset; i < matches.size() && i - offset < limit; i++) {
            details.add(unitDetails(matches.get(i)));
        }
        JsonObject result = new JsonObject();
        result.addProperty("total", matches.size());
        result.addProperty("limit", limit);
        if (object.has("offset")) result.addProperty("offset", offset);
        result.addProperty("truncated", matches.size() - offset > limit);
        result.add("unitDetails", details);
        return result;
    }

    static JsonObject unitActions(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "unit_actions payload");
        boolean paged = object.has("offset") || object.has("limit");
        int offset = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "offset", 0, 0, Integer.MAX_VALUE));
        int limit = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", paged ? 100 : Integer.MAX_VALUE, 1, 10_000));
        int visible = 0;
        BaseUnit unit = findUnit(SimulatorProtocol.requireString(object, "unitId", 20));
        JsonArray actions = new JsonArray();
        JsonArray buildableUnits = new JsonArray();
        if (unit instanceof OrderableUnit) {
            for (AbstractUnitAction action : ((OrderableUnit) unit).getAvailableActions()) {
                boolean locked, affordable;
                try (var check = SimulatorLogicTrace.inspect(unit, action, "unit_actions")) {
                    if (!action.b(unit)) continue;
                    if (visible++ < offset || actions.size() >= limit) continue;
                    locked = action.isNotAvailable(unit);
                    affordable = action.canAfford(unit, false);
                }
                UnitType target = action.getUnitType();
                JsonObject item = new JsonObject();
                item.addProperty("actionId", action.getActionIdString());
                String section = actionSection(action);
                if (section != null) item.addProperty("actionSection", section);
                item.addProperty("recordId", SimulatorRecordIds.action(unit, action));
                String title = action.getDisplayName(unit);
                item.addProperty("name", title);
                item.addProperty("title", title);
                item.addProperty("description", action.getDescriptionForUnit(unit));
                item.addProperty("actionType", action.getActionType().name());
                item.addProperty("displayType", action.getActionDisplayType().name());
                item.addProperty("visible", true);
                item.addProperty("locked", locked);
                if (locked && action instanceof CustomAction) {
                    String message = action.getIcon(unit);
                    if (message != null && !message.isBlank()) {
                        item.addProperty("lockMessage", message.substring(0, Math.min(1024, message.length())));
                    }
                }
                item.addProperty("affordable", affordable);
                item.addProperty("queueCount", SimulatorMutations.queueCount((OrderableUnit) unit, action));
                item.add("price", SimulatorMutations.actionPrice(action.getDisplayText()));
                addUnitType(item, target);
                actions.add(item);
                if (target != null) {
                    JsonObject buildable = new JsonObject();
                    buildable.addProperty("actionId", action.getActionIdString());
                    buildable.addProperty("recordId", SimulatorRecordIds.action(unit, action));
                    buildable.addProperty("unitType", target.getUnitTypeDescriptionShort());
                    buildable.addProperty("unitName", target.getUnitName());
                    buildable.addProperty("locked", locked);
                    buildable.addProperty("affordable", affordable);
                    buildableUnits.add(buildable);
                }
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("unitId", Long.toUnsignedString(unit.objectId));
        result.addProperty("recordId", SimulatorRecordIds.unit(unit));
        result.add("actions", actions);
        result.add("buildableUnits", buildableUnits);
        if (paged) {
            result.addProperty("total", visible);
            result.addProperty("offset", offset);
            result.addProperty("limit", limit);
            result.addProperty("truncated", visible - offset > limit);
        }
        return result;
    }

    static String actionSection(AbstractUnitAction action) {
        return action instanceof CustomAction custom && custom.actionDef.displayName != null
                ? "action_" + custom.actionDef.displayName : null;
    }

    static void requireTarget(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        BaseUnit unit = findUnit(unitId);
        Set<String> types = object.has("expectedType")
                ? Set.of(normalize(SimulatorProtocol.requireString(object, "expectedType", 512))) : Set.of();
        Set<Integer> teams = object.has("expectedTeamId")
                ? Set.of((int) SimulatorProtocol.requireInteger(object, "expectedTeamId", -1, 99)) : Set.of();
        Set<String> tags = stringSet(object, "expectedTags", 128);
        if (object.has("expectedTags") && object.getAsJsonArray("expectedTags").size() > 128) {
            throw new SimulatorException("invalid_payload", "expectedTags 最多 128 项");
        }
        if (!matches(unit, Set.of(), Set.of(), Set.of(), types, tags, teams, true, null, null)) {
            throw new SimulatorException("target_changed", "单位已死亡或不再匹配筛选条件");
        }
        if (object.has("hostId") || object.has("slot")) {
            BaseUnit host = findUnit(SimulatorProtocol.requireString(object, "hostId", 20));
            String slot = SimulatorProtocol.requireString(object, "slot", 512);
            int count = 0;
            for (JsonElement raw : SimulatorRuntimeQueries.attachmentSlots(host)) {
                JsonObject item = raw.getAsJsonObject();
                if (!slot.equals(item.get("name").getAsString())) continue;
                if (!new JsonPrimitive(unitId).equals(item.get("unitId"))) {
                    throw new SimulatorException("scenario_slot_mismatch", "挂点已被清空或替换");
                }
                count++;
            }
            if (count != 1 || !isAlive(host)) throw new SimulatorException("scenario_slot_mismatch", "宿主或挂点已变化");
        }
    }

    static JsonObject unit(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "unit payload");
        return unitDetails(findUnit(SimulatorProtocol.requireString(object, "unitId", 20)));
    }

    static JsonObject unitDetails(BaseUnit unit) {
        UnitType type = unit.r();
        JsonObject result = new JsonObject();
        result.addProperty("unitId", Long.toUnsignedString(unit.objectId));
        result.addProperty("recordId", SimulatorRecordIds.unit(unit));
        result.addProperty("unitType", type == null ? unit.getClass().getSimpleName() : type.getUnitTypeDescriptionShort());
        result.addProperty("unitName", type == null ? unit.getClass().getSimpleName() : type.getUnitName());
        result.addProperty("teamId", unit.team == null ? -1 : unit.team.teamId);
        result.addProperty("x", unit.posX);
        result.addProperty("y", unit.posY);
        result.addProperty("z", unit.posZ);
        result.addProperty("direction", unit.direction);
        result.addProperty("health", unit.currentHealth);
        result.addProperty("maxHealth", unit.maxHealth);
        result.addProperty("armor", unit instanceof CustomUnit ? ((CustomUnit) unit).y.armour : unit.unitArmor);
        result.addProperty("shield", unit.shield);
        result.addProperty("maxShield", unit.unitEnergyMax);
        result.addProperty("energy", unit.currentEnergy);
        result.addProperty("maxEnergy", unit.bd());
        result.addProperty("buildProgress", unit.buildProgress);
        result.addProperty("experience", unit.unitExperience);
        result.add("tags", SimulatorMutations.tags(unit.getTags()));
        result.addProperty("radius", unit.radius);
        result.addProperty("custom", unit instanceof CustomUnit);
        result.addProperty("selected", unit.isSelected);
        result.addProperty("alive", isAlive(unit));
        if (unit instanceof OrderableUnit) {
            OrderableUnit orderable = (OrderableUnit) unit;
            result.addProperty("moveSpeed", orderable.getMoveSpeed());
            result.addProperty("maxTurnSpeed", orderable.getMaxTurnSpeed());
            result.addProperty("attackRange", orderable.m());
        } else {
            result.add("moveSpeed", JsonNull.INSTANCE);
            result.add("maxTurnSpeed", JsonNull.INSTANCE);
            result.add("attackRange", JsonNull.INSTANCE);
        }
        addDamage(result, unit);
        result.addProperty("dead", unit.isDead);
        result.addProperty("destroyed", unit.isDestroyed);
        result.addProperty("active", unit.isActive);
        return result;
    }

    private static boolean matches(
            BaseUnit unit,
            Set<String> unitIds,
            Set<String> recordIds,
            Set<String> names,
            Set<String> types,
            Set<String> tags,
            Set<Integer> teamIds,
            Boolean alive,
            Boolean selected,
            Boolean custom) {
        UnitType type = unit.r();
        if (!unitIds.isEmpty() && !unitIds.contains(Long.toUnsignedString(unit.objectId))) return false;
        if (!recordIds.isEmpty() && !recordIds.contains(SimulatorRecordIds.unit(unit))) return false;
        if (!names.isEmpty() && (type == null || !names.contains(normalize(type.getUnitName())))) return false;
        if (!types.isEmpty() && (type == null || !types.contains(normalize(type.getUnitTypeDescriptionShort())))) return false;
        if (!teamIds.isEmpty() && !teamIds.contains(unit.team == null ? -1 : unit.team.teamId)) return false;
        if (alive != null && alive != isAlive(unit)) return false;
        if (selected != null && selected != unit.isSelected) return false;
        if (custom != null && custom != (unit instanceof CustomUnit)) return false;
        if (!tags.isEmpty()) {
            Set<String> actual = new HashSet<>();
            for (JsonElement tag : SimulatorMutations.tags(unit.getTags())) actual.add(normalize(tag.getAsString()));
            if (!actual.containsAll(tags)) return false;
        }
        return true;
    }

    private static Set<String> stringSet(JsonObject object, String name, int maxLength) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null) return Set.of();
        if (!value.isJsonArray() || value.getAsJsonArray().size() > 1_000) {
            throw new SimulatorException("invalid_payload", name + " 必须是最多 1000 项的字符串数组");
        }
        Set<String> result = new HashSet<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new SimulatorException("invalid_payload", name + " 必须是字符串数组");
            }
            String text = item.getAsString().trim();
            if (text.isEmpty() || text.length() > maxLength) {
                throw new SimulatorException("invalid_payload", name + " 包含空值或过长值");
            }
            result.add(name.equals("unitIds") ? text : normalize(text));
        }
        return result;
    }

    private static Set<Integer> integerSet(JsonObject object, String name, int min, int max)
            throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null) return Set.of();
        if (!value.isJsonArray() || value.getAsJsonArray().size() > 100) {
            throw new SimulatorException("invalid_payload", name + " 必须是最多 100 项的整数数组");
        }
        Set<Integer> result = new HashSet<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) {
                throw new SimulatorException("invalid_payload", name + " 必须是整数数组");
            }
            try {
                int number = item.getAsInt();
                if (number < min || number > max || item.getAsDouble() != number) throw new NumberFormatException();
                result.add(number);
            } catch (NumberFormatException error) {
                throw new SimulatorException("invalid_payload", name + " 包含范围外整数", error);
            }
        }
        return result;
    }

    private static Boolean optionalBoolean(JsonObject object, String name) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", name + " 必须是布尔值");
        }
        return value.getAsBoolean();
    }

    private static BaseUnit findUnit(String unitId) throws SimulatorException {
        try {
            BaseUnit unit = com.corrodinggames.rts.gameFramework.GameObject.a(Long.parseUnsignedLong(unitId), true);
            if (unit == null) throw new SimulatorException("unit_not_found", "找不到单位：" + unitId);
            return unit;
        } catch (NumberFormatException error) {
            throw new SimulatorException("invalid_payload", "unitId 格式无效", error);
        }
    }

    private static boolean isAlive(BaseUnit unit) {
        return !unit.isDead && !unit.isDestroyed;
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static void addUnitType(JsonObject result, UnitType type) {
        if (type == null) {
            result.add("unitType", JsonNull.INSTANCE);
            result.add("unitName", JsonNull.INSTANCE);
        } else {
            result.addProperty("unitType", type.getUnitTypeDescriptionShort());
            result.addProperty("unitName", type.getUnitName());
        }
    }

    private static void addDamage(JsonObject result, BaseUnit unit) {
        if (!(unit instanceof CustomUnit)) {
            result.add("damage", JsonNull.INSTANCE);
            result.add("directDamage", JsonNull.INSTANCE);
            result.add("areaDamage", JsonNull.INSTANCE);
            return;
        }
        CustomUnit custom = (CustomUnit) unit;
        CustomProjectileTemplate[] projectiles = custom.unitConfig.projectileTemplatesById;
        if (projectiles == null || projectiles.length == 0) {
            result.add("damage", JsonNull.INSTANCE);
            result.add("directDamage", JsonNull.INSTANCE);
            result.add("areaDamage", JsonNull.INSTANCE);
            return;
        }
        float directDamage = 0.0f;
        float areaDamage = 0.0f;
        for (CustomProjectileTemplate projectile : projectiles) {
            if (projectile != null) {
                directDamage = Math.max(directDamage, projectile.b);
                areaDamage = Math.max(areaDamage, projectile.c);
            }
        }
        float multiplier = custom.y.shootDamageMultiplier;
        directDamage *= multiplier;
        areaDamage *= multiplier;
        result.addProperty("damage", Math.max(directDamage, areaDamage));
        result.addProperty("directDamage", directDamage);
        result.addProperty("areaDamage", areaDamage);
    }
}
