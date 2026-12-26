package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.java.SlickGameHandler;
import com.corrodinggames.rts.game.GameLogic;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GLContext;
import static org.lwjgl.opengl.EXTFramebufferObject.*;
import org.newdawn.slick.opengl.renderer.Renderer;

/** 只在游戏的渲染线程分发输入和读取游戏后缓冲区。编码在请求线程完成。 */
public final class SimulatorGuiControls {
    private static final AtomicReference<Request> pending = new AtomicReference<>();
    private static ByteBuffer pixels;
    private static Request capture;
    private static int framebuffer, color, oldFramebuffer, oldRenderbuffer;

    private static final class Request {
        final String action;
        final int x, y, steps;
        final CompletableFuture<Frame> done = new CompletableFuture<>();
        int phase;

        Request(JsonObject p) throws SimulatorException {
            action = SimulatorProtocol.requireString(p, "action", 16);
            boolean capture = action.equals("screenshot");
            if (!capture && !action.equals("click") && !action.equals("scroll")) {
                throw new SimulatorException("invalid_request", "不支持的窗口操作");
            }
            x = capture ? 0 : (int) SimulatorProtocol.requireInteger(p, "x", 0, 65535);
            y = capture ? 0 : (int) SimulatorProtocol.requireInteger(p, "y", 0, 65535);
            steps = action.equals("scroll") ? (int) SimulatorProtocol.requireInteger(p, "steps", -30, 30) : 0;
            if (action.equals("scroll") && steps == 0) throw new SimulatorException("invalid_request", "滚动步数不能为零");
        }
    }

    private static long frameNumber;

    private record Frame(int width, int height, byte[] rgba, JsonObject metadata) {}

    static JsonElement execute(JsonElement payload) throws SimulatorException {
        Request request = new Request(SimulatorProtocol.requireObject(payload, "gui"));
        if (!pending.compareAndSet(null, request)) throw new SimulatorException("gui_busy", "已有窗口操作，等待完成后再试");
        try {
            Frame frame = request.done.get(4, TimeUnit.SECONDS);
            JsonObject result = new JsonObject();
            result.addProperty("action", request.action);
            result.addProperty("width", frame.width);
            result.addProperty("height", frame.height);
            if (frame.rgba != null) {
                result.addProperty("png", encode(frame));
                result.add("frame", frame.metadata);
            }
            return result;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new SimulatorException("request_interrupted", "窗口操作中断", error);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof SimulatorException e) throw e;
            throw new SimulatorException("gui_failed", "渲染线程操作失败", error.getCause());
        } catch (TimeoutException error) {
            throw new SimulatorException("gui_timeout", "等待渲染帧超时", error);
        } finally {
            synchronized (request) {
                request.done.cancel(false);
                // 已按下的按键必须由渲染线程释放，不能在超时时丢弃释放事件。
                if (request.phase != 1) pending.compareAndSet(request, null);
            }
        }
    }

    public static void beforeFrame(SlickGameHandler handler) {
        Request r = pending.get();
        if (r == null || r.action.equals("screenshot")) return;
        synchronized (r) {
            if (pending.get() == r) dispatch(handler, r);
        }
    }

    private static void dispatch(SlickGameHandler handler, Request r) {
        try {
            if (r.phase == 1) {
                try {
                    handler.mouseReleased(0, r.x, r.y);
                } finally {
                    r.phase = 2;
                    if (r.done.isDone()) pending.compareAndSet(r, null);
                }
            } else if (r.phase == 0 && !r.done.isDone()) {
                if (r.x >= Display.getWidth() || r.y >= Display.getHeight()) {
                    throw new SimulatorException("invalid_request", "坐标超出游戏画面，请重新截图");
                }
                if (Display.isActive() && org.lwjgl.input.Mouse.isButtonDown(0)) {
                    throw new SimulatorException("gui_busy", "正在手动操作，请释放鼠标后再试");
                }
                handler.mouseMoved(r.x, r.y, r.x, r.y);
                if (r.action.equals("scroll")) {
                    handler.mouseWheelMoved(r.steps * 120);
                    r.phase = 2;
                } else {
                    r.phase = 1;
                    handler.mousePressed(0, r.x, r.y);
                }
            }
        } catch (Exception e) {
            r.done.completeExceptionally(e);
        }
    }

    // 最小化时窗口的默认后缓冲区可能保持最后一帧。只为截图请求渲染一次离屏帧。
    public static void beginRender() {
        Request r = pending.get();
        if (r == null || r.done.isDone() || !r.action.equals("screenshot")) return;
        capture = r;
        if (Display.isVisible()) return;
        try {
            if (!GLContext.getCapabilities().GL_EXT_framebuffer_object) {
                throw new SimulatorException("gui_not_visible", "显卡不支持最小化截图，请保持窗口非最小化");
            }
            int w = Display.getWidth(), h = Display.getHeight();
            if (w <= 0 || h <= 0 || (long) w * h > 8_388_608) {
                throw new SimulatorException("gui_frame_size", "请调整窗口分辨率后重试");
            }
            oldFramebuffer = GL11.glGetInteger(GL_FRAMEBUFFER_BINDING_EXT);
            oldRenderbuffer = GL11.glGetInteger(GL_RENDERBUFFER_BINDING_EXT);
            framebuffer = glGenFramebuffersEXT();
            color = glGenRenderbuffersEXT();
            glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, framebuffer);
            glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, color);
            glRenderbufferStorageEXT(GL_RENDERBUFFER_EXT, GL11.GL_RGBA8, w, h);
            glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_COLOR_ATTACHMENT0_EXT, GL_RENDERBUFFER_EXT, color);
            if (glCheckFramebufferStatusEXT(GL_FRAMEBUFFER_EXT) != GL_FRAMEBUFFER_COMPLETE_EXT) {
                throw new SimulatorException("gui_framebuffer", "无法建立离屏渲染目标");
            }
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
        } catch (Exception e) {
            r.done.completeExceptionally(e);
            endRender();
        }
    }

    public static void endRender() {
        capture = null;
        if (framebuffer != 0) {
            glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, oldFramebuffer);
            glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, oldRenderbuffer);
            glDeleteRenderbuffersEXT(color);
            glDeleteFramebuffersEXT(framebuffer);
            framebuffer = color = 0;
        }
    }

    public static void afterFrame(GameLogic game) {
        SimulatorGuiRuntime runtime = SimulatorHooks.guiRuntime;
        boolean rendered = runtime != null && runtime.frameRendered();
        frameNumber++;
        Request r = pending.get();
        if (r == null || r.done.isDone()) return;
        int w = Display.getWidth(), h = Display.getHeight();
        try {
            if (r.action.equals("screenshot")) {
                if (capture != r || !rendered) return;
                if (w <= 0 || h <= 0 || (long) w * h > 8_388_608) {
                    throw new SimulatorException("gui_frame_size", "请调整窗口分辨率后重试");
                }
                int size = w * h * 4;
                if (pixels == null || pixels.capacity() < size) pixels = BufferUtils.createByteBuffer(size);
                pixels.clear().limit(size);
                Renderer.get().flush();
                if (framebuffer != 0) {
                    if (GL11.glGetInteger(GL_FRAMEBUFFER_BINDING_EXT) != framebuffer)
                        throw new SimulatorException("gui_framebuffer", "渲染目标已变化，请重试");
                    GL11.glReadBuffer(GL_COLOR_ATTACHMENT0_EXT);
                }
                GL11.glReadPixels(0, 0, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
                byte[] rgba = new byte[size];
                pixels.get(rgba);
                JsonObject metadata = new JsonObject();
                metadata.addProperty("number", frameNumber);
                metadata.addProperty("tick", game.currentTick);
                metadata.addProperty("paused", game.gameSpeed == 0.0f);
                JsonObject camera = new JsonObject();
                camera.addProperty("x", game.viewpointX + game.viewpointWidth / 2.0f);
                camera.addProperty("y", game.viewpointY + game.visibleWorldHeight / 2.0f);
                camera.addProperty("zoom", game.zoom);
                metadata.add("camera", camera);
                JsonArray selected = new JsonArray();
                for (BaseUnit unit : BaseUnit.getGlobalUnitList()) {
                    if (unit.isSelected) selected.add(Long.toUnsignedString(unit.objectId));
                }
                metadata.add("selectedUnitIds", selected);
                r.done.complete(new Frame(w, h, rgba, metadata));
            } else if (r.phase == 2) {
                r.done.complete(new Frame(w, h, null, null));
            }
        } catch (Exception e) {
            r.done.completeExceptionally(e);
        }
    }

    private static String encode(Frame frame) throws SimulatorException {
        BufferedImage image = new BufferedImage(frame.width, frame.height, BufferedImage.TYPE_INT_RGB);
        int[] row = new int[frame.width];
        int i = 0;
        for (int y = frame.height - 1; y >= 0; y--) {
            for (int x = 0; x < frame.width; x++, i += 4) {
                row[x] = (frame.rgba[i] & 255) << 16 | (frame.rgba[i + 1] & 255) << 8 | (frame.rgba[i + 2] & 255);
            }
            image.setRGB(0, y, frame.width, 1, row, 0, frame.width);
        }
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(image, "png", out);
            if (out.size() > (SimulatorProtocol.MAX_FRAME_BYTES - 4096) / 4 * 3) {
                throw new SimulatorException("gui_frame_size", "截图超过传输上限，请缩小窗口");
            }
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (IOException e) {
            throw new SimulatorException("gui_capture_failed", "PNG 编码失败", e);
        }
    }
}
