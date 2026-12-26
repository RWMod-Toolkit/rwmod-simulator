package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.Projectile;
import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.custom.CustomUnitConfig;
import com.corrodinggames.rts.game.units.custom.logic.CustomAction;
import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.gameFramework.GameObject;
import com.corrodinggames.rts.gameFramework.audio.Sound;
import com.corrodinggames.rts.gameFramework.audio.SoundEngine;
import com.corrodinggames.rts.java.OpenALSoundFactory;
import com.google.gson.JsonObject;

/** 每次实际请求独立携带证据。音频线程只写回本次回执，不读取游戏对象或逻辑栈。 */
public final class SimulatorAudio {
    private final SimulatorLogicTrace trace;
    private final BaseUnit actor;
    final int tick;
    final JsonObject source;
    final JsonObject payload;
    long id, origin;
    SimulatorAudioClip.Voice voice;
    private float gain, pitch;

    private SimulatorAudio(SimulatorLogicTrace trace, BaseUnit actor, CustomAction action,
            String section, String key, String audience) {
        this.trace = trace;
        this.actor = trace == null ? null : actor;
        tick = GameEngine.getInstance().currentTick;
        source = action == null ? new JsonObject() : SimulatorLogicTrace.source(action, key);
        if (action == null) {
            source.addProperty("kind", section == null ? "engine" : "mod");
            if (section != null && section.length() <= 512) source.addProperty("section", section);
            if (key != null) source.addProperty("key", key);
        }
        payload = actor == null ? new JsonObject() : SimulatorLogicTrace.payload(actor, action);
        if (actor != null) {
            payload.addProperty("unitId", Long.toUnsignedString(actor.objectId));
            payload.addProperty("teamId", actor.team == null ? -1 : actor.team.teamId);
            number("unitX", actor.posX);
            number("unitY", actor.posY);
        }
        payload.addProperty("audience", audience);
        var listener = GameEngine.getInstance().playerTeam;
        if (listener != null) payload.addProperty("listenerTeamId", listener.teamId);
        payload.addProperty("outcome", "pending");
        payload.addProperty("backend", backend());
    }

    static String backend() {
        if (SoundEngine.soundFactory instanceof OpenALSoundFactory factory)
            return factory.f.hasDevice() ? "openal" : "openalNoDevice";
        return SoundEngine.soundFactory.getClass().getSimpleName();
    }

    public static SimulatorAudio begin(BaseUnit actor, CustomAction action, String section, String key, String audience) {
        SimulatorLogicTrace trace = SimulatorHooks.logicTrace();
        SimulatorGuiRuntime gui = SimulatorHooks.guiRuntime;
        if (trace == null && (gui == null || !gui.audio.enabled)) return null;
        if (trace != null && !trace.observes(actor, action)) return null;
        SimulatorAudio event = new SimulatorAudio(trace, actor, action, section, key, audience);
        if (gui != null) gui.audio.add(event);
        return event;
    }

    public static SimulatorAudio world(GameObject emitter, GameObject attachment, CustomUnitConfig owner,
                                       String section, String key) {
        BaseUnit actor = emitter instanceof Projectile shot ? shot.j : emitter instanceof BaseUnit unit ? unit : null;
        SimulatorAudio event = begin(actor, null, section, key, "world");
        if (event == null) return null;
        if (emitter instanceof Projectile shot) event.projectile(shot.objectId);
        if (attachment instanceof BaseUnit target && target != actor)
            event.payload.addProperty("targetUnitId", Long.toUnsignedString(target.objectId));
        if (owner != null && (actor == null || actor.r() != owner)) {
            event.payload.remove("unitPath");
            event.payload.addProperty("unitType", owner.getUnitTypeDescriptionShort());
            SimulatorLogicTrace.unitSource(event.payload, owner);
        }
        return event;
    }

    public void projectile(long id) {
        payload.addProperty("projectileId", Long.toUnsignedString(id));
    }

    public void selected(int index, int entries) {
        payload.addProperty("playIndex", index);
        payload.addProperty("entries", entries);
    }

    public void number(String key, float value) {
        if (Float.isFinite(value)) payload.addProperty(key, value);
    }

    public void engine(Sound sound, float volume, boolean ui, boolean disabled) {
        GameEngine engine = GameEngine.getInstance();
        var settings = engine.settingsEngine;
        payload.addProperty("sound", sound.e);
        payload.addProperty("enableSounds", settings.enableSounds);
        payload.addProperty("disabled", disabled);
        payload.addProperty("stopped", engine.isStopped);
        number("volume", volume);
        number("masterVolume", settings.masterVolume);
        number(ui ? "interfaceVolume" : "gameVolume", ui ? settings.interfaceVolume : settings.gameVolume);
        number("soundGain", sound.d);
        number("zoom", engine.zoom);
    }

    public void muted(boolean disabled) {
        suppress(disabled || !GameEngine.getInstance().settingsEngine.enableSounds ? "disabled" : "lowVolume");
    }

    public synchronized void suppress(String reason) {
        finish("suppressed", reason);
    }

    public synchronized void backendFailure() {
        finish("unobservable", "backendError");
    }

    private void finish(String outcome, String reason) {
        payload.addProperty("outcome", outcome);
        if (reason != null) payload.addProperty("reason", reason);
        if (trace != null) trace.emit("logic.sound", actor, null, source, payload, trace.current);
    }

    public void dispatch(Sound sound, float gain, float pitch) {
        this.gain = gain;
        this.pitch = pitch;
        number("gain", gain);
        number("pitch", pitch);
        if (sound instanceof com.corrodinggames.rts.java.OpenALSound al) {
            al.enqueue(gain, gain, 1, 0, pitch, this);
        } else {
            sound.a(gain, gain, 1, 0, pitch);
            if (sound instanceof com.corrodinggames.rts.gameFramework.sound.NullSound &&
                    !(SoundEngine.soundFactory instanceof com.corrodinggames.rts.gameFramework.audio.NullSound))
                suppress("assetNotLoaded");
            else finish("unobservable", "noAudioOutput");
        }
    }

    public synchronized void receipt(boolean device, long soundId, SimulatorAudioClip.Pcm pcm) {
        payload.addProperty("backendId", soundId);
        if (!device) finish("unobservable", "noDevice");
        else if (soundId < 0) suppress("noSource");
        else {
            long sample = SimulatorAudioClip.sample(origin);
            payload.addProperty("submittedSample", sample);
            if (pcm != null && Float.isFinite(gain) && Float.isFinite(pitch) && pitch > 0)
                voice = new SimulatorAudioClip.Voice(sample, tick, gain, pitch, pcm);
            else payload.addProperty("previewUnavailable", true);
            finish("submitted", null);
        }
    }
}
