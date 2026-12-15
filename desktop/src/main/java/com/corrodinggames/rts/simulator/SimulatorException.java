package com.corrodinggames.rts.simulator;

public final class SimulatorException extends Exception {
    private final String code;

    public SimulatorException(String code, String message) {
        super(message);
        this.code = code;
    }

    public SimulatorException(String code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    public String code() {
        return this.code;
    }
}
