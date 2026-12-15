package com.corrodinggames.rts.simulator;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

final class SimulatorUnsafeAccess implements AutoCloseable {
    private static final int MAX_HANDLES = 100_000;

    private final Map<String, Object> handles = new HashMap<>();
    private final IdentityHashMap<Object, String> reverseHandles = new IdentityHashMap<>();
    private final Method moduleOpen;
    private long nextHandle = 1;

    SimulatorUnsafeAccess() throws SimulatorException {
        try {
            this.moduleOpen = Module.class.getDeclaredMethod("implAddOpens", String.class, Module.class);
            if (!this.moduleOpen.trySetAccessible()) {
                throw new SimulatorException(
                        "unsafe_dev_unavailable",
                        "JVM 未开放 java.base/java.lang，无法启用完整 unsafe-dev");
            }
        } catch (NoSuchMethodException | SecurityException error) {
            throw new SimulatorException("unsafe_dev_unavailable", "JVM 不支持完整 unsafe-dev 模块开放", error);
        }
    }

    JsonObject execute(JsonElement payload) throws SimulatorException {
        JsonObject request = SimulatorProtocol.requireObject(payload, "unsafe payload");
        String operation = requireString(request, "operation", 32, false);
        return switch (operation) {
            case "construct" -> construct(request);
            case "invoke" -> invoke(request);
            case "getField" -> getField(request);
            case "setField" -> setField(request);
            case "release" -> release(request);
            default -> throw new SimulatorException("unsafe_invalid_request", "不支持的 unsafe operation：" + operation);
        };
    }

    private JsonObject construct(JsonObject request) throws SimulatorException {
        requireOnly(request, "operation", "className", "parameterTypes", "arguments");
        Class<?> type = resolveType(requireString(request, "className", 1024, false));
        Parameters parameters = parameters(request);
        try {
            Constructor<?> constructor = type.getDeclaredConstructor(parameters.types());
            ensureAccessible(constructor, null);
            Object value = constructor.newInstance(parameters.arguments());
            return valueResult("construct", encode(value, type));
        } catch (NoSuchMethodException error) {
            throw new SimulatorException("unsafe_member_not_found", "找不到构造器：" + type.getName(), error);
        } catch (InvocationTargetException error) {
            throw invocationFailure("构造器执行失败：" + type.getName(), error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new SimulatorException("unsafe_invocation_failed", "构造器执行失败：" + type.getName(), error);
        } catch (IllegalArgumentException error) {
            throw new SimulatorException("unsafe_type_mismatch", "构造器参数类型不匹配：" + type.getName(), error);
        }
    }

    private JsonObject invoke(JsonObject request) throws SimulatorException {
        requireOnly(request, "operation", "className", "target", "member", "parameterTypes", "arguments");
        Class<?> type = resolveType(requireString(request, "className", 1024, false));
        String memberName = requireString(request, "member", 512, false);
        Parameters parameters = parameters(request);
        try {
            Method method = findMethod(type, memberName, parameters.types());
            Object target = target(request, type, Modifier.isStatic(method.getModifiers()));
            ensureAccessible(method, target);
            Object value = method.invoke(target, parameters.arguments());
            return valueResult("invoke", encode(value, method.getReturnType()));
        } catch (NoSuchMethodException error) {
            throw new SimulatorException(
                    "unsafe_member_not_found", "找不到方法：" + type.getName() + "." + memberName, error);
        } catch (InvocationTargetException error) {
            throw invocationFailure("方法执行失败：" + type.getName() + "." + memberName, error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new SimulatorException(
                    "unsafe_invocation_failed", "方法执行失败：" + type.getName() + "." + memberName, error);
        } catch (IllegalArgumentException error) {
            throw new SimulatorException(
                    "unsafe_type_mismatch", "方法参数或目标类型不匹配：" + type.getName() + "." + memberName, error);
        }
    }

    private JsonObject getField(JsonObject request) throws SimulatorException {
        requireOnly(request, "operation", "className", "target", "member");
        Class<?> type = resolveType(requireString(request, "className", 1024, false));
        String memberName = requireString(request, "member", 512, false);
        try {
            Field field = findField(type, memberName);
            Object target = target(request, type, Modifier.isStatic(field.getModifiers()));
            ensureAccessible(field, target);
            return valueResult("getField", encode(field.get(target), field.getType()));
        } catch (NoSuchFieldException error) {
            throw new SimulatorException(
                    "unsafe_member_not_found", "找不到字段：" + type.getName() + "." + memberName, error);
        } catch (ReflectiveOperationException error) {
            throw new SimulatorException(
                    "unsafe_invocation_failed", "读取字段失败：" + type.getName() + "." + memberName, error);
        } catch (IllegalArgumentException error) {
            throw new SimulatorException(
                    "unsafe_type_mismatch", "字段目标类型不匹配：" + type.getName() + "." + memberName, error);
        }
    }

    private JsonObject setField(JsonObject request) throws SimulatorException {
        requireOnly(request, "operation", "className", "target", "member", "value");
        Class<?> type = resolveType(requireString(request, "className", 1024, false));
        String memberName = requireString(request, "member", 512, false);
        try {
            Field field = findField(type, memberName);
            Object target = target(request, type, Modifier.isStatic(field.getModifiers()));
            ensureAccessible(field, target);
            field.set(target, decode(request.get("value"), field.getType()));
            return valueResult("setField", kind("void"));
        } catch (NoSuchFieldException error) {
            throw new SimulatorException(
                    "unsafe_member_not_found", "找不到字段：" + type.getName() + "." + memberName, error);
        } catch (ReflectiveOperationException error) {
            throw new SimulatorException(
                    "unsafe_invocation_failed", "写入字段失败：" + type.getName() + "." + memberName, error);
        } catch (IllegalArgumentException error) {
            throw new SimulatorException(
                    "unsafe_type_mismatch", "字段值或目标类型不匹配：" + type.getName() + "." + memberName, error);
        }
    }

    private JsonObject release(JsonObject request) throws SimulatorException {
        requireOnly(request, "operation", "handle");
        String handle = requireHandle(request, "handle");
        Object removed = this.handles.remove(handle);
        if (removed != null) {
            this.reverseHandles.remove(removed);
        }
        JsonObject result = baseResult("release");
        result.addProperty("released", removed != null);
        return result;
    }

    private Parameters parameters(JsonObject request) throws SimulatorException {
        JsonArray typeValues = optionalArray(request, "parameterTypes", 256);
        JsonArray argumentValues = optionalArray(request, "arguments", 256);
        if (typeValues.size() != argumentValues.size()) {
            throw new SimulatorException("unsafe_invalid_request", "parameterTypes 与 arguments 数量必须相同");
        }
        Class<?>[] types = new Class<?>[typeValues.size()];
        Object[] arguments = new Object[argumentValues.size()];
        for (int index = 0; index < types.length; index++) {
            JsonElement typeValue = typeValues.get(index);
            if (!typeValue.isJsonPrimitive() || !typeValue.getAsJsonPrimitive().isString()) {
                throw new SimulatorException("unsafe_invalid_request", "parameterTypes 项必须是字符串");
            }
            String typeName = typeValue.getAsString();
            if (typeName.isEmpty() || typeName.length() > 1024) {
                throw new SimulatorException("unsafe_invalid_request", "parameterTypes 项长度无效");
            }
            types[index] = resolveType(typeName);
            arguments[index] = decode(argumentValues.get(index), types[index]);
        }
        return new Parameters(types, arguments);
    }

    private Object target(JsonObject request, Class<?> declaringType, boolean isStatic) throws SimulatorException {
        if (isStatic) {
            if (request.has("target")) {
                throw new SimulatorException("unsafe_invalid_request", "静态成员不能提供 target");
            }
            return null;
        }
        if (!request.has("target")) {
            throw new SimulatorException("unsafe_invalid_request", "实例成员必须提供 target");
        }
        return decode(request.get("target"), declaringType);
    }

    private Object decode(JsonElement input, Class<?> expectedType) throws SimulatorException {
        JsonObject value = SimulatorProtocol.requireObject(input, "unsafe value");
        String kind = requireString(value, "kind", 32, false);
        Object decoded = switch (kind) {
            case "null" -> {
                requireOnly(value, "kind");
                yield null;
            }
            case "boolean" -> {
                requireOnly(value, "kind", "value");
                JsonElement booleanValue = value.get("value");
                if (booleanValue == null
                        || !booleanValue.isJsonPrimitive()
                        || !booleanValue.getAsJsonPrimitive().isBoolean()) {
                    throw new SimulatorException("unsafe_invalid_request", "boolean.value 必须是布尔值");
                }
                yield booleanValue.getAsBoolean();
            }
            case "byte" -> {
                requireOnly(value, "kind", "value");
                yield (byte) SimulatorProtocol.requireInteger(value, "value", Byte.MIN_VALUE, Byte.MAX_VALUE);
            }
            case "short" -> {
                requireOnly(value, "kind", "value");
                yield (short) SimulatorProtocol.requireInteger(value, "value", Short.MIN_VALUE, Short.MAX_VALUE);
            }
            case "int" -> {
                requireOnly(value, "kind", "value");
                yield (int) SimulatorProtocol.requireInteger(value, "value", Integer.MIN_VALUE, Integer.MAX_VALUE);
            }
            case "long" -> {
                requireOnly(value, "kind", "value");
                try {
                    yield Long.parseLong(requireString(value, "value", 20, false));
                } catch (NumberFormatException error) {
                    throw new SimulatorException("unsafe_invalid_request", "long.value 超出范围", error);
                }
            }
            case "float" -> {
                requireOnly(value, "kind", "value");
                try {
                    yield Float.valueOf(requireString(value, "value", 64, false));
                } catch (NumberFormatException error) {
                    throw new SimulatorException("unsafe_invalid_request", "float.value 格式无效", error);
                }
            }
            case "double" -> {
                requireOnly(value, "kind", "value");
                try {
                    yield Double.valueOf(requireString(value, "value", 128, false));
                } catch (NumberFormatException error) {
                    throw new SimulatorException("unsafe_invalid_request", "double.value 格式无效", error);
                }
            }
            case "char" -> {
                requireOnly(value, "kind", "value");
                String text = requireString(value, "value", 1, false);
                if (text.length() != 1) {
                    throw new SimulatorException("unsafe_invalid_request", "char.value 必须恰好包含一个 UTF-16 字符");
                }
                yield text.charAt(0);
            }
            case "string" -> {
                requireOnly(value, "kind", "value");
                yield requireString(value, "value", 4 * 1024 * 1024, true);
            }
            case "handle" -> {
                requireOnly(value, "kind", "handle");
                yield resolveHandle(requireHandle(value, "handle"));
            }
            case "class" -> {
                requireOnly(value, "kind", "className");
                yield resolveType(requireString(value, "className", 1024, false));
            }
            case "enum" -> {
                requireOnly(value, "kind", "className", "constant");
                Class<?> enumType = resolveType(requireString(value, "className", 1024, false));
                if (!enumType.isEnum()) {
                    throw new SimulatorException("unsafe_type_mismatch", "unsafe enum 类型不是枚举：" + enumType.getName());
                }
                String constant = requireString(value, "constant", 512, false);
                try {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object enumValue = Enum.valueOf((Class<? extends Enum>) enumType, constant);
                    yield enumValue;
                } catch (IllegalArgumentException error) {
                    throw new SimulatorException(
                            "unsafe_member_not_found", "找不到枚举常量：" + enumType.getName() + "." + constant, error);
                }
            }
            case "array" -> decodeArray(value);
            default -> throw new SimulatorException("unsafe_invalid_request", "不支持的 unsafe value kind：" + kind);
        };
        if (!accepts(expectedType, decoded)) {
            throw new SimulatorException(
                    "unsafe_type_mismatch",
                    "值类型 " + (decoded == null ? "null" : decoded.getClass().getName())
                            + " 不能用于 " + expectedType.getTypeName());
        }
        return decoded;
    }

    private Object decodeArray(JsonObject value) throws SimulatorException {
        requireOnly(value, "kind", "componentType", "items");
        Class<?> componentType = resolveType(requireString(value, "componentType", 1024, false));
        if (componentType == void.class) {
            throw new SimulatorException("unsafe_type_mismatch", "数组元素不能是 void");
        }
        JsonArray items = requireArray(value, "items", 100_000);
        Object array = Array.newInstance(componentType, items.size());
        try {
            for (int index = 0; index < items.size(); index++) {
                Array.set(array, index, decode(items.get(index), componentType));
            }
        } catch (IllegalArgumentException error) {
            throw new SimulatorException("unsafe_type_mismatch", "数组元素类型不匹配", error);
        }
        return array;
    }

    private JsonObject encode(Object value, Class<?> declaredType) throws SimulatorException {
        if (declaredType == void.class) {
            return kind("void");
        }
        if (value == null) {
            return kind("null");
        }
        JsonObject result = new JsonObject();
        if (value instanceof Boolean booleanValue) {
            result.addProperty("kind", "boolean");
            result.addProperty("value", booleanValue);
        } else if (value instanceof Byte byteValue) {
            result.addProperty("kind", "byte");
            result.addProperty("value", byteValue);
        } else if (value instanceof Short shortValue) {
            result.addProperty("kind", "short");
            result.addProperty("value", shortValue);
        } else if (value instanceof Integer integerValue) {
            result.addProperty("kind", "int");
            result.addProperty("value", integerValue);
        } else if (value instanceof Long longValue) {
            result.addProperty("kind", "long");
            result.addProperty("value", longValue.toString());
        } else if (value instanceof Float floatValue) {
            result.addProperty("kind", "float");
            result.addProperty("value", Float.toString(floatValue));
        } else if (value instanceof Double doubleValue) {
            result.addProperty("kind", "double");
            result.addProperty("value", Double.toString(doubleValue));
        } else if (value instanceof Character characterValue) {
            result.addProperty("kind", "char");
            result.addProperty("value", characterValue.toString());
        } else if (value instanceof String stringValue) {
            result.addProperty("kind", "string");
            result.addProperty("value", stringValue);
        } else if (value instanceof Enum<?> enumValue) {
            result.addProperty("kind", "enum");
            result.addProperty("className", enumValue.getDeclaringClass().getName());
            result.addProperty("constant", enumValue.name());
        } else if (value instanceof Class<?> classValue) {
            result.addProperty("kind", "class");
            result.addProperty("className", classValue.getName());
        } else {
            result.addProperty("kind", "handle");
            result.addProperty("handle", retain(value));
        }
        return result;
    }

    private String retain(Object value) throws SimulatorException {
        String existing = this.reverseHandles.get(value);
        if (existing != null) {
            return existing;
        }
        if (this.handles.size() >= MAX_HANDLES || this.nextHandle == Long.MAX_VALUE) {
            throw new SimulatorException("unsafe_handle_limit", "unsafe 对象句柄数量达到上限");
        }
        String handle = "o" + this.nextHandle;
        this.nextHandle += 1;
        this.handles.put(handle, value);
        this.reverseHandles.put(value, handle);
        return handle;
    }

    private Object resolveHandle(String handle) throws SimulatorException {
        Object value = this.handles.get(handle);
        if (value == null) {
            throw new SimulatorException("unsafe_handle_not_found", "找不到 unsafe 对象句柄：" + handle);
        }
        return value;
    }

    private static Method findMethod(Class<?> type, String name, Class<?>[] parameterTypes)
            throws NoSuchMethodException {
        try {
            return type.getDeclaredMethod(name, parameterTypes);
        } catch (NoSuchMethodException ignored) {
            return type.getMethod(name, parameterTypes);
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        try {
            return type.getDeclaredField(name);
        } catch (NoSuchFieldException ignored) {
            return type.getField(name);
        }
    }

    private void ensureAccessible(AccessibleObject object, Object target) throws SimulatorException {
        Member member = (Member) object;
        openPackage(member.getDeclaringClass());
        try {
            if (object.canAccess(target) || object.trySetAccessible()) {
                return;
            }
        } catch (SecurityException error) {
            throw new SimulatorException("unsafe_access_denied", "JVM 拒绝反射访问", error);
        }
        throw new SimulatorException(
                "unsafe_access_denied",
                "JVM 模块拒绝反射访问：" + member.getDeclaringClass().getName() + "." + member.getName());
    }

    private void openPackage(Class<?> type) throws SimulatorException {
        Module targetModule = type.getModule();
        Module callerModule = SimulatorUnsafeAccess.class.getModule();
        String packageName = type.getPackageName();
        if (packageName.isEmpty() || targetModule.isOpen(packageName, callerModule)) {
            return;
        }
        try {
            this.moduleOpen.invoke(targetModule, packageName, callerModule);
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new SimulatorException(
                    "unsafe_access_denied",
                    "无法开放 JVM 模块包：" + targetModule.getName() + "/" + packageName,
                    error);
        }
    }

    private static Class<?> resolveType(String name) throws SimulatorException {
        Class<?> primitive = switch (name) {
            case "boolean" -> boolean.class;
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "char" -> char.class;
            case "void" -> void.class;
            default -> null;
        };
        if (primitive != null) {
            return primitive;
        }
        if (name.endsWith("[]")) {
            Class<?> component = resolveType(name.substring(0, name.length() - 2));
            if (component == void.class) {
                throw new SimulatorException("unsafe_type_mismatch", "数组元素不能是 void");
            }
            return Array.newInstance(component, 0).getClass();
        }
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            return Class.forName(name, true, loader == null ? SimulatorUnsafeAccess.class.getClassLoader() : loader);
        } catch (ClassNotFoundException | LinkageError error) {
            throw new SimulatorException("unsafe_class_not_found", "找不到或无法加载类：" + name, error);
        }
    }

    private static boolean accepts(Class<?> expectedType, Object value) {
        if (value == null) {
            return !expectedType.isPrimitive();
        }
        if (!expectedType.isPrimitive()) {
            return expectedType.isInstance(value);
        }
        if (expectedType == boolean.class) {
            return value instanceof Boolean;
        }
        if (expectedType == char.class) {
            return value instanceof Character;
        }
        if (expectedType == byte.class) {
            return value instanceof Byte;
        }
        if (expectedType == short.class) {
            return value instanceof Byte || value instanceof Short;
        }
        if (expectedType == int.class) {
            return value instanceof Byte || value instanceof Short || value instanceof Character || value instanceof Integer;
        }
        if (expectedType == long.class) {
            return value instanceof Byte
                    || value instanceof Short
                    || value instanceof Character
                    || value instanceof Integer
                    || value instanceof Long;
        }
        if (expectedType == float.class) {
            return value instanceof Byte
                    || value instanceof Short
                    || value instanceof Character
                    || value instanceof Integer
                    || value instanceof Long
                    || value instanceof Float;
        }
        return value instanceof Byte
                || value instanceof Short
                || value instanceof Character
                || value instanceof Integer
                || value instanceof Long
                || value instanceof Float
                || value instanceof Double;
    }

    private static JsonArray optionalArray(JsonObject object, String name, int maxSize) throws SimulatorException {
        return object.has(name) ? requireArray(object, name, maxSize) : new JsonArray();
    }

    private static JsonArray requireArray(JsonObject object, String name, int maxSize) throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > maxSize) {
            throw new SimulatorException("unsafe_invalid_request", name + " 必须是最多 " + maxSize + " 项的数组");
        }
        return value.getAsJsonArray();
    }

    private static String requireHandle(JsonObject object, String name) throws SimulatorException {
        String handle = requireString(object, name, 20, false);
        if (!handle.matches("o[1-9]\\d{0,18}")) {
            throw new SimulatorException("unsafe_invalid_request", name + " 不是有效对象句柄");
        }
        return handle;
    }

    private static String requireString(JsonObject object, String name, int maxLength, boolean allowEmpty)
            throws SimulatorException {
        JsonElement value = object.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new SimulatorException("unsafe_invalid_request", "缺少字符串字段：" + name);
        }
        String result = value.getAsString();
        if ((!allowEmpty && result.isEmpty()) || result.length() > maxLength) {
            throw new SimulatorException("unsafe_invalid_request", "字段长度无效：" + name);
        }
        return result;
    }

    private static void requireOnly(JsonObject object, String... names) throws SimulatorException {
        Set<String> allowed = Set.of(names);
        for (String name : object.keySet()) {
            if (!allowed.contains(name)) {
                throw new SimulatorException("unsafe_invalid_request", "未知 unsafe 字段：" + name);
            }
        }
    }

    private static SimulatorException invocationFailure(String message, Throwable cause) {
        String details = cause == null
                ? message
                : message + "（" + cause.getClass().getName()
                        + (cause.getMessage() == null ? "" : "：" + cause.getMessage()) + "）";
        return new SimulatorException("unsafe_invocation_failed", details, cause);
    }

    private static JsonObject baseResult(String operation) {
        JsonObject result = new JsonObject();
        result.addProperty("operation", operation);
        result.addProperty("tainted", true);
        return result;
    }

    private static JsonObject valueResult(String operation, JsonObject value) {
        JsonObject result = baseResult(operation);
        result.add("value", value);
        return result;
    }

    private static JsonObject kind(String kind) {
        JsonObject value = new JsonObject();
        value.addProperty("kind", kind);
        return value;
    }

    @Override
    public void close() {
        this.handles.clear();
        this.reverseHandles.clear();
    }

    private record Parameters(Class<?>[] types, Object[] arguments) {
    }
}
