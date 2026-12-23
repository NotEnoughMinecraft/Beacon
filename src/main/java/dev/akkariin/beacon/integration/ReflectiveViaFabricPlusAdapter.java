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
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-hard-dependency reflective adapter for ViaFabricPlus ({@code com.viaversion.viafabricplus.ViaFabricPlus}).
 */
public final class ReflectiveViaFabricPlusAdapter implements ViaFabricPlusAdapter {

    private static final String MOD_ID = "viafabricplus";
    private static final String VIA_CLASS = "com.viaversion.viafabricplus.ViaFabricPlus";
    private static final String PROTOCOL_VERSION_CLASS = "com.viaversion.viaversion.api.protocol.version.ProtocolVersion";

    private final AtomicBoolean warnedFailure = new AtomicBoolean(false);

    @Override
    public IntegrationStatus getStatus() {
        boolean modLoaded = isViaFabricPlusLoaded();
        String version = resolveModVersion();
        Class<?> apiEntry = findClass(VIA_CLASS);

        if (!modLoaded && apiEntry == null) {
            return new IntegrationStatus(
                    false,
                    MOD_ID,
                    null,
                    "absent",
                    "ViaFabricPlus mod is not loaded in this environment"
            );
        }

        if (apiEntry == null) {
            return new IntegrationStatus(
                    false,
                    MOD_ID,
                    version,
                    "absent",
                    "ViaFabricPlus mod is loaded, but ViaFabricPlus API class is unavailable"
            );
        }

        try {
            Object translation = getProtocolTranslationApi(apiEntry);
            if (translation == null) {
                return new IntegrationStatus(
                        false,
                        MOD_ID,
                        version,
                        "absent",
                        "ViaFabricPlus protocolTranslation API is not initialized"
                );
            }
            return new IntegrationStatus(
                    true,
                    MOD_ID,
                    version,
                    "reflective",
                    "ViaFabricPlus API detected"
            );
        } catch (Throwable t) {
            logWarnOnce("Failed probing ViaFabricPlus API", t);
            return new IntegrationStatus(
                    false,
                    MOD_ID,
                    version,
                    "absent",
                    "ViaFabricPlus API probe failed: " + t.getClass().getSimpleName()
            );
        }
    }

    @Override
    public String getCurrentTargetVersion() {
        try {
            Class<?> apiEntry = findClass(VIA_CLASS);
            if (apiEntry == null) {
                return null;
            }
            Object translation = getProtocolTranslationApi(apiEntry);
            if (translation == null) {
                return null;
            }
            Method getTarget = translation.getClass().getMethod("getTargetVersion");
            Object protocolVersion = getTarget.invoke(translation);
            return extractVersionName(protocolVersion);
        } catch (Throwable t) {
            logWarnOnce("Failed querying ViaFabricPlus target version", t);
            return null;
        }
    }

    @Override
    public List<ProtocolVersionEntry> listVersions() {
        IntegrationStatus status = getStatus();
        if (!status.available()) {
            return List.of();
        }
        try {
            String currentName = getCurrentTargetVersion();
            Class<?> pvClass = findClass(PROTOCOL_VERSION_CLASS);
            if (pvClass == null) {
                return List.of();
            }
            Method getProtocols = pvClass.getMethod("getProtocols");
            Object raw = getProtocols.invoke(null);
            if (!(raw instanceof Collection<?> protocols)) {
                return List.of();
            }
            List<ProtocolVersionEntry> list = new ArrayList<>();
            for (Object pv : protocols) {
                if (pv == null) {
                    continue;
                }
                String name = extractVersionName(pv);
                int protoNum = extractProtocolNumber(pv);
                boolean isCurrent = name != null && name.equalsIgnoreCase(currentName);
                list.add(new ProtocolVersionEntry(
                        name != null ? name : String.valueOf(protoNum),
                        name != null ? name : String.valueOf(protoNum),
                        protoNum,
                        isCurrent
                ));
            }
            return List.copyOf(list);
        } catch (Throwable t) {
            logWarnOnce("Failed listing ViaFabricPlus protocol versions", t);
            return List.of();
        }
    }

    @Override
    public String setTargetVersion(String version) {
        IntegrationStatus status = getStatus();
        if (!status.available()) {
            throw new RpcException(
                    RpcErrorCode.MOD_NOT_AVAILABLE,
                    "ViaFabricPlus integration is not available: " + status.reason(),
                    status.toModDetailsJson()
            );
        }
        try {
            Class<?> apiEntry = findClass(VIA_CLASS);
            Class<?> pvClass = findClass(PROTOCOL_VERSION_CLASS);
            if (apiEntry == null || pvClass == null) {
                throw new RpcException(
                        RpcErrorCode.MOD_NOT_AVAILABLE,
                        "ViaFabricPlus API classes unavailable",
                        status.toModDetailsJson()
                );
            }
            Object translation = getProtocolTranslationApi(apiEntry);
            Object resolvedPv = resolveProtocolVersion(pvClass, version);
            if (resolvedPv == null) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Unknown or unsupported ViaFabricPlus protocol version: " + version
                );
            }
            Method setTarget = translation.getClass().getMethod("setTargetVersion", pvClass);
            setTarget.invoke(translation, resolvedPv);
            String resolvedName = extractVersionName(resolvedPv);
            return resolvedName != null ? resolvedName : version;
        } catch (RpcException e) {
            throw e;
        } catch (Throwable t) {
            logWarnOnce("Failed setting ViaFabricPlus target version", t);
            throw new RpcException(
                    RpcErrorCode.EXECUTION_ERROR,
                    "Failed to set ViaFabricPlus target version: " + t.getMessage(),
                    t
            );
        }
    }

    private static Object getProtocolTranslationApi(Class<?> viaClass) throws Throwable {
        Method apiMethod = viaClass.getMethod("api");
        Object api = apiMethod.invoke(null);
        if (api == null) {
            return null;
        }
        Method ptMethod = api.getClass().getMethod("protocolTranslation");
        return ptMethod.invoke(api);
    }

    private static Object resolveProtocolVersion(Class<?> pvClass, String query) throws Throwable {
        if (query == null || query.isBlank()) {
            return null;
        }
        String trimmed = query.trim();
        // Try getClosest(String)
        try {
            Method getClosest = pvClass.getMethod("getClosest", String.class);
            Object pv = getClosest.invoke(null, trimmed);
            if (pv != null) {
                return pv;
            }
        } catch (NoSuchMethodException ignored) {
        }
        // Fallback: scan getProtocols()
        Method getProtocols = pvClass.getMethod("getProtocols");
        Object raw = getProtocols.invoke(null);
        if (raw instanceof Collection<?> protocols) {
            String lower = trimmed.toLowerCase(Locale.ROOT);
            for (Object pv : protocols) {
                String name = extractVersionName(pv);
                if (name != null && name.toLowerCase(Locale.ROOT).equals(lower)) {
                    return pv;
                }
                int num = extractProtocolNumber(pv);
                if (String.valueOf(num).equals(trimmed)) {
                    return pv;
                }
            }
        }
        return null;
    }

    private static String extractVersionName(Object pv) {
        if (pv == null) {
            return null;
        }
        try {
            Method getName = pv.getClass().getMethod("getName");
            Object val = getName.invoke(pv);
            if (val != null) {
                return val.toString();
            }
        } catch (Throwable ignored) {
        }
        return pv.toString();
    }

    private static int extractProtocolNumber(Object pv) {
        if (pv == null) {
            return -1;
        }
        try {
            Method getVersion = pv.getClass().getMethod("getVersion");
            Object val = getVersion.invoke(pv);
            if (val instanceof Number n) {
                return n.intValue();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static boolean isViaFabricPlusLoaded() {
        try {
            FabricLoader loader = FabricLoader.getInstance();
            return loader != null && loader.isModLoaded(MOD_ID);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String resolveModVersion() {
        try {
            Optional<ModContainer> container = FabricLoader.getInstance().getModContainer(MOD_ID);
            return container.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> findClass(String name) {
        try {
            return Class.forName(name, false, ReflectiveViaFabricPlusAdapter.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void logWarnOnce(String msg, Throwable t) {
        if (warnedFailure.compareAndSet(false, true)) {
            BeaconMod.LOGGER.warn(msg, t);
        }
    }
}
