package com.nbk.realtimesync;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.world.InteractionResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public class NBKRealTimeSyncMod implements ModInitializer {
    public static final String MOD_ID = "nbk_realtime_sync";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static TimeSyncController controller;

    @Override
    public void onInitialize() {
        SyncConfig config = SyncConfig.load(LOGGER);
        controller = new TimeSyncController(config, LOGGER);

        registerSleepTimeHook();

        EntitySleepEvents.ALLOW_RESETTING_TIME.register(player -> !controller.getConfig().syncSkyToRealtime);

        ServerLifecycleEvents.SERVER_STARTED.register(controller::onServerStarted);
        ServerTickEvents.END_SERVER_TICK.register(controller::onEndServerTick);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                RealTimeCommands.register(dispatcher, controller, LOGGER)
        );

        LOGGER.info("[NBK RealTimeSync] Initialized (Zero-Mixin Server-Side Mod)!");
    }

    @SuppressWarnings("unchecked")
    private static void registerSleepTimeHook() {
        try {
            Field evField = EntitySleepEvents.class.getField("ALLOW_SLEEP_TIME");
            Object eventObj = evField.get(null);
            if (eventObj instanceof Event<?> rawEvent) {
                Event<EntitySleepEvents.AllowSleepTime> sleepEvent = (Event<EntitySleepEvents.AllowSleepTime>) rawEvent;
                sleepEvent.register((player, sleepingPos, vanillaResult) -> {
                    if (controller.getConfig().syncSkyToRealtime && controller.getConfig().allowDaytimeBedSleep) {
                        return InteractionResult.SUCCESS;
                    }
                    return InteractionResult.PASS;
                });
                return;
            }
            if (eventObj != null) {
                Method regMethod = eventObj.getClass().getMethod("register", Object.class);
                EntitySleepEvents.AllowSleepTime cb = (player, sleepingPos, vanillaResult) -> {
                    if (controller.getConfig().syncSkyToRealtime && controller.getConfig().allowDaytimeBedSleep) {
                        return InteractionResult.SUCCESS;
                    }
                    return InteractionResult.PASS;
                };
                regMethod.invoke(eventObj, cb);
            }
        } catch (Throwable t) {
            LOGGER.warn("[NBK RealTimeSync] Sleep time hook fallback: {}", t.getMessage());
        }
    }
}
