package com.nbk.realtimesync;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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

    // Fast-forward state
    private long ffTotalDelta = 0L;
    private long ffRemainingTicks = 0L;
    private double ffAccumulator = 0.0;
    private boolean ffTargetIsMorning = true;

    // Override hold state (default 60 minutes)
    private long overrideEndEpochMs = 0L;
    private double holdDriftAccumulator = 0.0;
    private boolean warnedOneMinuteLeft = false;

    // Smooth resync state (default 120 seconds = 2 minutes)
    private long resyncEndEpochMs = 0L;
    private double resyncAccumulator = 0.0;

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

    public void onServerStarted(MinecraftServer server) {
        VersionCompatBridge.initForServer(server, logger);
        if (config.syncSkyToRealtime) {
            VersionCompatBridge.setAdvanceTimeRule(server, false);
            snapToRealTimeNow(server);
        }
        syncScoreboard(server, ZonedDateTime.now(config.resolveZoneId()));
        logger.info("[NBK RealTimeSync] Started! Zone={}, Override={}m, Resync={}s, Threshold={}%",
                config.timezone, config.overrideDurationMinutes, config.resyncSmoothSec, config.bedThresholdPercent);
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
        int confirmTicksNeeded = config.bedConfirmDelaySec * 20;

        for (ServerPlayer player : eligible) {
            UUID id = player.getUUID();
            eligibleIds.add(id);
            if (player.isSleeping()) {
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

        int totalEligible = eligible.size();
        double sleepPercent = (totalEligible > 0) ? (confirmedSleepers * 100.0 / totalEligible) : 0.0;
        boolean thresholdMet = (totalEligible > 0) && (sleepPercent >= config.bedThresholdPercent);

        // Show gentle bed progress when someone is sleeping but hasn't hit threshold yet
        if (mode != Mode.FAST_FORWARDING && rawSleepers > 0 && !thresholdMet && tickCounter % 10 == 0) {
            if (config.showActionbarHud) {
                int needed = (int) Math.ceil(totalEligible * (config.bedThresholdPercent / 100.0));
                String msg = String.format("🛏 Đang nằm giường: %d/%d người (cần %d người · giữ yên %ds để tua)",
                        confirmedSleepers, totalEligible, needed, config.bedConfirmDelaySec);
                broadcastActionBar(eligible, Component.literal(msg).withStyle(ChatFormatting.YELLOW));
            }
        }

        // 3. Trigger fast-forward from REALTIME_SYNC, OVERRIDE_HOLD, or RESYNCING
        if (mode != Mode.FAST_FORWARDING && thresholdMet) {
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
                // Keep day count continuous while aligning time-of-day
                long baseDay = curTotal - curMod;
                VersionCompatBridge.setOverworldTotalTicks(server, baseDay + targetDayTick);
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
        mode = Mode.FAST_FORWARDING;

        if (config.showActionbarHud) {
            String dir = ffTargetIsMorning ? "☀ Đang tua sang Ban Ngày..." : "🌙 Đang tua sang Ban Đêm...";
            broadcastActionBar(eligible, Component.literal(dir).withStyle(ChatFormatting.AQUA));
        }
    }

    private void tickFastForward(MinecraftServer server, List<ServerPlayer> eligible,
                                 int confirmedSleepers, int totalEligible,
                                 double sleepPercent, boolean thresholdMet) {
        if (!thresholdMet) {
            // Players got out of bed before completion -> cancel fast-forward cleanly
            if (overrideEndEpochMs > System.currentTimeMillis()) {
                mode = Mode.OVERRIDE_HOLD;
            } else {
                startSmoothResync(server, eligible, false);
            }
            if (config.showActionbarHud) {
                broadcastActionBar(eligible, Component.literal("🛏 Đã hủy tua nhanh do chưa đủ người nằm giường.").withStyle(ChatFormatting.GRAY));
            }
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

        if (config.showActionbarHud && tickCounter % 4 == 0) {
            int pct = (int) Math.round(100.0 * (ffTotalDelta - ffRemainingTicks) / Math.max(1L, ffTotalDelta));
            String icon = ffTargetIsMorning ? "☀" : "🌙";
            String label = ffTargetIsMorning ? "Tua sang Sáng" : "Tua sang Đêm";
            String bar = String.format("%s %s: %d%% │ 🛏 %d/%d (tốc độ %.1fs)",
                    icon, label, Math.min(100, pct), confirmedSleepers, totalEligible, durationSec);
            broadcastActionBar(eligible, Component.literal(bar).withStyle(ChatFormatting.GOLD));
        }

        if (ffRemainingTicks <= 0L) {
            // Wake up sleeping players cleanly
            for (ServerPlayer player : eligible) {
                if (player.isSleeping()) {
                    player.stopSleepInBed(false, true);
                }
            }
            sleepConfirmTicks.clear();

            if (ffTargetIsMorning && config.clearWeatherOnMorningSkip) {
                VersionCompatBridge.clearWeather(server.overworld());
            }

            // Enter OVERRIDE_HOLD for configured minutes (default 60 minutes)
            overrideEndEpochMs = System.currentTimeMillis() + (config.overrideDurationMinutes * 60_000L);
            holdDriftAccumulator = 0.0;
            warnedOneMinuteLeft = false;
            mode = Mode.OVERRIDE_HOLD;

            if (config.showActionbarHud) {
                String done = ffTargetIsMorning
                        ? String.format("☀ Trời đã sáng! Duy trì %d phút trước khi tua mượt về giờ thực UTC+7.", config.overrideDurationMinutes)
                        : String.format("🌙 Trời đã tối! Duy trì %d phút trước khi tua mượt về giờ thực UTC+7.", config.overrideDurationMinutes);
                broadcastActionBar(eligible, Component.literal(done).withStyle(ChatFormatting.GREEN));
            }
        }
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

        // 1-minute warning before smooth 2-minute resync
        if (!warnedOneMinuteLeft && remMs <= 60_000L && remMs > 0L) {
            warnedOneMinuteLeft = true;
            if (config.showActionbarHud) {
                String warn = String.format("⏳ Còn 1 phút nữa bầu trời sẽ tự tua mượt (%ds) về đúng giờ thực %s!",
                        config.resyncSmoothSec, config.timezone);
                broadcastActionBar(eligible, Component.literal(warn).withStyle(ChatFormatting.YELLOW));
            }
        }

        if (remMs <= 0L) {
            startSmoothResync(server, eligible, true);
        }
    }

    public void startSmoothResync(MinecraftServer server, List<ServerPlayer> eligible, boolean announce) {
        overrideEndEpochMs = 0L;
        resyncEndEpochMs = System.currentTimeMillis() + (config.resyncSmoothSec * 1000L);
        resyncAccumulator = 0.0;
        mode = Mode.RESYNCING;

        if (announce && config.showActionbarHud && eligible != null) {
            String msg = String.format("🕰 Đang tua mượt bầu trời về đúng giờ thực UTC+7 (trong %d giây)...", config.resyncSmoothSec);
            broadcastActionBar(eligible, Component.literal(msg).withStyle(ChatFormatting.AQUA));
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

            if (config.showActionbarHud) {
                String synced = String.format("✦ Bầu trời đã đồng bộ chuẩn giờ thực %02d:%02d (%s)!",
                        now.getHour(), now.getMinute(), config.timezone);
                broadcastActionBar(eligible, Component.literal(synced).withStyle(ChatFormatting.GREEN));
            }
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

        if (config.showActionbarHud && tickCounter % 20 == 0) {
            long secLeft = Math.max(1L, (remMs + 999L) / 1000L);
            String hud = String.format("🕰 Đang đồng bộ mượt về giờ thực %02d:%02d · Còn %ds",
                    now.getHour(), now.getMinute(), secLeft);
            broadcastActionBar(eligible, Component.literal(hud).withStyle(ChatFormatting.AQUA));
        }
    }

    public void snapToRealTimeNow(MinecraftServer server) {
        ZonedDateTime now = ZonedDateTime.now(config.resolveZoneId());
        long targetMod = computeRealtimeDayTick(now);
        long curTotal = VersionCompatBridge.getOverworldTotalTicks(server);
        long curMod = Math.floorMod(curTotal, 24000L);
        long baseDay = curTotal - curMod;
        VersionCompatBridge.setOverworldTotalTicks(server, baseDay + targetMod);
        lastSyncedRealtimeDayTick = targetMod;
        overrideEndEpochMs = 0L;
        resyncEndEpochMs = 0L;
        mode = Mode.REALTIME_SYNC;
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
        if (player.getTags().contains(config.ignoreTag)) return true;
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

    private void broadcastActionBar(List<ServerPlayer> players, Component msg) {
        for (ServerPlayer player : players) {
            VersionCompatBridge.sendActionBar(player, msg);
        }
    }
}
