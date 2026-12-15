package com.corrodinggames.rts.simulator;

public final class SimulatorNativeLoadSelfCheck {
    private SimulatorNativeLoadSelfCheck() {
    }

    public static void main(String[] args) {
        if (args.length == 1) {
            System.load(args[0]);
            System.out.println("{\"ok\":true,\"path\":\"" + args[0].replace("\\", "\\\\") + "\"}");
            return;
        }
        SimulatorNativeLibraries.loadRocketConnector();
        System.out.println("{\"ok\":true,\"library\":\"rocketConnector\"}");
    }
}
