package com.corrodinggames.rts.java;

import com.corrodinggames.rts.gameFramework.GameEngine;
import com.corrodinggames.rts.simulator.SimulatorAudio;
import com.corrodinggames.rts.gameFramework.Utility;
import com.corrodinggames.rts.gameFramework.audio.Sound;
import com.corrodinggames.rts.gameFramework.audio.SoundFactory;

/* JADX INFO: renamed from: com.corrodinggames.rts.java.q */
/* JADX INFO: loaded from: game-lib.jar:com/corrodinggames/rts/java/q.class */
public class OpenALSound extends Sound {
    com.corrodinggames.rts.java.audio.Sound a;
    final /* synthetic */ OpenALSoundFactory b;

    /* JADX WARN: 'super' call moved to the top of the method (can break code semantics) */
    public OpenALSound(OpenALSoundFactory openALSoundFactory, String str, SoundFactory soundFactory) {
        super(str, soundFactory);
        this.b = openALSoundFactory;
    }

    @Override // com.corrodinggames.rts.gameFramework.audio.Sound
    public void a(float f, float f2, int i, int i2, float f3) {
        enqueue(f, f2, i, i2, f3, null);
    }

    public void enqueue(float f, float f2, int i, int i2, float f3, SimulatorAudio evidence) {
        SoundPlayRequest soundPlayRequest = (SoundPlayRequest) this.b.c.get();
        if (soundPlayRequest == null) {
            if (evidence != null) evidence.suppress("requestPoolExhausted");
            return;
        }
        soundPlayRequest.b = f;
        soundPlayRequest.c = f2;
        soundPlayRequest.d = i;
        soundPlayRequest.e = i2;
        soundPlayRequest.f = f3;
        soundPlayRequest.a = this;
        soundPlayRequest.evidence = evidence;
        this.b.b.offer(soundPlayRequest);
    }

    void b(float f, float f2, int i, int i2, float f3, SimulatorAudio evidence) {
        if (this.a == null) {
            if (evidence != null) evidence.suppress("assetNotLoaded");
            GameEngine.log("Sound not loaded");
            return;
        }
        long id;
        try {
            synchronized (this.b.b()) {
                id = this.a.play(Utility.max(f, f2), f3, 0.0f);
            }
        } catch (RuntimeException error) {
            if (evidence != null) evidence.backendFailure();
            throw error;
        }
        if (evidence != null) evidence.receipt(this.b.f.hasDevice(), id,
                this.a instanceof com.corrodinggames.rts.java.audio.lwjgl.OpenALSound sound ? sound.preview : null);
    }

    @Override // com.corrodinggames.rts.gameFramework.audio.Sound
    public int a() {
        return this.a.getBytesUsed();
    }
}
