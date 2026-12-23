package dev.akkariin.beacon.integration;

import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-hard-dependency reflective adapter for AccountSwitch / In-Game Account Switcher mods.
 *
 * <p>Probes FabricLoader and known entry classes safely, catching all {@link Throwable}s so
 * missing or incompatible mods never crash startup or RPC handling.</p>
 */
public final class ReflectiveAccountSwitchAdapter implements AccountSwitchAdapter {

    private static final List<String> CANDIDATE_MOD_IDS = List.of(
            "accountswitch",
            "ias",
            "in-game-account-switcher"
    );

    private static final List<String> CANDIDATE_API_CLASSES = List.of(
            "dev.akkariin.accountswitch.AccountSwitchApi",
            "ru.vidtu.ias.IAS",
            "ru.vidtu.ias.account.Account",
            "the_fireplace.ias.IAS"
    );

    private final AtomicBoolean warnedFailure = new AtomicBoolean(false);

    @Override
    public IntegrationStatus getStatus() {
        String loadedModId = findLoadedModId();
        String version = resolveModVersion(loadedModId);
        Class<?> apiClass = findApiClass();

        if (loadedModId == null && apiClass == null) {
            return new IntegrationStatus(
                    false,
                    "accountswitch",
                    null,
                    "absent",
                    "AccountSwitch mod is not loaded in this environment"
            );
        }

        if (apiClass == null) {
            return new IntegrationStatus(
                    false,
                    loadedModId != null ? loadedModId : "accountswitch",
                    version,
                    "absent",
                    "Mod '" + loadedModId + "' is loaded, but no compatible AccountSwitch API class was found"
            );
        }

        return new IntegrationStatus(
                true,
                loadedModId != null ? loadedModId : "accountswitch",
                version,
                "reflective",
                "Reflective AccountSwitch API detected (" + apiClass.getName() + ")"
        );
    }

    @Override
    public List<AccountEntry> listAccounts() {
        IntegrationStatus status = getStatus();
        if (!status.available()) {
            return List.of();
        }
        try {
            Class<?> apiClass = findApiClass();
            if (apiClass == null) {
                return List.of();
            }
            Object rawAccounts = invokeStaticNoArg(apiClass, "getAccounts", "listAccounts", "accounts");
            if (!(rawAccounts instanceof Collection<?> collection)) {
                return List.of();
            }
            List<AccountEntry> entries = new ArrayList<>();
            for (Object item : collection) {
                if (item == null) {
                    continue;
                }
                String name = invokeString(item, "name", "getName", "username", "getUsername");
                if (name == null) {
                    continue;
                }
                String uuid = invokeString(item, "uuid", "getUuid", "profileId", "getProfileId");
                String id = invokeString(item, "id", "getId");
                if (id == null) {
                    id = uuid != null ? uuid : name;
                }
                String type = invokeString(item, "type", "getType", "accountType", "getAccountType");
                boolean active = invokeBoolean(item, false, "isActive", "active");
                entries.add(new AccountEntry(id, name, uuid, type != null ? type : "unknown", active));
            }
            return List.copyOf(entries);
        } catch (Throwable t) {
            logWarnOnce("Failed to list accounts via reflective AccountSwitch API", t);
            return List.of();
        }
    }

    @Override
    public SwitchResult switchAccount(String identifier, Boolean offline) {
        IntegrationStatus status = getStatus();
        if (!status.available()) {
            throw new RpcException(
                    RpcErrorCode.MOD_NOT_AVAILABLE,
                    "AccountSwitch integration is not available: " + status.reason(),
                    status.toModDetailsJson()
            );
        }
        try {
            Class<?> apiClass = findApiClass();
            if (apiClass != null) {
                // Attempt common static entrypoints: switchAccount(String, boolean) or switchAccount(String) or loginOffline(String)
                if (Boolean.TRUE.equals(offline)) {
                    Method offlineMethod = findMethod(apiClass, new Class<?>[]{String.class}, "loginOffline", "switchOffline", "useOffline");
                    if (offlineMethod != null) {
                        offlineMethod.invoke(null, identifier);
                        return new SwitchResult(true, identifier, offlineUuid(identifier), "offline",
                                "Switched to offline account via " + apiClass.getSimpleName());
                    }
                }
                Method switchTwoArg = findMethod(apiClass, new Class<?>[]{String.class, boolean.class}, "switchAccount", "login");
                if (switchTwoArg != null) {
                    switchTwoArg.invoke(null, identifier, Boolean.TRUE.equals(offline));
                    return new SwitchResult(true, identifier, null, Boolean.TRUE.equals(offline) ? "offline" : "accountswitch",
                            "Switched account via " + apiClass.getSimpleName());
                }
                Method switchOneArg = findMethod(apiClass, new Class<?>[]{String.class}, "switchAccount", "login");
                if (switchOneArg != null) {
                    switchOneArg.invoke(null, identifier);
                    return new SwitchResult(true, identifier, null, "accountswitch",
                            "Switched account via " + apiClass.getSimpleName());
                }
            }
        } catch (Throwable t) {
            logWarnOnce("Failed to switch account via reflective AccountSwitch API", t);
            throw new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "AccountSwitch reflective invocation failed: " + t.getMessage(),
                    t
            );
        }

        throw new RpcException(
                RpcErrorCode.MOD_NOT_AVAILABLE,
                "AccountSwitch API does not expose a compatible switchAccount method",
                status.toModDetailsJson()
        );
    }

    private static String findLoadedModId() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            if (loader == null) {
                return null;
            }
            for (String id : CANDIDATE_MOD_IDS) {
                if (loader.isModLoaded(id)) {
                    return id;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String resolveModVersion(String modId) {
        if (modId == null) {
            return null;
        }
        try {
            Optional<ModContainer> container = FabricLoader.getInstance().getModContainer(modId);
            return container.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findApiClass() {
        ClassLoader cl = ReflectiveAccountSwitchAdapter.class.getClassLoader();
        for (String name : CANDIDATE_API_CLASSES) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object invokeStaticNoArg(Class<?> target, String... names) throws Throwable {
        for (String name : names) {
            try {
                Method m = target.getMethod(name);
                m.setAccessible(true);
                return m.invoke(null);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> target, Class<?>[] params, String... names) {
        for (String name : names) {
            try {
                Method m = target.getMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static String invokeString(Object target, String... methodNames) {
        for (String name : methodNames) {
            try {
                Method m = target.getClass().getMethod(name);
                m.setAccessible(true);
                Object v = m.invoke(target);
                if (v != null) {
                    return v.toString();
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static boolean invokeBoolean(Object target, boolean defaultVal, String... methodNames) {
        for (String name : methodNames) {
            try {
                Method m = target.getClass().getMethod(name);
                m.setAccessible(true);
                Object v = m.invoke(target);
                if (v instanceof Boolean b) {
                    return b;
                }
            } catch (Throwable ignored) {
            }
        }
        return defaultVal;
    }

    private static String offlineUuid(String username) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + username).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
    }

    private void logWarnOnce(String msg, Throwable t) {
        if (warnedFailure.compareAndSet(false, true)) {
            BeaconMod.LOGGER.warn(msg, t);
        }
    }
}
