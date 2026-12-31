package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.units.custom.UnitEventType;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.Utility;
import com.corrodinggames.rts.gameFramework.file.FileHelper;
import com.corrodinggames.rts.java.Main;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class SimulatorMain {
    private static final String DEFAULT_MAP = "maps/skirmish/[p2]Small_Island (2p).tmx";

    private SimulatorMain() {
    }

    public static void main(String[] args) {
        SimulatorStartup.begin();
        System.setProperty("java.awt.headless", List.of(args).contains("--gui") ? "false" : "true");
        try {
            run(args);
        } catch (Exception error) {
            JsonObject failure = new JsonObject();
            JsonObject details = new JsonObject();
            details.addProperty("code", "startup_failed");
            details.addProperty("message", error.getMessage() == null ? error.getClass().getName() : error.getMessage());
            details.addProperty("type", error.getClass().getName());
            failure.addProperty("ok", false);
            failure.add("error", details);
            System.err.println(SimulatorProtocol.GSON.toJson(failure));
            error.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.protocolSelfCheck) {
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("protocolVersion", SimulatorProtocol.PROTOCOL_VERSION);
            result.addProperty("schemaHash", SimulatorProtocol.SCHEMA_HASH);
            result.addProperty("maxFrameBytes", SimulatorProtocol.MAX_FRAME_BYTES);
            result.addProperty("unitEventTypeCount", UnitEventType.values().length);
            System.out.println(SimulatorProtocol.GSON.toJson(result));
            return;
        }
        SimulatorStartup.mark("arguments");
        config.engineBuildHash = engineBuildHash();
        SimulatorStartup.mark("classpathDigest");
        if (config.prewarm != null) {
            if (!config.server || !config.startPaused || config.recordingDirectory == null)
                throw new IllegalArgumentException("只允许预热独立暂停批次");
            SimulatorStartup.prewarm(Paths.get(config.sessionDirectory), config.sessionId, config.prewarm);
        }
        if (config.server) {
            runServer(config);
            return;
        }
        if (config.gui) {
            runGui(config);
            return;
        }
        if (!config.selfCheck) {
            throw new IllegalArgumentException("missing_mode: --self-check、--server 或 --gui");
        }
        runSelfCheck(config);
    }

    /** 按可执行类路径内容计算构建身份，与安装位置无关。 */
    private static String engineBuildHash() throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String entry : System.getProperty("java.class.path").split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            Path root = Paths.get(entry);
            if (!Files.exists(root)) continue;
            digest.update((byte) (Files.isDirectory(root) ? 1 : 0));
            if (Files.isDirectory(root)) {
                try (var paths = Files.walk(root)) {
                    for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                        digest.update(root.relativize(path).toString().replace('\\', '/').getBytes(StandardCharsets.UTF_8));
                        digest.update((byte) 0);
                        updateBuildDigest(digest, path);
                    }
                }
            } else {
                updateBuildDigest(digest, root);
            }
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void updateBuildDigest(MessageDigest digest, Path path) throws Exception {
        MessageDigest fileDigest = MessageDigest.getInstance("SHA-256");
        try (var stream = Files.newInputStream(path)) {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = stream.read(buffer)) != -1) fileDigest.update(buffer, 0, count);
        }
        digest.update(fileDigest.digest());
    }

    private static void runGui(Config config) {
        SimulatorHooks.activate(config.seed, config.modSources);
        SimulatorHooks.configureGui(SimulatorEngine.normalizeMap(config.map), config.aiDifficulty, config.noNukes);
        SimulatorHooks.setGuiReadyAction(() -> {
            try {
                GameLogic game = (GameLogic) GameEngine.getInstance();
                SimulatorHooks.applyGuiRoomSettings(game);
                SimulatorMutations.setAiFrozen(true);
                if (config.startPaused) game.gameSpeed = 0.0f;
                SimulatorHooks.guiRuntime = SimulatorGuiRuntime.start(
                        Paths.get(config.sessionDirectory).toAbsolutePath().normalize(),
                        config.sessionId == null ? SimulatorProtocol.newSessionId() : config.sessionId,
                        config.engineBuildHash,
                        config.projectId,
                        config.requestedMap,
                        config.seed,
                        config.noNukes,
                        config.projectHash, config.dependencyHash);
            } catch (Exception error) {
                throw new IllegalStateException("gui_session_start_failed", error);
            }
        });
        Main.main(new String[]{
                "-sandbox",
                "-width", Integer.toString(config.width),
                "-height", Integer.toString(config.height)
        });
    }

    private static void runSelfCheck(Config config) throws Exception {
        verifyFileReplacement();
        verifySharedRandomSeed(config.seed);
        try (SimulatorEngine engine = SimulatorEngine.start(
                config.map, config.seed, config.modSources, config.aiDifficulty, config.noNukes)) {
            if (SimulatorHooks.effectiveNoNukes() != config.noNukes) {
                throw new IllegalStateException("nukes_enabled_logic_self_check_failed");
            }
            for (int i = 0; i < config.ticks; i++) {
                engine.tick();
            }
            verifyScenarioSteps(engine, config.modSources.stream()
                    .anyMatch(source -> source.id().equals("simulator-queue-self-check")));
            verifyReloadRequests(engine);
            JsonObject result = new JsonObject();
            result.addProperty("ok", true);
            result.addProperty("tick", engine.tickNumber());
            result.addProperty("seed", engine.seed());
            result.addProperty("map", engine.game().currentMapPath);
            result.addProperty("requestedNoNukes", config.noNukes);
            result.addProperty("noNukes", SimulatorHooks.effectiveNoNukes());
            result.addProperty("unitCount", engine.unitCount());
            result.addProperty("deltaBits", Integer.toHexString(Float.floatToRawIntBits(SimulatorEngine.FIXED_DELTA)));
            System.out.println(result);
        }
    }

    private static void verifySharedRandomSeed(int seed) {
        Utility.resetSharedRandomSeed(seed);
        int first = Utility.getRandomIntInRange(0, Integer.MAX_VALUE - 1);
        int second = Utility.getRandomIntInRange(0, Integer.MAX_VALUE - 1);
        Utility.resetSharedRandomSeed(seed);
        int replayed = Utility.getRandomIntInRange(0, Integer.MAX_VALUE - 1);
        Utility.resetSharedRandomSeed();
        int preserved = Utility.getRandomIntInRange(0, Integer.MAX_VALUE - 1);
        Utility.resetSharedRandomSeed(seed + 1L);
        int differentSeed = Utility.getRandomIntInRange(0, Integer.MAX_VALUE - 1);
        if (first != replayed || second != preserved || first == differentSeed) {
            throw new IllegalStateException("shared_random_seed_self_check_failed");
        }
    }

    private static void verifyReloadResult(JsonObject result, String expectedMode) {
        if (!expectedMode.equals(result.get("mode").getAsString())
                || !result.has("reloaded")
                || !result.has("activeModCount")
                || !result.has("customUnitTypeCount")
                || !result.has("tick")) {
            throw new IllegalStateException("reload_self_check_failed: " + expectedMode);
        }
    }

    private static void verifyReloadRequests(SimulatorEngine engine) throws Exception {
        try (SimulatorRuntime runtime = new SimulatorRuntime(
                engine, true, SimulatorEventStream.DEFAULT_LIMIT_BYTES)) {
            Throwable[] failure = new Throwable[1];
            Thread loop = new Thread(() -> {
                try {
                    runtime.run();
                } catch (Throwable error) {
                    failure[0] = error;
                }
            }, "SimulatorReloadSelfCheck");
            loop.start();
            verifyReloadResult(
                    runtime.handle("reload_units", new JsonObject()).getAsJsonObject(), "reload_units");
            verifyReloadResult(
                    runtime.handle("quick_reload", new JsonObject()).getAsJsonObject(), "quick_reload");
            runtime.requestStop();
            loop.join(5_000L);
            if (loop.isAlive()) {
                throw new IllegalStateException("reload_self_check_thread_timeout");
            }
            if (failure[0] != null) {
                throw new IllegalStateException("reload_self_check_runtime_failed", failure[0]);
            }
        }
    }

    private static void verifyBattleProbe(SimulatorRuntime runtime) throws Exception {
        for (String mode : List.of("event", "profile")) {
            JsonObject status = runtime.handle("status", new JsonObject()).getAsJsonObject();
            int start = status.get("tick").getAsInt();
            JsonObject input = new JsonObject();
            input.addProperty("action", "start");
            input.addProperty("mode", mode);
            input.addProperty("id", "check-" + mode);
            input.addProperty("selector", "state.delta");
            input.addProperty("expectedTick", start);
            input.add("expectedEpoch", status.get("epoch"));
            input.addProperty("count", 3);
            runtime.handle("battle_probe", input);
            input.addProperty("action", "read");
            long deadline = System.nanoTime() + 5_000_000_000L;
            JsonObject result;
            do {
                if (System.nanoTime() >= deadline) throw new IllegalStateException("战斗观测超时");
                Thread.sleep(1);
                result = runtime.handle("battle_probe", input).getAsJsonObject();
            } while (!result.get("done").getAsBoolean());
            JsonObject after = runtime.handle("status", new JsonObject()).getAsJsonObject();
            int ticks = mode.equals("event") ? 1 : 3;
            if (result.get("tick").getAsInt() != start + ticks || after.get("stepRemaining").getAsInt() != 0
                    || !after.get("stateHash").equals(result.get("stateHash")) || !after.get("paused").getAsBoolean()
                    || (mode.equals("event") ? !result.has("hit") : result.getAsJsonArray("unit").size() == 0)) {
                throw new IllegalStateException("战斗观测停帧或采样错误：" + mode);
            }
        }
    }

    private static void verifyScenarioSteps(SimulatorEngine engine, boolean verifyProductionLifecycle) throws Exception {
        try (SimulatorRuntime runtime = new SimulatorRuntime(
                engine, true, SimulatorEventStream.DEFAULT_LIMIT_BYTES)) {
            Throwable[] failure = new Throwable[1];
            Thread loop = new Thread(() -> {
                try {
                    runtime.run();
                } catch (Throwable error) {
                    failure[0] = error;
                }
            }, "SimulatorScenarioSelfCheck");
            loop.start();
            int stepCount = 0;
            try {
                String initialHash = runtime.handle("status", new JsonObject()).getAsJsonObject().get("stateHash").getAsString();
                JsonObject mobile = runtime.handle("spawn", spawnPayload("tank", 0, 640.0f, 360.0f))
                        .getAsJsonObject();
                String mobileId = requireField(mobile, "unitId");
                if (!mobile.get("recordId").getAsString().equals("unit:" + mobileId)) {
                    throw new IllegalStateException("unit_record_id_self_check_failed");
                }
                stepCount++;
                JsonObject building = runtime.handle("spawn", spawnPayload(
                        verifyProductionLifecycle ? "simulatorQueueFactory" : "landFactory",
                        0,
                        720.0f,
                        360.0f))
                        .getAsJsonObject();
                String buildingId = requireField(building, "unitId");
                stepCount++;
                String nativeUnitId = buildingId;
                if (verifyProductionLifecycle) {
                    nativeUnitId = requireField(runtime.handle(
                            "spawn", spawnPayload("landFactory", 0, 800.0f, 360.0f)).getAsJsonObject(), "unitId");
                    stepCount++;
                }

                JsonObject resource = mutation("resource");
                resource.addProperty("unitId", mobileId);
                resource.addProperty("resourceName", "credits");
                resource.addProperty("operation", "set");
                resource.addProperty("value", 0.0d);
                requireValue(runtime.handle("mutate", resource), "value", 0.0d);
                stepCount++;
                resource = mutation("resource");
                resource.addProperty("unitId", mobileId);
                resource.addProperty("resourceName", "credits");
                resource.addProperty("operation", "add");
                resource.addProperty("value", 50.0d);
                requireValue(runtime.handle("mutate", resource), "value", 50.0d);
                stepCount++;
                resource = mutation("resource");
                resource.addProperty("unitId", buildingId);
                resource.addProperty("resourceName", "credits");
                resource.addProperty("operation", "read");
                requireValue(runtime.handle("mutate", resource), "value", 50.0d);
                JsonObject inspect = new JsonObject();
                inspect.addProperty("unitId", buildingId);
                JsonArray resources = new JsonArray();
                resources.add("credits");
                resources.add("simulatorMissing");
                inspect.add("resources", resources);
                JsonObject snapshot = runtime.handle("inspect", inspect).getAsJsonObject();
                requireValue(snapshot.getAsJsonArray("fields").get(0), "value", 50.0d);
                if (snapshot.getAsJsonObject("runtime").get("tick").getAsInt() != engine.tickNumber()
                        || !"resource_not_found".equals(snapshot.getAsJsonArray("fields").get(1)
                        .getAsJsonObject().get("unavailable").getAsString())) {
                    throw new IllegalStateException("inspect_self_check_failed");
                }

                JsonObject actionsPayload = new JsonObject();
                actionsPayload.addProperty("unitId", buildingId);
                JsonArray actions = runtime.handle("unit_actions", actionsPayload).getAsJsonObject().getAsJsonArray("actions");
                JsonObject productionAction = null;
                JsonObject lockedAction = null;
                for (JsonElement raw : actions) {
                    JsonObject action = raw.getAsJsonObject();
                    if (!action.get("locked").getAsBoolean() && !action.get("unitType").isJsonNull()) {
                        productionAction = action;
                    }
                    if (verifyProductionLifecycle && action.get("locked").getAsBoolean()
                            && "锁定行动".equals(action.get("title").getAsString())) {
                        lockedAction = action;
                    }
                }
                if (productionAction == null || !productionAction.has("price") || !productionAction.has("queueCount")) {
                    throw new IllegalStateException("queue_action_discovery_self_check_failed");
                }
                if (verifyProductionLifecycle && (lockedAction == null
                        || !"锁定说明".equals(lockedAction.get("description").getAsString()))) {
                    throw new IllegalStateException("action_text_self_check_failed");
                }
                String productionActionId = productionAction.get("actionId").getAsString();
                double productionPrice = productionAction.getAsJsonObject("price").get("credits").getAsDouble();
                if (!productionAction.get("recordId").getAsString().equals(
                        "action:" + buildingId + ":" + productionActionId)) {
                    throw new IllegalStateException("action_record_id_self_check_failed");
                }
                JsonObject queueAction = mutation("queueAction");
                queueAction.addProperty("unitId", buildingId);
                queueAction.addProperty("actionId", productionActionId);
                queueAction.addProperty("operation", "enqueue");
                JsonObject rejected = runtime.handle("mutate", queueAction).getAsJsonObject();
                if (rejected.get("accepted").getAsBoolean() || rejected.get("failureReason").isJsonNull()
                        || (verifyProductionLifecycle
                            && !"insufficient_resources".equals(rejected.get("failureReason").getAsString()))) {
                    throw new IllegalStateException("queue_action_rejection_self_check_failed");
                }
                stepCount++;
                resource = mutation("resource");
                resource.addProperty("unitId", buildingId);
                resource.addProperty("resourceName", "credits");
                resource.addProperty("operation", "set");
                resource.addProperty("value", 100_000.0d);
                runtime.handle("mutate", resource);
                stepCount++;
                JsonObject guarded = queueAction.deepCopy();
                guarded.addProperty("expectedEpoch", 0);
                guarded.addProperty("expectedTick", engine.tickNumber());
                guarded.addProperty("expectedTeamId", 0);
                guarded.addProperty("expectedType", snapshot.getAsJsonObject("unit").get("unitType").getAsString());
                if (productionAction.has("actionSection")) guarded.add("expectedActionSection", productionAction.get("actionSection"));
                JsonObject queued = runtime.handle("guarded_mutate", guarded).getAsJsonObject();
                if (!queued.get("accepted").getAsBoolean() || !queued.get("queued").getAsBoolean()
                        || queued.get("queueItemId").isJsonNull() || !queued.has("resourceChanges")
                        || queued.get("queueCountBefore").getAsInt() != 0
                        || queued.get("queueCountAfter").getAsInt() != 1
                        || resourceDelta(queued, "credits") != -productionPrice) {
                    throw new IllegalStateException("queue_action_enqueue_self_check_failed");
                }
                JsonArray queuedItems = runtime.handle("unit_runtime", actionsPayload)
                        .getAsJsonObject().getAsJsonArray("actionQueue");
                if (queuedItems.size() != 1
                        || queuedItems.get(0).getAsJsonObject().get("progress").getAsDouble() != 0.0d
                        || !queued.get("queueItemId").getAsString().equals(
                                queuedItems.get(0).getAsJsonObject().get("recordId").getAsString())) {
                    throw new IllegalStateException("queue_action_initial_progress_self_check_failed");
                }
                stepCount++;
                queueAction.addProperty("operation", "cancel");
                JsonObject cancelled = runtime.handle("mutate", queueAction).getAsJsonObject();
                if (!cancelled.get("accepted").getAsBoolean()
                        || cancelled.get("queueCountAfter").getAsInt() != 0
                        || resourceDelta(cancelled, "credits") != productionPrice) {
                    throw new IllegalStateException("queue_action_cancel_self_check_failed");
                }
                stepCount++;
                if (verifyProductionLifecycle) {
                    JsonObject lockedRequest = mutation("queueAction");
                    lockedRequest.addProperty("unitId", buildingId);
                    lockedRequest.addProperty("actionId", lockedAction.get("actionId").getAsString());
                    lockedRequest.addProperty("operation", "enqueue");
                    JsonObject locked = runtime.handle("mutate", lockedRequest).getAsJsonObject();
                    if (locked.get("accepted").getAsBoolean()
                            || !"action_locked".equals(locked.get("failureReason").getAsString())) {
                        throw new IllegalStateException("queue_action_locked_self_check_failed");
                    }
                    stepCount++;
                }
                queueAction.addProperty("operation", "enqueue");
                if (!runtime.handle("mutate", queueAction).getAsJsonObject().get("accepted").getAsBoolean()) {
                    throw new IllegalStateException("queue_action_requeue_self_check_failed");
                }
                stepCount++;

                JsonObject property = mutation("setUnitProperty");
                property.addProperty("unitId", mobileId);
                property.addProperty("property", "x");
                property.addProperty("value", 680.0f);
                requireValue(runtime.handle("mutate", property), "value", 680.0d);
                stepCount++;
                property = mutation("setUnitProperty");
                property.addProperty("unitId", buildingId);
                property.addProperty("property", "buildProgress");
                property.addProperty("value", 0.5f);
                requireValue(runtime.handle("mutate", property), "value", 0.5d);
                stepCount++;

                JsonObject tag = mutation("teamTag");
                tag.addProperty("teamId", 0);
                tag.addProperty("operation", "set");
                tag.addProperty("tag", "scenario_power");
                runtime.handle("mutate", tag);
                stepCount++;
                tag = mutation("teamTag");
                tag.addProperty("teamId", 0);
                tag.addProperty("operation", "remove");
                tag.addProperty("tag", "scenario_power");
                runtime.handle("mutate", tag);
                stepCount++;

                JsonObject freeze = mutation("freezeAi");
                freeze.addProperty("frozen", true);
                runtime.handle("mutate", freeze);
                stepCount++;
                freeze = mutation("freezeAi");
                freeze.addProperty("frozen", false);
                runtime.handle("mutate", freeze);
                stepCount++;

                if (verifyProductionLifecycle) {
                    property = mutation("setUnitProperty");
                    property.addProperty("unitId", buildingId);
                    property.addProperty("property", "buildProgress");
                    property.addProperty("value", 1.0f);
                    requireValue(runtime.handle("mutate", property), "value", 1.0d);
                    stepCount++;
                }

                JsonObject complete = mutation("completeAction");
                complete.addProperty("unitId", buildingId);
                int unitCountBeforeCompletion = engine.unitCount();
                if (!runtime.handle("mutate", complete).getAsJsonObject().get("completed").getAsBoolean()) {
                    throw new IllegalStateException("complete_action_self_check_failed");
                }
                stepCount++;
                if (verifyProductionLifecycle) {
                    int targetTick = engine.tickNumber() + 3;
                    JsonObject metricRequest = new JsonObject();
                    metricRequest.addProperty("action", "start");
                    runtime.handle("tick_metrics", metricRequest);
                    JsonObject step = new JsonObject();
                    step.addProperty("action", "step");
                    step.addProperty("count", 3);
                    step.addProperty("expectedEpoch", 0);
                    step.addProperty("expectedTick", engine.tickNumber());
                    JsonObject status = runtime.handle("guarded_control", step).getAsJsonObject();
                    int previousTime = status.get("gameTimeMillis").getAsInt();
                    if (status.get("acceptedTick").getAsInt() != targetTick - 3
                            || status.get("targetTick").getAsInt() != targetTick
                            || status.get("completed").getAsBoolean() || status.get("stepRemaining").getAsInt() != 3) {
                        throw new IllegalStateException("step_receipt_self_check_failed");
                    }
                    long deadline = System.nanoTime() + 5_000_000_000L;
                    while (status.get("tick").getAsInt() < targetTick && System.nanoTime() < deadline) {
                        Thread.sleep(10L);
                        status = runtime.handle("status", new JsonObject()).getAsJsonObject();
                    }
                    if (status.get("tick").getAsInt() != targetTick || status.get("stepRemaining").getAsInt() != 0
                            || !status.get("paused").getAsBoolean() || status.get("gameTimeMillis").getAsInt() <= previousTime
                            || engine.unitCount() != unitCountBeforeCompletion + 1) {
                        JsonArray currentQueue = runtime.handle("unit_runtime", actionsPayload)
                                .getAsJsonObject().getAsJsonArray("actionQueue");
                        throw new IllegalStateException("queue_action_completion_self_check_failed: targetTick="
                                + targetTick + ", actualTick=" + status.get("tick").getAsInt()
                                + ", unitsBefore=" + unitCountBeforeCompletion + ", unitsAfter=" + engine.unitCount()
                                + ", queue=" + currentQueue);
                    }
                    metricRequest.addProperty("action", "stop");
                    JsonObject metrics = runtime.handle("tick_metrics", metricRequest).getAsJsonObject();
                    if (metrics.get("enabled").getAsBoolean() || metrics.get("tickCount").getAsInt() != 3
                            || metrics.get("endTick").getAsInt() != targetTick
                            || metrics.get("updateWallNanos").getAsLong() <= 0) {
                        throw new IllegalStateException("tick_metrics_self_check_failed: " + metrics);
                    }
                    stepCount += 3;
                    JsonObject completionEvent = null;
                    for (JsonElement raw : runtime.handle("events", new JsonObject())
                            .getAsJsonObject().getAsJsonArray("items")) {
                        JsonObject event = raw.getAsJsonObject();
                        if ("unit.queuedUnitFinished".equals(event.get("eventType").getAsString())
                                && buildingId.equals(event.getAsJsonObject("actor").get("id").getAsString())) {
                            completionEvent = event;
                        }
                    }
                    if (completionEvent == null || completionEvent.get("target").isJsonNull()) {
                        throw new IllegalStateException("queued_unit_finished_event_self_check_failed");
                    }
                    String producedUnitId = completionEvent.getAsJsonObject("target").get("id").getAsString();
                    String producedUnitType = productionAction.get("unitType").getAsString();
                    JsonObject producedPayload = new JsonObject();
                    producedPayload.addProperty("unitId", producedUnitId);
                    JsonObject produced = runtime.handle("unit", producedPayload).getAsJsonObject();
                    if (!producedUnitType.equals(produced.get("unitType").getAsString())
                            || !producedUnitType.equals(completionEvent.getAsJsonObject("target").get("type").getAsString())
                            || !produced.get("recordId").getAsString().equals("unit:" + producedUnitId)) {
                        throw new IllegalStateException("produced_unit_identity_self_check_failed");
                    }
                    JsonObject memory = mutation("memory");
                    memory.addProperty("unitId", buildingId);
                    memory.addProperty("memoryName", "lastProduced");
                    memory.addProperty("operation", "read");
                    if (!producedUnitId.equals(runtime.handle("mutate", memory)
                            .getAsJsonObject().get("value").getAsString())) {
                        throw new IllegalStateException("queued_unit_event_source_self_check_failed");
                    }
                    if (runtime.handle("mutate", complete).getAsJsonObject().get("completed").getAsBoolean()) {
                        throw new IllegalStateException("complete_action_replay_self_check_failed");
                    }
                    stepCount++;
                } else {
                    if (!runtime.handle("mutate", complete).getAsJsonObject().has("completed")) {
                        throw new IllegalStateException("complete_action_replay_self_check_failed");
                    }
                    stepCount++;
                }

                JsonObject kill = mutation("killUnits");
                JsonArray unitIds = new JsonArray();
                unitIds.add(mobileId);
                kill.add("unitIds", unitIds);
                requireValue(runtime.handle("mutate", kill), "killedCount", 1.0d);
                stepCount++;

                expectMutationError(runtime, mutation("selectUnit"), "unsupported_mutation");
                expectMutationError(runtime, mutation("centerCameraOnUnit"), "unsupported_mutation");
                JsonObject invalidPosition = mutation("executePositionAction");
                invalidPosition.addProperty("unitId", buildingId);
                invalidPosition.addProperty("targetKind", "action");
                invalidPosition.addProperty("target", productionActionId);
                invalidPosition.addProperty("x", -1);
                invalidPosition.addProperty("y", 10);
                expectMutationError(runtime, invalidPosition, "invalid_coordinates");
                try {
                    runtime.handle("unsafe", new JsonObject());
                    throw new IllegalStateException("unsafe_self_check_failed");
                } catch (SimulatorException error) {
                    if (!"unsafe_dev_disabled".equals(error.code())) {
                        throw error;
                    }
                }

                JsonObject trigger = mutation("triggerAction");
                trigger.addProperty("unitId", nativeUnitId);
                trigger.addProperty("actionName", "self_check_missing_action");
                expectMutationError(runtime, trigger, "custom_unit_required");
                JsonObject memory = mutation("memory");
                memory.addProperty("unitId", nativeUnitId);
                memory.addProperty("memoryName", "self_check_missing_memory");
                memory.addProperty("operation", "read");
                expectMutationError(runtime, memory, "custom_unit_required");
                JsonObject unitTag = mutation("unitTag");
                unitTag.addProperty("unitId", nativeUnitId);
                unitTag.addProperty("operation", "add");
                unitTag.addProperty("tag", "self_check_tag");
                expectMutationError(runtime, unitTag, "custom_unit_required");

                JsonObject runtimePayload = new JsonObject();
                runtimePayload.addProperty("unitId", buildingId);
                JsonObject unitRuntime = runtime.handle("unit_runtime", runtimePayload).getAsJsonObject();
                if (!buildingId.equals(unitRuntime.get("unitId").getAsString())
                        || !unitRuntime.get("recordId").getAsString().equals("unit:" + buildingId)
                        || !unitRuntime.has("waypoints") || !unitRuntime.has("animation")) {
                    throw new IllegalStateException("unit_runtime_self_check_failed");
                }
                JsonObject observationPayload = new JsonObject();
                observationPayload.addProperty("cursor", 0);
                observationPayload.addProperty("limit", 10);
                JsonObject projectiles = runtime.handle("projectiles", observationPayload).getAsJsonObject();
                JsonObject effects = runtime.handle("effects", observationPayload).getAsJsonObject();
                for (JsonObject page : List.of(projectiles, effects)) {
                    if (!page.has("epoch") || !page.has("items") || !page.has("nextCursor")) {
                        throw new IllegalStateException("observation_page_self_check_failed");
                    }
                }

                if (!runtime.handle("status", new JsonObject())
                        .getAsJsonObject().get("consistencyProofAvailable").getAsBoolean()) {
                    throw new IllegalStateException("scenario_consistency_proof_self_check_failed");
                }
                JsonObject events = runtime.handle("events", new JsonObject()).getAsJsonObject();
                JsonArray eventItems = events.getAsJsonArray("items");
                if (eventItems.size() == 0 || !eventItems.get(0).getAsJsonObject().get("recordId")
                        .getAsString().startsWith("event:0:")) {
                    throw new IllegalStateException("event_record_id_self_check_failed");
                }
                JsonObject recordFilter = new JsonObject();
                JsonArray recordIds = new JsonArray();
                recordIds.add(eventItems.get(0).getAsJsonObject().get("recordId").getAsString());
                recordFilter.add("recordIds", recordIds);
                if (runtime.handle("events", recordFilter).getAsJsonObject().getAsJsonArray("items").size() != 1) {
                    throw new IllegalStateException("event_record_id_filter_self_check_failed");
                }
                JsonObject eventFilter = new JsonObject();
                JsonArray eventTypes = new JsonArray();
                eventTypes.add("state.delta");
                eventFilter.add("eventTypes", eventTypes);
                eventFilter.addProperty("fromTick", 0);
                eventFilter.addProperty("toTick", engine.tickNumber());
                if (runtime.handle("events", eventFilter).getAsJsonObject().getAsJsonArray("items").size() == 0) {
                    throw new IllegalStateException("event_filter_self_check_failed");
                }
                String lastHash = initialHash;
                int stateDeltaCount = 0;
                Set<String> changedPaths = new HashSet<>();
                for (JsonElement item : events.getAsJsonArray("items")) {
                    if ("state.delta".equals(item.getAsJsonObject().get("eventType").getAsString())) {
                        stateDeltaCount++;
                        JsonObject delta = item.getAsJsonObject().getAsJsonObject("payload");
                        JsonArray changes = delta.getAsJsonArray("changes");
                        if (!lastHash.equals(delta.get("fromHash").getAsString())
                                || changes.size() != delta.get("changedCount").getAsInt()
                                || !delta.get("toHash").equals(delta.getAsJsonObject("hashes").get("overall"))) {
                            throw new IllegalStateException("状态增量不连续或条数错误：" + stateDeltaCount);
                        }
                        lastHash = delta.get("toHash").getAsString();
                        for (JsonElement change : changes) {
                            changedPaths.add(change.getAsJsonObject().get("path").getAsString());
                        }
                    }
                }
                if (!lastHash.equals(runtime.handle("status", new JsonObject()).getAsJsonObject().get("stateHash").getAsString())) {
                    throw new IllegalStateException("末次状态增量与会话状态不符");
                }
                if (stateDeltaCount != stepCount) {
                    throw new IllegalStateException(
                            "scenario_state_delta_self_check_failed: " + stateDeltaCount + "/" + stepCount);
                }
                for (String prefix : List.of(
                        "/teams/0/creditsBits",
                        "/teams/0/tags",
                        "/units/" + mobileId + "/xBits",
                        "/units/" + buildingId + "/buildProgressBits",
                        "/aiFrozen")) {
                    if (changedPaths.stream().noneMatch(path -> path.startsWith(prefix))) {
                        throw new IllegalStateException("scenario_state_delta_path_missing: " + prefix);
                    }
                }
                verifyBattleProbe(runtime);
            } finally {
                runtime.requestStop();
                loop.join(5_000L);
            }
            if (loop.isAlive()) {
                throw new IllegalStateException("scenario_self_check_thread_timeout");
            }
            if (failure[0] != null) {
                throw new IllegalStateException("scenario_self_check_runtime_failed", failure[0]);
            }
        }
    }

    private static double resourceDelta(JsonObject result, String resourceName) {
        for (JsonElement raw : result.getAsJsonArray("resourceChanges")) {
            JsonObject change = raw.getAsJsonObject();
            if (resourceName.equals(change.get("resourceName").getAsString())) {
                return change.get("delta").getAsDouble();
            }
        }
        throw new IllegalStateException("resource_change_missing: " + resourceName);
    }

    private static JsonObject spawnPayload(String unitType, int teamId, float x, float y) {
        JsonObject payload = new JsonObject();
        payload.addProperty("unitType", unitType);
        payload.addProperty("teamId", teamId);
        payload.addProperty("x", x);
        payload.addProperty("y", y);
        return payload;
    }

    private static JsonObject mutation(String kind) {
        JsonObject payload = new JsonObject();
        payload.addProperty("kind", kind);
        return payload;
    }

    private static String requireField(JsonObject value, String name) {
        if (!value.has(name) || !value.get(name).isJsonPrimitive()) {
            throw new IllegalStateException("scenario_result_missing: " + name);
        }
        return value.get(name).getAsString();
    }

    private static void requireValue(JsonElement value, String name, double expected) {
        JsonObject object = value.getAsJsonObject();
        if (!object.has(name) || Double.compare(object.get(name).getAsDouble(), expected) != 0) {
            throw new IllegalStateException("scenario_result_mismatch: " + name);
        }
    }

    private static void expectMutationError(
            SimulatorRuntime runtime, JsonObject payload, String expectedCode) throws Exception {
        try {
            runtime.handle("mutate", payload);
            throw new IllegalStateException("mutation_rejection_self_check_failed: " + payload.get("kind"));
        } catch (SimulatorException error) {
            if (!expectedCode.equals(error.code())) {
                throw error;
            }
        }
    }

    private static void verifyFileReplacement() throws Exception {
        Path source = Files.createTempFile("rwmod-simulator-rename-", ".tmp");
        Path target = Files.createTempFile("rwmod-simulator-rename-", ".dat");
        try {
            Files.writeString(source, "new");
            String oldContent = "old".repeat(5_000);
            Files.writeString(target, oldContent);
            if (!oldContent.equals(Utility.readStreamToString(Files.newInputStream(target)))) {
                throw new IllegalStateException("cache_stream_read_self_check_failed");
            }
            if (!FileHelper.renameFileInternal(source.toFile(), target.toFile())
                    || !"new".equals(Files.readString(target))) {
                throw new IllegalStateException("file_replace_self_check_failed");
            }
        } finally {
            Files.deleteIfExists(source);
            Files.deleteIfExists(target);
        }
    }

    private static void runServer(Config config) throws Exception {
        try (SimulatorEngine engine = SimulatorEngine.start(
                config.map, config.seed, config.modSources, config.aiDifficulty, config.noNukes)) {
            SimulatorMutations.setAiFrozen(true);
            try (SimulatorRuntime runtime = new SimulatorRuntime(
                     engine,
                     config.startPaused,
                     config.eventLimitBytes,
                     config.recordingDirectory,
                     config.unsafeDev)) {
                String sessionId = config.sessionId == null ? SimulatorProtocol.newSessionId() : config.sessionId;
                String token = SimulatorProtocol.newSessionToken();
                try (SimulatorServer server = new SimulatorServer(sessionId, token, config.engineBuildHash, runtime)) {
                    server.start();
                    Path sessionDirectory = Paths.get(config.sessionDirectory).toAbsolutePath().normalize();
                    try (SimulatorSessionRegistration registration = SimulatorSessionRegistration.create(
                            sessionDirectory,
                            sessionId,
                            token,
                            config.engineBuildHash,
                            config.projectId,
                            config.requestedMap, config.seed, config.noNukes, engine.game(),
                            config.projectHash, config.dependencyHash, server.port())) {
                        JsonObject ready = new JsonObject();
                        ready.addProperty("ok", true);
                        ready.addProperty("sessionId", registration.sessionId());
                        ready.addProperty("host", "127.0.0.1");
                        ready.addProperty("port", server.port());
                        ready.addProperty("registrationPath", registration.path().toString());
                        System.out.println(SimulatorProtocol.GSON.toJson(ready));
                        Thread shutdown = new Thread(() -> {
                            runtime.requestStop();
                            server.close();
                        }, "SimulatorShutdown");
                        Runtime.getRuntime().addShutdownHook(shutdown);
                        try {
                            runtime.run();
                        } finally {
                            try {
                                Runtime.getRuntime().removeShutdownHook(shutdown);
                            } catch (IllegalStateException ignored) {
                            }
                        }
                    }
                }
            }
        }
    }

    private static final class Config {
        private boolean selfCheck;
        private boolean server;
        private Long prewarm;
        private boolean gui;
        private boolean protocolSelfCheck;
        private boolean startPaused;
        private boolean unsafeDev;
        private String map = DEFAULT_MAP;
        private int seed = 1;
        private int ticks = 1;
        private int width = 1280;
        private int height = 720;
        private int aiDifficulty = 3;
        private boolean noNukes;
        private String requestedMap;
        private String projectHash;
        private String dependencyHash;
        private long eventLimitBytes = SimulatorEventStream.DEFAULT_LIMIT_BYTES;
        private String projectId = "standalone";
        private String engineBuildHash;
        private String sessionDirectory = ".rwmod/simulator/sessions";
        private Path recordingDirectory;
        private String sessionId;
        private final List<SimulatorHooks.ModSource> modSources = new ArrayList<>();

        private static Config parse(String[] args) {
            Config config = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--self-check" -> config.selfCheck = true;
                    case "--server" -> config.server = true;
                    case "--prewarm" -> config.prewarm = Long.parseLong(requireValue(args, ++i, "--prewarm"));
                    case "--gui" -> config.gui = true;
                    case "--protocol-self-check" -> config.protocolSelfCheck = true;
                    case "--start-paused" -> config.startPaused = true;
                    case "--unsafe-dev" -> config.unsafeDev = true;
                    case "--map" -> config.map = requireValue(args, ++i, "--map");
                    case "--seed" -> config.seed = Integer.parseInt(requireValue(args, ++i, "--seed"));
                    case "--ticks" -> config.ticks = Integer.parseInt(requireValue(args, ++i, "--ticks"));
                    case "--width" -> config.width = Integer.parseInt(requireValue(args, ++i, "--width"));
                    case "--height" -> config.height = Integer.parseInt(requireValue(args, ++i, "--height"));
                    case "--ai-difficulty" -> config.aiDifficulty = parseAiDifficulty(
                            requireValue(args, ++i, "--ai-difficulty"));
                    case "--event-limit-bytes" -> config.eventLimitBytes = Long.parseLong(
                            requireValue(args, ++i, "--event-limit-bytes"));
                    case "--project-id" -> config.projectId = requireValue(args, ++i, "--project-id");
                    case "--no-nukes" -> config.noNukes = parseBoolean(requireValue(args, ++i, "--no-nukes"));
                    case "--requested-map" -> config.requestedMap = requireValue(args, ++i, "--requested-map");
                    case "--project-hash" -> config.projectHash = requireValue(args, ++i, "--project-hash");
                    case "--dependency-hash" -> config.dependencyHash = requireValue(args, ++i, "--dependency-hash");
                    case "--session-directory" -> config.sessionDirectory = requireValue(args, ++i, "--session-directory");
                    case "--recording-directory" -> config.recordingDirectory = Paths.get(
                            requireValue(args, ++i, "--recording-directory"));
                    case "--session-id" -> config.sessionId = requireValue(args, ++i, "--session-id");
                    case "--mod-source" -> config.modSources.add(parseModSource(requireValue(args, ++i, "--mod-source")));
                    default -> throw new IllegalArgumentException("unknown_option: " + args[i]);
                }
            }
            if ((config.selfCheck ? 1 : 0) + (config.server ? 1 : 0) + (config.gui ? 1 : 0)
                    + (config.protocolSelfCheck ? 1 : 0) > 1) {
                throw new IllegalArgumentException("conflicting_modes");
            }
            if (config.unsafeDev && !config.server) {
                throw new IllegalArgumentException("invalid_unsafe_dev_mode");
            }
            if (config.ticks < 0) {
                throw new IllegalArgumentException("invalid_ticks");
            }
            if (config.width < 640 || config.width > 7680) {
                throw new IllegalArgumentException("invalid_gui_width");
            }
            if (config.height < 480 || config.height > 4320) {
                throw new IllegalArgumentException("invalid_gui_height");
            }
            if (config.eventLimitBytes < SimulatorEventStream.MIN_LIMIT_BYTES
                    || config.eventLimitBytes > SimulatorEventStream.MAX_LIMIT_BYTES) {
                throw new IllegalArgumentException("invalid_event_limit_bytes");
            }
            if (!config.projectId.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}")) {
                throw new IllegalArgumentException("invalid_project_id");
            }
            if (config.requestedMap == null) config.requestedMap = config.map;
            if (config.projectHash != null && !SimulatorProtocol.isSha256(config.projectHash)) {
                throw new IllegalArgumentException("invalid_project_hash");
            }
            if (config.dependencyHash != null && !SimulatorProtocol.isSha256(config.dependencyHash)) {
                throw new IllegalArgumentException("invalid_dependency_hash");
            }
            if (config.sessionId != null && !config.sessionId.matches("[a-f0-9]{32}")) {
                throw new IllegalArgumentException("invalid_session_id");
            }
            if (config.recordingDirectory != null && !config.recordingDirectory.isAbsolute()) {
                throw new IllegalArgumentException("invalid_recording_directory");
            }
            Set<String> modIds = new HashSet<>();
            for (SimulatorHooks.ModSource modSource : config.modSources) {
                if (!modIds.add(modSource.id())) {
                    throw new IllegalArgumentException("duplicate_mod_id: " + modSource.id());
                }
            }
            return config;
        }

        private static boolean parseBoolean(String value) {
            if (value.equals("true")) return true;
            if (value.equals("false")) return false;
            throw new IllegalArgumentException("invalid_no_nukes: " + value);
        }

        private static int parseAiDifficulty(String value) {
            return switch (value.toLowerCase(java.util.Locale.ROOT)) {
                case "very-easy", "-2" -> -2;
                case "easy", "-1" -> -1;
                case "medium", "0" -> 0;
                case "hard", "1" -> 1;
                case "very-hard", "2" -> 2;
                case "impossible", "3" -> 3;
                default -> throw new IllegalArgumentException("invalid_ai_difficulty: " + value);
            };
        }

        private static SimulatorHooks.ModSource parseModSource(String value) {
            int separator = value.indexOf('=');
            if (separator < 1 || separator == value.length() - 1) {
                throw new IllegalArgumentException("invalid_mod_source");
            }
            String id = value.substring(0, separator);
            if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,255}")) {
                throw new IllegalArgumentException("invalid_mod_id: " + id);
            }
            Path path = Paths.get(value.substring(separator + 1));
            if (!path.isAbsolute()
                || (!Files.isDirectory(path)
                    && !(Files.isRegularFile(path) && path.toString().endsWith(".rwmod")))) {
                throw new IllegalArgumentException("invalid_mod_source_path: " + id);
            }
            return new SimulatorHooks.ModSource(id, path.normalize().toString());
        }

        private static String requireValue(String[] args, int index, String option) {
            if (index >= args.length) {
                throw new IllegalArgumentException("missing_value: " + option);
            }
            return args[index];
        }
    }
}
