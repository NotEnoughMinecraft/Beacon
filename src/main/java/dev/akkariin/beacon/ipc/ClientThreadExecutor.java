/*
 * Copyright (c) 2026 YueBao, Akkariin (FallenCrystal), NotEnoughMinecraft contributors
 * SPDX-License-Identifier: MIT
 */

package dev.akkariin.beacon.ipc;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Non-blocking marshaling bridge between IPC virtual threads and the Minecraft client/render thread.
 *
 * <p>Provides a shared daemon {@link ScheduledExecutorService} so timed interactions (e.g. key holds,
 * mouse drags, chat feedback collection) never call {@code Thread.sleep} on the client thread.</p>
 */
public final class ClientThreadExecutor {

    private final Executor clientSubmitter;
    private final BooleanSupplier isOnClientThread;
    private final ScheduledExecutorService scheduler;
    private final boolean ownsScheduler;

    public ClientThreadExecutor(Executor clientSubmitter, BooleanSupplier isOnClientThread) {
        this(clientSubmitter, isOnClientThread, createDefaultScheduler(), true);
    }

    public ClientThreadExecutor(
            Executor clientSubmitter,
            BooleanSupplier isOnClientThread,
            ScheduledExecutorService scheduler
    ) {
        this(clientSubmitter, isOnClientThread, scheduler, false);
    }

    private ClientThreadExecutor(
            Executor clientSubmitter,
            BooleanSupplier isOnClientThread,
            ScheduledExecutorService scheduler,
            boolean ownsScheduler
    ) {
        this.clientSubmitter = Objects.requireNonNull(clientSubmitter, "clientSubmitter");
        this.isOnClientThread = Objects.requireNonNull(isOnClientThread, "isOnClientThread");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.ownsScheduler = ownsScheduler;
    }

    public static ClientThreadExecutor directForTest() {
        return new ClientThreadExecutor(Runnable::run, () -> true);
    }

    private static ScheduledExecutorService createDefaultScheduler() {
        return Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "beacon-ipc-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    public ScheduledExecutorService scheduler() {
        return scheduler;
    }

    public boolean isClientThread() {
        return isOnClientThread.getAsBoolean();
    }

    public <T> CompletableFuture<T> supplyAsync(Supplier<T> task, long timeoutMs) {
        Objects.requireNonNull(task, "task");
        long effectiveTimeout = timeoutMs > 0 ? timeoutMs : RpcRequest.DEFAULT_TIMEOUT_MS;
        CompletableFuture<T> future = new CompletableFuture<>();

        Runnable runner = () -> {
            if (future.isDone()) {
                return;
            }
            try {
                future.complete(task.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        };

        if (isOnClientThread.getAsBoolean()) {
            runner.run();
            return future;
        }

        try {
            clientSubmitter.execute(runner);
        } catch (Throwable t) {
            future.completeExceptionally(t);
            return future;
        }

        return future
                .orTimeout(effectiveTimeout, TimeUnit.MILLISECONDS)
                .exceptionallyCompose(err -> {
                    Throwable cause = unwrap(err);
                    if (cause instanceof TimeoutException) {
                        return CompletableFuture.failedFuture(new RpcException(
                                RpcErrorCode.CLIENT_THREAD_TIMEOUT,
                                "Minecraft client thread did not complete task within " + effectiveTimeout + "ms",
                                cause
                        ));
                    }
                    return CompletableFuture.failedFuture(cause);
                });
    }

    public CompletableFuture<Void> runAsync(Runnable task, long timeoutMs) {
        Objects.requireNonNull(task, "task");
        return supplyAsync(() -> {
            task.run();
            return null;
        }, timeoutMs);
    }

    /**
     * Schedules a follow-up task onto the Minecraft client thread after {@code delayMs} without
     * blocking any client or IPC thread.
     */
    public CompletableFuture<Void> scheduleOnClientThread(Runnable task, long delayMs, long timeoutMs) {
        Objects.requireNonNull(task, "task");
        if (delayMs <= 0) {
            return runAsync(task, timeoutMs);
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        scheduler.schedule(() -> {
            runAsync(task, timeoutMs).whenComplete((ignored, err) -> {
                if (err != null) {
                    result.completeExceptionally(unwrap(err));
                } else {
                    result.complete(null);
                }
            });
        }, delayMs, TimeUnit.MILLISECONDS);
        return result;
    }

    public void shutdown() {
        if (ownsScheduler) {
            scheduler.shutdownNow();
        }
    }

    private static Throwable unwrap(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && (cur instanceof java.util.concurrent.CompletionException
                || cur instanceof java.util.concurrent.ExecutionException)) {
            cur = cur.getCause();
        }
        return cur;
    }
}
