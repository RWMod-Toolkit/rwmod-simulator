package com.corrodinggames.rts.java;

/* JADX INFO: renamed from: com.corrodinggames.rts.java.p */
/* JADX INFO: loaded from: game-lib.jar:com/corrodinggames/rts/java/p.class */
public class SoundPlayRequest {
    OpenALSound a;
    float b;
    float c;
    int d;
    int e;
    float f;
    com.corrodinggames.rts.simulator.SimulatorAudio evidence;

    public void a() {
        var request = evidence;
        evidence = null;
        this.a.b(this.b, this.c, this.d, this.e, this.f, request);
    }
}
