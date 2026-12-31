/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.service.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.akkariin.beacon.BeaconMod;
import dev.akkariin.beacon.ipc.RpcContext;
import dev.akkariin.beacon.ipc.RpcErrorCode;
import dev.akkariin.beacon.ipc.RpcException;
import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * R3 Log inspection & copy service backed by an in-memory Log4j2 ring buffer (capacity 2000)
 * and canonicalized access to {@code <gameDir>/logs}.
 */
public final class LogService {

    public static final int DEFAULT_CAPACITY = 2000;
    public static final int DEFAULT_READ_LINES = 200;
    public static final int MAX_READ_LINES = 2000;
    public static final int DEFAULT_COPY_MAX_BYTES = 10 * 1024 * 1024;
    public static final int MAX_COPY_MAX_BYTES = 100 * 1024 * 1024;
    private static final String APPENDER_NAME = "BeaconRingBuffer";
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.systemDefault());

    public record LogEntry(
            long timestampMs,
            String level,
            String logger,
            String thread,
            String message,
            String formatted
    ) {
        public JsonObject toJson() {
            JsonObject obj = new JsonObject();
            obj.addProperty("timestampMs", timestampMs);
            obj.addProperty("level", level);
            obj.addProperty("logger", logger);
            obj.addProperty("thread", thread);
            obj.addProperty("message", message);
            obj.addProperty("formatted", formatted);
            return obj;
        }
    }

    private static volatile LogService instance = new LogService(DEFAULT_CAPACITY, LogService::defaultLogsDir);
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private final int capacity;
    private final Supplier<Path> logsDirSupplier;
    private final Deque<LogEntry> buffer;
    private final Object lock = new Object();

    public LogService() {
        this(DEFAULT_CAPACITY, LogService::defaultLogsDir);
    }

    public LogService(int capacity, Supplier<Path> logsDirSupplier) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        this.capacity = capacity;
        this.logsDirSupplier = logsDirSupplier != null ? logsDirSupplier : LogService::defaultLogsDir;
        this.buffer = new ArrayDeque<>(Math.min(capacity, 256));
    }

    public static LogService getInstance() {
        return instance;
    }

    public static void setInstance(LogService service) {
        if (service != null) {
            instance = service;
        }
    }

    /**
     * Attaches the Log4j2 ring buffer appender to the root logger (idempotent).
     */
    public static void init() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        try {
            LoggerContext context = LoggerContext.getContext(false);
            if (context == null) {
                return;
            }
            Configuration config = context.getConfiguration();
            if (config == null) {
                return;
            }
            LoggerConfig rootLogger = config.getRootLogger();
            if (rootLogger.getAppenders().containsKey(APPENDER_NAME)) {
                return;
            }
            Appender appender = new AbstractAppender(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    if (event == null) {
                        return;
                    }
                    LogService current = instance;
                    if (current != null) {
                        current.recordLog4jEvent(event);
                    }
                }
            };
            appender.start();
            config.addAppender(appender);
            rootLogger.addAppender(appender, null, null);
            context.updateLoggers();
        } catch (Throwable t) {
            BeaconMod.LOGGER.warn("Failed to attach Beacon Log4j2 ring buffer appender", t);
        }
    }

    public void recordLog4jEvent(LogEvent event) {
        if (event == null) {
            return;
        }
        Level lvl = event.getLevel();
        String level = lvl != null ? lvl.name() : "INFO";
        String logger = event.getLoggerName() != null ? event.getLoggerName() : "";
        String thread = event.getThreadName() != null ? event.getThreadName() : "";
        long ts = event.getTimeMillis() > 0 ? event.getTimeMillis() : System.currentTimeMillis();
        String msg = event.getMessage() != null ? event.getMessage().getFormattedMessage() : "";
        Throwable thrown = event.getThrown();
        if (thrown != null) {
            StringWriter sw = new StringWriter();
            thrown.printStackTrace(new PrintWriter(sw));
            msg = msg + System.lineSeparator() + sw;
        }
        record(ts, level, logger, thread, msg);
    }

    public LogEntry record(long timestampMs, String level, String logger, String thread, String message) {
        String normLevel = level != null && !level.isBlank() ? level.trim().toUpperCase(Locale.ROOT) : "INFO";
        String normLogger = logger != null ? logger : "";
        String normThread = thread != null ? thread : "";
        String normMessage = message != null ? message : "";
        String shortLogger = shortenLogger(normLogger);
        String timeStr = TIME_FMT.format(Instant.ofEpochMilli(timestampMs));
        String formatted = shortLogger.isEmpty()
                ? String.format("[%s] [%s/%s]: %s", timeStr, normThread, normLevel, normMessage)
                : String.format("[%s] [%s/%s] (%s): %s", timeStr, normThread, normLevel, shortLogger, normMessage);

        LogEntry entry = new LogEntry(timestampMs, normLevel, normLogger, normThread, normMessage, formatted);
        synchronized (lock) {
            if (buffer.size() >= capacity) {
                buffer.removeFirst();
            }
            buffer.addLast(entry);
        }
        return entry;
    }

    public int getBufferSize() {
        synchronized (lock) {
            return buffer.size();
        }
    }

    public int getCapacity() {
        return capacity;
    }

    public List<LogEntry> readBuffer(int lines, String levelFilter, String substringFilter) {
        int limit = Math.max(1, Math.min(lines, MAX_READ_LINES));
        String normLevel = (levelFilter != null && !levelFilter.isBlank())
                ? levelFilter.trim().toUpperCase(Locale.ROOT)
                : null;
        String normSub = (substringFilter != null && !substringFilter.isBlank())
                ? substringFilter.toLowerCase(Locale.ROOT)
                : null;

        List<LogEntry> snapshot;
        synchronized (lock) {
            snapshot = new ArrayList<>(buffer);
        }

        List<LogEntry> matched = new ArrayList<>(Math.min(limit, snapshot.size()));
        for (int i = snapshot.size() - 1; i >= 0 && matched.size() < limit; i--) {
            LogEntry entry = snapshot.get(i);
            if (normLevel != null && !normLevel.equalsIgnoreCase(entry.level())) {
                continue;
            }
            if (normSub != null && !entry.formatted().toLowerCase(Locale.ROOT).contains(normSub)
                    && !entry.message().toLowerCase(Locale.ROOT).contains(normSub)
                    && !entry.logger().toLowerCase(Locale.ROOT).contains(normSub)) {
                continue;
            }
            matched.add(entry);
        }
        Collections.reverse(matched);
        return matched;
    }

    public JsonObject read(RpcContext ctx) {
        String source = ctx.optString("source", "buffer").trim().toLowerCase(Locale.ROOT);
        int lines = ctx.optInt("lines", DEFAULT_READ_LINES);
        if (lines < 1) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'lines' must be >= 1");
        }
        int effectiveLines = Math.min(lines, MAX_READ_LINES);
        String level = ctx.optString("level", null);
        if (level != null && !level.isBlank()) {
            validateLevel(level);
        }
        String filter = ctx.optString("filter", null);

        if ("buffer".equals(source)) {
            List<LogEntry> entries = readBuffer(effectiveLines, level, filter);
            JsonObject res = new JsonObject();
            res.addProperty("source", "buffer");
            res.addProperty("capacity", capacity);
            res.addProperty("totalBuffered", getBufferSize());
            res.addProperty("count", entries.size());
            JsonArray linesArr = new JsonArray();
            JsonArray entriesArr = new JsonArray();
            for (LogEntry entry : entries) {
                linesArr.add(entry.formatted());
                entriesArr.add(entry.toJson());
            }
            res.add("lines", linesArr);
            res.add("entries", entriesArr);
            return res;
        }

        if ("file".equals(source)) {
            Path logFile = resolveSafeLogPath("latest.log");
            JsonObject res = new JsonObject();
            res.addProperty("source", "file");
            res.addProperty("fileName", "latest.log");
            if (!Files.isRegularFile(logFile)) {
                res.addProperty("exists", false);
                res.addProperty("count", 0);
                res.add("lines", new JsonArray());
                return res;
            }
            List<String> matchedLines = readFileTail(logFile, effectiveLines, level, filter);
            res.addProperty("exists", true);
            res.addProperty("count", matchedLines.size());
            JsonArray linesArr = new JsonArray();
            for (String l : matchedLines) {
                linesArr.add(l);
            }
            res.add("lines", linesArr);
            return res;
        }

        throw new RpcException(
                RpcErrorCode.INVALID_PARAMS,
                "Invalid log source '" + source + "'; expected 'buffer' or 'file'"
        );
    }

    public JsonObject copy(RpcContext ctx) {
        String logFile = ctx.optString("logFile", "latest.log");
        int maxBytes = ctx.optInt("maxBytes", DEFAULT_COPY_MAX_BYTES);
        if (maxBytes < 1) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'maxBytes' must be >= 1");
        }
        int effectiveMaxBytes = Math.min(maxBytes, MAX_COPY_MAX_BYTES);

        Path target = resolveSafeLogPath(logFile);
        if (!Files.isRegularFile(target)) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Log file does not exist: " + logFile);
        }

        byte[] content;
        boolean truncated;
        try {
            long totalSize = Files.size(target);
            try (InputStream in = Files.newInputStream(target)) {
                content = in.readNBytes(effectiveMaxBytes);
            }
            truncated = totalSize > content.length;
        } catch (IOException e) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Failed to read log file '" + logFile + "': " + e.getMessage(), e);
        }

        JsonObject res = new JsonObject();
        res.addProperty("fileName", target.getFileName().toString());
        res.addProperty("mimeType", "text/plain");
        res.addProperty("encoding", "base64");
        res.addProperty("contentBase64", Base64.getEncoder().encodeToString(content));
        res.addProperty("bytes", content.length);
        res.addProperty("sha256", sha256Hex(content));
        res.addProperty("truncated", truncated);
        return res;
    }

    public Path resolveSafeLogPath(String logFile) {
        if (logFile == null || logFile.isBlank()) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'logFile' must not be blank");
        }
        if (logFile.indexOf('\0') >= 0) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'logFile' contains null byte");
        }
        if (logFile.startsWith("/") || logFile.startsWith("\\")) {
            throw new RpcException(RpcErrorCode.INVALID_PARAMS, "Parameter 'logFile' must be relative to logs directory");
        }
        for (String segment : logFile.split("[/\\\\]+")) {
            if ("..".equals(segment)) {
                throw new RpcException(
                        RpcErrorCode.INVALID_PARAMS,
                        "Path traversal '..' is forbidden in logFile: " + logFile
                );
            }
        }

        Path logsRoot = logsDirSupplier.get().toAbsolutePath().normalize();
        Path resolved = logsRoot.resolve(logFile).normalize();
        if (!resolved.startsWith(logsRoot)) {
            throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "logFile resolves outside logs directory: " + logFile
            );
        }
        if (Files.exists(logsRoot) && Files.exists(resolved)) {
            try {
                Path realRoot = logsRoot.toRealPath();
                Path realTarget = resolved.toRealPath();
                if (!realTarget.startsWith(realRoot)) {
                    throw new RpcException(
                            RpcErrorCode.INVALID_PARAMS,
                            "logFile real path resolves outside logs directory: " + logFile
                    );
                }
            } catch (IOException e) {
                throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Failed to canonicalize log path: " + e.getMessage(), e);
            }
        }
        return resolved;
    }

    private static List<String> readFileTail(Path file, int limit, String levelFilter, String substringFilter) {
        String normLevel = (levelFilter != null && !levelFilter.isBlank())
                ? levelFilter.trim().toUpperCase(Locale.ROOT)
                : null;
        String normSub = (substringFilter != null && !substringFilter.isBlank())
                ? substringFilter.toLowerCase(Locale.ROOT)
                : null;

        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE);

        Deque<String> tail = new ArrayDeque<>(Math.min(limit, 256));
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(Files.newInputStream(file), decoder))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (normLevel != null && !matchesFileLineLevel(line, normLevel)) {
                    continue;
                }
                if (normSub != null && !line.toLowerCase(Locale.ROOT).contains(normSub)) {
                    continue;
                }
                if (tail.size() >= limit) {
                    tail.removeFirst();
                }
                tail.addLast(line);
            }
        } catch (IOException e) {
            throw new RpcException(RpcErrorCode.EXECUTION_ERROR, "Failed to read log file: " + e.getMessage(), e);
        }

        return new ArrayList<>(tail);
    }

    private static boolean matchesFileLineLevel(String line, String upperLevel) {
        return line.contains("/" + upperLevel + "]")
                || line.contains("[" + upperLevel + "]")
                || line.contains(" " + upperLevel + " ");
    }

    private static void validateLevel(String level) {
        String upper = level.trim().toUpperCase(Locale.ROOT);
        switch (upper) {
            case "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL" -> { }
            default -> throw new RpcException(
                    RpcErrorCode.INVALID_PARAMS,
                    "Invalid log level '" + level + "'; expected TRACE, DEBUG, INFO, WARN, ERROR, or FATAL"
            );
        }
    }

    private static String shortenLogger(String logger) {
        if (logger == null || logger.isEmpty()) {
            return "";
        }
        int dot = logger.lastIndexOf('.');
        return dot >= 0 && dot + 1 < logger.length() ? logger.substring(dot + 1) : logger;
    }

    private static Path defaultLogsDir() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.gameDirectory != null) {
                return mc.gameDirectory.toPath().resolve("logs");
            }
        } catch (Throwable ignored) {
        }
        return Path.of("logs");
    }

    static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
