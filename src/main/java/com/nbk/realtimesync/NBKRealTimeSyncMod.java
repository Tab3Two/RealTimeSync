package com.nbk.realtimesync;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.EntitySleepEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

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
        ServerLifecycleEvents.SERVER_STOPPING.register(controller::onServerStopping);
        ServerTickEvents.END_SERVER_TICK.register(controller::onEndServerTick);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                RealTimeCommands.register(dispatcher, controller, LOGGER)
        );

        LOGGER.info("[NBK RealTimeSync] Initialized (Zero-Mixin Server-Side Mod)!");
    }

    private static void registerSleepTimeHook() {
        try {
            Field evField = EntitySleepEvents.class.getField("ALLOW_SLEEP_TIME");
            Object eventObj = evField.get(null);
            if (eventObj == null) {
                LOGGER.warn("[NBK RealTimeSync] EntitySleepEvents.ALLOW_SLEEP_TIME is null!");
                return;
            }

            Class<?> listenerInterface = EntitySleepEvents.AllowSleepTime.class;
            Method registerMethod = null;
            for (Method m : eventObj.getClass().getMethods()) {
                if (m.getName().equals("register") && m.getParameterCount() == 1) {
                    registerMethod = m;
                    break;
                }
            }
            if (registerMethod == null) {
                LOGGER.warn("[NBK RealTimeSync] Could not find Event.register(T) on ALLOW_SLEEP_TIME!");
                return;
            }

            Object proxy = Proxy.newProxyInstance(
                    listenerInterface.getClassLoader(),
                    new Class<?>[]{listenerInterface},
                    new SleepTimeHandler(listenerInterface)
            );
            registerMethod.invoke(eventObj, proxy);
            LOGGER.info("[NBK RealTimeSync] Registered ALLOW_SLEEP_TIME hook ({}) successfully!",
                    listenerInterface.getSimpleName());
        } catch (Throwable t) {
            LOGGER.error("[NBK RealTimeSync] Failed to register ALLOW_SLEEP_TIME hook: {}", t.getMessage(), t);
        }
    }

    private record SleepTimeHandler(Class<?> listenerInterface) implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getDeclaringClass() == Object.class) {
                return switch (method.getName()) {
                    case "toString" -> "NBKRealTimeSyncSleepTimeListener";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                };
            }

            Class<?> retType = method.getReturnType();
            boolean shouldAllow = controller != null
                    && controller.getConfig().syncSkyToRealtime
                    && controller.getConfig().allowDaytimeBedSleep;

            if (retType == boolean.class || retType == Boolean.class) {
                return shouldAllow;
            }

            if (retType != void.class && retType != Void.class && retType.isEnum()) {
                Object[] constants = retType.getEnumConstants();
                if (constants != null && constants.length > 0) {
                    if (shouldAllow) {
                        for (Object c : constants) {
                            String n = c.toString().toUpperCase();
                            if (n.equals("SUCCESS") || n.equals("ALLOW")) {
                                return c;
                            }
                        }
                        for (Object c : constants) {
                            String n = c.toString().toUpperCase();
                            if (n.contains("SUCCESS") || n.contains("ALLOW")) {
                                return c;
                            }
                        }
                    }
                    for (Object c : constants) {
                        String n = c.toString().toUpperCase();
                        if (n.contains("PASS") || n.contains("DEFAULT")) {
                            return c;
                        }
                    }
                    return constants[0];
                }
            }
            return null;
        }
    }
}
