package com.corrodinggames.rts.simulator;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

public final class SimulatorUnsafeAccessSelfCheck {
    private SimulatorUnsafeAccessSelfCheck() {
    }

    public static void main(String[] args) throws Exception {
        try (SimulatorUnsafeAccess access = new SimulatorUnsafeAccess()) {
            JsonObject builder = execute(access,
                    "{\"operation\":\"construct\",\"className\":\"java.lang.StringBuilder\"}");
            String builderHandle = builder.getAsJsonObject("value").get("handle").getAsString();
            execute(access,
                    "{\"operation\":\"invoke\",\"className\":\"java.lang.StringBuilder\","
                            + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + builderHandle + "\"},"
                            + "\"member\":\"append\",\"parameterTypes\":[\"java.lang.String\"],"
                            + "\"arguments\":[{\"kind\":\"string\",\"value\":\"ok\"}]}" );
            JsonObject text = execute(access,
                    "{\"operation\":\"invoke\",\"className\":\"java.lang.StringBuilder\","
                            + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + builderHandle + "\"},"
                            + "\"member\":\"toString\"}");
            require("ok".equals(text.getAsJsonObject("value").get("value").getAsString()), "JDK 方法调用失败");

            JsonObject count = execute(access,
                    "{\"operation\":\"getField\",\"className\":\"java.lang.AbstractStringBuilder\","
                            + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + builderHandle + "\"},"
                            + "\"member\":\"count\"}");
            require(count.getAsJsonObject("value").get("value").getAsInt() == 2, "JDK 私有字段读取失败");

            String fixtureClass = Fixture.class.getName();
            JsonObject fixture = execute(access,
                    "{\"operation\":\"construct\",\"className\":\"" + fixtureClass + "\"}");
            String fixtureHandle = fixture.getAsJsonObject("value").get("handle").getAsString();
            execute(access,
                    "{\"operation\":\"setField\",\"className\":\"" + fixtureClass + "\","
                            + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + fixtureHandle + "\"},"
                            + "\"member\":\"value\",\"value\":{\"kind\":\"int\",\"value\":7}}");
            JsonObject value = execute(access,
                    "{\"operation\":\"getField\",\"className\":\"" + fixtureClass + "\","
                            + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + fixtureHandle + "\"},"
                            + "\"member\":\"value\"}");
            require(value.getAsJsonObject("value").get("value").getAsInt() == 7, "私有字段写入失败");

            JsonObject released = execute(access,
                    "{\"operation\":\"release\",\"handle\":\"" + fixtureHandle + "\"}");
            require(released.get("released").getAsBoolean(), "句柄释放失败");
            try {
                execute(access,
                        "{\"operation\":\"getField\",\"className\":\"" + fixtureClass + "\","
                                + "\"target\":{\"kind\":\"handle\",\"handle\":\"" + fixtureHandle + "\"},"
                                + "\"member\":\"value\"}");
                throw new IllegalStateException("释放后的句柄仍可使用");
            } catch (SimulatorException error) {
                require("unsafe_handle_not_found".equals(error.code()), "释放后的错误码不正确");
            }
        }
        System.out.println("simulator unsafe access self-check: ok");
    }

    private static JsonObject execute(SimulatorUnsafeAccess access, String request) throws SimulatorException {
        return access.execute(JsonParser.parseString(request));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static final class Fixture {
        private int value = 1;

        private Fixture() {
        }
    }
}
