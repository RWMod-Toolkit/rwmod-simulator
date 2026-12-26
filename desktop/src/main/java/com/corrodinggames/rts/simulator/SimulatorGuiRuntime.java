package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.EditorOrBuilder;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class SimulatorGuiRuntime implements SimulatorServer.RequestHandler, AutoCloseable {
    private final GameLogic engine;
    private final SimulatorCommandScheduler commandScheduler;
    private final SimulatorServer server;
    private final SimulatorSessionRegistration registration;
    private final Thread shutdownHook;
    private final AtomicBoolean closed = new AtomicBoolean();
    private float resumeSpeed = 1.0f;
    private Float previousSpeed;
    private float previousResumeSpeed;
    private int epoch;
    private int stepBudget;
    volatile SimulatorAudioSession audio = new SimulatorAudioSession();
    private int renderedTick = -1;
    private int drawnTick = -1;

    private SimulatorGuiRuntime(
            GameLogic engine,
            Path sessionDirectory,
            String sessionId,
            String engineBuildHash,
            String projectId,
            String requestedMap,
            int requestedSeed,
            boolean requestedNoNukes,
            String projectHash, String dependencyHash) throws Exception {
        this.engine = engine;
        this.commandScheduler = new SimulatorCommandScheduler(engine);
        String token = SimulatorProtocol.newSessionToken();
        this.server = new SimulatorServer(sessionId, token, engineBuildHash, this);
        this.server.start();
        try {
            this.registration = SimulatorSessionRegistration.create(
                    sessionDirectory,
                    sessionId,
                    token,
                    engineBuildHash,
                    projectId,
                    requestedMap, requestedSeed, requestedNoNukes, engine, projectHash, dependencyHash, this.server.port());
        } catch (Exception error) {
            this.server.close();
            throw error;
        }
        this.shutdownHook = new Thread(this::close, "SimulatorGuiShutdown");
        Runtime.getRuntime().addShutdownHook(this.shutdownHook);
    }

    public static SimulatorGuiRuntime start(
            Path sessionDirectory,
            String sessionId,
            String engineBuildHash,
            String projectId,
            String requestedMap,
            int requestedSeed,
            boolean requestedNoNukes,
            String projectHash, String dependencyHash) throws Exception {
        GameEngine current = GameEngine.getInstance();
        if (!(current instanceof GameLogic)) {
            throw new IllegalStateException("gui_engine_not_ready");
        }
        GameLogic engine = (GameLogic) current;
        if (!engine.hasLoadedLevel) {
            throw new IllegalStateException("gui_level_not_ready");
        }
        SimulatorHooks.verifyConfiguredMods(engine.modManager);
        return new SimulatorGuiRuntime(
                engine, sessionDirectory, sessionId, engineBuildHash, projectId, requestedMap, requestedSeed, requestedNoNukes, projectHash, dependencyHash);
    }

    void levelReset() {
        epoch++;
        audio = new SimulatorAudioSession();
        commandScheduler.clearPending();
        stepBudget = 0;
        drawnTick = renderedTick = -1;
        previousSpeed = null;
        resumeSpeed = 1.0f;
    }

    void frameDrawn() {
        drawnTick = engine.currentTick;
    }

    boolean frameRendered() {
        int tick = drawnTick;
        drawnTick = -1;
        if (tick != engine.currentTick) return false;
        renderedTick = tick;
        audio.frame(tick);
        return true;
    }

    void update(float delta) throws IOException {
        if (closed.get()) return;
        if (engine.gameSpeed != 0.0f) {
            stepBudget = 0;
            if (engine.currentTick < Integer.MAX_VALUE) commandScheduler.enqueueDue(engine.currentTick + 1);
            engine.update(delta);
            return;
        }
        // 原版 update(0) 仍会递增 Tick 并调度命令；暂停时只消费显式步数，给渲染和控制请求留出时间。
        if (stepBudget == 0) return;
        engine.gameSpeed = 1.0f;
        try {
            for (int i = 0; i < 32 && stepBudget > 0; i++) {
                if (i > 0 && engine.shouldSkipUpdate(false)) break;
                commandScheduler.enqueueDue(engine.currentTick + 1);
                stepBudget--;
                engine.update(SimulatorEngine.FIXED_DELTA);
            }
        } finally {
            engine.gameSpeed = 0.0f;
        }
    }

    @Override
    public JsonElement handle(String type, JsonElement payload) throws SimulatorException {
        if (this.closed.get()) {
            throw new SimulatorException("session_stopped", "有头仿真会话已停止");
        }
        if ("gui".equals(type)) return SimulatorGuiControls.execute(payload);
        CompletableFuture<java.util.function.Supplier<JsonElement>> result = new CompletableFuture<>();
        this.engine.queueGameThreadTask(() -> {
            if (result.isDone() || this.closed.get()) return;
            try {
                if ("audio".equals(type)) result.complete(audio.query(payload, epoch, engine.currentTick));
                else {
                    JsonElement response = dispatch(type, payload);
                    result.complete(() -> response);
                }
            } catch (Throwable error) {
                result.completeExceptionally(error);
            }
        });
        try {
            return result.get(30, TimeUnit.SECONDS).get();
        } catch (InterruptedException error) {
            result.cancel(false);
            Thread.currentThread().interrupt();
            throw new SimulatorException("request_interrupted", "请求线程被中断", error);
        } catch (TimeoutException error) {
            result.cancel(false);
            throw new SimulatorException("request_timeout", "请求等待 GUI 游戏线程超时", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof SimulatorException) {
                throw (SimulatorException) cause;
            }
            throw new SimulatorException("internal_error", "GUI 仿真请求执行失败", cause);
        }
    }

    private JsonElement dispatch(String type, JsonElement payload) throws SimulatorException {
        return switch (type) {
            case "ping", "status" -> status();
            case "state" -> SimulatorState.capture(this.engine).value();
            case "query" -> SimulatorRuntime.query(payload);
            case "command" -> this.commandScheduler.schedule(payload);
            case "control" -> control(payload);
            case "guarded_control" -> control(SimulatorRuntime.guard(
                    payload, true, epoch, engine.currentTick, engine.gameSpeed == 0.0f, stepBudget));
            case "guarded_mutate" -> SimulatorMutations.guardedQueue(SimulatorRuntime.guard(
                    payload, false, epoch, engine.currentTick, engine.gameSpeed == 0.0f, stepBudget));
            case "inspect" -> SimulatorRuntimeQueries.inspect(payload, epoch, engine.currentTick);
            case "spawn" -> SimulatorRuntime.spawn(payload);
            case "unit" -> SimulatorUnitQueries.unit(payload);
            case "units" -> SimulatorUnitQueries.units(this.engine, payload);
            case "unit_actions" -> SimulatorUnitQueries.unitActions(payload);
            case "unit_runtime" -> SimulatorRuntimeQueries.unitRuntime(payload, epoch, this.engine.currentTick);
            case "projectiles" -> SimulatorRuntimeQueries.projectiles(payload, epoch, this.engine.currentTick);
            case "effects" -> SimulatorRuntimeQueries.effects(payload, epoch, this.engine.currentTick);
            case "mutate" -> SimulatorMutations.apply(payload);
            case "reload_units" -> reloadUnitData(payload, false);
            case "quick_reload" -> reloadUnitData(payload, true);
            default -> throw new SimulatorException("unsupported_request", "有头仿真不支持请求类型：" + type);
        };
    }

    private JsonObject reloadUnitData(JsonElement payload, boolean quick) throws SimulatorException {
        SimulatorProtocol.requireObject(payload, quick ? "quick_reload payload" : "reload_units payload");
        return SimulatorRuntime.reloadUnitData(this.engine, quick);
    }

    private JsonObject status() throws SimulatorException {
        SimulatorState.Snapshot state = SimulatorState.capture(this.engine);
        JsonObject result = new JsonObject();
        result.addProperty("mode", "gui");
        result.addProperty("gameSpeed", this.engine.gameSpeed);
        result.addProperty("gameTimeMillis", this.engine.gameTimeMillis);
        result.addProperty("tick", this.engine.currentTick);
        result.addProperty("epoch", epoch);
        result.addProperty("stepRemaining", stepBudget);
        result.addProperty("liveGuards", true);
        if (renderedTick >= 0) result.addProperty("renderedTick", renderedTick);
        result.addProperty("seed", this.engine.globalSeed);
        result.addProperty("unitCount", BaseUnit.getGlobalUnitList().size());
        result.addProperty("customUnitTypeCount", CustomUnitConfig.activeConfigs.size());
        result.addProperty("aiDifficulty", this.engine.networkEngine.roomSettings.aiDifficulty);
        result.addProperty("noNukes", SimulatorHooks.effectiveNoNukes());
        result.addProperty("map", this.engine.currentMapPath.replace('\\', '/'));
        JsonArray mods = new JsonArray();
        for (String modId : SimulatorHooks.loadedModIds()) {
            mods.add(modId);
        }
        result.add("mods", mods);
        result.addProperty("paused", this.engine.gameSpeed == 0.0f);
        result.addProperty("running", !this.closed.get());
        result.addProperty("eventBackpressured", false);
        result.addProperty("recording", false);
        result.addProperty("failed", false);
        result.addProperty("unsafeDev", false);
        result.addProperty("tainted", false);
        result.addProperty("consistencyProofAvailable", false);
        result.addProperty("stateHash", state.hash());
        result.add("stateHashes", state.hashes());
        result.add("nativeChecksum", state.nativeChecksum());
        return result;
    }

    private JsonObject control(JsonElement payload) throws SimulatorException {
        JsonObject object = SimulatorProtocol.requireObject(payload, "control payload");
        String action = SimulatorProtocol.requireString(object, "action", 32);
        if (stepBudget > 0 && ("fastForward".equals(action) || "restoreSpeed".equals(action))) {
            throw new SimulatorException("step_pending", "步进尚未完成，请先等待，或用 resume 取消剩余步数");
        }
        switch (action) {
            case "fastForward": {
                int speed = Math.toIntExact(SimulatorProtocol.requireInteger(object, "speed", 1, 10));
                if (speed > 5 && speed != 10) throw new SimulatorException("invalid_payload", "快进档位为 1、2、3、4、5、10");
                if (previousSpeed == null) {
                    previousSpeed = engine.gameSpeed;
                    previousResumeSpeed = resumeSpeed;
                }
                for (int i = 0; i < 6 && engine.gameSpeed != speed; i++) EditorOrBuilder.clickFastForward();
                if (engine.gameSpeed != speed) throw new SimulatorException("unsupported_control", "编辑器未切至目标档位");
                resumeSpeed = engine.gameSpeed;
                JsonObject receipt = status();
                receipt.addProperty("requestedSpeed", speed);
                return receipt;
            }
            case "restoreSpeed":
                if (previousSpeed != null) {
                    engine.gameSpeed = previousSpeed;
                    resumeSpeed = previousResumeSpeed;
                    previousSpeed = null;
                }
                break;
            case "step":
            case "pause":
                boolean stepping = "step".equals(action);
                if (stepping) stepBudget = SimulatorRuntime.nextStepBudget(object, engine.currentTick, stepBudget);
                if (this.engine.gameSpeed != 0.0f) {
                    this.resumeSpeed = this.engine.gameSpeed;
                }
                this.engine.gameSpeed = 0.0f;
                if (stepping) return SimulatorRuntime.stepReceipt(status(), stepBudget);
                break;
            case "resume":
                stepBudget = 0;
                this.engine.gameSpeed = this.resumeSpeed == 0.0f ? 1.0f : this.resumeSpeed;
                break;
            case "stop":
                JsonObject result = status();
                result.addProperty("running", false);
                SimulatorHooks.requestGuiExit();
                return result;
            default:
                throw new SimulatorException(
                        "unsupported_control", "有头仿真支持 pause、step、resume、fastForward、restoreSpeed 和 stop");
        }
        return status();
    }

    @Override
    public void close() {
        if (!this.closed.compareAndSet(false, true)) {
            return;
        }
        this.server.close();
        this.registration.close();
        try {
            Runtime.getRuntime().removeShutdownHook(this.shutdownHook);
        } catch (IllegalStateException ignored) {
        }
    }
}
