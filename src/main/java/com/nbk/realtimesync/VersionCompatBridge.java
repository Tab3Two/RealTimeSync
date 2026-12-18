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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.slf4j.Logger;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Optional;
import java.util.function.Predicate;

public final class VersionCompatBridge {
    private static boolean initialized = false;

    private static Holder<WorldClock> cachedOverworldClock;
    private static Object cachedClockManager;
    private static Method clockGetTotalTicksMethod;
    private static Method clockGetInstanceMethod;
    private static Method clockInstanceTotalTicksMethod;
    private static Method clockSetTotalTicksMethod;
    private static Method clockAddTicksIntMethod;
    private static Method clockAddTicksLongMethod;

    private static Method serverSetWeatherMethod;
    private static Method levelSetWeatherMethod;

    private static Method entityGetTagsMethod;
    private static Field entityTagsField;

    private static Method playerSendOverlayMethod;
    private static Method playerSendSystemMsgMethod;
    private static Method playerDisplayClientMsgMethod;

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
        clockAddTicksIntMethod = null;
        clockAddTicksLongMethod = null;

        ServerLevel overworld = server.overworld();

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
            clockAddTicksIntMethod = findMethod(cmClass, "addTicks", Holder.class, int.class);
            clockAddTicksLongMethod = findMethod(cmClass, "addTicks", Holder.class, long.class);

            if (clockGetTotalTicksMethod == null && clockGetInstanceMethod != null && cachedOverworldClock != null) {
                try {
                    Object inst = clockGetInstanceMethod.invoke(cachedClockManager, cachedOverworldClock);
                    if (inst != null) {
                        clockInstanceTotalTicksMethod = findNoArgMethod(inst.getClass(), "totalTicks", "getTotalTicks");
                    }
                } catch (Throwable ignored) {}
            }
        }

        serverSetWeatherMethod = findMethod(server.getClass(), "setWeatherParameters", int.class, int.class, boolean.class, boolean.class);
        levelSetWeatherMethod = findMethod(overworld.getClass(), "setWeatherParameters", int.class, int.class, boolean.class, boolean.class);

        entityGetTagsMethod = findNoArgMethod(Entity.class, "getTags", "getCommandTags");
        try {
            entityTagsField = Entity.class.getDeclaredField("tags");
            entityTagsField.setAccessible(true);
        } catch (NoSuchFieldException ignored) {
            entityTagsField = null;
        }

        playerSendOverlayMethod = findMethod(ServerPlayer.class, "sendOverlayMessage", Component.class);
        playerSendSystemMsgMethod = findMethod(ServerPlayer.class, "sendSystemMessage", Component.class);
        playerDisplayClientMsgMethod = findMethod(ServerPlayer.class, "displayClientMessage", Component.class, boolean.class);

        initAdminPermissionCheck();
        initialized = true;

        logger.info("[NBK RealTimeSync] Bridge diagnostics: clockHolder={}, clockMgr={}, getTotal={}, setTotal={}, addInt={}, addLong={}",
                cachedOverworldClock != null,
                cachedClockManager != null ? cachedClockManager.getClass().getSimpleName() : "null",
                clockGetTotalTicksMethod != null || clockInstanceTotalTicksMethod != null,
                clockSetTotalTicksMethod != null,
                clockAddTicksIntMethod != null,
                clockAddTicksLongMethod != null);
        if (cachedOverworldClock == null || cachedClockManager == null || clockSetTotalTicksMethod == null) {
            logger.warn("[NBK RealTimeSync] WARNING: WorldClock/ServerClockManager API incomplete — sky sync may not work on this MC build!");
        }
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
        if (source.getEntity() == null) return true;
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

    @SuppressWarnings("unchecked")
    public static boolean hasTag(Entity entity, String tag) {
        if (entity == null || tag == null || tag.isBlank()) return false;
        try {
            if (entityGetTagsMethod != null) {
                Object raw = entityGetTagsMethod.invoke(entity);
                if (raw instanceof Collection<?> col) {
                    return col.contains(tag);
                }
            }
            if (entityTagsField != null) {
                Object raw = entityTagsField.get(entity);
                if (raw instanceof Collection<?> col) {
                    return col.contains(tag);
                }
            }
        } catch (Throwable ignored) {}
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
        return overworld.getGameTime();
    }

    public static void setOverworldTotalTicks(MinecraftServer server, long totalTicks) {
        long safeTicks = Math.max(0L, totalTicks);
        if (cachedClockManager != null && cachedOverworldClock != null && clockSetTotalTicksMethod != null) {
            try {
                clockSetTotalTicksMethod.invoke(cachedClockManager, cachedOverworldClock, safeTicks);
            } catch (Throwable ignored) {}
        }
    }

    public static void addOverworldTicks(MinecraftServer server, int deltaTicks) {
        if (deltaTicks == 0) return;
        if (cachedClockManager != null && cachedOverworldClock != null) {
            if (clockAddTicksIntMethod != null) {
                try {
                    clockAddTicksIntMethod.invoke(cachedClockManager, cachedOverworldClock, deltaTicks);
                    return;
                } catch (Throwable ignored) {}
            }
            if (clockAddTicksLongMethod != null) {
                try {
                    clockAddTicksLongMethod.invoke(cachedClockManager, cachedOverworldClock, (long) deltaTicks);
                    return;
                } catch (Throwable ignored) {}
            }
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

    public static void clearWeather(MinecraftServer server) {
        try {
            if (serverSetWeatherMethod == null) {
                serverSetWeatherMethod = findMethod(server.getClass(), "setWeatherParameters", int.class, int.class, boolean.class, boolean.class);
            }
            if (serverSetWeatherMethod != null) {
                serverSetWeatherMethod.invoke(server, 12000, 0, false, false);
                return;
            }
            ServerLevel overworld = server.overworld();
            if (levelSetWeatherMethod == null) {
                levelSetWeatherMethod = findMethod(overworld.getClass(), "setWeatherParameters", int.class, int.class, boolean.class, boolean.class);
            }
            if (levelSetWeatherMethod != null) {
                levelSetWeatherMethod.invoke(overworld, 12000, 0, false, false);
            }
        } catch (Throwable ignored) {}
    }

    public static void sendChat(ServerPlayer player, Component message) {
        if (player == null || message == null) return;
        try {
            if (playerSendSystemMsgMethod != null) {
                playerSendSystemMsgMethod.invoke(player, message);
                return;
            }
            if (playerDisplayClientMsgMethod != null) {
                playerDisplayClientMsgMethod.invoke(player, message, false);
            }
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
