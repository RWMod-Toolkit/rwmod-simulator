package com.corrodinggames.rts.simulator;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

public final class SimulatorProtocol {
    public static final String PROTOCOL_VERSION = "1.1";
    public static final String GAME_VERSION = "1.15";
    public static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;
    public static final String SCHEMA_DESCRIPTOR =
            "rwmod-simulator-jsonl/1.1;request=id,type,sessionId,payload;response=id,ok,result|error;handshake=token,protocolVersion,schemaHash,engineBuildHash,gameVersion;memory=read|set|setElement|append|clear|shrink;memoryTypes=number|bool|string|unit|number[]|bool[]|unit[];memoryIndex=0..10000;runtime=unitRuntime(unitId);actions=unitActions(price,visible,queueCount)|queueAction(enqueue|cancel,result,resourceChanges);recordId=unit|action|queue|projectile|effect|event,observationOnly,excludedFromStateHash;observations=projectiles|effects(epoch,cursor,limit,filters,items);observationId=epochScoped,excludedFromStateHash;events=cursor?,limit?,recordIds?,eventTypes?,phases?,actorIds?,targetIds?,fromTick?,toTick?;scenarioQuery=memory|unitActions|unitRuntime|projectiles|effects|events;scenarioOperand=boundValue(name,jsonPointer);session=map,seed,roomSettings,projectHash,dependencyHash,initialStateHash,engineVersion,engineSource;projectileLifecycle=sourceUnitId,targetUnitId,name;unsafeBoundary=unchanged";
    public static final String SCHEMA_HASH = sha256(SCHEMA_DESCRIPTOR);
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();

    private static final SecureRandom RANDOM = new SecureRandom();

    private SimulatorProtocol() {
    }

    public static String newSessionId() {
        return hex(randomBytes(16));
    }

    public static String newSessionToken() {
        return hex(randomBytes(32));
    }

    public static String sha256(String value) {
        return sha256(value.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] value) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    public static boolean isSha256(String value) {
        return value != null && value.matches("[a-f0-9]{64}");
    }

    public static JsonObject readObject(InputStream input) throws IOException, SimulatorException {
        String frame = readFrame(input);
        if (frame == null) {
            return null;
        }
        try {
            JsonElement parsed = JsonParser.parseString(frame);
            if (!parsed.isJsonObject()) {
                throw new SimulatorException("invalid_request", "JSONL 帧必须是对象");
            }
            return parsed.getAsJsonObject();
        } catch (IllegalStateException | com.google.gson.JsonParseException e) {
            throw new SimulatorException("invalid_json", "JSONL 帧不是有效 JSON", e);
        }
    }

    public static void writeObject(OutputStream output, JsonObject object) throws IOException, SimulatorException {
        byte[] bytes = GSON.toJson(object).getBytes(StandardCharsets.UTF_8);
        if (bytes.length + 1 > MAX_FRAME_BYTES) {
            throw new SimulatorException("frame_too_large", "响应超过单帧大小上限");
        }
        output.write(bytes);
        output.write('\n');
        output.flush();
    }

    public static JsonObject success(String id, JsonElement result) {
        JsonObject response = new JsonObject();
        response.addProperty("id", id);
        response.addProperty("ok", true);
        response.add("result", result == null ? JsonNull.INSTANCE : result);
        return response;
    }

    public static JsonObject error(String id, SimulatorException error) {
        JsonObject response = new JsonObject();
        response.addProperty("id", id == null || id.isEmpty() ? "unknown" : id);
        response.addProperty("ok", false);
        JsonObject body = new JsonObject();
        body.addProperty("code", error.code());
        body.addProperty("message", error.getMessage() == null ? error.code() : error.getMessage());
        response.add("error", body);
        return response;
    }

    public static String requireString(JsonObject object, String name, int maxLength) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new SimulatorException("invalid_request", "缺少字符串字段：" + name);
        }
        String result = value.getAsString();
        if (result.isEmpty() || result.length() > maxLength) {
            throw new SimulatorException("invalid_request", "字段长度无效：" + name);
        }
        return result;
    }

    public static JsonObject requireObject(JsonElement value, String name) throws SimulatorException {
        if (value == null || !value.isJsonObject()) {
            throw new SimulatorException("invalid_payload", name + " 必须是 JSON 对象");
        }
        return value.getAsJsonObject();
    }

    public static long requireInteger(JsonObject object, String name, long min, long max)
            throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new SimulatorException("invalid_payload", name + " 必须是整数");
        }
        long result;
        try {
            result = new BigDecimal(value.getAsString()).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new SimulatorException("invalid_payload", name + " 必须是整数", e);
        }
        if (result < min || result > max) {
            throw new SimulatorException("invalid_payload", name + " 超出范围");
        }
        return result;
    }

    public static long optionalInteger(JsonObject object, String name, long fallback, long min, long max)
            throws SimulatorException {
        return object.has(name) ? requireInteger(object, name, min, max) : fallback;
    }

    private static String readFrame(InputStream input) throws IOException, SimulatorException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(1024);
        for (;;) {
            int value = input.read();
            if (value == -1) {
                if (bytes.size() == 0) {
                    return null;
                }
                throw new SimulatorException("incomplete_frame", "连接在 JSONL 换行前关闭");
            }
            if (value == '\n') {
                break;
            }
            if (bytes.size() >= MAX_FRAME_BYTES) {
                throw new SimulatorException("frame_too_large", "请求超过单帧大小上限");
            }
            bytes.write(value);
        }
        byte[] frame = bytes.toByteArray();
        int length = frame.length;
        if (length > 0 && frame[length - 1] == '\r') {
            length -= 1;
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(frame, 0, length))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new SimulatorException("invalid_utf8", "请求不是有效 UTF-8", e);
        }
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }
}
