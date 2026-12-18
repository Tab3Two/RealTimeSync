package com.nbk.realtimesync;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.BedBlock;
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

        // MC 26.2+: ALLOW_SLEEP_TIME was removed in favor of BedRule.
        // Intercept daytime bed clicks directly via UseBlockCallback so 2-way Day <-> Night bed fast-forward works reliably!
        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            if (world.isClientSide() || hand != InteractionHand.MAIN_HAND || !(player instanceof ServerPlayer sp)) {
                return InteractionResult.PASS;
            }
            if (controller == null
                    || !controller.getConfig().syncSkyToRealtime
                    || !controller.getConfig().allowDaytimeBedSleep
                    || sp.isShiftKeyDown()) {
                return InteractionResult.PASS;
            }
            if (!(world.getBlockState(hitResult.getBlockPos()).getBlock() instanceof BedBlock)) {
                return InteractionResult.PASS;
            }
            if (controller.tryStartDaytimeBedRest(sp, hitResult.getBlockPos())) {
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

        LOGGER.info("[NBK RealTimeSync] Initialized v1.0.2 (Zero-Mixin MC 26.2+ Mod, Daytime Bed Rest Enabled)!");
    }
}
