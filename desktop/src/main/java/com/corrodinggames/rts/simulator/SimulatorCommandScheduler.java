package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.gameFramework.Command;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Comparator;
import java.util.PriorityQueue;

public final class SimulatorCommandScheduler {
    private static final int MAX_PENDING_COMMANDS = 100_000;

    private final GameLogic engine;
    private final SimulatorEventStream events;
    private final PriorityQueue<ScheduledCommand> pending = new PriorityQueue<>(
            Comparator.comparingInt((ScheduledCommand command) -> command.effectiveTick)
                    .thenComparing(command -> command.clientId)
                    .thenComparingLong(command -> command.clientSequence));

    public SimulatorCommandScheduler(SimulatorEngine engine, SimulatorEventStream events) {
        this(engine.game(), events);
    }

    SimulatorCommandScheduler(GameLogic engine) {
        this(engine, null);
    }

    private SimulatorCommandScheduler(GameLogic engine, SimulatorEventStream events) {
        this.engine = engine;
        this.events = events;
    }

    public JsonObject schedule(JsonElement payload) throws SimulatorException {
        if (this.pending.size() >= MAX_PENDING_COMMANDS) {
            throw new SimulatorException("command_queue_full", "待执行命令数量达到上限");
        }
        JsonObject object = SimulatorProtocol.requireObject(payload, "command payload");
        String clientId = SimulatorProtocol.requireString(object, "clientId", 128);
        if (!clientId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")) {
            throw new SimulatorException("invalid_payload", "clientId 格式无效");
        }
        long clientSequence = SimulatorProtocol.requireInteger(object, "clientSequence", 0, Long.MAX_VALUE);
        int requestedTick = Math.toIntExact(
                SimulatorProtocol.requireInteger(object, "targetTick", 0, Integer.MAX_VALUE));
        JsonObject command = SimulatorProtocol.requireObject(object.get("command"), "command").deepCopy();
        validateCommand(command);
        int currentTick = this.engine.currentTick;
        if (currentTick == Integer.MAX_VALUE) {
            throw new SimulatorException("tick_overflow", "Tick 已达到整数上限");
        }
        int effectiveTick = requestedTick <= currentTick ? currentTick + 1 : requestedTick;
        String commandId = clientId + ":" + clientSequence;
        ScheduledCommand scheduled = new ScheduledCommand(
                commandId,
                clientId,
                clientSequence,
                requestedTick,
                effectiveTick,
                command);
        JsonObject eventPayload = result(scheduled);
        eventPayload.addProperty("kind", command.get("kind").getAsString());
        if (this.events != null) {
            this.events.recordCommandEvent("command.scheduled", currentTick, commandId, eventPayload);
        }
        this.pending.add(scheduled);
        return result(scheduled);
    }

    public void enqueueDue(int tick) {
        while (!this.pending.isEmpty() && this.pending.peek().effectiveTick <= tick) {
            ScheduledCommand scheduled = this.pending.remove();
            JsonObject eventPayload = result(scheduled);
            eventPayload.addProperty("kind", scheduled.command.get("kind").getAsString());
            try {
                enqueueOriginalCommand(scheduled.command);
                if (this.events != null) {
                    this.events.recordCommandEvent("command.executed", tick, scheduled.commandId, eventPayload);
                }
            } catch (SimulatorException e) {
                eventPayload.addProperty("errorCode", e.code());
                eventPayload.addProperty("message", e.getMessage());
                if (this.events != null) {
                    this.events.recordCommandEvent("command.failed", tick, scheduled.commandId, eventPayload);
                }
            }
        }
    }

    public void clearPending() {
        this.pending.clear();
    }

    private void enqueueOriginalCommand(JsonObject input) throws SimulatorException {
        int teamId = Math.toIntExact(
                SimulatorProtocol.requireInteger(input, "teamId", 0, PlayerTeam.TEAM_NEUTRAL - 1L));
        PlayerTeam team = PlayerTeam.k(teamId);
        if (team == null) {
            throw new SimulatorException("invalid_command", "找不到队伍：" + teamId);
        }
        Command command = this.engine.commandController.createCommand();
        command.team = team;
        command.createdTick = this.engine.gameTimeMillis;
        JsonArray unitIds = input.getAsJsonArray("unitIds");
        for (JsonElement idValue : unitIds) {
            long id;
            try {
                id = Long.parseUnsignedLong(idValue.getAsString());
            } catch (NumberFormatException e) {
                throw new SimulatorException("invalid_command", "单位 ID 格式无效", e);
            }
            OrderableUnit unit = GameObject.b(id, true);
            if (unit == null || unit.team != team) {
                throw new SimulatorException("invalid_command", "命令单位不存在或不属于指定队伍：" + idValue.getAsString());
            }
            command.addUnitToCommand(unit);
        }
        command.isQueued = optionalBoolean(input, "queued", false);
        if (optionalBoolean(input, "clearExistingOrders", false)) {
            command.setClearExistingOrders();
        }
        String kind = input.get("kind").getAsString();
        switch (kind) {
            case "move":
                command.setMoveTarget(finiteFloat(input, "x"), finiteFloat(input, "y"));
                break;
            case "attackMove":
                command.setAttackMoveTarget(finiteFloat(input, "x"), finiteFloat(input, "y"));
                break;
            case "attack":
                command.setAttackTarget(requireUnit(input, "targetUnitId"));
                break;
            case "stop":
                command.stopCurrentAction = true;
                break;
            default:
                throw new SimulatorException("unsupported_command", "不支持的命令类型：" + kind);
        }
        if (!command.prepareAndValidateCommand()) {
            throw new SimulatorException("invalid_command", "原版引擎拒绝命令");
        }
        this.engine.commandController.pendingCommands.add(command);
    }

    private static void validateCommand(JsonObject command) throws SimulatorException {
        String kind = SimulatorProtocol.requireString(command, "kind", 64);
        if (!kind.matches("move|attackMove|attack|stop")) {
            throw new SimulatorException("unsupported_command", "不支持的命令类型：" + kind);
        }
        SimulatorProtocol.requireInteger(command, "teamId", 0, PlayerTeam.TEAM_NEUTRAL - 1L);
        JsonElement unitIdsValue = command.get("unitIds");
        if (unitIdsValue == null || !unitIdsValue.isJsonArray()) {
            throw new SimulatorException("invalid_payload", "unitIds 必须是数组");
        }
        JsonArray unitIds = unitIdsValue.getAsJsonArray();
        if (unitIds.isEmpty() || unitIds.size() > 10_000) {
            throw new SimulatorException("invalid_payload", "unitIds 数量超出范围");
        }
        for (JsonElement id : unitIds) {
            if (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString() || !id.getAsString().matches("[0-9]+")) {
                throw new SimulatorException("invalid_payload", "unitIds 只能包含十进制字符串 ID");
            }
        }
        if ("move".equals(kind) || "attackMove".equals(kind)) {
            finiteFloat(command, "x");
            finiteFloat(command, "y");
        }
        if ("attack".equals(kind)) {
            SimulatorProtocol.requireString(command, "targetUnitId", 20);
        }
        optionalBoolean(command, "queued", false);
        optionalBoolean(command, "clearExistingOrders", false);
    }

    private static BaseUnit requireUnit(JsonObject object, String name) throws SimulatorException {
        String value = SimulatorProtocol.requireString(object, name, 20);
        try {
            BaseUnit unit = GameObject.a(Long.parseUnsignedLong(value), true);
            if (unit == null) {
                throw new SimulatorException("invalid_command", "找不到目标单位：" + value);
            }
            return unit;
        } catch (NumberFormatException e) {
            throw new SimulatorException("invalid_command", "目标单位 ID 格式无效", e);
        }
    }

    private static float finiteFloat(JsonObject object, String name) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值");
        }
        float result;
        try {
            result = value.getAsFloat();
        } catch (NumberFormatException e) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值", e);
        }
        if (!Float.isFinite(result)) {
            throw new SimulatorException("invalid_payload", name + " 必须是有限浮点数");
        }
        return result;
    }

    private static boolean optionalBoolean(JsonObject object, String name, boolean fallback) throws SimulatorException {
        if (!object.has(name)) {
            return fallback;
        }
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new SimulatorException("invalid_payload", name + " 必须是布尔值");
        }
        return value.getAsBoolean();
    }

    private static JsonObject result(ScheduledCommand command) {
        JsonObject result = new JsonObject();
        result.addProperty("commandId", command.commandId);
        result.addProperty("clientId", command.clientId);
        result.addProperty("clientSequence", command.clientSequence);
        result.addProperty("requestedTick", command.requestedTick);
        result.addProperty("effectiveTick", command.effectiveTick);
        result.addProperty("late", command.effectiveTick != command.requestedTick);
        return result;
    }

    private static final class ScheduledCommand {
        private final String commandId;
        private final String clientId;
        private final long clientSequence;
        private final int requestedTick;
        private final int effectiveTick;
        private final JsonObject command;

        private ScheduledCommand(
                String commandId,
                String clientId,
                long clientSequence,
                int requestedTick,
                int effectiveTick,
                JsonObject command) {
            this.commandId = commandId;
            this.clientId = clientId;
            this.clientSequence = clientSequence;
            this.requestedTick = requestedTick;
            this.effectiveTick = effectiveTick;
            this.command = command;
        }
    }
}
