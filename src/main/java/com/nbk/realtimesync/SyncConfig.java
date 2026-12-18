package com.nbk.realtimesync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

public class SyncConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("nbk_realtime_sync.json");

    public String timezone = "Asia/Ho_Chi_Minh";
    public boolean syncSkyToRealtime = true;
    public boolean allowDaytimeBedSleep = true;

    public int bedThresholdPercent = 50;
    public int bedConfirmDelaySec = 2;
    public int fastForwardMinSec = 5;
    public int fastForwardMaxSec = 30;

    public int overrideDurationMinutes = 60;
    public int resyncSmoothSec = 120;
    public boolean clearWeatherOnMorningSkip = true;

    public int morningTargetTick = 0;
    public int nightTargetTick = 13000;

    public String ignoreTag = "nbk_time_ignore";
    public List<String> ignoredPlayers = new ArrayList<>(List.of("aterbot"));

    public String scoreboardObjective = "nbk_rt";
    public boolean showActionbarHud = true;
    public String hudMode = "bossbar";

    public void sanitize() {
        if (timezone == null || timezone.isBlank()) {
            timezone = "Asia/Ho_Chi_Minh";
        }
        try {
            ZoneId.of(timezone);
        } catch (Exception e) {
            timezone = "Asia/Ho_Chi_Minh";
        }
        bedThresholdPercent = Math.max(1, Math.min(100, bedThresholdPercent));
        bedConfirmDelaySec = Math.max(0, Math.min(15, bedConfirmDelaySec));
        fastForwardMinSec = Math.max(1, Math.min(60, fastForwardMinSec));
        fastForwardMaxSec = Math.max(fastForwardMinSec, Math.min(120, fastForwardMaxSec));
        overrideDurationMinutes = Math.max(1, Math.min(720, overrideDurationMinutes));
        resyncSmoothSec = Math.max(5, Math.min(600, resyncSmoothSec));
        morningTargetTick = Math.floorMod(morningTargetTick, 24000);
        nightTargetTick = Math.floorMod(nightTargetTick, 24000);
        if (ignoreTag == null || ignoreTag.isBlank()) {
            ignoreTag = "nbk_time_ignore";
        }
        if (ignoredPlayers == null) {
            ignoredPlayers = new ArrayList<>();
        }
        if (scoreboardObjective == null || scoreboardObjective.isBlank()) {
            scoreboardObjective = "nbk_rt";
        }
        if (hudMode == null) {
            hudMode = "bossbar";
        } else {
            String norm = hudMode.trim().toLowerCase();
            if (!norm.equals("bossbar") && !norm.equals("actionbar") && !norm.equals("chat") && !norm.equals("none")) {
                hudMode = "bossbar";
            } else {
                hudMode = norm;
            }
        }
    }

    public ZoneId resolveZoneId() {
        try {
            return ZoneId.of(timezone);
        } catch (Exception e) {
            return ZoneId.of("Asia/Ho_Chi_Minh");
        }
    }

    public boolean isIgnoredName(String playerName) {
        if (playerName == null) return false;
        for (String entry : ignoredPlayers) {
            if (entry != null && entry.equalsIgnoreCase(playerName)) {
                return true;
            }
        }
        return false;
    }

    public boolean addIgnoredName(String name) {
        if (name == null || name.isBlank() || isIgnoredName(name)) return false;
        ignoredPlayers.add(name.trim());
        return true;
    }

    public boolean removeIgnoredName(String name) {
        if (name == null || name.isBlank()) return false;
        return ignoredPlayers.removeIf(entry -> entry != null && entry.equalsIgnoreCase(name.trim()));
    }

    public static SyncConfig load(Logger logger) {
        if (Files.exists(CONFIG_PATH)) {
            try {
                String raw = Files.readString(CONFIG_PATH, StandardCharsets.UTF_8);
                SyncConfig loaded = GSON.fromJson(raw, SyncConfig.class);
                if (loaded != null) {
                    loaded.sanitize();
                    loaded.save(logger);
                    return loaded;
                }
            } catch (Exception e) {
                logger.error("[NBK RealTimeSync] Failed to read config, using defaults: {}", e.getMessage());
            }
        }
        SyncConfig defaults = new SyncConfig();
        defaults.sanitize();
        defaults.save(logger);
        return defaults;
    }

    public void save(Logger logger) {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(this) + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            logger.error("[NBK RealTimeSync] Failed to save config: {}", e.getMessage());
        }
    }
}
