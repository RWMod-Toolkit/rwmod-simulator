package com.corrodinggames.rts.simulator;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

final class SimulatorSourceSnapshot {
    // ponytail: 大素材只比较大小和高精度修改时间；需要识别保留时间戳的外部替换时再改为内容哈希。
    private static final int MAX_FILES = 100_000;
    private static final int MAX_CHANGED_PATHS = 1_000;
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            ".git", ".hg", ".svn", ".rwmod", "node_modules");
    private static final Set<String> ASSET_EXTENSIONS = Set.of(
            ".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif", ".ogg", ".wav", ".mp3");

    enum Mode {
        NONE("none"),
        FAST("fast"),
        UNITS("units"),
        WORLD("world");

        private final String wireName;

        Mode(String wireName) {
            this.wireName = wireName;
        }

        String wireName() {
            return this.wireName;
        }
    }

    record Change(Mode mode, int changedCount, List<String> changedPaths) {
    }

    private enum Kind {
        FAST,
        UNIT,
        WORLD
    }

    private record FileState(Kind kind, long size, long modifiedNanos) {
    }

    private final List<SimulatorHooks.ModSource> sources;
    private final Map<String, FileState> files;

    private SimulatorSourceSnapshot(List<SimulatorHooks.ModSource> sources, Map<String, FileState> files) {
        this.sources = sources;
        this.files = files;
    }

    static SimulatorSourceSnapshot capture(List<SimulatorHooks.ModSource> inputSources) throws SimulatorException {
        ArrayList<SimulatorHooks.ModSource> sources = new ArrayList<>(inputSources.size());
        HashMap<String, FileState> files = new HashMap<>();
        int[] fileCount = {0};
        for (SimulatorHooks.ModSource source : inputSources) {
            Path path = Paths.get(source.path()).toAbsolutePath().normalize();
            try {
                if (!Files.isDirectory(path) && !Files.isRegularFile(path)) {
                    throw new SimulatorException("sync_source_missing", "模组源不存在或类型无效：" + source.id());
                }
                path = path.toRealPath();
                SimulatorHooks.ModSource normalized = new SimulatorHooks.ModSource(source.id(), path.toString());
                sources.add(normalized);
                if (Files.isDirectory(path)) {
                    scanDirectory(normalized, path, files, fileCount);
                } else if (Files.isRegularFile(path)
                        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".rwmod")) {
                    addFile(files, source.id() + "/@archive", Kind.WORLD,
                            Files.readAttributes(path, BasicFileAttributes.class), fileCount);
                } else {
                    throw new SimulatorException("sync_source_missing", "模组源不存在或类型无效：" + source.id());
                }
            } catch (IOException e) {
                throw new SimulatorException("sync_scan_failed", "扫描模组源失败：" + source.id(), e);
            }
        }
        return new SimulatorSourceSnapshot(List.copyOf(sources), Map.copyOf(files));
    }

    List<SimulatorHooks.ModSource> sources() {
        return this.sources;
    }

    Change diff(SimulatorSourceSnapshot next) {
        Mode mode = this.sources.equals(next.sources) ? Mode.NONE : Mode.WORLD;
        int changedCount = mode == Mode.WORLD ? 1 : 0;
        ArrayList<String> changedPaths = new ArrayList<>();
        if (mode == Mode.WORLD) {
            changedPaths.add("@mods");
        }
        TreeSet<String> paths = new TreeSet<>(this.files.keySet());
        paths.addAll(next.files.keySet());
        for (String path : paths) {
            FileState before = this.files.get(path);
            FileState after = next.files.get(path);
            if (java.util.Objects.equals(before, after)) {
                continue;
            }
            mode = max(mode, classifyChange(before, after));
            changedCount += 1;
            if (changedPaths.size() < MAX_CHANGED_PATHS) {
                changedPaths.add(path);
            }
        }
        return new Change(mode, changedCount, List.copyOf(changedPaths));
    }

    private static void scanDirectory(
            SimulatorHooks.ModSource source,
            Path root,
            Map<String, FileState> files,
            int[] fileCount) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (!directory.equals(root)
                        && EXCLUDED_DIRECTORIES.contains(directory.getFileName().toString().toLowerCase(Locale.ROOT))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                Kind kind = classifyFile(file.getFileName().toString());
                if (kind != null && attributes.isRegularFile()) {
                    String relative = root.relativize(file).toString().replace('\\', '/');
                    addFile(files, source.id() + "/" + relative, kind, attributes, fileCount);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void addFile(
            Map<String, FileState> files,
            String key,
            Kind kind,
            BasicFileAttributes attributes,
            int[] fileCount) throws IOException {
        fileCount[0] += 1;
        if (fileCount[0] > MAX_FILES) {
            throw new IOException("模组源文件数量超过上限");
        }
        files.put(key, new FileState(
                kind,
                attributes.size(),
                attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS)));
    }

    private static Kind classifyFile(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.equals("mod-info.txt") || lower.equals("mod-info.ini")
                || lower.endsWith(".tmx") || lower.endsWith(".tsx")) {
            return Kind.WORLD;
        }
        if (lower.endsWith(".ini")) {
            return Kind.UNIT;
        }
        if (lower.endsWith(".template")) {
            return Kind.FAST;
        }
        for (String extension : ASSET_EXTENSIONS) {
            if (lower.endsWith(extension)) {
                return Kind.FAST;
            }
        }
        return null;
    }

    private static Mode classifyChange(FileState before, FileState after) {
        Kind beforeKind = before == null ? null : before.kind();
        Kind afterKind = after == null ? null : after.kind();
        if (beforeKind == Kind.WORLD || afterKind == Kind.WORLD) {
            return Mode.WORLD;
        }
        if ((before == null || after == null) && (beforeKind == Kind.UNIT || afterKind == Kind.UNIT)) {
            return Mode.UNITS;
        }
        return Mode.FAST;
    }

    private static Mode max(Mode left, Mode right) {
        return left.ordinal() >= right.ordinal() ? left : right;
    }
}
