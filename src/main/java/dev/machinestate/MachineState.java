package dev.machinestate;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MachineState implements ModInitializer {
    static final Logger LOG=LoggerFactory.getLogger("MachineState");
    @Override public void onInitialize() {
        new Control().register();
        if(FabricLoader.getInstance().isDevelopmentEnvironment() && Boolean.getBoolean("machinestate.bench")) {
            ServerTickEvents.END_SERVER_TICK.register(new Bench()::tick);
        }
    }
}
