package com.nbk.realtimesync;

import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.BossEvent;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class TimeSyncController {
    public enum Mode {
        REALTIME_SYNC,
        FAST_FORWARDING,
        OVERRIDE_HOLD,
        RESYNCING
    }

    private static final double REALTIME_TICKS_PER_SERVER_TICK = 24000.0 / (86400.0 * 20.0); // ~0.0138889

    private final Logger logger;
    private SyncConfig config;

    private Mode mode = Mode.REALTIME_SYNC;
    private final Map<UUID, Integer> sleepConfirmTicks = new HashMap<>();
    private final Map<UUID, BlockPos> daytimeRestBeds = new HashMap<>();

    // Fast-forward state
    private long ffTotalDelta = 0L;
    private long ffRemainingTicks = 0L;
    private double ffAccumulator = 0.0;
    private boolean ffTargetIsMorning = true;

    // Override hold state (default 60 minutes)
    private long overrideEndEpochMs = 0L;
    private double holdDriftAccumulator = 0.0;
    private boolean warnedOneMinuteLeft = false;

    // Volatile Test/Debug mode (never overwrites saved config JSON!)
    private boolean testMode = false;
    private static final int TEST_OVERRIDE_SEC = 15;
    private static final int TEST_RESYNC_SEC = 10;
    private static final int TEST_BED_CONFIRM_SEC = 1;

    // Smooth resync state (default 120 seconds = 2 minutes)
    private long resyncEndEpochMs = 0L;
    private long resyncTotalMs = 0L;
    private double resyncAccumulator = 0.0;

    // Temporary Bossbar HUD (Java + Bedrock compatible, never clashes with NBK_Core Actionbar)
    private ServerBossEvent syncBossBar = null;
    private int bossBarToastTicks = 0;

    // Housekeeping counters
    private int tickCounter = 0;
    private long lastSyncedRealtimeDayTick = -1L;

    public TimeSyncController(SyncConfig config, Logger logger) {
        this.config = config;
        this.logger = logger;
    }

    public SyncConfig getConfig() {
        return config;
    }

    public void reloadConfig() {
        this.config = SyncConfig.load(logger);
    }

    public Mode getMode() {
        return mode;
    }

    public boolean isTestMode() {
        return testMode;
    }

    public void setTestMode(boolean enabled) {
        this.testMode = enabled;
    }

    public int getActiveOverrideDurationSec() {
        return testMode ? TEST_OVERRIDE_SEC : (config.overrideDurationMinutes * 60);
    }

    public int getActiveResyncSec() {
        return testMode ? TEST_RESYNC_SEC : config.resyncSmoothSec;
    }

    public int getActiveBedConfirmSec() {
        return testMode ? TEST_BED_CONFIRM_SEC : config.bedConfirmDelaySec;
    }

    public void unlockOverrideHold(MinecraftServer server) {
        if (mode == Mode.OVERRIDE_HOLD) {
            overrideEndEpochMs = 0L;
            mode = Mode.REALTIME_SYNC;
            hideBossBar();
        }
    }

    public void setTestSkyTick(MinecraftServer server, long dayTick) {
        long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
        long curMod = Math.floorMod(curTotal, 24000L);
        long baseDay = curTotal - curMod;
        long targetTotal = baseDay + Math.floorMod(dayTick, 24000L);
        VersionCompatBridge.setOverworldTotalTicks(server, targetTotal);
        overrideEndEpochMs = 0L;
        resyncEndEpochMs = 0L;
        mode = Mode.REALTIME_SYNC;
        hideBossBar();
    }

    public void onServerStarted(MinecraftServer server) {
        VersionCompatBridge.initForServer(server, logger);
        ensureBossBar();
        hideBossBar();
        if (config.syncSkyToRealtime) {
            VersionCompatBridge.setAdvanceTimeRule(server, false);
            snapToRealTimeNow(server);
        }
        syncScoreboard(server, ZonedDateTime.now(config.resolveZoneId()));
        logger.info("[NBK RealTimeSync] Started! Zone={}, Override={}m, Resync={}s, Threshold={}%, Hud={}",
                config.timezone, config.overrideDurationMinutes, config.resyncSmoothSec, config.bedThresholdPercent, config.hudMode);
    }

    public void onServerStopping(MinecraftServer server) {
        hideBossBar();
        syncBossBar = null;
        sleepConfirmTicks.clear();
        daytimeRestBeds.clear();
    }

    /**
     * MC 26.2+ daytime bed rest handler:
     * - During OVERRIDE_HOLD (60m lock): NEVER accept fast-forward events; only save respawn point!
     * - During daytime (< 12541): save respawn point & register daytime rest (without vanilla startSleeping kick-out).
     */
    public boolean tryStartDaytimeBedRest(ServerPlayer player, BlockPos bedPos) {
        if (!(player.level() instanceof ServerLevel sl)) return false;
        MinecraftServer server = sl.getServer();
        if (sl != server.overworld() || isExcludedPlayer(player)) return false;

        long curMod = Math.floorMod(VersionCompatBridge.getOverworldTotalTicks(server), 24000L);
        // Only intercept during daytime (< 12541); at night let vanilla bed set respawn/sleep normally.
        if (curMod >= 12541L) return false;

        // Always save respawn point at the bed
        saveSpawnPoint(server, player, bedPos);

        // 60-minute lock rule: during OVERRIDE_HOLD, bed only saves respawn point and ignores fast-forward!
        if (mode == Mode.OVERRIDE_HOLD) {
            long remSec = Math.max(1L, getOverrideRemainingSeconds());
            String remLabel = (remSec >= 60L)
                    ? ("~" + ((remSec + 59L) / 60L) + " phút")
                    : (remSec + " giây");
            VersionCompatBridge.sendChat(player,
                    Component.literal("🛏 Đã lưu điểm hồi sinh! (Đang duy trì thời gian còn " + remLabel + " — giường tạm khóa tua nhanh).")
                            .withStyle(ChatFormatting.AQUA));
            return true;
        }

        // Seat player neatly onto the bed during daytime rest (prevents vanilla kick-out!)
        daytimeRestBeds.put(player.getUUID(), bedPos.immutable());
        Vec3 bedTop = Vec3.atCenterOf(bedPos).add(0.0, 0.5625, 0.0);
        if (player.position().distanceToSqr(bedTop) > 0.35) {
            player.connection.teleport(bedTop.x, bedTop.y, bedTop.z, player.getYRot(), player.getXRot());
        }
        int confirmSec = getActiveBedConfirmSec();
        VersionCompatBridge.sendChat(player,
                Component.literal("🛏 Đã lưu điểm hồi sinh & nằm nghỉ ban ngày — giữ yên " + confirmSec + "s để tua sang Ban Đêm (Shift hoặc bước đi để dậy).")
                        .withStyle(ChatFormatting.YELLOW));
        return true;
    }

    private void saveSpawnPoint(MinecraftServer server, ServerPlayer player, BlockPos pos) {
        try {
            String cmd = String.format("spawnpoint %s %d %d %d",
                    player.getScoreboardName(), pos.getX(), pos.getY(), pos.getZ());
            server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withSuppressedOutput(),
                    cmd
            );
        } catch (Throwable ignored) {}
    }

    private boolean isDaytimeResting(ServerPlayer player) {
        BlockPos bedPos = daytimeRestBeds.get(player.getUUID());
        if (bedPos == null) return false;
        if (player.isShiftKeyDown()) {
            daytimeRestBeds.remove(player.getUUID());
            return false;
        }
        Vec3 center = Vec3.atCenterOf(bedPos);
        if (player.position().distanceToSqr(center) > 9.0) {
            daytimeRestBeds.remove(player.getUUID());
            return false;
        }
        return true;
    }

    public void onEndServerTick(MinecraftServer server) {
        tickCounter++;
        ZonedDateTime now = ZonedDateTime.now(config.resolveZoneId());

        // 1. Always keep scoreboard bridge updated every 1 second (20 ticks)
        if (tickCounter % 20 == 0) {
            syncScoreboard(server, now);
            if (config.syncSkyToRealtime) {
                // Keep vanilla advance_time disabled so sky never double-ticks
                VersionCompatBridge.setAdvanceTimeRule(server, false);
            }
        }

        if (!config.syncSkyToRealtime) {
            return;
        }

        // 2. Track real players & confirmed bed sleepers (ignoring bots + Spectators)
        List<ServerPlayer> eligible = getEligibleOverworldPlayers(server);
        Set<UUID> eligibleIds = new HashSet<>();
        int confirmedSleepers = 0;
        int rawSleepers = 0;
        int confirmTicksNeeded = getActiveBedConfirmSec() * 20;

        for (ServerPlayer player : eligible) {
            UUID id = player.getUUID();
            eligibleIds.add(id);
            if (player.isSleeping() || isDaytimeResting(player)) {
                rawSleepers++;
                int held = sleepConfirmTicks.getOrDefault(id, 0) + 1;
                sleepConfirmTicks.put(id, held);
                if (held >= confirmTicksNeeded) {
                    confirmedSleepers++;
                }
            } else {
                sleepConfirmTicks.remove(id);
            }
        }
        sleepConfirmTicks.keySet().removeIf(id -> !eligibleIds.contains(id));
        daytimeRestBeds.keySet().removeIf(id -> !eligibleIds.contains(id));

        int totalEligible = eligible.size();
        double sleepPercent = (totalEligible > 0) ? (confirmedSleepers * 100.0 / totalEligible) : 0.0;
        boolean thresholdMet = (totalEligible > 0) && (sleepPercent >= config.bedThresholdPercent);

        // Show gentle bed progress when someone is sleeping (NOT during 60m OVERRIDE_HOLD!)
        if (mode != Mode.FAST_FORWARDING && mode != Mode.OVERRIDE_HOLD && rawSleepers > 0 && !thresholdMet) {
            if (tickCounter % 5 == 0) {
                int needed = Math.max(1, (int) Math.ceil(totalEligible * (config.bedThresholdPercent / 100.0)));
                float progress = Math.max(0.0f, Math.min(1.0f, (float) confirmedSleepers / needed));
                String msg = String.format("🛏 Đang nằm giường: %d/%d người (cần %d · giữ yên %ds để tua)",
                        confirmedSleepers, totalEligible, needed, getActiveBedConfirmSec());
                showProgressHud(eligible, Component.literal(msg).withStyle(ChatFormatting.YELLOW),
                        progress, BossEvent.BossBarColor.YELLOW);
            }
        } else if (mode != Mode.FAST_FORWARDING && mode != Mode.RESYNCING) {
            // Auto-hide Bossbar when idle (after optional toast expires)
            if (bossBarToastTicks > 0) {
                bossBarToastTicks--;
                if (bossBarToastTicks == 0) {
                    hideBossBar();
                }
            } else {
                hideBossBar();
            }
        }

        // 3. Trigger fast-forward ONLY from REALTIME_SYNC or RESYNCING (NEVER during 60m OVERRIDE_HOLD!)
        if (mode != Mode.FAST_FORWARDING && mode != Mode.OVERRIDE_HOLD && thresholdMet) {
            startBedFastForward(server, eligible);
        }

        // 4. Advance active mode
        switch (mode) {
            case REALTIME_SYNC -> tickRealtimeSync(server, now);
            case FAST_FORWARDING -> tickFastForward(server, eligible, confirmedSleepers, totalEligible, sleepPercent, thresholdMet);
            case OVERRIDE_HOLD -> tickOverrideHold(server, eligible, now);
            case RESYNCING -> tickSmoothResync(server, eligible, now);
        }
    }

    private void tickRealtimeSync(MinecraftServer server, ZonedDateTime now) {
        if (tickCounter % 20 != 0) return;
        long targetDayTick = computeRealtimeDayTick(now);
        if (targetDayTick != lastSyncedRealtimeDayTick) {
            long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
            long curMod = Math.floorMod(curTotal, 24000L);
            long diff = targetDayTick - curMod;
            if (diff < -12000L) diff += 24000L;
            else if (diff > 12000L) diff -= 24000L;

            if (Math.abs(diff) <= 30) {
                VersionCompatBridge.setOverworldTotalTicks(server, curTotal + diff);
            } else {
                // Keep day count continuous (never rewind backwards across 06:00)
                long baseDay = curTotal - curMod;
                long targetTotal = baseDay + targetDayTick;
                if (targetTotal < curTotal - 12000L) {
                    targetTotal += 24000L;
                }
                VersionCompatBridge.setOverworldTotalTicks(server, targetTotal);
            }
            lastSyncedRealtimeDayTick = targetDayTick;
        }
    }

    private void startBedFastForward(MinecraftServer server, List<ServerPlayer> eligible) {
        long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
        long curMod = Math.floorMod(curTotal, 24000L);

        // Daytime (< 12500) -> Fast-forward to Night (13000)
        // Nighttime (>= 12500) -> Fast-forward to Morning (0)
        if (curMod < 12500L) {
            ffTargetIsMorning = false;
            ffTotalDelta = Math.floorMod(config.nightTargetTick - curMod, 24000L);
        } else {
            ffTargetIsMorning = true;
            ffTotalDelta = Math.floorMod(config.morningTargetTick - curMod, 24000L);
        }
        if (ffTotalDelta < 400L) {
            ffTotalDelta += 24000L;
        }

        ffRemainingTicks = ffTotalDelta;
        ffAccumulator = 0.0;
        bossBarToastTicks = 0;
        mode = Mode.FAST_FORWARDING;

        String dir = ffTargetIsMorning ? "☀ Đang tua sang Ban Ngày..." : "🌙 Đang tua sang Ban Đêm...";
        showProgressHud(eligible, Component.literal(dir).withStyle(ChatFormatting.AQUA),
                0.0f, ffTargetIsMorning ? BossEvent.BossBarColor.YELLOW : BossEvent.BossBarColor.BLUE);
    }

    private void tickFastForward(MinecraftServer server, List<ServerPlayer> eligible,
                                 int confirmedSleepers, int totalEligible,
                                 double sleepPercent, boolean thresholdMet) {
        double completedRatio = (ffTotalDelta > 0L)
                ? (double) (ffTotalDelta - ffRemainingTicks) / ffTotalDelta
                : 1.0;

        if (!thresholdMet) {
            // If vanilla auto-woke players near dawn/dusk (>= 85% complete), finish cleanly & enter full OVERRIDE_HOLD!
            if (completedRatio >= 0.85) {
                if (ffRemainingTicks > 0L) {
                    VersionCompatBridge.addOverworldTicks(server, (int) Math.min(Integer.MAX_VALUE, ffRemainingTicks));
                    ffRemainingTicks = 0L;
                }
                finishFastForward(server, eligible);
                return;
            }

            // Players genuinely got out of bed early -> cancel fast-forward cleanly
            if (overrideEndEpochMs > System.currentTimeMillis()) {
                mode = Mode.OVERRIDE_HOLD;
            } else {
                startSmoothResync(server, eligible, false);
            }
            showToastHud(eligible, Component.literal("🛏 Đã hủy tua nhanh do chưa đủ người nằm giường.").withStyle(ChatFormatting.GRAY),
                    BossEvent.BossBarColor.WHITE, 60);
            return;
        }

        // Linear duration interpolation: threshold% -> maxSec (30s), 100% -> minSec (5s)
        double durationSec;
        if (config.bedThresholdPercent >= 100) {
            durationSec = config.fastForwardMinSec;
        } else {
            double ratio = Math.max(0.0, Math.min(1.0,
                    (sleepPercent - config.bedThresholdPercent) / (100.0 - config.bedThresholdPercent)));
            durationSec = config.fastForwardMaxSec - ratio * (config.fastForwardMaxSec - config.fastForwardMinSec);
        }
        durationSec = Math.max(1.0, durationSec);

        double stepPerTick = ffTotalDelta / (durationSec * 20.0);
        ffAccumulator += stepPerTick;
        int wholeStep = (int) Math.floor(ffAccumulator);
        if (wholeStep > 0) {
            ffAccumulator -= wholeStep;
            int actual = (int) Math.min(wholeStep, ffRemainingTicks);
            VersionCompatBridge.addOverworldTicks(server, actual);
            ffRemainingTicks -= actual;
        }

        if (tickCounter % 4 == 0) {
            float progress = Math.max(0.0f, Math.min(1.0f, (float) (ffTotalDelta - ffRemainingTicks) / Math.max(1L, ffTotalDelta)));
            int pct = Math.min(100, Math.round(progress * 100.0f));
            String icon = ffTargetIsMorning ? "☀" : "🌙";
            String label = ffTargetIsMorning ? "Tua sang Sáng" : "Tua sang Đêm";
            String bar = String.format("%s %s: %d%% │ 🛏 %d/%d (tốc độ %.1fs)",
                    icon, label, pct, confirmedSleepers, totalEligible, durationSec);
            showProgressHud(eligible, Component.literal(bar).withStyle(ChatFormatting.GOLD),
                    progress, ffTargetIsMorning ? BossEvent.BossBarColor.YELLOW : BossEvent.BossBarColor.BLUE);
        }

        if (ffRemainingTicks <= 0L) {
            finishFastForward(server, eligible);
        }
    }

    private void finishFastForward(MinecraftServer server, List<ServerPlayer> eligible) {
        // Wake up sleeping players cleanly
        for (ServerPlayer player : eligible) {
            if (player.isSleeping()) {
                player.stopSleepInBed(false, true);
            }
        }
        sleepConfirmTicks.clear();
        daytimeRestBeds.clear();

        if (ffTargetIsMorning && config.clearWeatherOnMorningSkip) {
            VersionCompatBridge.clearWeather(server);
        }

        // Enter OVERRIDE_HOLD for active duration (60m normal, 15s test mode)
        int holdSec = getActiveOverrideDurationSec();
        overrideEndEpochMs = System.currentTimeMillis() + (holdSec * 1000L);
        holdDriftAccumulator = 0.0;
        warnedOneMinuteLeft = false;
        mode = Mode.OVERRIDE_HOLD;

        String holdLabel = testMode ? (holdSec + " giây [TEST]") : (config.overrideDurationMinutes + " phút");
        String done = ffTargetIsMorning
                ? String.format("☀ Trời đã sáng! Duy trì %s trước khi tua mượt về giờ thực UTC+7.", holdLabel)
                : String.format("🌙 Trời đã tối! Duy trì %s trước khi tua mượt về giờ thực UTC+7.", holdLabel);
        showToastHud(eligible, Component.literal(done).withStyle(ChatFormatting.GREEN),
                BossEvent.BossBarColor.GREEN, 80);
    }

    private void tickOverrideHold(MinecraftServer server, List<ServerPlayer> eligible, ZonedDateTime now) {
        long remMs = overrideEndEpochMs - System.currentTimeMillis();

        // Advance gently at natural real-time speed (1 tick per 3.6s -> ~1000 ticks/hour) so sky stays alive
        holdDriftAccumulator += REALTIME_TICKS_PER_SERVER_TICK;
        if (holdDriftAccumulator >= 1.0) {
            int step = (int) Math.floor(holdDriftAccumulator);
            holdDriftAccumulator -= step;
            VersionCompatBridge.addOverworldTicks(server, step);
        }

        // 1-minute warning before smooth resync (skip in short test mode)
        if (!testMode && !warnedOneMinuteLeft && remMs <= 60_000L && remMs > 0L) {
            warnedOneMinuteLeft = true;
            String warn = String.format("⏳ Còn 1 phút nữa bầu trời sẽ tự tua mượt (%ds) về đúng giờ thực %s!",
                    getActiveResyncSec(), config.timezone);
            showToastHud(eligible, Component.literal(warn).withStyle(ChatFormatting.YELLOW),
                    BossEvent.BossBarColor.YELLOW, 80);
        }

        if (remMs <= 0L) {
            startSmoothResync(server, eligible, true);
        }
    }

    public void startSmoothResync(MinecraftServer server, List<ServerPlayer> eligible, boolean announce) {
        overrideEndEpochMs = 0L;
        int rs = getActiveResyncSec();
        resyncTotalMs = Math.max(1000L, rs * 1000L);
        resyncEndEpochMs = System.currentTimeMillis() + resyncTotalMs;
        resyncAccumulator = 0.0;
        bossBarToastTicks = 0;
        mode = Mode.RESYNCING;

        if (announce && eligible != null) {
            String msg = String.format("🕰 Đang tua mượt bầu trời về đúng giờ thực UTC+7 (trong %d giây)...", rs);
            showProgressHud(eligible, Component.literal(msg).withStyle(ChatFormatting.AQUA),
                    0.0f, BossEvent.BossBarColor.BLUE);
        }
    }

    private void tickSmoothResync(MinecraftServer server, List<ServerPlayer> eligible, ZonedDateTime now) {
        long remMs = resyncEndEpochMs - System.currentTimeMillis();
        long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
        long curMod = Math.floorMod(curTotal, 24000L);
        long targetMod = computeRealtimeDayTick(now);
        long forwardDelta = Math.floorMod(targetMod - curMod, 24000L);

        if (remMs <= 50L || forwardDelta <= 2L) {
            // Final seamless lock onto exact real-time tick (no visual jump!)
            long baseDay = curTotal - curMod;
            long finalTicks = baseDay + targetMod;
            if (finalTicks < curTotal) {
                finalTicks += 24000L;
            }
            VersionCompatBridge.setOverworldTotalTicks(server, finalTicks);
            lastSyncedRealtimeDayTick = targetMod;
            mode = Mode.REALTIME_SYNC;

            String synced = String.format("✦ Bầu trời đã đồng bộ chuẩn giờ thực %02d:%02d (%s)!",
                    now.getHour(), now.getMinute(), config.timezone);
            showToastHud(eligible, Component.literal(synced).withStyle(ChatFormatting.GREEN),
                    BossEvent.BossBarColor.GREEN, 80);
            return;
        }

        // Dynamically pace remaining forward ticks over remaining server ticks -> lands right on live UTC+7!
        double remServerTicks = Math.max(1.0, remMs / 50.0);
        double stepPerTick = (forwardDelta / remServerTicks) + REALTIME_TICKS_PER_SERVER_TICK;
        resyncAccumulator += stepPerTick;
        int wholeStep = (int) Math.floor(resyncAccumulator);
        if (wholeStep > 0) {
            resyncAccumulator -= wholeStep;
            int clamped = (int) Math.min(wholeStep, forwardDelta);
            if (clamped > 0) {
                VersionCompatBridge.addOverworldTicks(server, clamped);
            }
        }

        if (tickCounter % 10 == 0) {
            long secLeft = Math.max(1L, (remMs + 999L) / 1000L);
            float progress = Math.max(0.0f, Math.min(1.0f,
                    1.0f - (float) remMs / Math.max(1L, resyncTotalMs)));
            String hud = String.format("🕰 Đang đồng bộ mượt về giờ thực %02d:%02d · Còn %ds",
                    now.getHour(), now.getMinute(), secLeft);
            showProgressHud(eligible, Component.literal(hud).withStyle(ChatFormatting.AQUA),
                    progress, BossEvent.BossBarColor.BLUE);
        }
    }

    public void snapToRealTimeNow(MinecraftServer server) {
        ZonedDateTime now = ZonedDateTime.now(config.resolveZoneId());
        long targetMod = computeRealtimeDayTick(now);
        long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
        long curMod = Math.floorMod(curTotal, 24000L);
        long baseDay = curTotal - curMod;
        long targetTotal = baseDay + targetMod;
        if (targetTotal < curTotal - 12000L) {
            targetTotal += 24000L;
        }
        VersionCompatBridge.setOverworldTotalTicks(server, targetTotal);
        lastSyncedRealtimeDayTick = targetMod;
        overrideEndEpochMs = 0L;
        resyncEndEpochMs = 0L;
        mode = Mode.REALTIME_SYNC;
        hideBossBar();
    }

    public List<ServerPlayer> getEligibleOverworldPlayers(MinecraftServer server) {
        List<ServerPlayer> result = new ArrayList<>();
        ServerLevel overworld = server.overworld();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.level() != overworld) continue;
            if (isExcludedPlayer(player)) continue;
            result.add(player);
        }
        return result;
    }

    public boolean isExcludedPlayer(ServerPlayer player) {
        if (player.isSpectator()) return true;
        if (VersionCompatBridge.hasTag(player, config.ignoreTag)) return true;
        return config.isIgnoredName(player.getScoreboardName());
    }

    public long getOverrideRemainingSeconds() {
        if (mode != Mode.OVERRIDE_HOLD) return 0L;
        return Math.max(0L, (overrideEndEpochMs - System.currentTimeMillis()) / 1000L);
    }

    public long getResyncRemainingSeconds() {
        if (mode != Mode.RESYNCING) return 0L;
        return Math.max(0L, (resyncEndEpochMs - System.currentTimeMillis()) / 1000L);
    }

    /**
     * Converts local wall-clock time to Minecraft day-ticks:
     * 06:00 = 0 | 12:00 = 6000 | 18:00 = 12000 | 00:00 = 18000
     */
    public static long computeRealtimeDayTick(ZonedDateTime now) {
        long secOfDay = now.getHour() * 3600L + now.getMinute() * 60L + now.getSecond();
        long shifted = Math.floorMod(secOfDay - 21600L, 86400L); // shift so 06:00 -> 0
        return Math.floorMod(Math.round(shifted * 24000.0 / 86400.0), 24000L);
    }

    private void syncScoreboard(MinecraftServer server, ZonedDateTime now) {
        int epoch32 = (int) (now.toEpochSecond() & 0x7FFFFFFFL);
        int remSec = (int) Math.min(Integer.MAX_VALUE, getOverrideRemainingSeconds());
        VersionCompatBridge.syncScoreboardClock(
                server,
                config.scoreboardObjective,
                epoch32,
                now.getHour(),
                now.getMinute(),
                now.getSecond(),
                now.getDayOfMonth(),
                now.getMonthValue(),
                now.getYear(),
                remSec
        );
    }

    private void ensureBossBar() {
        if (syncBossBar == null) {
            syncBossBar = new ServerBossEvent(
                    UUID.randomUUID(),
                    Component.literal("NBK RealTimeSync"),
                    BossEvent.BossBarColor.BLUE,
                    BossEvent.BossBarOverlay.PROGRESS
            );
            syncBossBar.setVisible(false);
        }
    }

    private void hideBossBar() {
        if (syncBossBar != null) {
            syncBossBar.removeAllPlayers();
            syncBossBar.setVisible(false);
        }
        bossBarToastTicks = 0;
    }

    private void showProgressHud(List<ServerPlayer> players, Component msg, float progress, BossEvent.BossBarColor color) {
        if (!config.showActionbarHud || "none".equals(config.hudMode) || players == null || players.isEmpty()) {
            hideBossBar();
            return;
        }
        switch (config.hudMode) {
            case "actionbar" -> broadcastActionBar(players, msg);
            case "chat" -> {
                // Avoid spamming chat on continuous progress ticks
            }
            default -> updateBossBar(players, msg, progress, color);
        }
    }

    private void showToastHud(List<ServerPlayer> players, Component msg, BossEvent.BossBarColor color, int durationTicks) {
        if (!config.showActionbarHud || "none".equals(config.hudMode) || players == null || players.isEmpty()) {
            hideBossBar();
            return;
        }
        switch (config.hudMode) {
            case "actionbar" -> broadcastActionBar(players, msg);
            case "chat" -> {
                for (ServerPlayer player : players) {
                    VersionCompatBridge.sendChat(player, msg);
                }
            }
            default -> {
                updateBossBar(players, msg, 1.0f, color);
                bossBarToastTicks = Math.max(20, durationTicks);
            }
        }
    }

    private void updateBossBar(List<ServerPlayer> players, Component msg, float progress, BossEvent.BossBarColor color) {
        ensureBossBar();
        syncBossBar.setName(msg);
        syncBossBar.setColor(color);
        syncBossBar.setProgress(Math.max(0.0f, Math.min(1.0f, progress)));
        syncBossBar.setVisible(true);

        Set<ServerPlayer> targetSet = new HashSet<>(players);
        List<ServerPlayer> existing = new ArrayList<>(syncBossBar.getPlayers());
        for (ServerPlayer p : existing) {
            if (!targetSet.contains(p)) {
                syncBossBar.removePlayer(p);
            }
        }
        for (ServerPlayer p : players) {
            syncBossBar.addPlayer(p);
        }
    }

    private void broadcastActionBar(List<ServerPlayer> players, Component msg) {
        for (ServerPlayer player : players) {
            VersionCompatBridge.sendActionBar(player, msg);
        }
    }
}
