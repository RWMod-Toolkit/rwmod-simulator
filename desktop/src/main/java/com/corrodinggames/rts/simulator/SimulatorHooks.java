package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.custom.UnitEventType;
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean;
import com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBooleanLoader;
import com.corrodinggames.rts.gameFramework.mod.ModInfo;
import com.corrodinggames.rts.gameFramework.mod.ModManager;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.google.gson.JsonObject;

public final class SimulatorHooks {
    public static final String GUI_READY_MARKER = "RWMOD_SIMULATOR_GUI_READY";
    private static volatile Integer seed;
    private static volatile String guiMap;
    private static volatile int guiAiDifficulty;
    private static volatile boolean guiNoNukes;
    private static volatile SimulatorEventStream events;
    private static volatile List<ModSource> modSources = List.of();
    private static volatile List<String> loadedModIds = List.of();
    private static volatile Runnable guiReadyAction;
    static volatile SimulatorGuiRuntime guiRuntime;
    private static final AtomicBoolean guiReady = new AtomicBoolean();
    private static final AtomicBoolean guiExitRequested = new AtomicBoolean();

    private SimulatorHooks() {
    }

    public static void activate(int fixedSeed, List<ModSource> sources) {
        seed = fixedSeed;
        modSources = List.copyOf(sources);
        loadedModIds = List.of();
        guiReadyAction = null;
        guiRuntime = null;
        guiMap = null;
        guiReady.set(false);
        guiExitRequested.set(false);
    }

    static void configureGui(String map, int aiDifficulty, boolean noNukes) {
        guiMap = map;
        guiAiDifficulty = aiDifficulty;
        guiNoNukes = noNukes;
    }

    public static String guiMap() {
        return guiMap;
    }

    public static void guiLevelReset() {
        SimulatorGuiRuntime runtime = guiRuntime;
        if (runtime != null) runtime.levelReset();
    }

    public static void guiFrameDrawn() {
        SimulatorGuiRuntime runtime = guiRuntime;
        if (runtime != null) runtime.frameDrawn();
    }

    public static void updateSinglePlayer(GameLogic game, float delta) throws IOException {
        SimulatorGuiRuntime runtime = guiRuntime;
        if (runtime == null) game.update(delta);
        else runtime.update(delta);
    }

    public static void applyGuiRoomSettings(GameLogic game) {
        if (guiMap != null) {
            SimulatorEngine.applyRoomSettings(game, guiAiDifficulty, guiNoNukes);
        }
    }

    static boolean effectiveNoNukes() {
        return !NukesEnabledLogic.EXPRESSION.read(null);
    }

    private static final class NukesEnabledLogic {
        private static final LogicBoolean EXPRESSION = LogicBooleanLoader.parseBooleanBlock(null, "game.nukesEnabled()", true);
    }

    public static boolean isActive() {
        return seed != null;
    }

    public static int selectSeed(int generatedSeed) {
        Integer current = seed;
        return current == null ? generatedSeed : current;
    }

    public static void configureMods(ModManager modManager) {
        int index = 1;
        for (ModSource source : modSources) {
            try {
                ModInfo mod = modManager.addOrUpdateMod(
                        source.id(), source.id(), source.path(), source.id(), true, false, false, index++);
                mod.disabled = false;
            } catch (IOException e) {
                throw new IllegalStateException("mod_load_failed: " + source.id(), e);
            }
        }
    }

    public static void verifyConfiguredMods(ModManager modManager) {
        ArrayList<String> loaded = new ArrayList<>();
        for (ModSource source : modSources) {
            ModInfo mod = modManager.getModByUuid(source.id());
            if (mod == null || !mod.isEnabled()) {
                String details = mod == null ? "not_found" : mod.getErrorsAndWarnings();
                throw new IllegalStateException("mod_load_failed: " + source.id() + ": " + details);
            }
            loaded.add(source.id());
        }
        loadedModIds = List.copyOf(loaded);
    }

    public static List<String> loadedModIds() {
        return loadedModIds;
    }

    public static List<ModSource> modSources() {
        return modSources;
    }

    public static void replaceModSources(List<ModSource> sources) {
        modSources = List.copyOf(sources);
    }

    public static void setEventStream(SimulatorEventStream eventStream) {
        events = eventStream;
    }

    public static void clearEventStream(SimulatorEventStream eventStream) {
        if (events == eventStream) {
            events = null;
        }
    }

    static JsonObject projectileData(Projectile projectile, BaseUnit target) {
        JsonObject data = SimulatorRuntimeQueries.projectileIdentity(projectile, target);
        data.addProperty("projectileId", Long.toUnsignedString(projectile.objectId));
        return data;
    }

    public static void recordProjectileCreated(Projectile projectile) {
        SimulatorEventStream current = events;
        if (current == null) return;
        var created = current.recordRuntimeEvent("projectile.created", projectile.j, projectile.l,
                projectileData(projectile, projectile.l));
        if (created != null && current.logic.enabled && current.logic.observes(projectile.j, null)) {
            current.logic.current = created;
            SimulatorLogicTrace.defer(projectile, created);
        }
    }

    public static void recordProjectileHit(Projectile projectile, BaseUnit target) {
        SimulatorEventStream current = events;
        if (current != null) current.recordRuntimeEvent("projectile.hit", projectile.j, target,
                projectileData(projectile, target));
    }

    public static void recordUnitEvent(UnitEventType type, BaseUnit actor, BaseUnit target) {
        recordEventCause(type, actor, target);
    }

    public static SimulatorLogicTrace.Cause recordEventCause(UnitEventType type, BaseUnit actor, BaseUnit target) {
        SimulatorEventStream current = events;
        return current == null ? null : current.recordUnitEvent(type, actor, target);
    }

    public static SimulatorLogicTrace logicTrace() {
        SimulatorEventStream current = events;
        return current == null || !current.logic.enabled ? null : current.logic;
    }

    public static void recordRuntimeEvent(
            String eventType, BaseUnit actor, BaseUnit target, JsonObject payload) {
        SimulatorEventStream current = events;
        if (current != null) current.recordRuntimeEvent(eventType, actor, target, payload);
    }

    public static void setGuiReadyAction(Runnable action) {
        guiReadyAction = action;
    }

    public static boolean isGuiReady() {
        return isActive() && guiReady.get();
    }

    public static void requestGuiExit() {
        if (!isActive() || !guiExitRequested.compareAndSet(false, true)) {
            return;
        }
        Thread exitThread = new Thread(() -> {
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            System.exit(0);
        }, "SimulatorGuiExit");
        exitThread.start();
    }

    public static void guiFrameCompleted() {
        if (isActive() && guiReady.compareAndSet(false, true)) {
            Runnable action = guiReadyAction;
            guiReadyAction = null;
            if (action != null) {
                action.run();
            }
            System.out.println(GUI_READY_MARKER);
        }
    }

    public record ModSource(String id, String path) {
    }
}
