package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/** 只重建提交给 OpenAL 的音效，不包含音乐、驱动混响、硬件延迟或系统声音。 */
public final class SimulatorAudioClip {
    static final int RATE = 48_000;
    private static final int FRAMES = RATE * 10;

    public record Pcm(byte[] data, int channels, int rate) {
        int at(int frame, int channel) {
            int offset = (frame * channels + (channels == 1 ? 0 : channel)) * 2;
            return (data[offset] & 255) | data[offset + 1] << 8;
        }
    }

    record Voice(long sample, int tick, float gain, float pitch, Pcm pcm) {}

    static long sample(long origin) {
        return (System.nanoTime() - origin) / 1000 * RATE / 1_000_000;
    }

    static JsonObject render(JsonObject result, List<Voice> voices, boolean incomplete) {
        if (voices.isEmpty()) {
            result.addProperty("unavailableReason", "没有可重建的已提交音效，请检查事件回执和设备状态");
            return result;
        }
        voices.sort(Comparator.comparingLong(Voice::sample));
        Voice first = voices.get(0);
        int lastTick = first.tick, frames = 0, overlaps = 0, rendered = 0;
        double[] mix = new double[FRAMES * 2];
        for (Voice voice : voices) {
            long offset = voice.sample - first.sample;
            if (offset >= FRAMES) {
                incomplete = true;
                break;
            }
            int start = (int) offset;
            if (start < frames) overlaps++;
            Pcm pcm = voice.pcm;
            int count = pcm.data.length / (pcm.channels * 2);
            double step = (double) pcm.rate * voice.pitch / RATE;
            double length = Math.ceil(count / step);
            if (length > FRAMES - start) incomplete = true;
            int end = Math.min(FRAMES - start, (int) length) + start;
            // 限制异常密集事件的离线计算量，超限时明确标出片段不完整。
            if ((rendered += end - start) > FRAMES * 32) {
                incomplete = true;
                break;
            }
            for (int i = start; i < end; i++) {
                double position = (i - start) * step;
                int a = Math.min((int) position, count - 1);
                int b = Math.min(a + 1, count - 1);
                for (int c = 0; c < 2; c++) {
                    int value = pcm.at(a, c);
                    mix[i * 2 + c] += (value + (pcm.at(b, c) - value) * (position - a)) * voice.gain;
                }
            }
            lastTick = voice.tick;
            frames = Math.max(frames, end);
        }
        ByteBuffer wav = ByteBuffer.allocate(44 + frames * 4).order(ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + frames * 4).putInt(0x45564157).putInt(0x20746d66)
                .putInt(16).putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * 4)
                .putShort((short) 4).putShort((short) 16).putInt(0x61746164).putInt(frames * 4);
        int clipped = 0;
        double peak = 0;
        for (int i = 0; i < frames * 2; i++) {
            peak = Math.max(peak, Math.abs(mix[i]));
            long value = Math.round(mix[i]);
            if (value < Short.MIN_VALUE || value > Short.MAX_VALUE) clipped++;
            wav.putShort((short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value)));
        }
        JsonObject clip = new JsonObject();
        clip.addProperty("kind", "eventReconstruction");
        clip.addProperty("source", "游戏音效提交时的 PCM、增益、音高和单调时钟，不含音乐和设备处理，不能证明实际听到");
        clip.addProperty("sampleRate", RATE);
        clip.addProperty("channels", 2);
        clip.addProperty("startSample", first.sample);
        clip.addProperty("endSampleExclusive", first.sample + frames);
        clip.addProperty("firstTick", first.tick);
        clip.addProperty("lastTick", lastTick);
        clip.addProperty("peak", peak / 32768.0);
        clip.addProperty("silent", peak < 0.5f);
        clip.addProperty("clippedSamples", clipped);
        clip.addProperty("overlaps", overlaps);
        clip.addProperty("truncated", incomplete);
        result.add("clip", clip);
        result.addProperty("wavBase64", Base64.getEncoder().encodeToString(wav.array()));
        return result;
    }
}
