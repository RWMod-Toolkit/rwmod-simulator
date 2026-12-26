package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import com.corrodinggames.rts.game.GameLogic;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;

public final class SimulatorSessionRegistration implements AutoCloseable {
    private final Path path;
    private final String sessionId;
    private final String token;

    private SimulatorSessionRegistration(Path path, String sessionId, String token) {
        this.path = path;
        this.sessionId = sessionId;
        this.token = token;
    }

    public static SimulatorSessionRegistration create(
            Path directory,
            String sessionId,
            String token,
            String engineBuildHash,
            String projectId,
            String requestedMap,
            int requestedSeed,
            boolean requestedNoNukes,
            GameLogic engine,
            String projectHash,
            String dependencyHash,
            int port) throws IOException, SimulatorException {
        if (!sessionId.matches("[a-f0-9]{32}") || !token.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("会话 ID 或令牌格式无效");
        }
        if (!SimulatorProtocol.isSha256(engineBuildHash)) {
            throw new IllegalArgumentException("引擎构建哈希格式无效");
        }
        Files.createDirectories(directory);
        Path target = directory.resolve(sessionId + ".json");
        JsonObject registration = new JsonObject();
        registration.addProperty("schemaVersion", "1.0.0");
        registration.addProperty("sessionId", sessionId);
        registration.addProperty("token", token);
        registration.addProperty("pid", Math.toIntExact(ProcessHandle.current().pid()));
        registration.addProperty("host", "127.0.0.1");
        registration.addProperty("port", port);
        registration.addProperty("protocolVersion", SimulatorProtocol.PROTOCOL_VERSION);
        registration.addProperty("schemaHash", SimulatorProtocol.SCHEMA_HASH);
        registration.addProperty("engineBuildHash", engineBuildHash);
        registration.addProperty("gameVersion", SimulatorProtocol.GAME_VERSION);
        String packageVersion = System.getProperty("jpackage.app-version");
        if (packageVersion != null) registration.addProperty("engineVersion", packageVersion);
        registration.addProperty("engineSource", packageVersion == null ? "classpath" : "jpackage");
        registration.addProperty("projectId", projectId);
        registration.addProperty("map", engine.currentMapPath.replace('\\', '/'));
        registration.addProperty("requestedMap", requestedMap);
        registration.addProperty("seed", engine.globalSeed);
        registration.addProperty("requestedSeed", requestedSeed);
        registration.addProperty("requestedNoNukes", requestedNoNukes);
        registration.addProperty("noNukes", SimulatorHooks.effectiveNoNukes());
        registration.addProperty("aiDifficulty", engine.networkEngine.roomSettings.aiDifficulty);
        if (projectHash != null) registration.addProperty("projectHash", projectHash);
        if (dependencyHash != null) registration.addProperty("dependencyHash", dependencyHash);
        SimulatorStartup.mark("serverInit");
        SimulatorState.Snapshot initial = SimulatorState.capture(engine);
        SimulatorStartup.mark("firstHash");
        registration.addProperty("initialStateHash", initial.hash());
        JsonObject opening = new JsonObject();
        opening.addProperty("mode", SimulatorHooks.isGuiReady() ? "gui" : "headless");
        opening.addProperty("tick", engine.currentTick);
        opening.addProperty("gameTimeMillis", engine.gameTimeMillis);
        opening.add("teamsHash", initial.hashes().get("teams"));
        opening.add("unitsHash", initial.hashes().get("units"));
        opening.add("rngHash", initial.hashes().get("rng"));
        registration.add("opening", opening);
        registration.addProperty("startedAt", Instant.now().toString());
        Path temporary = Files.createTempFile(directory, "." + sessionId + ".", ".tmp");
        try {
            Files.writeString(temporary, SimulatorProtocol.GSON.toJson(registration) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e2) {
            Files.deleteIfExists(temporary);
            throw e2;
        }
        SimulatorStartup.finish();
        return new SimulatorSessionRegistration(target, sessionId, token);
    }

    public Path path() {
        return this.path;
    }

    public String sessionId() {
        return this.sessionId;
    }

    public String token() {
        return this.token;
    }

    @Override
    public void close() {
        try {
            Files.deleteIfExists(this.path);
        } catch (IOException error) {
            System.err.println("会话登记清理失败：" + this.path + "：" + error.getMessage());
        }
    }
}
