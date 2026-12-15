package com.corrodinggames.rts.simulator;

import com.corrodinggames.rts.game.units.BaseUnit;
import com.corrodinggames.rts.game.units.actions.AbstractUnitAction;
import com.corrodinggames.rts.game.Projectile;

final class SimulatorRecordIds {
    private SimulatorRecordIds() {
    }

    static String unit(BaseUnit unit) {
        return "unit:" + Long.toUnsignedString(unit.objectId);
    }

    static String action(BaseUnit unit, AbstractUnitAction action) {
        return "action:" + Long.toUnsignedString(unit.objectId) + ":" + action.getActionIdString();
    }

    static String queue(BaseUnit unit, String actionId, int index) {
        return "queue:" + Long.toUnsignedString(unit.objectId) + ":" + actionId + ":" + index;
    }

    static String projectile(int epoch, Projectile projectile) {
        return "projectile:" + epoch + ":" + Long.toUnsignedString(projectile.objectId);
    }

    static String effect(int epoch, int index) {
        return "effect:" + epoch + ":" + index;
    }

    static String event(int epoch, long sequence) {
        return "event:" + epoch + ":" + sequence;
    }
}
