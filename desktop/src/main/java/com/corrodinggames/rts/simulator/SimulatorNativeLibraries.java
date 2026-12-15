package com.corrodinggames.rts.simulator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class SimulatorNativeLibraries {
    private static boolean loaded;

    private SimulatorNativeLibraries() {
    }

    public static synchronized void loadRocketConnector() {
        if (loaded) {
            return;
        }
        if (!System.getProperty("os.name").startsWith("Windows")) {
            System.loadLibrary("rocketConnector");
            loaded = true;
            return;
        }
        Path directory = findRuntimeDirectory();
        List<String> libraries = readContract(directory);
        if (libraries.isEmpty() || !libraries.get(libraries.size() - 1).equals("preload:rocketConnector64.dll")) {
            throw new IllegalStateException("Windows native contract must end with rocketConnector64.dll");
        }
        Set<String> unique = new HashSet<>();
        for (String entry : libraries) {
            String[] parts = entry.split(":", 2);
            if (parts.length != 2 || (!parts[0].equals("preload") && !parts[0].equals("required"))) {
                throw new IllegalStateException("Invalid Windows native contract entry: " + entry);
            }
            String library = parts[1];
            if (!unique.add(library)) {
                throw new IllegalStateException("Duplicate Windows native library: " + library);
            }
            Path path = directory.resolve(library);
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("Missing Windows native library: " + path);
            }
            if (parts[0].equals("preload")) {
                System.load(path.toAbsolutePath().toString());
            }
        }
        loaded = true;
    }

    private static Path findRuntimeDirectory() {
        String configured = System.getProperty("rwmod.native.directory");
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath();
        }
        for (String candidate : System.getProperty("java.library.path", "").split(System.getProperty("path.separator"))) {
            if (!candidate.isBlank()) {
                Path directory = Path.of(candidate).toAbsolutePath();
                if (Files.isRegularFile(directory.resolve("windows-x64-runtime.txt"))) {
                    return directory;
                }
            }
        }
        throw new IllegalStateException("Cannot find windows-x64-runtime.txt in java.library.path");
    }

    private static List<String> readContract(Path directory) {
        try {
            return Files.readAllLines(directory.resolve("windows-x64-runtime.txt"), StandardCharsets.UTF_8).stream()
                    .map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();
        } catch (IOException error) {
            throw new IllegalStateException("Cannot read Windows native runtime contract", error);
        }
    }
}
