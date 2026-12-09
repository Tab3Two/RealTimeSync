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

        // 1. Allow sleeping in bed during BOTH daytime and nighttime (server-side only, vanilla clients supported!)
        EntitySleepEvents.ALLOW_SLEEP_TIME.register((player, sleepingPos, vanillaResult) -> {
            if (controller.getConfig().syncSkyToRealtime && controller.getConfig().allowDaytimeBedSleep) {
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });

        // 2. Prevent Vanilla instant night skip so our smooth 5s-30s fast-forward handles all transitions!
        EntitySleepEvents.ALLOW_RESETTING_TIME.register(player -> !controller.getConfig().syncSkyToRealtime);

        // 3. Server lifecycle & 20 TPS tick loop
        ServerLifecycleEvents.SERVER_STARTED.register(controller::onServerStarted);
        ServerTickEvents.END_SERVER_TICK.register(controller::onEndServerTick);

        // 4. Admin commands (/rt status, /rt reload, /rt resync, /rt ignore, /rt duration, /rt resync_time)
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                RealTimeCommands.register(dispatcher, controller, LOGGER)
        );

        LOGGER.info("[NBK RealTimeSync] Initialized (Zero-Mixin Server-Side Mod)!");
    }
}
