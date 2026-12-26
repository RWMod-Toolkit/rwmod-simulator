package com.corrodinggames.rts.simulator;

import android.content.ServerContext;
import android.os.Looper;
import com.corrodinggames.rts.appFramework.GameView;
import com.corrodinggames.rts.appFramework.InGameActivity;
import com.corrodinggames.rts.appFramework.MultiTouchPointerState;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.PlayerTeam;
import com.corrodinggames.rts.game.ai.AIController;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.GameMode;
import com.corrodinggames.rts.gameFramework.MusicManager;
import com.corrodinggames.rts.gameFramework.NullMusicFactory;
import com.corrodinggames.rts.gameFramework.PlatformCallbacks;
import com.corrodinggames.rts.gameFramework.audio.NullSound;
import com.corrodinggames.rts.gameFramework.audio.SoundEngine;
import com.corrodinggames.rts.gameFramework.graphics.AudioRenderer;
import com.corrodinggames.rts.gameFramework.graphics.GraphicsInterface;
import com.corrodinggames.rts.gameFramework.graphics.NullGraphicsRenderer;
import java.util.List;

public final class SimulatorEngine implements AutoCloseable {
    public static final float FIXED_DELTA = 1.0f;

    private final GameLogic engine;
    private final int aiDifficulty;
    private final boolean noNukes;

    private SimulatorEngine(GameLogic engine, int aiDifficulty, boolean noNukes) {
        this.engine = engine;
        this.aiDifficulty = aiDifficulty;
        this.noNukes = noNukes;
    }

    public static SimulatorEngine start(String map, int seed) {
        return start(map, seed, List.of(), 3);
    }

    public static SimulatorEngine start(String map, int seed, List<SimulatorHooks.ModSource> modSources) {
        return start(map, seed, modSources, 3);
    }

    public static SimulatorEngine start(
            String map, int seed, List<SimulatorHooks.ModSource> modSources, int aiDifficulty) {
        return start(map, seed, modSources, aiDifficulty, false);
    }

    public static SimulatorEngine start(
            String map, int seed, List<SimulatorHooks.ModSource> modSources, int aiDifficulty, boolean noNukes) {
        if (GameEngine.getInstance() != null) {
            throw new IllegalStateException("engine_already_started");
        }
        SimulatorHooks.activate(seed, modSources);
        GameEngine.isNonAndroidVersion = true;
        GameEngine.isDesktopInitialized = true;
        GameEngine.isHeadlessMode = true;
        GameEngine.isMenuBackgroundDisabled = true;
        GameEngine.isPCOrIOSVersion = false;
        GameEngine.isJavaDesktopVersion = false;
        GameEngine.gameEngineClass = null;
        GameEngine.graphicsEngine = null;
        GameEngine.buildVersion = "rwmod-simulator";
        SoundEngine.soundFactory = new NullSound();
        MusicManager.musicFactory = new NullMusicFactory();
        if (Looper.b() == null) {
            Looper.a();
        }

        GameLogic game = (GameLogic) GameEngine.createGameEngine(new ServerContext(), new HeadlessCallbacks());
        SimulatorHooks.verifyConfiguredMods(game.modManager);
        game.settingsEngine.sendReports = false;
        HeadlessView view = new HeadlessView();
        game.activeGameView = view;
        game.pendingGameView = view;
        game.currentMapPath = normalizeMap(map);
        SimulatorEngine simulator = new SimulatorEngine(game, aiDifficulty, noNukes);
        SimulatorStartup.mark("engineSetup");
        SimulatorStartup.awaitStart();
        simulator.rebuildWorld();
        SimulatorStartup.mark("mapLoad");
        return simulator;
    }

    static void applyRoomSettings(GameLogic game, int aiDifficulty, boolean noNukes) {
        // 使用原版单机房间判定，使禁核条件生效，同时保留离线地图加载路径。
        game.networkEngine.singleplayerServer = true;
        game.networkEngine.roomSettings.noNukes = noNukes;
        applyAiDifficulty(game, aiDifficulty);
    }

    private static void applyAiDifficulty(GameLogic game, int aiDifficulty) {
        game.settingsEngine.aiDifficulty = aiDifficulty;
        game.networkEngine.roomSettings.aiDifficulty = aiDifficulty;
        for (PlayerTeam team : PlayerTeam.getTeams()) {
            if (team instanceof AIController && team.teamAIDifficultyOverride == null) {
                team.teamPingTime = aiDifficulty;
            }
        }
    }

    static String normalizeMap(String map) {
        String normalized = map.replace('\\', '/');
        return normalized.startsWith("assets/") ? normalized.substring("assets/".length()) : normalized;
    }

    public void tick() throws Exception {
        synchronized (this.engine.gameStateLock) {
            this.engine.update(FIXED_DELTA);
        }
    }

    public int tickNumber() {
        return this.engine.currentTick;
    }

    public int seed() {
        return this.engine.globalSeed;
    }

    public int unitCount() {
        return BaseUnit.getGlobalUnitList().size();
    }

    public GameLogic game() {
        return this.engine;
    }

    public void rebuildWorld() {
        applyRoomSettings(this.engine, this.aiDifficulty, this.noNukes);
        this.engine.currentMapPath = normalizeMap(this.engine.currentMapPath);
        this.engine.loadGame(true, GameMode.normal);
        if (!this.engine.hasLoadedLevel) {
            throw new IllegalStateException("map_load_failed: " + this.engine.currentMapPath);
        }
        this.engine.isStopped = false;
        this.engine.isGameStarted = true;
        applyRoomSettings(this.engine, this.aiDifficulty, this.noNukes);
    }

    @Override
    public void close() {
        this.engine.isStopped = true;
        this.engine.networkEngine.disconnectNetworking("simulator_shutdown");
    }

    private static final class HeadlessCallbacks extends PlatformCallbacks {
        @Override
        public void a(String value, int severity) {
        }

        @Override
        public void a(String title, String message) {
        }

        @Override
        public void a(String value, boolean important) {
        }

        @Override
        public void a(Throwable error) {
            GameEngine.log("simulator callback", error);
        }
    }

    private static final class HeadlessView implements GameView {
        private final MultiTouchPointerState settings = new MultiTouchPointerState();
        private final NullGraphicsRenderer graphics = new NullGraphicsRenderer();

        @Override
        public void pause() {
        }

        @Override
        public void resume(boolean focused) {
        }

        @Override
        public boolean isPaused() {
            return true;
        }

        @Override
        public boolean isSurfaceViewReady() {
            return false;
        }

        @Override
        public AudioRenderer getAudioRenderer() {
            return null;
        }

        @Override
        public boolean isContinuousRendering() {
            return false;
        }

        @Override
        public boolean isRendering() {
            return false;
        }

        @Override
        public Object getHolder() {
            return null;
        }

        @Override
        public void onPause() {
        }

        @Override
        public InGameActivity getSurfaceHolder() {
            return null;
        }

        @Override
        public void onResume() {
        }

        @Override
        public MultiTouchPointerState getSettings() {
            return this.settings;
        }

        @Override
        public void onDraw(float delta, int frame) {
        }

        @Override
        public void onUpdate(float delta, int frame) {
        }

        @Override
        public void onSizeChanged() {
        }

        @Override
        public GraphicsInterface lockCanvas(boolean force) {
            return this.graphics;
        }

        @Override
        public void unlockCanvasAndPost(GraphicsInterface graphicsInterface, boolean force) {
        }

        @Override
        public void stopRender() {
        }

        @Override
        public boolean hasBeenStarted() {
            return true;
        }
    }
}
