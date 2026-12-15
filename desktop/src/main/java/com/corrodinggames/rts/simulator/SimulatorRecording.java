package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.zip.GZIPOutputStream;

final class SimulatorRecording implements AutoCloseable {
    static final long DEFAULT_SEGMENT_LIMIT_BYTES = 64L * 1024L * 1024L;

    private final Path directory;
    private final long segmentLimitBytes;
    private GZIPOutputStream output;
    private long segmentBytes;
    private int segmentIndex;
    private boolean closed;

    SimulatorRecording(Path directory) {
        this(directory, DEFAULT_SEGMENT_LIMIT_BYTES);
    }

    SimulatorRecording(Path directory, long segmentLimitBytes) {
        if (segmentLimitBytes < 1) {
            throw new IllegalArgumentException("录制分段大小必须为正数");
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.segmentLimitBytes = segmentLimitBytes;
        try {
            Files.createDirectories(this.directory);
        } catch (IOException error) {
            throw new Failure(this.directory, error);
        }
    }

    Path directory() {
        return this.directory;
    }

    void write(List<JsonObject> events) {
        if (events.isEmpty()) {
            return;
        }
        if (this.closed) {
            throw new Failure(this.directory, new IOException("录制器已经关闭"));
        }
        try {
            for (JsonObject event : events) {
                byte[] line = (SimulatorProtocol.GSON.toJson(event) + "\n").getBytes(StandardCharsets.UTF_8);
                if (this.output != null
                        && this.segmentBytes > 0
                        && this.segmentBytes > this.segmentLimitBytes - line.length) {
                    closeSegment();
                }
                if (this.output == null) {
                    openSegment();
                }
                this.output.write(line);
                this.segmentBytes += line.length;
            }
            this.output.flush();
        } catch (IOException error) {
            closeQuietly();
            throw new Failure(this.directory, error);
        }
    }

    private void openSegment() throws IOException {
        if (this.segmentIndex == Integer.MAX_VALUE) {
            throw new IOException("录制分段数量达到上限");
        }
        this.segmentIndex += 1;
        Path path = this.directory.resolve(String.format("events-%06d.jsonl.gz", this.segmentIndex));
        OutputStream file = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        this.output = new GZIPOutputStream(new BufferedOutputStream(file), 8192, true);
        this.segmentBytes = 0;
    }

    private void closeSegment() throws IOException {
        if (this.output == null) {
            return;
        }
        this.output.close();
        this.output = null;
        this.segmentBytes = 0;
    }

    private void closeQuietly() {
        try {
            close();
        } catch (Failure ignored) {
        }
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        try {
            closeSegment();
        } catch (IOException error) {
            throw new Failure(this.directory, error);
        }
    }

    static final class Failure extends RuntimeException {
        private final Path directory;

        private Failure(Path directory, IOException cause) {
            super("recording_failed", cause);
            this.directory = directory;
        }

        Path directory() {
            return this.directory;
        }
    }
}
