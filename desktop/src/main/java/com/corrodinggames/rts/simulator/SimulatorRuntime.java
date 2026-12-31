package com.corrodinggames.rts.simulator;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.ai.AIController;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.OrderableUnit;
import com.corrodinggames.rts.game.units.UnitType;
import com.corrodinggames.rts.game.units.UnitTypeEnum;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfigParser;
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean;
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBooleanLoader;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.corrodinggames.rts.gameFramework.effects.Effect;
import com.corrodinggames.rts.gameFramework.effects.EffectManager;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class SimulatorRuntime implements SimulatorServer.RequestHandler, AutoCloseable {
    private final SimulatorEngine engine;
    private final SimulatorEventStream events;
    private final SimulatorCommandScheduler commandScheduler;
    private final SimulatorUnsafeAccess unsafeAccess;
    private final BlockingQueue<Command> commands = new LinkedBlockingQueue<>();
    private volatile boolean running = true;
    private boolean closed;
    private boolean paused;
    private int stepBudget;
    private int epoch;
    private TickMetrics tickMetrics;
    private SimulatorBattle battle;
    private JsonObject battleResult;

    private boolean tainted;
    private SimulatorException failure;
    private SimulatorState.Snapshot lastState;
    private SimulatorSourceSnapshot sourceSnapshot;
    private final Set<Long> observedProjectileIds = new HashSet<>();
    private final Set<Integer> observedEffectIds = new HashSet<>();

    public SimulatorRuntime(SimulatorEngine engine, boolean startPaused, long eventLimitBytes) throws SimulatorException {
        this(engine, startPaused, eventLimitBytes, null, false);
    }

    public SimulatorRuntime(
            SimulatorEngine engine,
            boolean startPaused,
            long eventLimitBytes,
            Path recordingDirectory) throws SimulatorException {
        this(engine, startPaused, eventLimitBytes, recordingDirectory, false);
    }

    public SimulatorRuntime(
            SimulatorEngine engine,
            boolean startPaused,
            long eventLimitBytes,
            Path recordingDirectory,
            boolean unsafeDev) throws SimulatorException {
        this.engine = engine;
        this.paused = startPaused;
        this.lastState = SimulatorState.capture(engine.game());
        this.sourceSnapshot = SimulatorSourceSnapshot.capture(SimulatorHooks.modSources());
        this.unsafeAccess = unsafeDev ? new SimulatorUnsafeAccess() : null;
        SimulatorRecording recording = null;
        if (recordingDirectory != null) {
            try {
                recording = new SimulatorRecording(recordingDirectory);
            } catch (SimulatorRecording.Failure failure) {
                throw new SimulatorException("recording_failed", "无法创建仿真录制目录：" + recordingDirectory, failure);
            }
        }
        this.events = new SimulatorEventStream(eventLimitBytes, recording);
        this.commandScheduler = new SimulatorCommandScheduler(engine, this.events);
        resetObservationSnapshot();
        SimulatorHooks.setEventStream(this.events);
    }

    public void run() throws Exception {
        try {
            while (this.running) {
                Command command;
                while (this.failure == null
                        && !this.events.isBackpressured()
                        && (command = this.commands.poll()) != null) {
                    apply(command);
                }
                if (!this.running) {
                    break;
                }
                if (this.failure != null
                        || this.events.isBackpressured()
                        || (this.paused && this.stepBudget == 0)) {
                    apply(this.commands.take());
                    continue;
                }
                if (this.engine.tickNumber() == Integer.MAX_VALUE) {
                    throw new SimulatorException("tick_overflow", "Tick 已达到整数上限");
                }
                this.events.beginTransaction();
                try {
                    SimulatorBattle.activate(battle);
                    this.commandScheduler.enqueueDue(this.engine.tickNumber() + 1);
                    long started = battle == null ? 0 : System.nanoTime();
                    TickMetrics metrics = this.tickMetrics;
                    if (metrics == null || !metrics.enabled) {
                        this.engine.tick();
                    } else {
                        long cpuBefore = metrics.cpuTime();
                        long wallBefore = System.nanoTime();
                        this.engine.tick();
                        metrics.record(this.epoch, this.engine.tickNumber(), System.nanoTime() - wallBefore, cpuBefore);
                    }
                    long elapsed = battle == null ? 0 : System.nanoTime() - started;
                    recordObservationLifecycle();
                    SimulatorState.Snapshot nextState = SimulatorState.capture(this.engine.game());
                    this.events.recordStateEvent(this.engine.tickNumber(), nextState.deltaFrom(this.lastState));
                    this.lastState = nextState;
                    this.events.commitTransaction();
                    if (this.stepBudget > 0) {
                        this.stepBudget -= 1;
                    }
                    if (battle != null) {
                        battle.finishTick(stepBudget, elapsed);
                        if (battle.finished()) finishBattle();
                    }
                } catch (SimulatorEventStream.EventOverflow overflow) {
                    failEventStream(overflow);
                } catch (SimulatorRecording.Failure failure) {
                    failRecording(failure);
                } finally {
                    SimulatorBattle.activate(null);
                }
            }
        } finally {
            close();
        }
    }

    public void requestStop() {
        this.running = false;
        this.commands.offer(Command.wakeup());
    }

    @Override
    public JsonElement handle(String type, JsonElement payload) throws SimulatorException {
        Command command = new Command(type, payload);
        if ("events".equals(type) && payload.isJsonObject() && payload.getAsJsonObject().has("eventStatus")) {
            JsonObject request = payload.getAsJsonObject();
            JsonObject options = SimulatorProtocol.requireObject(request.get("eventStatus"), "eventStatus");
            long target = SimulatorProtocol.requireInteger(options, "targetTick", 0, Integer.MAX_VALUE);
            long waitMs = SimulatorProtocol.requireInteger(options, "waitMs", 0, 100);
            long cursor = SimulatorProtocol.optionalInteger(request, "cursor", 0, 0, Long.MAX_VALUE);
            try {
                command.subscription = this.events.awaitEvents(request, cursor, target, waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SimulatorException("request_interrupted", "等待事件时被中断", e);
            }
        }
        if (!this.running) {
            throw new SimulatorException("session_stopped", "仿真会话已停止");
        }
        this.commands.offer(command);
        try {
            return command.result.get(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SimulatorException("request_interrupted", "请求线程被中断", e);
        } catch (java.util.concurrent.TimeoutException e2) {
            throw new SimulatorException("request_timeout", "请求等待 Tick 边界超时", e2);
        } catch (java.util.concurrent.ExecutionException e3) {
            Throwable cause = e3.getCause();
            if (cause instanceof SimulatorException) {
                throw (SimulatorException) cause;
            }
            throw new SimulatorException("internal_error", "仿真请求执行失败", cause);
        }
    }

    private void apply(Command command) {
        if (command.type == null) {
            return;
        }
        boolean changesState = "spawn".equals(command.type) || "guarded_mutate".equals(command.type)
                || ("mutate".equals(command.type) && !SimulatorMutations.readOnly(command.payload));
        boolean eventTransaction = "command".equals(command.type)
                || "sync".equals(command.type)
                || "reload_units".equals(command.type)
                || "quick_reload".equals(command.type)
                || changesState;
        boolean transactionStarted = false;
        try {
            if (battle != null && (eventTransaction || "unsafe".equals(command.type) || "guarded_control".equals(command.type)
                    || ("control".equals(command.type) && !new JsonPrimitive("stop").equals(
                    SimulatorProtocol.requireObject(command.payload, "control").get("action"))))) {
                throw new SimulatorException("probe_busy", "战斗观测正在步进，不能交叉修改会话");
            }
            if ("unsafe".equals(command.type)) {
                taintUnsafe();
            }
            if (this.failure != null && !isFailureSafe(command.type)) {
                throw this.failure;
            }
            if (this.events.isBackpressured() && eventTransaction) {
                throw new SimulatorException("event_backpressure", "可靠事件客户端尚未确认当前事件");
            }
            if (eventTransaction) {
                this.events.beginTransaction();
                transactionStarted = true;
            }
            JsonElement result;
            switch (command.type) {
                case "ping":
                case "status":
                    result = status();
                    break;
                case "battle_probe":
                    result = battleProbe(command.payload);
                    break;
                case "tick_metrics":
                    result = tickMetrics(command.payload);
                    break;
                case "state":
                    result = this.lastState.value();
                    break;
                case "events":
                    result = this.events.query(command.payload, command.subscription);
                    if (command.payload.getAsJsonObject().has("eventStatus")) {
                        JsonObject snapshot = new JsonObject();
                        snapshot.addProperty("tick", this.engine.tickNumber());
                        snapshot.addProperty("epoch", this.epoch);
                        snapshot.addProperty("stepRemaining", this.stepBudget);
                        snapshot.addProperty("stateHash", this.lastState.hash());
                        snapshot.addProperty("eventBackpressured", this.events.isBackpressured());
                        snapshot.addProperty("failed", this.failure != null);
                        snapshot.addProperty("paused", this.paused);
                        result.getAsJsonObject().add("status", snapshot);
                    }
                    break;
                case "query":
                    result = query(command.payload);
                    break;
                case "unit":
                    result = SimulatorUnitQueries.unit(command.payload);
                    break;
                case "units":
                    result = SimulatorUnitQueries.units(this.engine.game(), command.payload);
                    break;
                case "unit_actions":
                    result = SimulatorUnitQueries.unitActions(command.payload);
                    break;
                case "unit_runtime":
                    result = SimulatorRuntimeQueries.unitRuntime(command.payload, this.epoch, this.engine.tickNumber());
                    break;
                case "inspect":
                    result = SimulatorRuntimeQueries.inspect(command.payload, epoch, engine.tickNumber());
                    break;
                case "projectiles":
                    result = SimulatorRuntimeQueries.projectiles(command.payload, this.epoch, this.engine.tickNumber());
                    break;
                case "effects":
                    result = SimulatorRuntimeQueries.effects(command.payload, this.epoch, this.engine.tickNumber());
                    break;
                case "trace":
                    result = trace(command.payload);
                    break;
                case "command":
                    result = this.commandScheduler.schedule(command.payload);
                    break;
                case "spawn":
                    result = spawn(command.payload);
                    break;
                case "mutate":
                    result = SimulatorMutations.applyHeadless(command.payload);
                    break;
                case "guarded_mutate":
                    result = SimulatorMutations.guardedQueue(guard(command.payload, false, epoch, engine.tickNumber(), paused, stepBudget));
                    break;
                case "guarded_control":
                    result = control(guard(command.payload, true, epoch, engine.tickNumber(), paused, stepBudget));
                    break;
                case "control":
                    result = control(command.payload);
                    break;
                case "sync":
                    result = sync(command.payload);
                    break;
                case "reload_units":
                    result = reloadUnitData(command.payload, false);
                    break;
                case "quick_reload":
                    result = reloadUnitData(command.payload, true);
                    break;
                case "unsafe":
                    result = this.unsafeAccess.execute(command.payload);
                    break;
                default:
                    throw new SimulatorException("unsupported_request", "不支持的请求类型：" + command.type);
            }
            if (changesState) {
                SimulatorState.Snapshot nextState = SimulatorState.capture(this.engine.game());
                this.events.recordStateEvent(this.engine.tickNumber(), nextState.deltaFrom(this.lastState));
                this.lastState = nextState;
            }
            if (transactionStarted) {
                this.events.commitTransaction();
            }
            command.complete(result);
        } catch (SimulatorException e) {
            try {
                if (transactionStarted) {
                    this.events.commitTransaction();
                }
            } catch (SimulatorRecording.Failure failure) {
                command.completeExceptionally(failRecording(failure));
                return;
            }
            command.completeExceptionally(e);
        } catch (SimulatorEventStream.EventOverflow overflow) {
            command.completeExceptionally(failEventStream(overflow));
        } catch (SimulatorRecording.Failure failure) {
            command.completeExceptionally(failRecording(failure));
        }
    }

    private SimulatorException failEventStream(SimulatorEventStream.EventOverflow overflow) {
        try {
            this.events.recordOverflow(overflow);
        } catch (SimulatorRecording.Failure failure) {
            this.events.recordRecordingFailure(overflow.tick(), failure);
        }
        this.paused = true;
        this.stepBudget = 0;
        this.failure = new SimulatorException(
                "event_overflow",
                "Tick " + overflow.tick() + " 的事件事务超过上限：" + overflow.eventType());
        return this.failure;
    }

    private SimulatorException failRecording(SimulatorRecording.Failure failure) {
        this.events.recordRecordingFailure(this.engine.tickNumber(), failure);
        this.paused = true;
        this.stepBudget = 0;
        if (this.failure == null) {
            this.failure = new SimulatorException(
                    "recording_failed",
                    "仿真录制失败：" + failure.directory(),
                    failure);
        }
        return this.failure;
    }

    private static boolean isFailureSafe(String type) {
        return "ping".equals(type)
                || "status".equals(type)
                || "tick_metrics".equals(type)
                || "events".equals(type)
                || "trace".equals(type)
                || "unsafe".equals(type)
                || "control".equals(type);
    }

    private void taintUnsafe() throws SimulatorException {
        if (this.unsafeAccess == null) {
            throw new SimulatorException("unsafe_dev_disabled", "会话未使用 --unsafe-dev 启动");
        }
        if (this.tainted) {
            return;
        }
        this.tainted = true;
        JsonObject payload = new JsonObject();
        payload.addProperty("unsafeDev", true);
        payload.addProperty("consistencyProofAvailable", false);
        this.events.recordSessionEvent("session.unsafe_tainted", this.engine.tickNumber(), payload);
    }

    private JsonObject sync(JsonElement payload) throws SimulatorException {
        List<SimulatorHooks.ModSource> requestedSources = parseModSources(payload);
        SimulatorSourceSnapshot nextSnapshot = SimulatorSourceSnapshot.capture(requestedSources);
        SimulatorSourceSnapshot.Change change = this.sourceSnapshot.diff(nextSnapshot);
        if (change.mode() == SimulatorSourceSnapshot.Mode.NONE) {
            return syncResult(change);
        }

        this.events.recordLoadEvent("load.sync_started", this.engine.tickNumber(), syncResult(change));
        List<SimulatorHooks.ModSource> previousSources = SimulatorHooks.modSources();
        try {
            if (change.mode() == SimulatorSourceSnapshot.Mode.FAST) {
                String error = CustomUnitConfigParser.reloadAllCustomUnitConfigs();
                if (error != null) {
                    throw new SimulatorException("sync_failed", error);
                }
            } else {
                if (change.mode() == SimulatorSourceSnapshot.Mode.WORLD && this.epoch == Integer.MAX_VALUE) {
                    throw new SimulatorException("epoch_overflow", "epoch 已达到整数上限");
                }
                SimulatorHooks.replaceModSources(nextSnapshot.sources());
                this.engine.game().modManager.applyMods(true, false);
                SimulatorHooks.verifyConfiguredMods(this.engine.game().modManager);
                if (change.mode() == SimulatorSourceSnapshot.Mode.WORLD) {
                    this.commandScheduler.clearPending();
                    this.stepBudget = 0;
                    this.epoch += 1;
                    this.events.setEpoch(this.epoch);
                    resetObservationSnapshot();
                    this.engine.rebuildWorld();
                }
            }
            SimulatorState.Snapshot nextState = SimulatorState.capture(this.engine.game());
            this.events.recordStateEvent(this.engine.tickNumber(), nextState.deltaFrom(this.lastState));
            this.lastState = nextState;
            this.sourceSnapshot = nextSnapshot;
            JsonObject result = syncResult(change);
            this.events.recordLoadEvent("load.sync_completed", this.engine.tickNumber(), result);
            return result;
        } catch (SimulatorException e) {
            SimulatorHooks.replaceModSources(previousSources);
            recordSyncFailure(change, e.code(), e.getMessage());
            throw e;
        } catch (SimulatorEventStream.EventOverflow overflow) {
            SimulatorHooks.replaceModSources(previousSources);
            throw overflow;
        } catch (RuntimeException e) {
            SimulatorHooks.replaceModSources(previousSources);
            recordSyncFailure(change, "sync_failed", e.getMessage());
            throw new SimulatorException("sync_failed", "热同步失败", e);
        }
    }

    private JsonObject reloadUnitData(JsonElement payload, boolean quick) throws SimulatorException {
        SimulatorProtocol.requireObject(payload, quick ? "quick_reload payload" : "reload_units payload");
        JsonObject result = reloadUnitData(this.engine.game(), quick);
        SimulatorState.Snapshot nextState = SimulatorState.capture(this.engine.game());
        this.events.recordStateEvent(this.engine.tickNumber(), nextState.deltaFrom(this.lastState));
        this.lastState = nextState;
        this.events.recordLoadEvent(
                "load." + result.get("mode").getAsString() + "_completed",
                this.engine.tickNumber(),
                result);
        return result;
    }

    static JsonObject spawn(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "spawn payload");
        String unitTypeName = SimulatorProtocol.requireString(object, "unitType", 512);
        int teamId = Math.toIntExact(
                SimulatorProtocol.requireInteger(object, "teamId", 0, PlayerTeam.TEAM_NEUTRAL - 1L));
        float x = finiteFloat(object, "x", true, 0.0f);
        float y = finiteFloat(object, "y", true, 0.0f);
        float direction = finiteFloat(object, "direction", false, 0.0f);
        UnitType unitType = UnitTypeEnum.getUnitTypeByName(unitTypeName);
        if (unitType == null) {
            throw new SimulatorException("unit_type_not_found", "找不到单位类型：" + unitTypeName);
        }
        PlayerTeam team = PlayerTeam.k(teamId);
        if (team == null) {
            throw new SimulatorException("team_not_found", "找不到队伍：" + teamId);
        }
        BaseUnit created = unitType.a();
        created.posX = x;
        created.posY = y;
        created.direction = direction;
        created.setUnitTeam(team);
        PlayerTeam.c(created);
        created.isMoving = true;
        if (created instanceof OrderableUnit) {
            ((OrderableUnit) created).movementActiveThisFrame = true;
        }
        return SimulatorUnitQueries.unitDetails(created);
    }

    private static float finiteFloat(JsonObject object, String name, boolean required, float fallback)
            throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null && !required) {
            return fallback;
        }
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值");
        }
        float result;
        try {
            result = value.getAsFloat();
        } catch (NumberFormatException error) {
            throw new SimulatorException("invalid_payload", name + " 必须是数值", error);
        }
        if (!Float.isFinite(result)) {
            throw new SimulatorException("invalid_payload", name + " 必须是有限浮点数");
        }
        return result;
    }

    static JsonObject reloadUnitData(GameLogic game, boolean quick) throws SimulatorException {
        int activeModCount = game.modManager.getActiveModCount();
        JsonObject result = new JsonObject();
        result.addProperty("mode", quick ? "quick_reload" : "reload_units");
        if (activeModCount == 0) {
            result.addProperty("reloaded", false);
            result.addProperty("reason", "no_custom_units");
            result.addProperty("activeModCount", 0);
            result.addProperty("customUnitTypeCount", CustomUnitConfig.activeConfigs.size());
            result.addProperty("tick", game.currentTick);
            return result;
        }
        try {
            game.modManager.applyMods(true, quick);
            for (PlayerTeam playerTeam : PlayerTeam.getTeams()) {
                if (playerTeam instanceof AIController) {
                    ((AIController) playerTeam).initializeBuildStrategies();
                }
            }
        } catch (RuntimeException error) {
            throw new SimulatorException("reload_failed", "单位数据重载失败", error);
        }
        result.addProperty("reloaded", true);
        result.addProperty("activeModCount", game.modManager.getActiveModCount());
        result.addProperty("customUnitTypeCount", CustomUnitConfig.activeConfigs.size());
        result.addProperty("tick", game.currentTick);
        return result;
    }

    private List<SimulatorHooks.ModSource> parseModSources(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "sync payload");
        JsonElement modsValue = object.get("mods");
        if (modsValue == null || !modsValue.isJsonArray() || modsValue.getAsJsonArray().size() > 256) {
            throw new SimulatorException("invalid_payload", "mods 必须是最多 256 项的数组");
        }
        ArrayList<SimulatorHooks.ModSource> sources = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : modsValue.getAsJsonArray()) {
            JsonObject mod = SimulatorProtocol.requireObject(value, "sync mod");
            String id = SimulatorProtocol.requireString(mod, "id", 256);
            if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,255}") || !ids.add(id)) {
                throw new SimulatorException("invalid_payload", "模组 ID 格式无效或重复：" + id);
            }
            String pathValue = SimulatorProtocol.requireString(mod, "path", 32_767);
            try {
                Path path = Paths.get(pathValue);
                if (!path.isAbsolute()) {
                    throw new SimulatorException("invalid_payload", "模组源路径必须是绝对路径：" + id);
                }
                sources.add(new SimulatorHooks.ModSource(id, path.normalize().toString()));
            } catch (InvalidPathException e) {
                throw new SimulatorException("invalid_payload", "模组源路径无效：" + id, e);
            }
        }
        return List.copyOf(sources);
    }

    private JsonObject syncResult(SimulatorSourceSnapshot.Change change) {
        JsonObject result = new JsonObject();
        result.addProperty("mode", change.mode().wireName());
        result.addProperty("epoch", this.epoch);
        result.addProperty("tick", this.engine.tickNumber());
        result.addProperty("changedCount", change.changedCount());
        JsonArray paths = new JsonArray();
        for (String path : change.changedPaths()) {
            paths.add(path);
        }
        result.add("changedPaths", paths);
        return result;
    }

    private void recordSyncFailure(SimulatorSourceSnapshot.Change change, String code, String message) {
        JsonObject payload = syncResult(change);
        payload.addProperty("errorCode", code);
        payload.addProperty("message", message == null ? code : message);
        this.events.recordLoadEvent("load.sync_failed", this.engine.tickNumber(), payload);
    }

    private JsonObject control(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "control payload");
        String action = SimulatorProtocol.requireString(object, "action", 32);
        if (this.failure != null && !"stop".equals(action)) {
            throw this.failure;
        }
        switch (action) {
            case "pause":
                this.paused = true;
                break;
            case "resume":
                this.paused = false;
                this.stepBudget = 0;
                break;
            case "step":
                this.stepBudget = nextStepBudget(object, this.engine.tickNumber(), this.stepBudget);
                this.paused = true;
                return stepReceipt(status(), this.stepBudget);
            case "stop":
                this.running = false;
                break;
            default:
                throw new SimulatorException("invalid_payload", "不支持的 control action：" + action);
        }
        return status();
    }

    // 校验和写入处于同一次游戏线程调度，旧会话、其他操作和未结束的步进不能复用暂停快照。
    static JsonObject guard(JsonElement payload, boolean step, int epoch, int tick, boolean paused, int remaining)
            throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "guarded payload");
        if (SimulatorProtocol.requireInteger(object, "expectedEpoch", 0, Integer.MAX_VALUE) != epoch) {
            throw new SimulatorException("session_epoch_changed", "会话已重建，请重新定位单位");
        }
        if (step && (!"step".equals(SimulatorProtocol.requireString(object, "action", 32)) || !object.has("count"))) {
            throw new SimulatorException("invalid_payload", "guarded_control 需传入 step 和 count");
        }
        if (step || object.has("expectedTick")) {
            if (SimulatorProtocol.requireInteger(object, "expectedTick", 0, Integer.MAX_VALUE) != tick) {
                throw new SimulatorException("session_changed", "当前 Tick 已变为 " + tick + "，请重新采样");
            }
            if (!paused || remaining != 0) {
                throw new SimulatorException("session_not_idle", "请先暂停并等待在途步进完成");
            }
        }
        return object;
    }

    static int nextStepBudget(JsonObject object, int tick, int remaining) throws SimulatorException {
        int count = (int) SimulatorProtocol.optionalInteger(object, "count", 1, 1, 1_000_000);
        if (remaining > 1_000_000 - count) {
            throw new SimulatorException("invalid_payload", "step count 累计超出范围");
        }
        if (tick > Integer.MAX_VALUE - remaining - count) {
            throw new SimulatorException("tick_overflow", "目标 Tick 超出整数上限");
        }
        return remaining + count;
    }

    static JsonObject stepReceipt(JsonObject status, int remaining) {
        int tick = status.get("tick").getAsInt();
        status.addProperty("acceptedTick", tick);
        status.addProperty("targetTick", tick + remaining);
        status.addProperty("completed", false);
        return status;
    }

    static JsonObject query(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "query payload");
        String kind = SimulatorProtocol.requireString(object, "kind", 64);
        if (!"logicBoolean".equals(kind)) {
            throw new SimulatorException("unsupported_query", "不支持的查询类型：" + kind);
        }
        String unitId = SimulatorProtocol.requireString(object, "unitId", 20);
        String expression = SimulatorProtocol.requireString(object, "expression", 4096);
        OrderableUnit unit;
        try {
            unit = GameObject.b(Long.parseUnsignedLong(unitId), true);
        } catch (NumberFormatException e) {
            throw new SimulatorException("invalid_payload", "unitId 格式无效", e);
        }
        if (unit == null) {
            throw new SimulatorException("query_target_not_found", "找不到可命令单位：" + unitId);
        }
        CustomUnitConfig metadata = unit.r() instanceof CustomUnitConfig ? (CustomUnitConfig) unit.r() : null;
        boolean value;
        try {
            LogicBoolean logic = LogicBooleanLoader.parseBooleanBlock(metadata, expression, true);
            if (logic == null) {
                throw new IllegalArgumentException("LogicBoolean 为空");
            }
            value = logic.read(unit);
        } catch (RuntimeException e) {
            Throwable cause = e;
            for (int i = 0; i < 4 && cause.getCause() != null; i++) cause = cause.getCause();
            String reason = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
            throw new SimulatorException("invalid_logic_boolean", "LogicBoolean 表达式无效，单位 " + unitId
                    + " (" + unit.r().getUnitTypeDescriptionShort() + ")：" + reason.substring(0, Math.min(320, reason.length())), e);
        }
        JsonObject result = new JsonObject();
        result.addProperty("kind", "logicBoolean");
        result.addProperty("unitId", unitId);
        result.addProperty("value", value);
        return result;
    }

    private JsonObject trace(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "trace payload");
        String kind = SimulatorProtocol.requireString(object, "kind", 64);
        if ("logic".equals(kind)) return this.events.logicTrace(object, this.engine.tickNumber());
        if ("events".equals(kind)) {
            return this.events.queryTrace(object);
        }
        if (!"pathNodes".equals(kind)) {
            throw new SimulatorException("unsupported_trace", "不支持的 trace 类型：" + kind);
        }
        String pathId = SimulatorProtocol.requireString(object, "pathId", 80);
        if (!pathId.matches("[a-f0-9]{64}:\\d+")) {
            throw new SimulatorException("invalid_payload", "pathId 格式无效");
        }
        int cursor = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "cursor", 0, 0, Integer.MAX_VALUE));
        int limit = Math.toIntExact(SimulatorProtocol.optionalInteger(object, "limit", 1_000, 1, 10_000));
        JsonObject result = SimulatorState.tracePathNodes(this.engine.game(), this.epoch, pathId, cursor, limit);
        this.events.recordTraceEvent("trace.path_nodes", this.engine.tickNumber(), result);
        return result;
    }

    private JsonObject battleProbe(JsonElement payload) throws SimulatorException {
        JsonObject input = SimulatorProtocol.requireObject(payload, "battle_probe");
        String action = SimulatorProtocol.requireString(input, "action", 16);
        String id = SimulatorProtocol.requireString(input, "id", 64);
        if ("start".equals(action)) {
            SimulatorProtocol.requireInteger(input, "expectedTick", 0, Integer.MAX_VALUE);
            SimulatorProtocol.requireInteger(input, "count", 1, 36000);
            guard(input, false, epoch, engine.tickNumber(), paused, stepBudget);
            int count = nextStepBudget(input, engine.tickNumber(), 0);
            if (events.isBackpressured()) throw new SimulatorException("event_backpressure", "请先确认积压事件");
            battle = new SimulatorBattle(input, epoch, engine.tickNumber());
            battleResult = null;
            stepBudget = count;
        } else if (!"read".equals(action) && !"cancel".equals(action)) {
            throw new SimulatorException("invalid_payload", "观测操作必须是 start、read 或 cancel");
        }
        if (battleResult != null && id.equals(battleResult.get("id").getAsString())) return battleResult;
        if (battle == null || !id.equals(battle.id)) throw new SimulatorException("probe_changed", "观测不存在或已被替换");
        if ("cancel".equals(action)) {
            battle.cancel();
            finishBattle();
            return battleResult;
        }
        if (events.isBackpressured()) throw new SimulatorException("event_backpressure", "观测期间产生事件背压");
        return battle.report(engine.tickNumber());
    }

    private void finishBattle() {
        stepBudget = 0;
        battleResult = battle.report(engine.tickNumber());
        battleResult.addProperty("stateHash", lastState.hash());
        battle = null;
    }

    private JsonObject tickMetrics(JsonElement payload) throws SimulatorException {
        JsonObject input = SimulatorProtocol.requireObject(payload, "tick_metrics payload");
        String action = SimulatorProtocol.requireString(input, "action", 16);
        switch (action) {
            case "start" -> this.tickMetrics = new TickMetrics(this.epoch, this.engine.tickNumber(), true);
            case "read" -> { }
            case "stop" -> {
                if (this.tickMetrics != null) this.tickMetrics.enabled = false;
            }
            default -> throw new SimulatorException("invalid_payload", "不支持的 tick_metrics action：" + action);
        }
        TickMetrics metrics = this.tickMetrics;
        return (metrics == null ? new TickMetrics(this.epoch, this.engine.tickNumber(), false) : metrics).result();
    }

    private static final class TickMetrics {
        private final ThreadMXBean timer = ManagementFactory.getThreadMXBean();
        private final int startEpoch;
        private final int startTick;
        private int endEpoch;
        private int endTick;
        private boolean enabled;
        private long count;
        private long wallNanos;
        private long maxWallNanos;
        private long cpuNanos;

        TickMetrics(int epoch, int tick, boolean enabled) {
            this.startEpoch = this.endEpoch = epoch;
            this.startTick = this.endTick = tick;
            this.enabled = enabled;
            if (cpuTime() < 0) this.cpuNanos = -1;
        }

        long cpuTime() {
            return this.timer.isCurrentThreadCpuTimeSupported() ? this.timer.getCurrentThreadCpuTime() : -1;
        }

        void record(int epoch, int tick, long wallElapsed, long cpuBefore) {
            long cpuAfter = cpuTime();
            this.endEpoch = epoch;
            this.endTick = tick;
            this.count++;
            this.wallNanos += wallElapsed;
            this.maxWallNanos = Math.max(this.maxWallNanos, wallElapsed);
            if (this.cpuNanos >= 0) {
                this.cpuNanos = cpuBefore >= 0 && cpuAfter >= cpuBefore ? this.cpuNanos + cpuAfter - cpuBefore : -1;
            }
        }

        JsonObject result() {
            JsonObject result = new JsonObject();
            result.addProperty("enabled", this.enabled);
            result.addProperty("tickCount", this.count);
            result.addProperty("startEpoch", this.startEpoch);
            result.addProperty("endEpoch", this.endEpoch);
            result.addProperty("startTick", this.startTick);
            result.addProperty("endTick", this.endTick);
            result.addProperty("updateWallNanos", this.wallNanos);
            result.addProperty("maxUpdateWallNanos", this.maxWallNanos);
            if (this.cpuNanos >= 0) result.addProperty("updateCpuNanos", this.cpuNanos);
            else result.add("updateCpuNanos", JsonNull.INSTANCE);
            return result;
        }
    }

    private JsonObject status() {
        JsonObject result = new JsonObject();
        result.addProperty("tick", this.engine.tickNumber());
        result.addProperty("gameTimeMillis", this.engine.game().gameTimeMillis);
        result.addProperty("stepRemaining", this.stepBudget);
        result.addProperty("liveGuards", true);
        result.addProperty("epoch", this.epoch);
        result.addProperty("seed", this.engine.seed());
        result.addProperty("unitCount", this.engine.unitCount());
        result.addProperty("customUnitTypeCount", CustomUnitConfig.activeConfigs.size());
        result.addProperty("aiDifficulty", this.engine.game().networkEngine.roomSettings.aiDifficulty);
        result.addProperty("noNukes", SimulatorHooks.effectiveNoNukes());
        result.addProperty("map", this.engine.game().currentMapPath.replace('\\', '/'));
        JsonArray mods = new JsonArray();
        for (String modId : SimulatorHooks.loadedModIds()) {
            mods.add(modId);
        }
        result.add("mods", mods);
        result.addProperty("paused", this.paused);
        result.addProperty("running", this.running);
        result.addProperty("eventBackpressured", this.events.isBackpressured());
        result.addProperty("traceRetainedBytes", this.events.traceRetainedBytes());
        result.addProperty("recording", this.events.isRecording());
        String recordingDirectory = this.events.recordingDirectory();
        if (recordingDirectory != null) {
            result.addProperty("recordingDirectory", recordingDirectory);
        }
        result.addProperty("failed", this.failure != null);
        result.addProperty("unsafeDev", this.unsafeAccess != null);
        result.addProperty("tainted", this.tainted);
        result.addProperty("consistencyProofAvailable", !this.tainted);
        if (this.failure != null) {
            result.addProperty("errorCode", this.failure.code());
            result.addProperty("errorMessage", this.failure.getMessage());
        }
        result.addProperty("stateHash", this.lastState.hash());
        result.add("stateHashes", this.lastState.hashes());
        result.add("nativeChecksum", this.lastState.nativeChecksum());
        result.add("deltaBits", new JsonPrimitive(Integer.toHexString(Float.floatToRawIntBits(SimulatorEngine.FIXED_DELTA))));
        return result;
    }

    private void resetObservationSnapshot() {
        this.observedProjectileIds.clear();
        for (int index = 0; index < Projectile.a.size; index++) {
            Projectile projectile = Projectile.a.get(index);
            if (!projectile.isDestroyed) this.observedProjectileIds.add(projectile.objectId);
        }
        this.observedEffectIds.clear();
        for (int index = 0; index < EffectManager.effects.length; index++) {
            Effect effect = EffectManager.effects[index];
            if (effect != null && effect.o) this.observedEffectIds.add(index);
        }
    }

    private void recordObservationLifecycle() {
        Set<Long> currentProjectiles = new HashSet<>();
        for (int index = 0; index < Projectile.a.size; index++) {
            Projectile projectile = Projectile.a.get(index);
            if (projectile.isDestroyed) continue;
            currentProjectiles.add(projectile.objectId);
            if (!this.observedProjectileIds.contains(projectile.objectId)) {
                JsonObject payload = SimulatorRuntimeQueries.projectileIdentity(projectile, projectile.l);
                payload.addProperty("observationId", this.epoch + ":projectile:" + Long.toUnsignedString(projectile.objectId));
                this.events.recordTraceEvent("trace.projectile.created", this.engine.tickNumber(), payload);
            }
        }
        for (Long id : this.observedProjectileIds) {
            if (currentProjectiles.contains(id)) continue;
            JsonObject payload = new JsonObject();
            payload.addProperty("observationId", this.epoch + ":projectile:" + Long.toUnsignedString(id));
            this.events.recordTraceEvent("trace.projectile.removed", this.engine.tickNumber(), payload);
        }
        this.observedProjectileIds.clear();
        this.observedProjectileIds.addAll(currentProjectiles);

        Set<Integer> currentEffects = new HashSet<>();
        for (int index = 0; index < EffectManager.effects.length; index++) {
            Effect effect = EffectManager.effects[index];
            if (effect != null && effect.o) currentEffects.add(index);
        }
        recordLifecycleDiff("effect", this.observedEffectIds, currentEffects);
        this.observedEffectIds.clear();
        this.observedEffectIds.addAll(currentEffects);
    }

    private <T> void recordLifecycleDiff(String kind, Set<T> previous, Set<T> current) {
        for (T id : current) {
            if (previous.contains(id)) continue;
            JsonObject payload = new JsonObject();
            payload.addProperty("observationId", this.epoch + ":" + kind + ":" + id);
            this.events.recordTraceEvent("trace." + kind + ".created", this.engine.tickNumber(), payload);
        }
        for (T id : previous) {
            if (current.contains(id)) continue;
            JsonObject payload = new JsonObject();
            payload.addProperty("observationId", this.epoch + ":" + kind + ":" + id);
            this.events.recordTraceEvent("trace." + kind + ".removed", this.engine.tickNumber(), payload);
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        SimulatorHooks.clearEventStream(this.events);
        this.running = false;
        SimulatorException stopped = new SimulatorException("session_stopped", "仿真会话已停止");
        Command command;
        while ((command = this.commands.poll()) != null) {
            command.completeExceptionally(stopped);
        }
        if (this.unsafeAccess != null) {
            this.unsafeAccess.close();
        }
        this.events.close();
    }

    private static final class Command {
        private final String type;
        private final JsonElement payload;
        private SimulatorEventStream.Subscription subscription;
        private final CompletableFuture<JsonElement> result = new CompletableFuture<>();

        private Command(String type, JsonElement payload) {
            this.type = type;
            this.payload = payload;
        }

        private static Command wakeup() {
            return new Command(null, null);
        }

        private void complete(JsonElement value) {
            this.result.complete(value);
        }

        private void completeExceptionally(Throwable error) {
            this.result.completeExceptionally(error);
        }
    }
}
