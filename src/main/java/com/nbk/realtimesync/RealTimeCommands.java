package com.nbk.realtimesync;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;

import java.time.ZonedDateTime;

public final class RealTimeCommands {
    private RealTimeCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, TimeSyncController controller, Logger logger) {
        dispatcher.register(Commands.literal("rt")
                .requires(VersionCompatBridge::isAdmin)
                .then(Commands.literal("status").executes(ctx -> showStatus(ctx.getSource(), controller)))
                .then(Commands.literal("reload").executes(ctx -> {
                    controller.reloadConfig();
                    ctx.getSource().sendSuccess(() -> Component.literal("[NBK RealTimeSync] Đã nạp lại config/nbk_realtime_sync.json!")
                            .withStyle(ChatFormatting.GREEN), true);
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("resync")
                        .executes(ctx -> {
                            MinecraftServer server = ctx.getSource().getServer();
                            controller.startSmoothResync(server, controller.getEligibleOverworldPlayers(server), true);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[NBK RealTimeSync] Bắt đầu tua mượt về giờ thực trong " + controller.getConfig().resyncSmoothSec + " giây!")
                                    .withStyle(ChatFormatting.AQUA), true);
                            return Command.SINGLE_SUCCESS;
                        })
                        .then(Commands.literal("instant").executes(ctx -> {
                            controller.snapToRealTimeNow(ctx.getSource().getServer());
                            ctx.getSource().sendSuccess(() -> Component.literal("[NBK RealTimeSync] Đã đồng bộ tức thì về đúng giờ thực UTC+7!")
                                    .withStyle(ChatFormatting.GOLD), true);
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(Commands.literal("duration")
                        .then(Commands.argument("minutes", IntegerArgumentType.integer(1, 720))
                                .executes(ctx -> {
                                    int mins = IntegerArgumentType.getInteger(ctx, "minutes");
                                    controller.getConfig().overrideDurationMinutes = mins;
                                    controller.getConfig().save(logger);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[NBK RealTimeSync] Đã đặt thời gian duy trì Sáng/Tối thành " + mins + " phút!")
                                            .withStyle(ChatFormatting.GREEN), true);
                                    return Command.SINGLE_SUCCESS;
                                })))
                .then(Commands.literal("resync_time")
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(5, 600))
                                .executes(ctx -> {
                                    int secs = IntegerArgumentType.getInteger(ctx, "seconds");
                                    controller.getConfig().resyncSmoothSec = secs;
                                    controller.getConfig().save(logger);
                                    ctx.getSource().sendSuccess(() -> Component.literal(
                                            "[NBK RealTimeSync] Đã đặt tốc độ tua mượt về giờ thực thành " + secs + " giây!")
                                            .withStyle(ChatFormatting.GREEN), true);
                                    return Command.SINGLE_SUCCESS;
                                })))
                .then(Commands.literal("ignore")
                        .then(Commands.literal("list").executes(ctx -> {
                            String bots = String.join(", ", controller.getConfig().ignoredPlayers);
                            ctx.getSource().sendSuccess(() -> Component.literal(
                                    "[NBK RealTimeSync] Bot miễn trừ (" + controller.getConfig().ignoredPlayers.size() + "): "
                                            + (bots.isEmpty() ? "(trống)" : bots)
                                            + " │ Tag miễn trừ: " + controller.getConfig().ignoreTag)
                                    .withStyle(ChatFormatting.YELLOW), false);
                            return Command.SINGLE_SUCCESS;
                        }))
                        .then(Commands.literal("add")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String name = StringArgumentType.getString(ctx, "player");
                                            if (controller.getConfig().addIgnoredName(name)) {
                                                controller.getConfig().save(logger);
                                                ctx.getSource().sendSuccess(() -> Component.literal(
                                                        "[NBK RealTimeSync] Đã thêm '" + name + "' vào danh sách miễn trừ (không tính % ngủ)!")
                                                        .withStyle(ChatFormatting.GREEN), true);
                                            } else {
                                                ctx.getSource().sendSuccess(() -> Component.literal(
                                                        "[NBK RealTimeSync] '" + name + "' đã có trong danh sách miễn trừ.")
                                                        .withStyle(ChatFormatting.GRAY), false);
                                            }
                                            return Command.SINGLE_SUCCESS;
                                        })))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .executes(ctx -> {
                                            String name = StringArgumentType.getString(ctx, "player");
                                            if (controller.getConfig().removeIgnoredName(name)) {
                                                controller.getConfig().save(logger);
                                                ctx.getSource().sendSuccess(() -> Component.literal(
                                                        "[NBK RealTimeSync] Đã gỡ '" + name + "' khỏi danh sách miễn trừ!")
                                                        .withStyle(ChatFormatting.YELLOW), true);
                                            } else {
                                                ctx.getSource().sendSuccess(() -> Component.literal(
                                                        "[NBK RealTimeSync] Không tìm thấy '" + name + "' trong danh sách.")
                                                        .withStyle(ChatFormatting.RED), false);
                                            }
                                            return Command.SINGLE_SUCCESS;
                                        }))))
        );
    }

    private static int showStatus(CommandSourceStack source, TimeSyncController controller) {
        MinecraftServer server = source.getServer();
        SyncConfig cfg = controller.getConfig();
        ZonedDateTime now = ZonedDateTime.now(cfg.resolveZoneId());
        long curTick = Math.floorMod(VersionCompatBridge.getOverworldTotalTicks(server), 24000L);
        long rtTick = TimeSyncController.computeRealtimeDayTick(now);
        int eligible = controller.getEligibleOverworldPlayers(server).size();

        String extra = "";
        if (controller.getMode() == TimeSyncController.Mode.OVERRIDE_HOLD) {
            long rem = controller.getOverrideRemainingSeconds();
            extra = String.format(" (còn %dp %ds)", rem / 60, rem % 60);
        } else if (controller.getMode() == TimeSyncController.Mode.RESYNCING) {
            extra = String.format(" (còn %ds)", controller.getResyncRemainingSeconds());
        }

        String summary = String.format(
                "━━━ NBK RealTimeSync (%s) ━━━\n"
                        + "• Giờ thực: %02d:%02d:%02d (tick %d) │ Bầu trời: tick %d\n"
                        + "• Trạng thái: %s%s │ Người chơi thật: %d\n"
                        + "• Cấu hình: Ngưỡng %d%% (%ds–%ds) │ Giữ %dp │ Tua về thực %ds",
                cfg.timezone,
                now.getHour(), now.getMinute(), now.getSecond(), rtTick, curTick,
                controller.getMode().name(), extra, eligible,
                cfg.bedThresholdPercent, cfg.fastForwardMinSec, cfg.fastForwardMaxSec,
                cfg.overrideDurationMinutes, cfg.resyncSmoothSec
        );
        source.sendSuccess(() -> Component.literal(summary).withStyle(ChatFormatting.AQUA), false);
        return Command.SINGLE_SUCCESS;
    }
}
