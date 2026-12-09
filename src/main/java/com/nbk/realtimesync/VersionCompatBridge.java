package com.nbk.realtimesync;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Cross-version compatibility bridge for Minecraft 26.1 / 26.2 / 26.3+ unobfuscated servers.
 * Uses cached reflection handles where Mojang APIs evolved between 26.x releases
 * (e.g., ClockManager#getTotalTicks in 26.2 vs ClockManager#getInstance().totalTicks() in 26.3+).
 */
public final class VersionCompatBridge {
    private static boolean initialized = false;

    private static Holder<WorldClock> cachedOverworldClock;
    private static Object cachedClockManager;
    private static Method clockGetTotalTicksMethod;     // 26.1 / 26.2: long getTotalTicks(Holder)
    private static Method clockGetInstanceMethod;       // 26.3+: ClockInstance getInstance(Holder)
    private static Method clockInstanceTotalTicksMethod; // 26.3+: long totalTicks() / getTotalTicks()
    private static Method clockSetTotalTicksMethod;     // 26.1+: void setTotalTicks(Holder, long)
    private static Method clockAddTicksMethod;          // 26.1+: void addTicks(Holder, int)

    private static Method legacyGetDayTimeMethod;
    private static Method legacySetDayTimeMethod;

    private static Method playerSendOverlayMethod;      // 26.1+: sendOverlayMessage(Component)
    private static Method playerDisplayClientMsgMethod; // fallback: displayClientMessage(Component, boolean)

    private static Predicate<CommandSourceStack> adminCheckPredicate;
    private static Method legacySourceHasPermMethod;

    private VersionCompatBridge() {}

    public static void initForServer(MinecraftServer server, Logger logger) {
        cachedOverworldClock = null;
        cachedClockManager = null;
        clockGetTotalTicksMethod = null;
        clockGetInstanceMethod = null;
        clockInstanceTotalTicksMethod = null;
        clockSetTotalTicksMethod = null;
        clockAddTicksMethod = null;

        ServerLevel overworld = server.overworld();

        // 1. Resolve Overworld Holder<WorldClock>
        try {
            Optional<Holder<WorldClock>> defClock = overworld.dimensionType().defaultClock();
            if (defClock.isPresent()) {
                cachedOverworldClock = defClock.get();
            }
        } catch (Throwable ignored) {}

        if (cachedOverworldClock == null) {
            try {
                ResourceKey<WorldClock> owKey = ResourceKey.create(
                        Registries.WORLD_CLOCK,
                        Identifier.withDefaultNamespace("overworld")
                );
                server.registryAccess().lookup(Registries.WORLD_CLOCK)
                        .flatMap(reg -> reg.get(owKey))
                        .ifPresent(holder -> cachedOverworldClock = holder);
            } catch (Throwable t) {
                logger.warn("[NBK RealTimeSync] Could not resolve WorldClock overworld holder: {}", t.getMessage());
            }
        }

        // 2. Resolve ServerClockManager & its methods (26.1 / 26.2 / 26.3+ compatible)
        try {
            Method cmGetter = findNoArgMethod(server.getClass(), "clockManager", "getClockManager");
            if (cmGetter != null) {
                cachedClockManager = cmGetter.invoke(server);
            }
            if (cachedClockManager == null) {
                Method lvlCm = findNoArgMethod(overworld.getClass(), "clockManager", "getClockManager");
                if (lvlCm != null) {
                    cachedClockManager = lvlCm.invoke(overworld);
                }
            }
        } catch (Throwable t) {
            logger.warn("[NBK RealTimeSync] Could not resolve ServerClockManager: {}", t.getMessage());
        }

        if (cachedClockManager != null) {
            Class<?> cmClass = cachedClockManager.getClass();
            clockGetTotalTicksMethod = findMethod(cmClass, "getTotalTicks", Holder.class);
            clockGetInstanceMethod = findMethod(cmClass, "getInstance", Holder.class);
            clockSetTotalTicksMethod = findMethod(cmClass, "setTotalTicks", Holder.class, long.class);
            clockAddTicksMethod = findMethod(cmClass, "addTicks", Holder.class, int.class);

            if (clockGetTotalTicksMethod == null && clockGetInstanceMethod != null && cachedOverworldClock != null) {
                try {
                    Object inst = clockGetInstanceMethod.invoke(cachedClockManager, cachedOverworldClock);
                    if (inst != null) {
                        clockInstanceTotalTicksMethod = findNoArgMethod(inst.getClass(), "totalTicks", "getTotalTicks");
                    }
                } catch (Throwable ignored) {}
            }
            logger.info("[NBK RealTimeSync] Clock bridge ready (26.x ServerClockManager: getTotalTicks={}, getInstance={}, setTotalTicks={})",
                    clockGetTotalTicksMethod != null, clockGetInstanceMethod != null, clockSetTotalTicksMethod != null);
        }

        // Fallback ServerLevel dayTime methods (just in case)
        legacyGetDayTimeMethod = findNoArgMethod(overworld.getClass(), "getDayTime");
        legacySetDayTimeMethod = findMethod(overworld.getClass(), "setDayTime", long.class);

        // 3. Player Actionbar Overlay methods
        playerSendOverlayMethod = findMethod(ServerPlayer.class, "sendOverlayMessage", Component.class);
        playerDisplayClientMsgMethod = findMethod(ServerPlayer.class, "displayClientMessage", Component.class, boolean.class);

        // 4. Command Admin Permission check (supports 1.21.11 / 26.1 / 26.2 / 26.3+ PermissionCheck & legacy int)
        initAdminPermissionCheck();

        initialized = true;
    }

    @SuppressWarnings("unchecked")
    private static void initAdminPermissionCheck() {
        adminCheckPredicate = null;
        legacySourceHasPermMethod = null;
        try {
            Field gmField = Commands.class.getField("LEVEL_GAMEMASTERS");
            Object gmCheck = gmField.get(null);
            for (Method m : Commands.class.getMethods()) {
                if (m.getName().equals("hasPermission") && m.getParameterCount() == 1) {
                    if (m.getParameterTypes()[0].isInstance(gmCheck)) {
                        Object pred = m.invoke(null, gmCheck);
                        if (pred instanceof Predicate<?> p) {
                            adminCheckPredicate = (Predicate<CommandSourceStack>) p;
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (adminCheckPredicate == null) {
            legacySourceHasPermMethod = findMethod(CommandSourceStack.class, "hasPermission", int.class);
        }
    }

    public static boolean isAdmin(CommandSourceStack source) {
        if (source == null) return false;
        if (source.getEntity() == null) return true; // Console / RCON
        if (!initialized) {
            initAdminPermissionCheck();
        }
        if (adminCheckPredicate != null) {
            try {
                return adminCheckPredicate.test(source);
            } catch (Throwable ignored) {}
        }
        if (legacySourceHasPermMethod != null) {
            try {
                return Boolean.TRUE.equals(legacySourceHasPermMethod.invoke(source, 2));
            } catch (Throwable ignored) {}
        }
        return false;
    }

    public static long getOverworldTotalTicks(MinecraftServer server) {
        ServerLevel overworld = server.overworld();
        if (cachedClockManager != null && cachedOverworldClock != null) {
            try {
                if (clockGetTotalTicksMethod != null) {
                    Object res = clockGetTotalTicksMethod.invoke(cachedClockManager, cachedOverworldClock);
                    if (res instanceof Long l) return l;
                }
                if (clockGetInstanceMethod != null) {
                    Object inst = clockGetInstanceMethod.invoke(cachedClockManager, cachedOverworldClock);
                    if (inst != null) {
                        if (clockInstanceTotalTicksMethod == null) {
                            clockInstanceTotalTicksMethod = findNoArgMethod(inst.getClass(), "totalTicks", "getTotalTicks");
                        }
                        if (clockInstanceTotalTicksMethod != null) {
                            Object res = clockInstanceTotalTicksMethod.invoke(inst);
                            if (res instanceof Long l) return l;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (legacyGetDayTimeMethod != null) {
            try {
                Object res = legacyGetDayTimeMethod.invoke(overworld);
                if (res instanceof Long l) return l;
            } catch (Throwable ignored) {}
        }
        return overworld.getGameTime();
    }

    public static void setOverworldTotalTicks(MinecraftServer server, long totalTicks) {
        long safeTicks = Math.max(0L, totalTicks);
        ServerLevel overworld = server.overworld();
        if (cachedClockManager != null && cachedOverworldClock != null && clockSetTotalTicksMethod != null) {
            try {
                clockSetTotalTicksMethod.invoke(cachedClockManager, cachedOverworldClock, safeTicks);
                return;
            } catch (Throwable ignored) {}
        }
        if (legacySetDayTimeMethod != null) {
            try {
                legacySetDayTimeMethod.invoke(overworld, safeTicks);
            } catch (Throwable ignored) {}
        }
    }

    public static void addOverworldTicks(MinecraftServer server, int deltaTicks) {
        if (deltaTicks == 0) return;
        if (cachedClockManager != null && cachedOverworldClock != null && clockAddTicksMethod != null) {
            try {
                clockAddTicksMethod.invoke(cachedClockManager, cachedOverworldClock, deltaTicks);
                return;
            } catch (Throwable ignored) {}
        }
        long current = getOverworldTotalTicks(server);
        setOverworldTotalTicks(server, current + deltaTicks);
    }

    public static void setAdvanceTimeRule(MinecraftServer server, boolean enabled) {
        try {
            ServerLevel overworld = server.overworld();
            GameRules rules = overworld.getGameRules();
            Boolean current = rules.get(GameRules.ADVANCE_TIME);
            if (current == null || current != enabled) {
                rules.set(GameRules.ADVANCE_TIME, enabled, server);
            }
        } catch (Throwable ignored) {}
    }

    public static void clearWeather(ServerLevel overworld) {
        try {
            overworld.setWeatherParameters(12000, 0, false, false);
        } catch (Throwable ignored) {}
    }

    public static void sendActionBar(ServerPlayer player, Component message) {
        if (player == null || message == null) return;
        try {
            if (playerSendOverlayMethod != null) {
                playerSendOverlayMethod.invoke(player, message);
                return;
            }
            if (playerDisplayClientMsgMethod != null) {
                playerDisplayClientMsgMethod.invoke(player, message, true);
                return;
            }
            player.sendOverlayMessage(message);
        } catch (Throwable ignored) {}
    }

    public static void syncScoreboardClock(MinecraftServer server, String objectiveName,
                                           int epochSec, int hour, int minute, int second,
                                           int day, int month, int year, int overrideRemSec) {
        try {
            ServerScoreboard scoreboard = server.getScoreboard();
            Objective obj = scoreboard.getObjective(objectiveName);
            if (obj == null) {
                obj = scoreboard.addObjective(
                        objectiveName,
                        ObjectiveCriteria.DUMMY,
                        Component.literal("NBK RealTime UTC+7"),
                        ObjectiveCriteria.RenderType.INTEGER,
                        true,
                        (NumberFormat) null
                );
            }
            if (obj == null) return;
            setScore(scoreboard, obj, "#active", 1);
            setScore(scoreboard, obj, "#epoch", epochSec);
            setScore(scoreboard, obj, "#hour", hour);
            setScore(scoreboard, obj, "#min", minute);
            setScore(scoreboard, obj, "#sec", second);
            setScore(scoreboard, obj, "#day", day);
            setScore(scoreboard, obj, "#month", month);
            setScore(scoreboard, obj, "#year", year);
            setScore(scoreboard, obj, "#override_rem", Math.max(0, overrideRemSec));
        } catch (Throwable ignored) {}
    }

    private static void setScore(ServerScoreboard scoreboard, Objective obj, String holderName, int value) {
        scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly(holderName), obj).set(value);
    }

    private static Method findNoArgMethod(Class<?> cls, String... names) {
        for (String name : names) {
            try {
                Method m = cls.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}
