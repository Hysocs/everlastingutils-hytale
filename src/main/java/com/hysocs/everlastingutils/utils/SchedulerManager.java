package com.hysocs.everlastingutils.utils;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A robust task scheduler for managing synchronous (main-thread) and asynchronous tasks.
 * Designed to be adaptable for Hytale's server environment.
 */
public final class SchedulerManager {
    private static final Logger LOGGER = Logger.getLogger("SchedulerManager");
    private static final int POOL_SIZE = Math.min(Runtime.getRuntime().availableProcessors(), 4);

    private static ScheduledExecutorService scheduler;
    private static final Map<String, Set<ScheduledFuture<?>>> activeTasks = new ConcurrentHashMap<>();
    private static final AtomicBoolean isShuttingDown = new AtomicBoolean(false);
    private static final Object lock = new Object();

    // Counter for naming threads safely
    private static final AtomicInteger threadId = new AtomicInteger(1);

    // This must be set by the main plugin entry point to execute tasks on the game thread.
    private static Consumer<Runnable> mainThreadExecutor = Runnable::run;

    static {
        recreateScheduler();
        Runtime.getRuntime().addShutdownHook(new Thread(SchedulerManager::shutdownNow));
    }

    private SchedulerManager() {}

    /**
     * Initializes the Scheduler with a way to execute tasks on the main game thread.
     */
    public static void init(Consumer<Runnable> executor) {
        mainThreadExecutor = executor;
        LOGGER.info("SchedulerManager initialized with a main thread executor.");
    }

    private static void recreateScheduler() {
        synchronized (lock) {
            if (scheduler != null && !scheduler.isShutdown()) {
                scheduler.shutdownNow();
            }

            // REPLACEMENT: Standard Java ThreadFactory (No Guava needed)
            ThreadFactory namedThreadFactory = r -> {
                Thread t = new Thread(r, "EverlastingUtils-Scheduler-" + threadId.getAndIncrement());
                t.setDaemon(true); // Don't prevent server shutdown
                return t;
            };

            scheduler = Executors.newScheduledThreadPool(POOL_SIZE, namedThreadFactory);

            isShuttingDown.set(false);
            LOGGER.info("Scheduler thread pool has been created.");
        }
    }

    private static boolean isSchedulerAvailable() {
        synchronized (lock) {
            return !isShuttingDown.get() && !scheduler.isShutdown();
        }
    }

    /**
     * Schedules a one-shot task.
     */
    public static ScheduledFuture<?> schedule(String id, long delay, TimeUnit unit, boolean runAsync, Runnable task) {
        if (!isSchedulerAvailable()) {
            LOGGER.warning("Cannot schedule task '" + id + "' - scheduler is shutting down.");
            return new CancelledFuture<>();
        }

        Runnable taskWrapper = () -> {
            try {
                if (runAsync) {
                    task.run();
                } else {
                    mainThreadExecutor.accept(task);
                }
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "Task '" + id + "' threw an uncaught exception.", e);
            } finally {
                untrackTask(id, null);
            }
        };

        ScheduledFuture<?> future = scheduler.schedule(taskWrapper, delay, unit);
        trackTask(id, future);
        return future;
    }

    /**
     * Schedules a repeating task.
     */
    public static ScheduledFuture<?> scheduleAtFixedRate(String id, long initialDelay, long period, TimeUnit unit, boolean runAsync, Runnable task) {
        if (!isSchedulerAvailable()) {
            LOGGER.warning("Cannot schedule repeating task '" + id + "' - scheduler is shutting down.");
            return new CancelledFuture<>();
        }

        final AtomicBoolean isCancelled = new AtomicBoolean(false);

        Runnable taskWrapper = () -> {
            if (isCancelled.get() || isShuttingDown.get()) return;

            try {
                if (runAsync) {
                    task.run();
                } else {
                    mainThreadExecutor.accept(task);
                }
            } catch (Exception e) {
                LOGGER.log(Level.SEVERE, "Repeating task '" + id + "' threw an exception. It will be cancelled.", e);
                activeTasks.getOrDefault(id, Set.of()).forEach(f -> {
                    if (!f.isDone()) f.cancel(false);
                });
                isCancelled.set(true);
            }
        };

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(taskWrapper, initialDelay, period, unit);
        trackTask(id, future);
        return future;
    }

    public static void cancelTasks(String id, boolean mayInterrupt) {
        Set<ScheduledFuture<?>> tasks = activeTasks.remove(id);
        if (tasks != null) {
            tasks.forEach(future -> future.cancel(mayInterrupt));
            LOGGER.info("Cancelled all tasks for ID: " + id);
        }
    }

    public static void shutdownNow() {
        if (isShuttingDown.compareAndSet(false, true)) {
            LOGGER.info("SchedulerManager shutting down...");
            activeTasks.keySet().forEach(id -> cancelTasks(id, false));
            activeTasks.clear();
            scheduler.shutdown();
            try {
                if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                    scheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                scheduler.shutdownNow();
                Thread.currentThread().interrupt();
            }
            LOGGER.info("SchedulerManager has been shut down.");
        }
    }

    private static void trackTask(String id, ScheduledFuture<?> future) {
        activeTasks.computeIfAbsent(id, k -> new ConcurrentHashMap<>().newKeySet()).add(future);
    }

    private static void untrackTask(String id, ScheduledFuture<?> future) {
        activeTasks.computeIfPresent(id, (k, v) -> {
            if (future != null) v.remove(future);
            else v.removeIf(ScheduledFuture::isDone);
            return v.isEmpty() ? null : v;
        });
    }

    private static class CancelledFuture<V> implements ScheduledFuture<V> {
        @Override public long getDelay(TimeUnit unit) { return 0; }
        @Override public int compareTo(Delayed o) { return -1; }
        @Override public boolean cancel(boolean mayInterruptIfRunning) { return false; }
        @Override public boolean isCancelled() { return true; }
        @Override public boolean isDone() { return true; }
        @Override public V get() throws ExecutionException { throw new CancellationException(); }
        @Override public V get(long timeout, TimeUnit unit) throws ExecutionException { throw new CancellationException(); }
    }
}