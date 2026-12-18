package com.nbk.realtimesync;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.world.InteractionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class NBKRealTimeSyncMod implements ModInitializer {
    public static final String MOD_ID = "nbk_realtime_sync";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static TimeSyncController controller;

    @Override
    public void onInitialize() {
        SyncConfig config = SyncConfig.load(LOGGER);
        controller = new TimeSyncController(config, LOGGER);

        // MC 26.2+: InteractionResult is a sealed interface (not an enum), so register directly!
        EntitySleepEvents.ALLOW_SLEEP_TIME.register((player, sleepingPos, vanillaResult) -> {
            if (controller != null
                    && controller.getConfig().syncSkyToRealtime
                    && controller.getConfig().allowDaytimeBedSleep) {
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });

        EntitySleepEvents.ALLOW_RESETTING_TIME.register(player -> !controller.getConfig().syncSkyToRealtime);

        ServerLifecycleEvents.SERVER_STARTED.register(controller::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(controller::onServerStopping);
        ServerTickEvents.END_SERVER_TICK.register(controller::onEndServerTick);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                RealTimeCommands.register(dispatcher, controller, LOGGER)
        );

        LOGGER.info("[NBK RealTimeSync] Initialized v1.0.2 (Zero-Mixin Server-Side Mod, Daytime Sleep Enabled)!");
    }
}
