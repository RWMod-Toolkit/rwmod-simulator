package com.corrodinggames.rts.simulator;

import android.graphics.PointF;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.ProjectileTemplate;
import com.corrodinggames.rts.game.ai.AIController;
import com.corrodinggames.rts.game.ai.AIStrategyNode;
import com.corrodinggames.rts.game.ai.behaviors.AIBehavior;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.EditorOrBuilder;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitCommand;
import com.corrodinggames.rts.game.units.UnitType;
import com.corrodinggames.rts.game.units.actions.ActionId;
import com.corrodinggames.rts.game.units.custom.AnimationSet;
import com.corrodinggames.rts.game.units.custom.CustomProjectileTemplate;
import com.corrodinggames.rts.game.units.custom.CustomUnit;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.game.units.custom.condition.ResourceDefinition;
import com.corrodinggames.rts.game.units.custom.condition.resources.Resource;
import com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope;
import com.corrodinggames.rts.gameFramework.Command;
import com.corrodinggames.rts.gameFramework.CommandTarget;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.corrodinggames.rts.gameFramework.Utility;
import com.corrodinggames.rts.gameFramework.network.ChecksumField;
import com.corrodinggames.rts.gameFramework.network.GameOutputStream;
import com.corrodinggames.rts.gameFramework.network.GameStateChecksum;
import com.corrodinggames.rts.gameFramework.path.PathEngine;
import com.corrodinggames.rts.gameFramework.pathfinding.Path;
import com.corrodinggames.rts.gameFramework.pathfinding.PathPoint;
import com.corrodinggames.rts.gameFramework.utility.FastArrayList;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedList;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class SimulatorState {
    private static final Set<String> PROJECTILE_STATE_FIELDS = Set.of(
            "A", "B", "C", "D", "E", "F", "G", "H", "J", "K", "L", "M", "P", "Q", "R", "S", "T",
            "U", "V", "W", "X", "Y", "Z", "aa", "aA", "ab", "aB", "ac", "aC", "ad", "aD", "ae",
            "aE", "af", "ag", "aG", "ah", "aH", "ai", "aI", "aj", "aJ", "ak", "aK", "al", "aL",
            "am", "aM", "an", "aN", "ao", "aO", "ap", "aQ", "ar", "aR", "as", "aS", "at", "au",
            "aU", "av", "aV", "aw", "aW", "ax", "aX", "ay", "aY", "az", "bn", "g", "h", "i", "j",
            "k", "l", "m", "n", "o", "p", "q", "r", "s", "t", "x", "y", "z");
    private static final Set<String> COMMAND_STATE_FIELDS = Set.of(
            "isReplayCommand", "scheduledTick", "createdTick", "team", "unitCommand", "targetPoint", "targetUnit",
            "attackMode", "rallyPoint", "sourceTeam", "allowedTeamMask", "isSystemAction", "gameSpeedChange",
            "systemFloat", "systemActionType", "isQueued", "isInstantCommand", "stopCurrentAction", "isHighPriority",
            "actionId", "clearExistingOrders", "hasProcessedTargets");
    private static final Set<String> AI_CONTROLLER_STATE_FIELDS = Set.of(
            "mapWidth", "mapHeight", "mapSeed", "baseCount", "advancedBaseCount", "attackGroupCount",
            "landAttackGroupCount", "airAttackGroupCount", "builderGroupCount", "waterBuilderGroupCount",
            "totalBuilderUnits", "transporterGroupCount", "activeTransporterGroupCount", "constructingBaseCount",
            "nextStrategyId", "aiFlags", "aiEnabled", "attackTimerEasy", "attackTimerNormal", "attackTimerHard",
            "attackTimerInsane", "resourceMultiplierEasy", "resourceMultiplierNormal", "resourceMultiplierHard",
            "resourceMultiplierInsane", "globalTimer", "attackTimersUpdateCounter", "pathfindingUpdateTimer",
            "attackRangeMultiplier", "canBuild", "isAggressive", "enableScouting", "unitProductionTimer",
            "unitCount", "buildingCount", "enableNaval", "enableAirForce", "enableExperimentalUnits",
            "avoidDamageZone", "isReadyForAttack", "hasSufficientUnitsForAttack",
            "isWaitingForBetterAttackTiming", "isAttackAllowed", "attackCooldownTimer", "difficultyLevel",
            "aiUnitManagementTimer", "unitsToProcess");
    private static final Set<String> AI_STRATEGY_STATE_FIELDS = Set.of(
            "posX", "posY", "radius", "isDestroyed");
    private static final Set<String> PATH_ID_FIELDS = Set.of(
            "e", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p", "q", "isLowPriority", "s");
    private static final Set<String> PATH_STATE_FIELDS = Set.of(
            "e", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p", "q", "isLowPriority", "s", "t",
            "u", "w");
    private static final Field SHARED_RANDOM_A = field(Utility.class, "a");
    private static final Field SHARED_RANDOM_B = field(Utility.class, "b");
    private static final Field VARIABLE_NAMES = field(VariableScope.class, "variableNames");
    private static final Field VARIABLE_DATA = field(VariableScope.class, "variableData");
    private static final Field VARIABLE_NUMBER = field(VariableScope.VariableDataNumber.class, "number");
    private static final Field VARIABLE_BOOLEAN = field(VariableScope.VariableDataBoolean.class, "bool");
    private static final Field VARIABLE_STRING = field(VariableScope.VariableDataString.class, "text");
    private static final Field VARIABLE_UNIT = field(VariableScope.VariableDataUnit.class, "unit");
    private static final Field COMMAND_SELECTED_UNITS = field(Command.class, "selectedUnits");
    private static final Field COMMAND_PENDING_UNIT_IDS = field(Command.class, "pendingUnitIds");
    private static final Field COMMAND_TARGETS = field(Command.class, "commandTargets");
    private static final Field AI_STRATEGY_NODES = field(AIController.class, "strategyNodes");
    private static final Field AI_ACTIVE_STRATEGIES = field(AIController.class, "activeStrategies");
    private static final Field ACTIVE_PATHS = field(PathEngine.class, "I");
    private static final Field EDITOR_AI_FROZEN = field(EditorOrBuilder.class, "controlPointPaints");

    private SimulatorState() {
    }

    public static Snapshot capture(GameLogic engine) throws SimulatorException {
        // ponytail: 异步路径节点不进默认哈希，需要检查节点时使用按需 trace。
        JsonObject engineState = new JsonObject();
        engineState.addProperty("tick", engine.currentTick);
        engineState.addProperty("seed", engine.globalSeed);
        engineState.addProperty("gameTimeMillis", engine.gameTimeMillis);

        List<BaseUnit> orderedUnits = new ArrayList<>();
        for (BaseUnit unit : BaseUnit.getGlobalUnitList()) {
            orderedUnits.add(unit);
        }
        orderedUnits.sort(Comparator.comparingLong(unit -> unit.objectId));

        JsonArray teams = new JsonArray();
        List<PlayerTeam> orderedTeams = new ArrayList<>(PlayerTeam.getTeams(true));
        orderedTeams.sort(Comparator.comparingInt(team -> team.teamId));
        engineState.addProperty("aiFrozen", aiFrozen(orderedTeams));
        Map<String, Resource> globalResources = globalResources();
        for (PlayerTeam team : orderedTeams) {
            JsonObject item = new JsonObject();
            item.addProperty("teamId", team.teamId);
            item.addProperty("active", team.isTeamActive);
            item.addProperty("controlledByAI", team.isTeamControlledByAI);
            item.addProperty("creditsBits", doubleBits(team.credits));
            item.addProperty("energyBits", doubleBits(team.energy));
            item.addProperty("unitCount", team.teamUnitCount);
            item.addProperty("colorId", team.teamColorId);
            item.addProperty("defeated", team.isTeamDefeated);
            item.addProperty("spectator", team.isTeamSpectator);
            item.addProperty("victory", team.isTeamVictory);
            item.addProperty("wipedOut", team.isTeamWipedOut);
            item.add("tags", tags(team.getTeamAnimationSet()));
            item.add("customResources", resourceValues(team, globalResources));
            teams.add(item);
        }

        JsonArray units = new JsonArray();
        for (BaseUnit unit : orderedUnits) {
            JsonObject item = new JsonObject();
            item.addProperty("id", Long.toUnsignedString(unit.objectId));
            item.addProperty("type", unit.r() == null
                    ? unit.getClass().getSimpleName()
                    : unit.r().getUnitTypeDescriptionShort());
            item.addProperty("teamId", unit.team == null ? -1 : unit.team.teamId);
            item.addProperty("xBits", floatBits(unit.posX));
            item.addProperty("yBits", floatBits(unit.posY));
            item.addProperty("zBits", floatBits(unit.posZ));
            item.addProperty("directionBits", floatBits(unit.direction));
            item.addProperty("healthBits", floatBits(unit.currentHealth));
            item.addProperty("maxHealthBits", floatBits(unit.maxHealth));
            item.addProperty("armorBits", floatBits(
                    unit instanceof CustomUnit ? ((CustomUnit) unit).y.armour : unit.unitArmor));
            item.addProperty("shieldBits", floatBits(unit.shield));
            item.addProperty("maxShieldBits", floatBits(unit.unitEnergyMax));
            item.addProperty("energyBits", floatBits(unit.currentEnergy));
            item.addProperty("maxEnergyBits", floatBits(unit.bd()));
            item.addProperty("buildProgressBits", floatBits(unit.buildProgress));
            item.addProperty("experienceBits", floatBits(unit.unitExperience));
            item.addProperty("dead", unit.isDead);
            item.addProperty("destroyed", unit.isDestroyed);
            item.addProperty("active", unit.isActive);
            if (unit instanceof OrderableUnit) {
                OrderableUnit orderable = (OrderableUnit) unit;
                item.addProperty("moveSpeedBits", floatBits(orderable.getMoveSpeed()));
                item.addProperty("maxTurnSpeedBits", floatBits(orderable.getMaxTurnSpeed()));
                item.addProperty("attackRangeBits", floatBits(orderable.m()));
            }
            if (unit instanceof CustomUnit) {
                CustomUnit custom = (CustomUnit) unit;
                item.addProperty("shootDamageMultiplierBits", floatBits(custom.y.shootDamageMultiplier));
                item.add("tags", tags(custom.getTags()));
                item.add("customResources", resourceValues(custom, localResources(custom)));
            }
            units.add(item);
        }

        JsonArray projectiles = new JsonArray();
        List<Projectile> orderedProjectiles = new ArrayList<>();
        for (int index = 0; index < Projectile.a.size; index++) {
            orderedProjectiles.add(Projectile.a.get(index));
        }
        orderedProjectiles.sort(Comparator.comparingLong(projectile -> projectile.objectId));
        for (Projectile projectile : orderedProjectiles) {
            JsonObject item = new JsonObject();
            item.addProperty("id", Long.toUnsignedString(projectile.objectId));
            item.addProperty("xBits", floatBits(projectile.posX));
            item.addProperty("yBits", floatBits(projectile.posY));
            item.addProperty("zBits", floatBits(projectile.posZ));
            item.addProperty("destroyed", projectile.isDestroyed);
            item.add("state", captureFields(projectile, Projectile.class, PROJECTILE_STATE_FIELDS));
            projectiles.add(item);
        }

        JsonArray ai = captureAI(orderedTeams);
        JsonArray paths = capturePaths(engine);
        JsonObject nativeChecksum = captureNativeChecksum();

        JsonArray tasks = new JsonArray();
        for (BaseUnit unit : orderedUnits) {
            if (!(unit instanceof OrderableUnit)) {
                continue;
            }
            OrderableUnit orderable = (OrderableUnit) unit;
            for (int index = 0; index < orderable.getWaypointCount(); index++) {
                UnitCommand waypoint = orderable.getWaypointAt(index);
                if (waypoint == null) {
                    continue;
                }
                JsonObject item = new JsonObject();
                String unitId = Long.toUnsignedString(unit.objectId);
                item.addProperty("id", unitId + ":" + index);
                item.addProperty("unitId", unitId);
                item.addProperty("index", index);
                item.add("state", captureFields(waypoint, UnitCommand.class, null));
                tasks.add(item);
            }
        }

        JsonArray commands = new JsonArray();
        captureCommands(commands, "pending", engine.commandController.pendingCommands);
        captureCommands(commands, "executed", engine.commandController.executedCommands);
        captureCommands(commands, "queued", engine.commandController.queuedCommands);

        JsonObject rng = new JsonObject();
        rng.addProperty("globalSeed", engine.globalSeed);
        rng.addProperty("tick", engine.currentTick);
        rng.addProperty("nextUnitId", Long.toUnsignedString(engine.networkEngine.nextUnitId));
        rng.addProperty("sharedRandomAHash", serializedObjectHash(SHARED_RANDOM_A));
        rng.addProperty("sharedRandomBHash", serializedObjectHash(SHARED_RANDOM_B));

        JsonArray modRuntime = new JsonArray();
        for (BaseUnit unit : orderedUnits) {
            if (unit.unitVariables == null || unit.unitVariables.isEmpty()) {
                continue;
            }
            JsonObject item = new JsonObject();
            item.addProperty("id", Long.toUnsignedString(unit.objectId));
            item.add("variables", captureVariables(unit.unitVariables));
            modRuntime.add(item);
        }

        JsonObject state = engineState.deepCopy();
        state.add("teams", teams);
        state.add("units", units);
        state.add("projectiles", projectiles);
        state.add("ai", ai);
        state.add("paths", paths);
        state.add("tasks", tasks);
        state.add("commands", commands);
        state.add("rng", rng);
        state.add("modRuntime", modRuntime);
        JsonObject hashes = new JsonObject();
        hashes.addProperty("engine", hash(engineState));
        hashes.addProperty("teams", hash(teams));
        hashes.addProperty("units", hash(units));
        hashes.addProperty("projectiles", hash(projectiles));
        hashes.addProperty("ai", hash(ai));
        hashes.addProperty("paths", hash(paths));
        hashes.addProperty("tasks", hash(tasks));
        hashes.addProperty("commands", hash(commands));
        hashes.addProperty("rng", hash(rng));
        hashes.addProperty("modRuntime", hash(modRuntime));
        hashes.addProperty("overall", hash(state));
        // 原版校验和只作辅助诊断，不参与权威 SHA-256 或字段增量。
        state.add("nativeChecksum", nativeChecksum);
        state.add("hashes", hashes);
        return new Snapshot(state, hashes);
    }

    private static boolean aiFrozen(List<PlayerTeam> teams) throws SimulatorException {
        EditorOrBuilder editor = EditorOrBuilder.L();
        if (editor != null) {
            return readField(EDITOR_AI_FROZEN, editor, Boolean.class);
        }
        boolean found = false;
        for (PlayerTeam team : teams) {
            if (team instanceof AIController) {
                found = true;
                if (((AIController) team).aiUnitManagementTimer != Float.MAX_VALUE) return false;
            }
        }
        return found;
    }

    private static JsonArray tags(AnimationSet value) {
        JsonArray result = new JsonArray();
        if (value == null) return result;
        Arrays.stream(value.a)
                .map(Object::toString)
                .sorted()
                .forEach(result::add);
        return result;
    }

    private static Map<String, Resource> globalResources() {
        Map<String, Resource> result = new TreeMap<>();
        for (CustomUnitConfig config : CustomUnitConfig.activeConfigs) {
            addResources(result, config, true);
        }
        return result;
    }

    private static Map<String, Resource> localResources(CustomUnit unit) {
        Map<String, Resource> result = new TreeMap<>();
        addResources(result, unit.factoryUnitConfig, false);
        if (unit.unitConfig != unit.factoryUnitConfig) {
            addResources(result, unit.unitConfig, false);
        }
        return result;
    }

    private static void addResources(
            Map<String, Resource> resources, CustomUnitConfig config, boolean global) {
        if (config == null) return;
        for (ResourceDefinition definition : config.customResourcesList) {
            if (definition.b.t == global) {
                resources.put(definition.b.b, definition.b);
            }
        }
    }

    private static JsonObject resourceValues(BaseUnit unit, Map<String, Resource> resources) {
        JsonObject result = new JsonObject();
        for (Map.Entry<String, Resource> entry : resources.entrySet()) {
            result.addProperty(entry.getKey(), doubleBits(entry.getValue().a(unit)));
        }
        return result;
    }

    private static JsonObject resourceValues(PlayerTeam team, Map<String, Resource> resources) {
        JsonObject result = new JsonObject();
        for (Map.Entry<String, Resource> entry : resources.entrySet()) {
            result.addProperty(entry.getKey(), doubleBits(team.c(entry.getValue())));
        }
        return result;
    }

    private static JsonArray captureAI(List<PlayerTeam> teams) throws SimulatorException {
        JsonArray result = new JsonArray();
        for (PlayerTeam team : teams) {
            if (!(team instanceof AIController)) {
                continue;
            }
            AIController controller = (AIController) team;
            Object strategySource = readField(AI_STRATEGY_NODES, controller, Object.class);
            if (!(strategySource instanceof Iterable<?>)) {
                throw new SimulatorException("state_capture_failed", "原版 AI 策略集合类型无效");
            }
            List<AIStrategyNode> strategies = new ArrayList<>();
            for (Object value : (Iterable<?>) strategySource) {
                if (!(value instanceof AIStrategyNode)) {
                    throw new SimulatorException("state_capture_failed", "原版 AI 策略项类型无效");
                }
                strategies.add((AIStrategyNode) value);
            }

            JsonObject item = new JsonObject();
            item.addProperty("teamId", controller.teamId);
            JsonObject controllerState = captureFields(
                    controller,
                    AIController.class,
                    AI_CONTROLLER_STATE_FIELDS);
            controllerState.add(
                    "activeStrategyIds",
                    stateValue(readField(AI_ACTIVE_STRATEGIES, controller, Object.class)));
            item.add("state", controllerState);

            List<JsonObject> strategyItems = new ArrayList<>();
            for (int index = 0; index < strategies.size(); index++) {
                AIStrategyNode strategy = strategies.get(index);
                JsonObject strategyItem = new JsonObject();
                strategyItem.addProperty("id", strategy.strategyId);
                strategyItem.addProperty("type", strategy.getClass().getSimpleName());
                strategyItem.addProperty("order", index);
                strategyItem.add("state", captureFields(
                        strategy,
                        AIStrategyNode.class,
                        AI_STRATEGY_STATE_FIELDS));
                strategyItems.add(strategyItem);
            }
            strategyItems.sort(Comparator.comparingInt(value -> value.get("id").getAsInt()));
            JsonArray strategyArray = new JsonArray();
            strategyItems.forEach(strategyArray::add);
            item.add("strategies", strategyArray);

            JsonArray behaviors = new JsonArray();
            for (int index = 0; index < controller.aiBehaviors.size; index++) {
                Object value = controller.aiBehaviors.get(index);
                if (!(value instanceof AIBehavior)) {
                    throw new SimulatorException("state_capture_failed", "原版 AI 行为项类型无效");
                }
                AIBehavior behavior = (AIBehavior) value;
                JsonObject behaviorItem = new JsonObject();
                behaviorItem.addProperty("id", behavior.a().name() + ":" + index);
                behaviorItem.addProperty("type", behavior.a().name());
                behaviors.add(behaviorItem);
            }
            item.add("behaviors", behaviors);
            item.addProperty("nestedStateHash", nestedAIStateHash(strategies, controller.aiBehaviors));
            result.add(item);
        }
        return result;
    }

    private static String nestedAIStateHash(List<AIStrategyNode> strategies, FastArrayList<?> behaviors)
            throws SimulatorException {
        try {
            GameOutputStream output = new GameOutputStream();
            output.writeInt(strategies.size());
            for (AIStrategyNode strategy : strategies) {
                output.writeInt(strategy.strategyId);
                strategy.a(output);
            }
            output.writeInt(behaviors.size);
            for (int index = 0; index < behaviors.size; index++) {
                AIBehavior behavior = (AIBehavior) behaviors.get(index);
                output.writeEnumOrdinal(behavior.a());
                behavior.a(output);
            }
            return SimulatorProtocol.sha256(output.toByteArray());
        } catch (IOException | ClassCastException e) {
            throw new SimulatorException("state_capture_failed", "无法捕获原版 AI 嵌套状态", e);
        }
    }

    private static JsonArray capturePaths(GameLogic engine) throws SimulatorException {
        JsonArray result = new JsonArray();
        for (PathEntry entry : activePathEntries(engine)) {
            JsonObject item = new JsonObject();
            item.addProperty("id", entry.id());
            item.add("state", captureFields(entry.path(), Path.class, PATH_STATE_FIELDS));
            result.add(item);
        }
        return result;
    }

    public static JsonObject tracePathNodes(
            GameLogic engine,
            int epoch,
            String pathId,
            int cursor,
            int limit) throws SimulatorException {
        PathEntry target = null;
        for (PathEntry entry : activePathEntries(engine)) {
            if (entry.id().equals(pathId)) {
                target = entry;
                break;
            }
        }
        if (target == null) {
            throw new SimulatorException("trace_target_not_found", "找不到活动路径：" + pathId);
        }

        JsonArray items = new JsonArray();
        int total;
        int nextCursor;
        synchronized (engine.pathfindingEngine.G) {
            LinkedList<?> nodes = target.path().a();
            total = nodes == null ? 0 : nodes.size();
            if (cursor > total) {
                throw new SimulatorException("invalid_payload", "trace cursor 超出路径节点范围");
            }
            nextCursor = (int) Math.min((long) cursor + limit, total);
            if (nodes != null) {
                int index = 0;
                for (Object value : nodes) {
                    if (index >= nextCursor) {
                        break;
                    }
                    if (index >= cursor) {
                        if (!(value instanceof PathPoint)) {
                            throw new SimulatorException("trace_failed", "原版路径节点类型无效");
                        }
                        PathPoint point = (PathPoint) value;
                        JsonObject item = new JsonObject();
                        item.addProperty("index", index);
                        item.addProperty("tileX", point.a);
                        item.addProperty("tileY", point.b);
                        items.add(item);
                    }
                    index++;
                }
            }
        }

        JsonObject result = new JsonObject();
        result.addProperty("kind", "pathNodes");
        result.addProperty("pathId", pathId);
        result.addProperty("epoch", epoch);
        result.addProperty("tick", engine.currentTick);
        result.addProperty("cursor", cursor);
        result.addProperty("nextCursor", nextCursor);
        result.addProperty("hasMore", nextCursor < total);
        result.addProperty("total", total);
        result.add("items", items);
        return result;
    }

    private static List<PathEntry> activePathEntries(GameLogic engine) throws SimulatorException {
        Object source = readField(ACTIVE_PATHS, engine.pathfindingEngine, Object.class);
        if (!(source instanceof Iterable<?>)) {
            throw new SimulatorException("state_capture_failed", "原版路径集合类型无效");
        }
        TreeMap<String, Integer> occurrences = new TreeMap<>();
        List<PathEntry> items = new ArrayList<>();
        for (Object value : (Iterable<?>) source) {
            if (!(value instanceof Path)) {
                throw new SimulatorException("state_capture_failed", "原版路径项类型无效");
            }
            Path path = (Path) value;
            String baseId = hash(captureFields(path, Path.class, PATH_ID_FIELDS));
            int occurrence = occurrences.getOrDefault(baseId, 0);
            occurrences.put(baseId, occurrence + 1);
            items.add(new PathEntry(baseId + ":" + occurrence, path));
        }
        items.sort(Comparator.comparing(PathEntry::id));
        return items;
    }

    private static JsonObject captureNativeChecksum() {
        GameStateChecksum checksum = new GameStateChecksum();
        checksum.computeChecksums();
        JsonObject result = new JsonObject();
        result.addProperty("total", Long.toString(checksum.totalChecksum));
        JsonArray fields = new JsonArray();
        for (ChecksumField field : checksum.fields) {
            JsonObject item = new JsonObject();
            item.addProperty("label", field.label);
            item.addProperty("value", Long.toString(field.value));
            fields.add(item);
        }
        result.add("fields", fields);
        return result;
    }

    private static void captureCommands(JsonArray target, String queue, List<Command> commands)
            throws SimulatorException {
        for (int index = 0; index < commands.size(); index++) {
            Command command = commands.get(index);
            JsonObject item = new JsonObject();
            item.addProperty("id", queue + ":" + index);
            item.addProperty("queue", queue);
            item.addProperty("index", index);
            item.add("state", captureFields(command, Command.class, COMMAND_STATE_FIELDS));
            item.add("selectedUnitIds", stateValue(readField(COMMAND_SELECTED_UNITS, command, Object.class)));
            item.add("pendingUnitIds", stateValue(readField(COMMAND_PENDING_UNIT_IDS, command, Object.class)));
            item.add("targets", stateValue(readField(COMMAND_TARGETS, command, Object.class)));
            target.add(item);
        }
    }

    private static JsonObject captureVariables(VariableScope scope) throws SimulatorException {
        TreeMap<String, VariableScope.VariableData> variables = new TreeMap<>();
        VariableScope.VariableName[] names = readField(VARIABLE_NAMES, scope, VariableScope.VariableName[].class);
        VariableScope.VariableData[] data = readField(VARIABLE_DATA, scope, VariableScope.VariableData[].class);
        for (int index = 0; index < names.length; index++) {
            VariableScope.VariableName name = names[index];
            if (name != null) {
                variables.put(name.getId(), index < data.length ? data[index] : null);
            }
        }
        JsonObject result = new JsonObject();
        for (Map.Entry<String, VariableScope.VariableData> entry : variables.entrySet()) {
            result.add(entry.getKey(), variableValue(entry.getValue()));
        }
        return result;
    }

    private static JsonElement variableValue(VariableScope.VariableData data) throws SimulatorException {
        if (data == null || data instanceof VariableScope.VariableDataNull) {
            return JsonNull.INSTANCE;
        }
        JsonObject result = new JsonObject();
        result.addProperty("type", data.getReturnType().name());
        if (data instanceof VariableScope.VariableDataNumber) {
            result.addProperty("valueBits", doubleBits(readField(VARIABLE_NUMBER, data, Double.class)));
        } else if (data instanceof VariableScope.VariableDataBoolean) {
            result.addProperty("value", readField(VARIABLE_BOOLEAN, data, Boolean.class));
        } else if (data instanceof VariableScope.VariableDataString) {
            result.addProperty("value", readField(VARIABLE_STRING, data, String.class));
        } else if (data instanceof VariableScope.VariableDataUnit) {
            result.add("value", objectId(readField(VARIABLE_UNIT, data, BaseUnit.class)));
        } else if (data instanceof VariableScope.VariableDataArray) {
            VariableScope.VariableDataArray array = (VariableScope.VariableDataArray) data;
            JsonArray values = new JsonArray();
            for (int index = 0; index < array.getArraySize(null); index++) {
                if (array instanceof VariableScope.VariableDataNumberArray) {
                    values.add(floatBits(array.readNumberIndex(index)));
                } else {
                    values.add(variableValue(array.readDataAtIndex(index)));
                }
            }
            result.add("value", values);
        } else {
            throw new SimulatorException(
                    "state_capture_failed",
                    "不支持的模组变量类型：" + data.getClass().getName());
        }
        return result;
    }

    private static <T> T readField(Field field, Object target, Class<T> type) throws SimulatorException {
        try {
            return type.cast(field.get(target));
        } catch (IllegalAccessException | ClassCastException e) {
            throw new SimulatorException("state_capture_failed", "无法读取原版状态字段：" + field.getName(), e);
        }
    }

    private static JsonObject captureFields(Object source, Class<?> type, Set<String> names)
            throws SimulatorException {
        Field[] fields = type.getDeclaredFields();
        Arrays.sort(fields, Comparator.comparing(Field::getName));
        JsonObject result = new JsonObject();
        try {
            for (Field field : fields) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) || (names == null && !Modifier.isPublic(modifiers))) {
                    continue;
                }
                if (names != null && !names.contains(field.getName())) {
                    continue;
                }
                if (!Modifier.isPublic(modifiers)) {
                    field.setAccessible(true);
                }
                JsonElement value = stateValue(field.get(source));
                if (value != null) {
                    result.add(field.getName(), value);
                }
            }
        } catch (IllegalAccessException | SecurityException e) {
            throw new SimulatorException("state_capture_failed", "无法读取原版状态字段", e);
        }
        return result;
    }

    private static JsonElement stateValue(Object value) throws SimulatorException {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof Boolean) {
            return new JsonPrimitive((Boolean) value);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer) {
            return new JsonPrimitive(((Number) value).intValue());
        }
        if (value instanceof Long) {
            return new JsonPrimitive(Long.toUnsignedString((Long) value));
        }
        if (value instanceof Float) {
            return new JsonPrimitive(floatBits((Float) value));
        }
        if (value instanceof Double) {
            return new JsonPrimitive(doubleBits((Double) value));
        }
        if (value instanceof Character || value instanceof String) {
            return new JsonPrimitive(value.toString());
        }
        if (value instanceof Enum<?>) {
            return new JsonPrimitive(((Enum<?>) value).name());
        }
        if (value instanceof GameObject) {
            return objectId((GameObject) value);
        }
        if (value instanceof PlayerTeam) {
            return new JsonPrimitive(((PlayerTeam) value).teamId);
        }
        if (value instanceof AIStrategyNode) {
            return new JsonPrimitive(((AIStrategyNode) value).strategyId);
        }
        if (value instanceof PointF) {
            JsonObject point = new JsonObject();
            point.addProperty("xBits", floatBits(((PointF) value).x));
            point.addProperty("yBits", floatBits(((PointF) value).y));
            return point;
        }
        if (value instanceof UnitType) {
            return new JsonPrimitive(((UnitType) value).getUnitTypeDescriptionShort());
        }
        if (value instanceof ActionId) {
            return new JsonPrimitive(((ActionId) value).getId());
        }
        if (value instanceof Path) {
            return new JsonPrimitive(((Path) value).e);
        }
        if (value instanceof AnimationSet) {
            return new JsonPrimitive(value.toString());
        }
        if (value instanceof CustomProjectileTemplate) {
            CustomProjectileTemplate template = (CustomProjectileTemplate) value;
            JsonObject identity = new JsonObject();
            identity.addProperty("kind", "custom");
            identity.addProperty("name", template.projectileName);
            identity.addProperty("id", template.projectileId);
            return identity;
        }
        if (value instanceof ProjectileTemplate) {
            JsonObject identity = new JsonObject();
            identity.addProperty("kind", "builtin");
            return identity;
        }
        if (value instanceof UnitCommand) {
            return captureFields(value, UnitCommand.class, null);
        }
        if (value instanceof CommandTarget) {
            return captureFields(value, CommandTarget.class, null);
        }
        if (value instanceof FastArrayList<?>) {
            JsonArray items = new JsonArray();
            FastArrayList<?> list = (FastArrayList<?>) value;
            for (int index = 0; index < list.size; index++) {
                Object item = list.get(index);
                JsonElement encoded = stateValue(item);
                items.add(encoded == null ? JsonNull.INSTANCE : encoded);
            }
            return items;
        }
        if (value instanceof Iterable<?>) {
            JsonArray items = new JsonArray();
            for (Object item : (Iterable<?>) value) {
                JsonElement encoded = stateValue(item);
                items.add(encoded == null ? JsonNull.INSTANCE : encoded);
            }
            return items;
        }
        if (value.getClass().isArray() && value.getClass().getComponentType().isPrimitive()) {
            JsonArray items = new JsonArray();
            for (int index = 0; index < Array.getLength(value); index++) {
                JsonElement encoded = stateValue(Array.get(value, index));
                items.add(encoded == null ? JsonNull.INSTANCE : encoded);
            }
            return items;
        }
        return null;
    }

    private static JsonElement objectId(GameObject object) {
        return object == null ? JsonNull.INSTANCE : new JsonPrimitive(Long.toUnsignedString(object.objectId));
    }

    private static Field field(Class<?> type, String name) {
        try {
            Field field = type.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("找不到原版 1.15 状态字段：" + type.getName() + "." + name, e);
        }
    }

    private static String serializedObjectHash(Field field) throws SimulatorException {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
                output.writeObject(field.get(null));
            }
            return SimulatorProtocol.sha256(bytes.toByteArray());
        } catch (IllegalAccessException | IOException e) {
            throw new SimulatorException("state_capture_failed", "无法捕获原版 RNG 状态", e);
        }
    }

    private static String floatBits(float value) {
        return Integer.toHexString(Float.floatToRawIntBits(value));
    }

    private static String doubleBits(double value) {
        return Long.toHexString(Double.doubleToRawLongBits(value));
    }

    private static String hash(JsonElement value) {
        return SimulatorProtocol.sha256(SimulatorProtocol.GSON.toJson(value));
    }

    private record PathEntry(String id, Path path) {
    }

    private static void addValueChange(JsonArray changes, String path, JsonElement before, JsonElement after) {
        if (before.equals(after)) {
            return;
        }
        if (before.isJsonObject() && after.isJsonObject()) {
            JsonObject beforeObject = before.getAsJsonObject();
            JsonObject afterObject = after.getAsJsonObject();
            TreeSet<String> fields = new TreeSet<>(beforeObject.keySet());
            fields.addAll(afterObject.keySet());
            for (String field : fields) {
                JsonElement beforeValue = beforeObject.get(field);
                JsonElement afterValue = afterObject.get(field);
                String childPath = path + "/" + escapePointer(field);
                if (beforeValue == null || afterValue == null) {
                    addChange(changes, childPath, beforeValue, afterValue);
                } else {
                    addValueChange(changes, childPath, beforeValue, afterValue);
                }
            }
            return;
        }
        if (before.isJsonArray() && after.isJsonArray()) {
            JsonArray beforeArray = before.getAsJsonArray();
            JsonArray afterArray = after.getAsJsonArray();
            int size = Math.max(beforeArray.size(), afterArray.size());
            for (int index = 0; index < size; index++) {
                JsonElement beforeValue = index < beforeArray.size() ? beforeArray.get(index) : null;
                JsonElement afterValue = index < afterArray.size() ? afterArray.get(index) : null;
                String childPath = path + "/" + index;
                if (beforeValue == null || afterValue == null) {
                    addChange(changes, childPath, beforeValue, afterValue);
                } else {
                    addValueChange(changes, childPath, beforeValue, afterValue);
                }
            }
            return;
        }
        addChange(changes, path, before, after);
    }

    private static void addChange(JsonArray changes, String path, JsonElement before, JsonElement after) {
        JsonObject change = new JsonObject();
        change.addProperty("path", path);
        change.add("before", before == null ? JsonNull.INSTANCE : before.deepCopy());
        change.add("after", after == null ? JsonNull.INSTANCE : after.deepCopy());
        changes.add(change);
    }

    private static void addEntityChange(
            JsonArray changes,
            String collection,
            String key,
            JsonObject before,
            JsonObject after) {
        String path = "/" + collection + "/" + escapePointer(key);
        if (before == null || after == null) {
            JsonObject change = new JsonObject();
            change.addProperty("path", path);
            change.add("before", before == null ? JsonNull.INSTANCE : before.deepCopy());
            change.add("after", after == null ? JsonNull.INSTANCE : after.deepCopy());
            changes.add(change);
            return;
        }
        TreeSet<String> fields = new TreeSet<>(before.keySet());
        fields.addAll(after.keySet());
        for (String field : fields) {
            JsonElement beforeValue = before.get(field);
            JsonElement afterValue = after.get(field);
            if (beforeValue == null || afterValue == null) {
                JsonObject change = new JsonObject();
                change.addProperty("path", path + "/" + escapePointer(field));
                change.add("before", beforeValue == null ? JsonNull.INSTANCE : beforeValue.deepCopy());
                change.add("after", afterValue == null ? JsonNull.INSTANCE : afterValue.deepCopy());
                changes.add(change);
            } else {
                addValueChange(changes, path + "/" + escapePointer(field), beforeValue, afterValue);
            }
        }
    }

    private static void addEntityChanges(
            JsonArray changes,
            String collection,
            String keyField,
            JsonArray before,
            JsonArray after) {
        Map<String, JsonObject> beforeByKey = entitiesByKey(before, keyField);
        Map<String, JsonObject> afterByKey = entitiesByKey(after, keyField);
        TreeSet<String> keys = new TreeSet<>(beforeByKey.keySet());
        keys.addAll(afterByKey.keySet());
        for (String key : keys) {
            addEntityChange(changes, collection, key, beforeByKey.get(key), afterByKey.get(key));
        }
    }

    private static void addObjectChanges(
            JsonArray changes,
            String path,
            JsonObject before,
            JsonObject after) {
        TreeSet<String> fields = new TreeSet<>(before.keySet());
        fields.addAll(after.keySet());
        for (String field : fields) {
            JsonElement beforeValue = before.get(field);
            JsonElement afterValue = after.get(field);
            if (beforeValue == null || afterValue == null) {
                addChange(changes, path + "/" + escapePointer(field), beforeValue, afterValue);
            } else {
                addValueChange(changes, path + "/" + escapePointer(field), beforeValue, afterValue);
            }
        }
    }

    private static Map<String, JsonObject> entitiesByKey(JsonArray values, String keyField) {
        TreeMap<String, JsonObject> result = new TreeMap<>();
        for (JsonElement value : values) {
            JsonObject object = value.getAsJsonObject();
            result.put(object.get(keyField).getAsString(), object);
        }
        return result;
    }

    private static String escapePointer(String value) {
        return value.replace("~", "~0").replace("/", "~1");
    }

    public static final class Snapshot {
        private final JsonObject value;
        private final JsonObject hashes;

        private Snapshot(JsonObject value, JsonObject hashes) {
            this.value = value;
            this.hashes = hashes;
        }

        public JsonObject value() {
            return this.value.deepCopy();
        }

        public String hash() {
            return this.hashes.get("overall").getAsString();
        }

        public JsonObject hashes() {
            return this.hashes.deepCopy();
        }

        public JsonObject nativeChecksum() {
            return this.value.getAsJsonObject("nativeChecksum").deepCopy();
        }

        public JsonObject deltaFrom(Snapshot previous) {
            JsonArray changes = new JsonArray();
            addValueChange(changes, "/tick", previous.value.get("tick"), this.value.get("tick"));
            addValueChange(changes, "/seed", previous.value.get("seed"), this.value.get("seed"));
            addValueChange(
                    changes,
                    "/gameTimeMillis",
                    previous.value.get("gameTimeMillis"),
                    this.value.get("gameTimeMillis"));
            addValueChange(
                    changes,
                    "/aiFrozen",
                    previous.value.get("aiFrozen"),
                    this.value.get("aiFrozen"));
            addEntityChanges(
                    changes,
                    "teams",
                    "teamId",
                    previous.value.getAsJsonArray("teams"),
                    this.value.getAsJsonArray("teams"));
            addEntityChanges(
                    changes,
                    "units",
                    "id",
                    previous.value.getAsJsonArray("units"),
                    this.value.getAsJsonArray("units"));
            addEntityChanges(
                    changes,
                    "projectiles",
                    "id",
                    previous.value.getAsJsonArray("projectiles"),
                    this.value.getAsJsonArray("projectiles"));
            addEntityChanges(
                    changes,
                    "ai",
                    "teamId",
                    previous.value.getAsJsonArray("ai"),
                    this.value.getAsJsonArray("ai"));
            addEntityChanges(
                    changes,
                    "paths",
                    "id",
                    previous.value.getAsJsonArray("paths"),
                    this.value.getAsJsonArray("paths"));
            addEntityChanges(
                    changes,
                    "tasks",
                    "id",
                    previous.value.getAsJsonArray("tasks"),
                    this.value.getAsJsonArray("tasks"));
            addEntityChanges(
                    changes,
                    "commands",
                    "id",
                    previous.value.getAsJsonArray("commands"),
                    this.value.getAsJsonArray("commands"));
            addObjectChanges(
                    changes,
                    "/rng",
                    previous.value.getAsJsonObject("rng"),
                    this.value.getAsJsonObject("rng"));
            addEntityChanges(
                    changes,
                    "modRuntime",
                    "id",
                    previous.value.getAsJsonArray("modRuntime"),
                    this.value.getAsJsonArray("modRuntime"));

            JsonObject delta = new JsonObject();
            delta.addProperty("fromHash", previous.hash());
            delta.addProperty("toHash", hash());
            delta.add("hashes", hashes());
            delta.add("nativeChecksum", this.value.getAsJsonObject("nativeChecksum").deepCopy());
            delta.addProperty("changedCount", changes.size());
            delta.add("changes", changes);
            return delta;
        }
    }
}
