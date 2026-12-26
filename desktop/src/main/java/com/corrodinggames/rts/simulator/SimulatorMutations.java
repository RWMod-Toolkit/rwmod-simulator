package com.corrodinggames.rts.simulator;

import android.graphics.PointF;
import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.ai.AIController;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.EditorOrBuilder;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitType;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.units.actions.ActionId;
import com.corrodinggames.rts.game.units.actions.ActionType;
import com.corrodinggames.rts.game.units.buildings.FactoryQueueInterface;
import com.corrodinggames.rts.game.units.buildings.Projectile;
import com.corrodinggames.rts.game.units.custom.AnimationSet;
import com.corrodinggames.rts.game.units.custom.AnimationTag;
import com.corrodinggames.rts.game.units.custom.CustomUnit;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.game.units.custom.condition.ResourceDefinition;
import com.corrodinggames.rts.game.units.custom.condition.StoredResourceEntry;
import com.corrodinggames.rts.game.units.custom.condition.resources.Resource;
import com.corrodinggames.rts.game.units.custom.logic.CustomAction;
import com.corrodinggames.rts.game.units.custom.logic.CustomActionDef;
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean;
import com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope;
import com.corrodinggames.rts.game.units.custom.price.UnitPrice;
import com.corrodinggames.rts.gameFramework.Command;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SimulatorMutations {
    private SimulatorMutations() {
    }

    static JsonObject apply(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "mutation payload");
        String kind = SimulatorProtocol.requireString(object, "kind", 64);
        return switch (kind) {
            case "completeAction" -> completeAction(object);
            case "queueAction" -> queueAction(object);
            case "selectUnit" -> selectUnit(object);
            case "centerCameraOnUnit" -> centerCameraOnUnit(object);
            case "executePositionAction" -> executePositionAction(object);
            case "killUnits" -> killUnits(object);
            case "setUnitProperty" -> setUnitProperty(object);
            case "triggerAction", "triggerConditionalAction" -> triggerAction(object, kind.equals("triggerConditionalAction"));
            case "resource" -> resource(object);
            case "memory" -> memory(object);
            case "teamTag" -> teamTag(object);
            case "unitTag" -> unitTag(object);
            case "freezeAi" -> freezeAi(object);
            default -> throw new SimulatorException("unsupported_mutation", "不支持的 mutation kind：" + kind);
        };
    }

    static boolean readOnly(JsonElement payload) {
        if (payload == null || !payload.isJsonObject()) return false;
        JsonObject object = payload.getAsJsonObject();
        JsonElement kind = object.get("kind");
        return kind != null && kind.isJsonPrimitive() && ("resource".equals(kind.getAsString()) || "memory".equals(kind.getAsString()))
                && new com.google.gson.JsonPrimitive("read").equals(object.get("operation"));
    }

    static JsonObject guardedQueue(JsonObject object) throws SimulatorException {
        if (!"queueAction".equals(SimulatorProtocol.requireString(object, "kind", 64))) {
            throw new SimulatorException("invalid_payload", "guarded_mutate 只支持 queueAction");
        }
        SimulatorUnitQueries.requireTarget(object);
        return queueAction(object);
    }

    static JsonObject applyHeadless(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "mutation payload");
        String kind = SimulatorProtocol.requireString(object, "kind", 64);
        return switch (kind) {
            case "completeAction", "queueAction", "executePositionAction", "killUnits", "setUnitProperty", "triggerAction", "triggerConditionalAction",
                    "resource", "memory", "teamTag", "unitTag", "freezeAi" -> apply(object);
            default -> throw new SimulatorException("unsupported_mutation", "headless 不支持 mutation kind：" + kind);
        };
    }

    private static JsonObject completeAction(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        BaseUnit unit = findUnit(unitId);
        if (!(unit instanceof FactoryQueueInterface)) {
            throw new SimulatorException("unit_has_no_action_queue", "单位没有可完成的行动队列：" + unitId);
        }
        FactoryQueueInterface queue = (FactoryQueueInterface) unit;
        boolean completed = !queue.dy();
        if (completed) {
            queue.dz();
        }
        JsonObject result = result("completeAction");
        result.addProperty("unitId", unitId);
        result.addProperty("completed", completed);
        return result;
    }

    private static JsonObject queueAction(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String actionId = SimulatorProtocol.requireString(object, "actionId", 512).trim();
        String operation = SimulatorProtocol.requireString(object, "operation", 16);
        if (actionId.isEmpty() || (!operation.equals("enqueue") && !operation.equals("cancel"))) {
            throw new SimulatorException("invalid_payload", "actionId 不能为空且 operation 必须是 enqueue 或 cancel");
        }
        OrderableUnit unit = requireOrderableUnit(findUnit(unitId), "queueAction");
        AbstractUnitAction action = findActionById(unit, actionId);
        if (object.has("expectedActionSection") && !SimulatorProtocol.requireString(object, "expectedActionSection", 512)
                .equals(SimulatorUnitQueries.actionSection(action))) {
            throw new SimulatorException("action_changed", "行动 ID 对应的节已变化，请重新查询");
        }
        if (action == null) {
            return queueActionResult(
                    unit, actionId, operation, false, "action_not_found", null, 0, 0, Map.of());
        }
        try (var check = SimulatorLogicTrace.inspect(unit, action, operation)) {
            JsonObject result = applyQueueAction(unit, action, actionId, operation);
            if (check != null) SimulatorLogicTrace.queueResult(unit, action, result);
            return result;
        }
    }

    private static JsonObject applyQueueAction(OrderableUnit unit, AbstractUnitAction action,
            String actionId, String operation) throws SimulatorException {
        String canonicalActionId = action.getActionIdString();
        List<QueueEntry> beforeEntries = queueEntries(unit);
        int beforeCount = queueCount(unit, action);
        String existingQueueItemId = lastQueueItemId(unit, canonicalActionId, beforeEntries);
        if (!action.b(unit)) {
            return queueActionResult(
                    unit, actionId, operation, false, "action_not_visible", existingQueueItemId,
                    beforeCount, beforeCount, Map.of());
        }
        boolean cancel = operation.equals("cancel");
        QueueEntry cancelledEntry = null;
        if (cancel) {
            if (beforeCount == 0) {
                return queueActionResult(
                        unit, actionId, operation, false, "action_not_queued", null, 0, 0, Map.of());
            }
            if (!SimulatorLogicTrace.gate(unit, action, "canPlayerCancel", action.canPlayerCancel(unit, true), "notCancellable")) {
                return queueActionResult(
                        unit, actionId, operation, false, "action_not_cancellable", existingQueueItemId,
                        beforeCount, beforeCount, Map.of());
            }
            cancelledEntry = lastQueueEntry(beforeEntries, canonicalActionId);
        } else {
            ActionType type = action.getActionType();
            if (type != ActionType.popupQueue && type != ActionType.none && type != ActionType.directToAction) {
                return queueActionResult(
                        unit, actionId, operation, false, "action_requires_target", existingQueueItemId,
                        beforeCount, beforeCount, Map.of());
            }
            if (action.isNotAvailable(unit)) {
                return queueActionResult(
                        unit, actionId, operation, false, "action_locked", existingQueueItemId,
                        beforeCount, beforeCount, Map.of());
            }
            String rejection = SimulatorLogicTrace.paymentRejection(unit, action);
            if (rejection != null) {
                return queueActionResult(
                        unit, actionId, operation, false, rejection, existingQueueItemId,
                        beforeCount, beforeCount, Map.of());
            }
        }

        UnitPrice price = action.getDisplayText();
        Map<String, Double> before = resourceValues(unit, price);
        unit.performUnitAction(action, cancel);
        List<QueueEntry> afterEntries = queueEntries(unit);
        int afterCount = queueCount(unit, action);
        boolean accepted = cancel ? afterCount < beforeCount : afterCount > beforeCount || action.getActionType() != ActionType.popupQueue;
        String queueItemId = null;
        if (accepted) {
            if (cancel) {
                queueItemId = cancelledEntry == null ? null : queueItemId(unit, cancelledEntry);
            } else {
                QueueEntry addedEntry = findAddedQueueEntry(beforeEntries, afterEntries, canonicalActionId);
                queueItemId = addedEntry == null ? lastQueueItemId(unit, canonicalActionId, afterEntries)
                        : queueItemId(unit, addedEntry);
            }
        } else {
            queueItemId = lastQueueItemId(unit, canonicalActionId, afterEntries);
        }
        return queueActionResult(
                unit,
                actionId,
                operation,
                accepted,
                accepted ? null : "action_rejected",
                queueItemId,
                beforeCount,
                afterCount,
                resourceChanges(before, resourceValues(unit, price)));
    }

    private static JsonObject queueActionResult(
            OrderableUnit unit,
            String actionId,
            String operation,
            boolean accepted,
            String failureReason,
            String queueItemId,
            int beforeCount,
            int afterCount,
            Map<String, double[]> changes) {
        String unitId = Long.toUnsignedString(unit.objectId);
        JsonObject result = result("queueAction");
        result.addProperty("unitId", unitId);
        result.addProperty("actionId", actionId);
        result.addProperty("operation", operation);
        result.addProperty("accepted", accepted);
        result.addProperty("queued", afterCount > 0);
        if (queueItemId != null) result.addProperty("queueItemId", queueItemId);
        else result.add("queueItemId", com.google.gson.JsonNull.INSTANCE);
        result.addProperty("queueCountBefore", beforeCount);
        result.addProperty("queueCountAfter", afterCount);
        JsonArray resourceChanges = new JsonArray();
        for (Map.Entry<String, double[]> entry : changes.entrySet()) {
            double[] values = entry.getValue();
            JsonObject change = new JsonObject();
            change.addProperty("resourceName", entry.getKey());
            change.addProperty("before", values[0]);
            change.addProperty("after", values[1]);
            change.addProperty("delta", values[1] - values[0]);
            resourceChanges.add(change);
        }
        result.add("resourceChanges", resourceChanges);
        if (failureReason == null) result.add("failureReason", com.google.gson.JsonNull.INSTANCE);
        else result.addProperty("failureReason", failureReason);
        return result;
    }

    /** 记录原版队列的全局位置，避免按行动分别计数导致分域 ID 与运行态不一致。 */
    private static List<QueueEntry> queueEntries(OrderableUnit unit) {
        if (!(unit instanceof FactoryQueueInterface)) return List.of();
        FactoryQueueInterface queue = (FactoryQueueInterface) unit;
        ArrayList<QueueEntry> entries = new ArrayList<>();
        for (int index = 0; index < queue.dx().size; index++) {
            Object raw = queue.dx().get(index);
            if (!(raw instanceof Projectile)) continue;
            Projectile queued = (Projectile) raw;
            String actionId = queued.j == null ? "<unknown>" : queued.j.getId();
            entries.add(new QueueEntry(queued, actionId, index));
        }
        return entries;
    }

    private static QueueEntry lastQueueEntry(List<QueueEntry> entries, String actionId) {
        for (int index = entries.size() - 1; index >= 0; index--) {
            QueueEntry entry = entries.get(index);
            if (entry.actionId.equals(actionId)) return entry;
        }
        return null;
    }

    private static String lastQueueItemId(OrderableUnit unit, String actionId, List<QueueEntry> entries) {
        QueueEntry entry = lastQueueEntry(entries, actionId);
        return entry == null ? null : queueItemId(unit, entry);
    }

    private static QueueEntry findAddedQueueEntry(
            List<QueueEntry> before,
            List<QueueEntry> after,
            String actionId) {
        for (QueueEntry candidate : after) {
            if (!candidate.actionId.equals(actionId)) continue;
            boolean existed = false;
            for (QueueEntry previous : before) {
                if (previous.item == candidate.item) {
                    existed = true;
                    break;
                }
            }
            if (!existed) return candidate;
        }
        return null;
    }

    private static String queueItemId(OrderableUnit unit, QueueEntry entry) {
        return SimulatorRecordIds.queue(unit, entry.actionId, entry.index);
    }

    private record QueueEntry(Projectile item, String actionId, int index) {
    }

    private static Map<String, double[]> resourceChanges(Map<String, Double> before, Map<String, Double> after) {
        Map<String, double[]> changes = new LinkedHashMap<>();
        for (Map.Entry<String, Double> entry : before.entrySet()) {
            double next = after.getOrDefault(entry.getKey(), entry.getValue());
            changes.put(entry.getKey(), new double[] {entry.getValue(), next});
        }
        return changes;
    }

    private static Map<String, Double> resourceValues(BaseUnit unit, UnitPrice price) {
        Map<String, Double> values = new LinkedHashMap<>();
        if (price.b != 0) values.put("credits", unit.team.credits);
        if (price.c != 0.0f) values.put("energy", (double) unit.currentEnergy);
        if (price.d != 0.0f) values.put("hp", (double) unit.currentHealth);
        if (price.e != 0.0f) values.put("shield", (double) unit.shield);
        if (price.f != 0) values.put("ammo", (double) unit.unitLevel);
        for (Object raw : price.k.b) {
            StoredResourceEntry entry = (StoredResourceEntry) raw;
            values.put(entry.a.b, entry.a.a(unit));
        }
        return values;
    }

    static JsonObject actionPrice(UnitPrice price) {
        JsonObject result = new JsonObject();
        result.addProperty("credits", price.b);
        result.addProperty("energy", price.c);
        result.addProperty("hp", price.d);
        result.addProperty("shield", price.e);
        result.addProperty("ammo", price.f);
        JsonArray custom = new JsonArray();
        for (Object raw : price.k.b) {
            StoredResourceEntry entry = (StoredResourceEntry) raw;
            JsonObject item = new JsonObject();
            item.addProperty("resourceName", entry.a.b);
            item.addProperty("amount", entry.b);
            custom.add(item);
        }
        result.add("custom", custom);
        return result;
    }

    static int queueCount(OrderableUnit unit, AbstractUnitAction action) {
        return unit instanceof FactoryQueueInterface
                ? ((FactoryQueueInterface) unit).a(action.getQueueId(), false)
                : 0;
    }

    private static JsonObject selectUnit(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        BaseUnit unit = findUnit(unitId);
        GameEngine gameEngine = GameEngine.getInstance();
        if (gameEngine == null || gameEngine.gameUI == null) {
            throw new SimulatorException("selection_unavailable", "当前会话尚未初始化单位选择界面");
        }
        gameEngine.gameUI.clearSelection();
        if (!gameEngine.gameUI.selectUnit(unit)) {
            throw new SimulatorException("unit_not_selectable", "单位当前不可选中：" + unitId);
        }
        JsonObject result = result("selectUnit");
        result.addProperty("unitId", unitId);
        result.addProperty("selected", true);
        result.addProperty("selectedUnitCount", gameEngine.gameUI.getSelectedUnitCount());
        return result;
    }

    private static JsonObject centerCameraOnUnit(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        BaseUnit unit = findUnit(unitId);
        if (unit.isDead || unit.isDestroyed) {
            throw new SimulatorException("unit_not_alive", "单位已经死亡或被销毁：" + unitId);
        }
        GameEngine gameEngine = GameEngine.getInstance();
        if (gameEngine == null) {
            throw new SimulatorException("camera_unavailable", "当前会话尚未初始化镜头");
        }
        gameEngine.centerViewpoint(unit.posX, unit.posY);
        gameEngine.clampCameraPosition();
        JsonObject result = result("centerCameraOnUnit");
        result.addProperty("unitId", unitId);
        result.addProperty("x", gameEngine.viewpointX + (gameEngine.viewpointWidth / 2.0f));
        result.addProperty("y", gameEngine.viewpointY + (gameEngine.visibleWorldHeight / 2.0f));
        result.addProperty("clamped", gameEngine.wasCameraClamped);
        return result;
    }

    private static JsonObject executePositionAction(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String targetKind = SimulatorProtocol.requireString(object, "targetKind", 16);
        String target = SimulatorProtocol.requireString(object, "target", 512).trim();
        if (target.isEmpty()) {
            throw new SimulatorException("invalid_payload", "target 不能为空");
        }
        float x = finiteFloat(object, "x");
        float y = finiteFloat(object, "y");
        GameEngine gameEngine = GameEngine.getInstance();
        if (gameEngine == null || gameEngine.gameUI == null || gameEngine.tileMap == null) {
            throw new SimulatorException("action_unavailable", "当前会话尚未初始化行动界面或地图");
        }
        if (x < 0.0f || y < 0.0f || x >= gameEngine.tileMap.getWorldWidth()
                || y >= gameEngine.tileMap.getWorldHeight()) {
            throw new SimulatorException("invalid_coordinates", "坐标不在当前地图范围内：" + x + "," + y);
        }

        BaseUnit baseUnit = findUnit(unitId);
        if (baseUnit.isDead || baseUnit.isDestroyed) {
            throw new SimulatorException("unit_not_alive", "单位已经死亡或被销毁：" + unitId);
        }
        OrderableUnit unit = requireOrderableUnit(baseUnit, "executePositionAction");
        if (!GameEngine.isHeadlessMode && !gameEngine.gameUI.canControlUnit(unit)) {
            throw new SimulatorException("unit_not_controllable", "当前玩家不能命令单位：" + unitId);
        }

        AbstractUnitAction action;
        if (targetKind.equals("action")) {
            action = findActionById(unit, target);
            if (action == null) {
                throw new SimulatorException("action_not_found", "单位行动列表中没有 actionId：" + target);
            }
            if (action.getActionType() == ActionType.placeBuilding) {
                throw new SimulatorException("action_requires_build_target", "放置建筑行动必须使用 build 目标类型：" + target);
            }
        } else if (targetKind.equals("build")) {
            action = findBuildAction(unit, target);
        } else {
            throw new SimulatorException("invalid_payload", "targetKind 必须是 action 或 build");
        }
        requireActionUsable(unit, action);

        float executedX = x;
        float executedY = y;
        if (targetKind.equals("action")) {
            if (action.getActionType() != ActionType.targetGround) {
                throw new SimulatorException("action_not_position_targeted", "行动不支持位置目标：" + target);
            }
            if (!unit.a(action, x, y)) {
                throw new SimulatorException("invalid_action_target", "行动不能在指定坐标执行：" + x + "," + y);
            }
            if (GameEngine.isHeadlessMode) {
                Command command = gameEngine.commandController.createCommandForTeam(unit.team);
                command.addUnitToCommand(unit);
                command.setActionTarget(action.getActionId(), new PointF(x, y), null);
            } else {
                gameEngine.gameUI.clearSelection();
                if (!gameEngine.gameUI.selectUnit(unit)) {
                    throw new SimulatorException("unit_not_selectable", "单位当前不可选中：" + unitId);
                }
                gameEngine.gameUI.executeUnitAction(action, x, y);
            }
        } else {
            UnitType unitType = action.getUnitType();
            BaseUnit preview = BaseUnit.canAttack(unitType);
            if (!(preview instanceof OrderableUnit)) {
                throw new SimulatorException("build_preview_unavailable", "无法创建建筑落点预览：" + target);
            }
            OrderableUnit building = (OrderableUnit) preview;
            gameEngine.tileMap.exportTmxToFile(x, y);
            executedX = gameEngine.tileMap.cursorTileX + building.getTileOffsetX();
            executedY = gameEngine.tileMap.cursorTileY + building.getTileOffsetY();
            building.setUnitTeam(unit.team);
            building.a(action.getQueueSize());
            boolean validPlacement;
            try {
                validPlacement = gameEngine.gameUI.validateBuildingPlacement(
                        building, executedX, executedY, false, false, unit);
            } finally {
                building.a(1);
            }
            if (!validPlacement) {
                throw new SimulatorException(
                        "invalid_build_placement", "建筑不能放置在指定坐标：" + executedX + "," + executedY);
            }
            Command command = GameEngine.isHeadlessMode
                    ? gameEngine.commandController.createCommandForTeam(unit.team) : gameEngine.gameUI.createBaseCommand();
            command.addUnitToCommand(unit);
            if (action.usesActionTarget()) {
                command.setActionTarget(action.getActionId(), new PointF(executedX, executedY), null);
            } else {
                command.setBuildTarget(executedX, executedY, unitType, action.getQueueSize());
            }
        }

        JsonObject result = result("executePositionAction");
        result.addProperty("unitId", unitId);
        result.addProperty("targetKind", targetKind);
        result.addProperty("target", target);
        result.addProperty("actionId", action.getActionIdString());
        result.addProperty("x", executedX);
        result.addProperty("y", executedY);
        result.addProperty("executed", true);
        return result;
    }

    private static JsonObject killUnits(JsonObject object) throws SimulatorException {
        JsonElement value = object.get("unitIds");
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() < 1
                || value.getAsJsonArray().size() > 10_000) {
            throw new SimulatorException("invalid_payload", "unitIds 必须是 1..10000 项的数组");
        }
        ArrayList<BaseUnit> units = new ArrayList<>();
        ArrayList<String> ids = new ArrayList<>();
        Set<String> unique = new HashSet<>();
        for (JsonElement item : value.getAsJsonArray()) {
            if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
                throw new SimulatorException("invalid_payload", "unitIds 必须全部是字符串对象 ID");
            }
            String unitId = item.getAsString();
            if (!unique.add(unitId)) {
                throw new SimulatorException("invalid_payload", "unitIds 不能重复：" + unitId);
            }
            units.add(findUnit(unitId));
            ids.add(unitId);
        }
        int killedCount = 0;
        for (BaseUnit unit : units) {
            if (!unit.isDead) {
                unit.markForDeath();
                unit.checkDeathOnZeroHp();
                killedCount++;
            }
        }
        JsonObject result = result("killUnits");
        JsonArray resultIds = new JsonArray();
        ids.forEach(resultIds::add);
        result.add("unitIds", resultIds);
        result.addProperty("killedCount", killedCount);
        return result;
    }

    private static JsonObject setUnitProperty(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String property = SimulatorProtocol.requireString(object, "property", 64);
        BaseUnit unit = findUnit(unitId);
        float value = finiteFloat(object, "value");
        switch (property) {
            case "x" -> unit.f(value, unit.posY);
            case "y" -> unit.f(unit.posX, value);
            case "z" -> unit.posZ = value;
            case "direction" -> unit.direction = value;
            case "health" -> {
                requireNonNegative(value, property);
                unit.o(value);
                unit.checkDeathOnZeroHp();
            }
            case "maxHealth" -> {
                int integer = positiveInteger(value, property);
                unit.maxHealth = integer;
                if (unit instanceof CustomUnit) {
                    CustomUnit custom = (CustomUnit) unit;
                    custom.dJ();
                    custom.y.maxHp = integer;
                }
            }
            case "armor" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.armour = value;
            }
            case "shield" -> {
                requireNonNegative(value, property);
                unit.shield = value;
            }
            case "maxShield" -> {
                int integer = nonNegativeInteger(value, property);
                unit.unitEnergyMax = integer;
                if (unit instanceof CustomUnit) {
                    CustomUnit custom = (CustomUnit) unit;
                    custom.dJ();
                    custom.y.maxShield = integer;
                }
            }
            case "energy" -> {
                requireNonNegative(value, property);
                unit.currentEnergy = value;
            }
            case "maxEnergy" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.maxEnergy = value;
            }
            case "buildProgress" -> {
                if (value < 0.0f || value > 1.0f) {
                    throw new SimulatorException("invalid_payload", "buildProgress 必须位于 0..1");
                }
                unit.r(value);
                unit.paidBuildProgress = value;
            }
            case "experience" -> unit.unitExperience = nonNegativeInteger(value, property);
            case "moveSpeed" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.moveSpeed = value;
            }
            case "maxTurnSpeed" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.maxTurnSpeed = value;
            }
            case "attackRange" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.maxAttackRange = value;
            }
            case "shootDamageMultiplier" -> {
                CustomUnit custom = requireCustomUnit(unit, property);
                requireNonNegative(value, property);
                custom.dJ();
                custom.y.shootDamageMultiplier = value;
            }
            default -> throw new SimulatorException("unsupported_unit_property", "不支持修改单位属性：" + property);
        }
        JsonObject result = result("setUnitProperty");
        result.addProperty("unitId", unitId);
        result.addProperty("property", property);
        result.addProperty("value", propertyValue(unit, property));
        return result;
    }

    private static JsonObject triggerAction(JsonObject object, boolean conditional) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String actionName = SimulatorProtocol.requireString(object, "actionName", 512).trim();
        if (actionName.isEmpty()) {
            throw new SimulatorException("invalid_payload", "actionName 不能为空");
        }
        CustomUnit unit = requireCustomUnit(findUnit(unitId), "triggerAction");
        AbstractUnitAction action = unit.validateActionId(ActionId.intern(actionName));
        if (action == null) {
            CustomUnitConfig config = unit.factoryUnitConfig != null ? unit.factoryUnitConfig : unit.unitConfig;
            CustomActionDef definition = config.findCustomActionDefByDisplayName(actionName);
            if (definition != null) {
                action = new CustomAction(definition, null);
            }
        }
        if (!(action instanceof CustomAction)) {
            throw new SimulatorException("action_not_found", "找不到自定义行动：" + actionName);
        }
        CustomAction customAction = (CustomAction) action;
        LogicBoolean condition = customAction.actionDef.requireConditional;
        PointF point = new PointF();
        point.x = unit.posX;
        point.y = unit.posY;
        boolean triggered = unit.triggerForSimulator(customAction, point, conditional);
        JsonObject result = result("triggerAction");
        result.addProperty("mode", conditional ? "conditional" : "direct");
        result.addProperty("hasCondition", condition != null);
        JsonArray bypassed = new JsonArray();
        if (condition != null && !conditional) bypassed.add("requireConditional");
        for (String item : new String[]{"price", "queue", "visibility", "lock"}) bypassed.add(item);
        result.add("bypassed", bypassed);
        result.addProperty("unitId", unitId);
        result.addProperty("actionName", actionName);
        result.addProperty("triggered", triggered);
        return result;
    }

    private static JsonObject resource(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String resourceName = SimulatorProtocol.requireString(object, "resourceName", 512).trim();
        String operation = SimulatorProtocol.requireString(object, "operation", 16);
        BaseUnit unit = findUnit(unitId);
        Resource resource = resolveResource(unit, resourceName);
        double current = resource.a(unit);
        if (!operation.equals("read")) {
            double amount = finiteDouble(object, "value");
            if (amount < 0.0d) {
                throw new SimulatorException("invalid_payload", "资源数值不能为负数");
            }
            double next = switch (operation) {
                case "add" -> current + amount;
                case "subtract" -> current - amount;
                case "set" -> amount;
                default -> throw new SimulatorException(
                        "invalid_payload", "资源 operation 必须是 read、add、subtract 或 set");
            };
            if (!Double.isFinite(next) || Math.abs(next) > Float.MAX_VALUE) {
                throw new SimulatorException("invalid_payload", "资源变更结果超出安全数值范围");
            }
            resource.a(unit, next);
        }
        JsonObject result = result("resource");
        result.addProperty("unitId", unitId);
        result.addProperty("resourceName", resourceName);
        result.addProperty("operation", operation);
        result.addProperty("value", resource.a(unit));
        return result;
    }

    private static JsonObject memory(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String memoryName = SimulatorProtocol.requireString(object, "memoryName", 512).trim();
        String operation = SimulatorProtocol.requireString(object, "operation", 16);
        CustomUnit unit = requireCustomUnit(findUnit(unitId), "memory");
        VariableScope.VariableDefinition definition = resolveMemoryDefinition(unit, memoryName);
        VariableScope.VariableData value = unit.unitVariables == null
                ? VariableScope.variableDataNull
                : unit.unitVariables.getDataObjectRaw(definition.name);
        switch (operation) {
            case "read" -> {
                // 只读操作在下方统一序列化。
            }
            case "set" -> value = memoryValue(object.get("value"), definition.type);
            case "setElement", "append" -> {
                VariableScope.VariableDataArray array = memoryArray(value, definition.type);
                int index = operation.equals("append")
                        ? array.getArraySize(unit)
                        : Math.toIntExact(SimulatorProtocol.requireInteger(object, "index", 0, 10_000));
                if (index > 10_000) {
                    throw new SimulatorException("memory_index_out_of_range", "Memory 数组索引必须位于 0..10000");
                }
                array.setDataAtIndex(memoryElementValue(object.get("value"), array.getElementReturnType()), index);
                value = array;
            }
            case "clear" -> value = emptyMemoryValue(definition.type);
            case "shrink" -> {
                VariableScope.VariableDataArray array = memoryArray(value, definition.type);
                array.shrink();
                value = array;
            }
            default -> throw new SimulatorException(
                    "invalid_payload", "Memory operation 必须是 read、set、setElement、append、clear 或 shrink");
        }
        if (!operation.equals("read")) {
            if (unit.unitVariables == null) unit.unitVariables = new VariableScope();
            unit.unitVariables.setDataRaw(definition.name, value);
        }

        JsonObject result = result("memory");
        result.addProperty("unitId", unitId);
        result.addProperty("memoryName", memoryName);
        result.addProperty("operation", operation);
        result.addProperty("valueType", memoryTypeName(definition.type));
        if (LogicBoolean.ReturnType.isArrayType(definition.type)) {
            VariableScope.VariableDataArray array = memoryArray(value, definition.type);
            int total = array.getArraySize(unit);
            int offset = object.has("offset")
                    ? Math.toIntExact(SimulatorProtocol.requireInteger(object, "offset", 0, 10_000)) : 0;
            int limit = object.has("limit")
                    ? Math.toIntExact(SimulatorProtocol.requireInteger(object, "limit", 1, 1_000)) : 100;
            int end = Math.min(total, offset + limit);
            JsonArray page = new JsonArray();
            for (int index = Math.min(offset, total); index < end; index++) {
                addMemoryArrayValue(page, array.readDataAtIndex(index), array.getElementReturnType());
            }
            result.add("value", page);
            result.addProperty("offset", offset);
            result.addProperty("limit", limit);
            result.addProperty("total", total);
            result.addProperty("hasMore", end < total);
        } else {
            addMemoryValue(result, "value", value, definition.type);
        }
        return result;
    }

    private static Resource resolveResource(BaseUnit unit, String name) throws SimulatorException {
        Set<Resource> matches = new LinkedHashSet<>();
        Resource builtIn = Resource.a(name);
        if (builtIn != null) {
            matches.add(builtIn);
        }
        boolean internalName = name.regionMatches(true, 0, "l_", 0, 2)
                || name.regionMatches(true, 0, "g_", 0, 2);
        if (unit instanceof CustomUnit) {
            CustomUnit custom = (CustomUnit) unit;
            addResourceMatches(matches, custom.factoryUnitConfig, name, internalName, false);
            if (custom.unitConfig != custom.factoryUnitConfig) {
                addResourceMatches(matches, custom.unitConfig, name, internalName, false);
            }
        }
        for (CustomUnitConfig config : CustomUnitConfig.activeConfigs) {
            addResourceMatches(matches, config, name, internalName, true);
        }
        Resource internal = Resource.b(name);
        if (internal != null) {
            matches.add(internal);
        }
        if (!internalName) {
            Resource local = Resource.b("l_" + name);
            Resource global = Resource.b("g_" + name);
            if (local != null) matches.add(local);
            if (global != null) matches.add(global);
        }
        if (matches.isEmpty()) {
            throw new SimulatorException("resource_not_found", "找不到资源：" + name);
        }
        if (matches.size() > 1) {
            throw new SimulatorException(
                    "resource_ambiguous", "资源名同时匹配多个定义，请使用 l_ 或 g_ 内部名称：" + name);
        }
        return matches.iterator().next();
    }

    private static void addResourceMatches(
            Set<Resource> matches,
            CustomUnitConfig config,
            String name,
            boolean internalName,
            boolean globalOnly) {
        if (config == null) return;
        for (ResourceDefinition definition : config.customResourcesList) {
            if (globalOnly && !definition.b.t) continue;
            String candidate = internalName ? definition.b.b : definition.a;
            if (candidate.equalsIgnoreCase(name)) {
                matches.add(definition.b);
            }
        }
    }

    private static VariableScope.VariableDefinition resolveMemoryDefinition(CustomUnit unit, String name)
            throws SimulatorException {
        CustomUnitConfig config = unit.factoryUnitConfig != null ? unit.factoryUnitConfig : unit.unitConfig;
        VariableScope.VariableDefinition definition = config.variableMapping.get(name);
        if (definition == null && config != unit.unitConfig) {
            definition = unit.unitConfig.variableMapping.get(name);
        }
        if (definition == null) {
            throw new SimulatorException("memory_not_found", "单位未声明 Memory：" + name);
        }
        if (definition.type != LogicBoolean.ReturnType.number
                && definition.type != LogicBoolean.ReturnType.bool
                && definition.type != LogicBoolean.ReturnType.string
                && definition.type != LogicBoolean.ReturnType.unit
                && !LogicBoolean.ReturnType.isArrayType(definition.type)) {
            throw new SimulatorException(
                    "unsupported_memory_type", "暂不支持读写该 Memory 类型：" + definition.type);
        }
        return definition;
    }

    private static VariableScope.VariableData memoryValue(
            JsonElement value,
            LogicBoolean.ReturnType type) throws SimulatorException {
        if (LogicBoolean.ReturnType.isArrayType(type)) {
            if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > 10_001) {
                throw new SimulatorException("invalid_payload", "数组 Memory set 需要最多 10001 项的数组 value");
            }
            VariableScope.VariableDataArray array = memoryArray(VariableScope.variableDataNull, type);
            int index = 0;
            for (JsonElement item : value.getAsJsonArray()) {
                array.setDataAtIndex(memoryElementValue(item, array.getElementReturnType()), index++);
            }
            return array;
        }
        return memoryElementValue(value, type);
    }

    private static VariableScope.VariableData memoryElementValue(
            JsonElement value,
            LogicBoolean.ReturnType type) throws SimulatorException {
        if (type == LogicBoolean.ReturnType.unit) {
            if (value == null || value.isJsonNull()) return new VariableScope.VariableDataUnit(null);
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
                throw new SimulatorException("invalid_payload", "unit Memory 只接受现存 unitId 或 null");
            }
            return new VariableScope.VariableDataUnit(findUnit(value.getAsString()));
        }
        if (value == null || !value.isJsonPrimitive()) {
            throw new SimulatorException("invalid_payload", "Memory value 类型与声明不匹配");
        }
        if (type == LogicBoolean.ReturnType.number) {
            double number;
            try {
                number = value.getAsDouble();
            } catch (NumberFormatException | UnsupportedOperationException error) {
                throw new SimulatorException("invalid_payload", "number Memory 需要有限数值", error);
            }
            if (!Double.isFinite(number) || Math.abs(number) > Float.MAX_VALUE) {
                throw new SimulatorException("invalid_payload", "number Memory 需要有限浮点数");
            }
            return new VariableScope.VariableDataNumber(number);
        }
        if (type == LogicBoolean.ReturnType.bool) {
            if (value.getAsJsonPrimitive().isBoolean()) {
                return new VariableScope.VariableDataBoolean(value.getAsBoolean());
            }
            String text = value.getAsString().trim();
            if (text.equalsIgnoreCase("true") || text.equals("1")) {
                return new VariableScope.VariableDataBoolean(true);
            }
            if (text.equalsIgnoreCase("false") || text.equals("0")) {
                return new VariableScope.VariableDataBoolean(false);
            }
            throw new SimulatorException("invalid_payload", "bool Memory 只接受 true、false、1 或 0");
        }
        if (!value.getAsJsonPrimitive().isString()) {
            throw new SimulatorException("invalid_payload", "string Memory 需要字符串");
        }
        String text = value.getAsString();
        if (text.length() > 4096) {
            throw new SimulatorException("invalid_payload", "string Memory 不能超过 4096 字符");
        }
        return new VariableScope.VariableDataString(text);
    }

    private static VariableScope.VariableDataArray memoryArray(
            VariableScope.VariableData value,
            LogicBoolean.ReturnType type) throws SimulatorException {
        if (!LogicBoolean.ReturnType.isArrayType(type)) {
            throw new SimulatorException("memory_not_array", "该 Memory 不是数组：" + type);
        }
        if (value instanceof VariableScope.VariableDataArray) {
            return (VariableScope.VariableDataArray) value;
        }
        return (VariableScope.VariableDataArray) emptyMemoryValue(type);
    }

    private static VariableScope.VariableData emptyMemoryValue(LogicBoolean.ReturnType type)
            throws SimulatorException {
        return switch (type) {
            case number -> new VariableScope.VariableDataNumber(0.0d);
            case bool -> new VariableScope.VariableDataBoolean(false);
            case string -> new VariableScope.VariableDataString("");
            case unit -> new VariableScope.VariableDataUnit(null);
            case numberArray -> new VariableScope.VariableDataNumberArray();
            case boolArray -> new VariableScope.VariableDataBoolArray();
            case unitArray -> new VariableScope.VariableDataUnitArray();
            default -> throw new SimulatorException("unsupported_memory_type", "不支持清理该 Memory 类型：" + type);
        };
    }

    private static String memoryTypeName(LogicBoolean.ReturnType type) {
        return LogicBoolean.ReturnType.toUserString(type);
    }

    private static void addMemoryValue(
            JsonObject result,
            String name,
            VariableScope.VariableData value,
            LogicBoolean.ReturnType type) {
        if (type == LogicBoolean.ReturnType.number) {
            result.addProperty(name, value.readNumber(null));
        } else if (type == LogicBoolean.ReturnType.bool) {
            result.addProperty(name, value.read(null));
        } else if (type == LogicBoolean.ReturnType.unit) {
            BaseUnit referenced = value.readUnit(null);
            if (referenced == null) result.add(name, com.google.gson.JsonNull.INSTANCE);
            else result.addProperty(name, Long.toString(referenced.objectId));
        } else {
            result.addProperty(name, value.readString(null));
        }
    }

    private static void addMemoryArrayValue(
            JsonArray result,
            VariableScope.VariableData value,
            LogicBoolean.ReturnType type) {
        if (type == LogicBoolean.ReturnType.number) {
            result.add(value.readNumber(null));
        } else if (type == LogicBoolean.ReturnType.bool) {
            result.add(value.read(null));
        } else {
            BaseUnit referenced = value.readUnit(null);
            if (referenced == null) result.add(com.google.gson.JsonNull.INSTANCE);
            else result.add(Long.toString(referenced.objectId));
        }
    }

    private static JsonObject teamTag(JsonObject object) throws SimulatorException {
        int teamId = Math.toIntExact(SimulatorProtocol.requireInteger(object, "teamId", 0, 99));
        String operation = SimulatorProtocol.requireString(object, "operation", 16);
        String tag = tagName(object);
        PlayerTeam team = PlayerTeam.k(teamId);
        if (team == null) {
            throw new SimulatorException("team_not_found", "找不到队伍：" + teamId);
        }
        AnimationSet value = AnimationTag.a(tag);
        applyTagOperation(operation, value, team);
        JsonObject result = result("teamTag");
        result.addProperty("teamId", teamId);
        result.addProperty("operation", operation);
        result.addProperty("tag", tag);
        result.add("tags", tags(team.getTeamAnimationSet()));
        return result;
    }

    private static JsonObject unitTag(JsonObject object) throws SimulatorException {
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String operation = SimulatorProtocol.requireString(object, "operation", 16);
        String tag = tagName(object);
        CustomUnit unit = requireCustomUnit(findUnit(unitId), "unitTag");
        AnimationSet value = AnimationTag.a(tag);
        switch (operation) {
            case "add" -> unit.a(value);
            case "remove" -> unit.b(value);
            case "set" -> unit.a(value, false);
            default -> throw new SimulatorException("invalid_payload", "标签 operation 必须是 add、remove 或 set");
        }
        JsonObject result = result("unitTag");
        result.addProperty("unitId", unitId);
        result.addProperty("operation", operation);
        result.addProperty("tag", tag);
        result.add("tags", tags(unit.getTags()));
        return result;
    }

    private static JsonObject freezeAi(JsonObject object) throws SimulatorException {
        JsonElement value = object.get("frozen");
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", "frozen 必须是布尔值");
        }
        return setAiFrozen(value.getAsBoolean());
    }

    static JsonObject setAiFrozen(boolean frozen) {
        EditorOrBuilder editor = EditorOrBuilder.L();
        if (editor != null) {
            editor.setAllAiFrozen(frozen);
        }
        int count = 0;
        for (PlayerTeam team : PlayerTeam.getTeams()) {
            if (team instanceof AIController) {
                if (editor == null) {
                    ((AIController) team).aiUnitManagementTimer = frozen ? Float.MAX_VALUE : 0.0f;
                }
                count++;
            }
        }
        JsonObject result = result("freezeAi");
        result.addProperty("frozen", frozen);
        result.addProperty("aiTeamCount", count);
        return result;
    }

    private static void applyTagOperation(String operation, AnimationSet value, PlayerTeam team)
            throws SimulatorException {
        switch (operation) {
            case "add" -> team.b(value);
            case "remove" -> team.c(value);
            case "set" -> team.a(value);
            default -> throw new SimulatorException("invalid_payload", "标签 operation 必须是 add、remove 或 set");
        }
    }

    private static String tagName(JsonObject object) throws SimulatorException {
        String tag = SimulatorProtocol.requireString(object, "tag", 128).trim();
        if (tag.isEmpty() || tag.indexOf(',') >= 0 || tag.indexOf('\r') >= 0 || tag.indexOf('\n') >= 0) {
            throw new SimulatorException("invalid_payload", "标签名不能为空且不能包含逗号或换行");
        }
        return tag;
    }

    static JsonArray tags(AnimationSet set) {
        JsonArray result = new JsonArray();
        if (set != null) {
            for (AnimationTag tag : set.a) {
                result.add(tag.toString());
            }
        }
        return result;
    }

    private static AbstractUnitAction findActionById(OrderableUnit unit, String actionId) {
        for (AbstractUnitAction action : unit.getAvailableActions()) {
            if (action.getActionIdString().equals(actionId)) {
                return action;
            }
        }
        return null;
    }

    private static AbstractUnitAction findBuildAction(OrderableUnit unit, String target)
            throws SimulatorException {
        AbstractUnitAction matchedType = null;
        StringBuilder candidates = new StringBuilder();
        for (AbstractUnitAction action : unit.getAvailableActions()) {
            UnitType unitType = action.getUnitType();
            if (action.getActionType() != ActionType.placeBuilding || unitType == null) {
                continue;
            }
            if (action.getActionIdString().equals(target)) {
                return action;
            }
            if (unitType.getUnitTypeDescriptionShort().equalsIgnoreCase(target)) {
                if (matchedType != null && candidates.length() == 0) candidates.append(matchedType.getActionIdString());
                if (matchedType != null && candidates.length() < 512) candidates.append(", ").append(action.getActionIdString());
                matchedType = action;
            }
        }
        if (candidates.length() > 0) {
            throw new SimulatorException("build_target_ambiguous", "建筑 " + target + " 匹配多个行动，请指定 actionId：" + candidates);
        }
        if (matchedType == null) {
            throw new SimulatorException("build_not_available", "建筑不在单位的可放置建筑列表中：" + target);
        }
        return matchedType;
    }

    private static void requireActionUsable(OrderableUnit unit, AbstractUnitAction action)
            throws SimulatorException {
        if (!action.b(unit)) {
            throw new SimulatorException("action_not_visible", "行动当前不可见：" + action.getActionIdString());
        }
        if (action.isNotAvailable(unit)) {
            throw new SimulatorException("action_locked", "行动当前被锁定：" + action.getActionIdString());
        }
        String rejection = SimulatorLogicTrace.paymentRejection(unit, action);
        if (rejection != null) throw new SimulatorException(rejection, "位置行动未通过执行条件：" + action.getActionIdString());
    }

    private static BaseUnit findUnit(String unitId) throws SimulatorException {
        try {
            BaseUnit unit = GameObject.a(Long.parseUnsignedLong(unitId), true);
            if (unit == null) {
                throw new SimulatorException("unit_not_found", "找不到单位：" + unitId);
            }
            return unit;
        } catch (NumberFormatException error) {
            throw new SimulatorException("invalid_payload", "unitId 格式无效", error);
        }
    }

    private static CustomUnit requireCustomUnit(BaseUnit unit, String operation) throws SimulatorException {
        if (!(unit instanceof CustomUnit)) {
            throw new SimulatorException("custom_unit_required", operation + " 只支持自定义单位");
        }
        return (CustomUnit) unit;
    }

    private static float propertyValue(BaseUnit unit, String property) throws SimulatorException {
        return switch (property) {
            case "x" -> unit.posX;
            case "y" -> unit.posY;
            case "z" -> unit.posZ;
            case "direction" -> unit.direction;
            case "health" -> unit.currentHealth;
            case "maxHealth" -> unit.maxHealth;
            case "armor" -> unit instanceof CustomUnit ? ((CustomUnit) unit).y.armour : unit.unitArmor;
            case "shield" -> unit.shield;
            case "maxShield" -> unit.unitEnergyMax;
            case "energy" -> unit.currentEnergy;
            case "maxEnergy" -> unit.bd();
            case "buildProgress" -> unit.buildProgress;
            case "experience" -> unit.unitExperience;
            case "moveSpeed" -> requireOrderableUnit(unit, property).getMoveSpeed();
            case "maxTurnSpeed" -> requireOrderableUnit(unit, property).getMaxTurnSpeed();
            case "attackRange" -> requireOrderableUnit(unit, property).m();
            case "shootDamageMultiplier" -> requireCustomUnit(unit, property).y.shootDamageMultiplier;
            default -> throw new SimulatorException("unsupported_unit_property", "不支持读取单位属性：" + property);
        };
    }

    private static OrderableUnit requireOrderableUnit(BaseUnit unit, String property) throws SimulatorException {
        if (!(unit instanceof OrderableUnit)) {
            throw new SimulatorException("orderable_unit_required", property + " 只支持可命令单位");
        }
        return (OrderableUnit) unit;
    }

    private static float finiteFloat(JsonObject object, String name) throws SimulatorException {
        double value = finiteDouble(object, name);
        if (Math.abs(value) > Float.MAX_VALUE) {
            throw new SimulatorException("invalid_payload", name + " 超出浮点数范围");
        }
        return (float) value;
    }

    private static double finiteDouble(JsonObject object, String name) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值");
        }
        try {
            double result = value.getAsDouble();
            if (!Double.isFinite(result)) {
                throw new SimulatorException("invalid_payload", name + " 必须是有限数值");
            }
            return result;
        } catch (NumberFormatException error) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值", error);
        }
    }

    private static void requireNonNegative(float value, String property) throws SimulatorException {
        if (value < 0.0f) {
            throw new SimulatorException("invalid_payload", property + " 不能为负数");
        }
    }

    private static int positiveInteger(float value, String property) throws SimulatorException {
        int result = nonNegativeInteger(value, property);
        if (result == 0) {
            throw new SimulatorException("invalid_payload", property + " 必须大于 0");
        }
        return result;
    }

    private static int nonNegativeInteger(float value, String property) throws SimulatorException {
        if (value < 0.0f || value > Integer.MAX_VALUE || value != Math.rint(value)) {
            throw new SimulatorException("invalid_payload", property + " 必须是非负整数");
        }
        return (int) value;
    }

    private static JsonObject result(String kind) {
        JsonObject result = new JsonObject();
        result.addProperty("kind", kind);
        return result;
    }
}
