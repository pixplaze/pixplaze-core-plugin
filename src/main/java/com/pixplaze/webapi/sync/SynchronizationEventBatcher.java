package com.pixplaze.webapi.sync;

import com.pixplaze.api.ext.data.sync.event.SynchronizationEvent;
import com.pixplaze.util.concurrent.DaemonThreadFactory;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class SynchronizationEventBatcher<V extends SynchronizationEvent> implements AutoCloseable {

    @FunctionalInterface
    public interface Sender<V> {
        void send(Collection<V> events) throws Exception;
    }

    private final Duration throttle;
    private final Sender<V> sender;
    private final Consumer<? super Throwable> errorHandler;
    private final Logger logger;

    private final ScheduledExecutorService scheduler;
    private ScheduledFuture<?> flushTask;

    // Все обращения к events и closed синхронизированы на this.
    private LinkedHashMap<Object, V> events = new LinkedHashMap<>();
    private boolean closed;

    public SynchronizationEventBatcher(
            Duration throttle,
            Sender<V> sender,
            Consumer<? super Throwable> errorHandler,
            Logger logger
    ) {
        this.throttle = Objects.requireNonNull(throttle, "throttle");
        this.sender = Objects.requireNonNull(sender, "sender");
        this.errorHandler = Objects.requireNonNull(errorHandler, "errorHandler");
        this.logger = logger;

        this.scheduler = Executors.newSingleThreadScheduledExecutor(new DaemonThreadFactory("pixplaze-daemon-pool", "sync-event-batcher"));
    }

    /**
     * Добавляет событие или компенсирует уже накопленное событие
     * с таким же identity.
     */
    public synchronized void put(V value) {
        Objects.requireNonNull(value, "value");

        if (closed) {
            throw new IllegalStateException("Batcher is closed");
        }

        Object identity = Objects.requireNonNull(
                value.identity(),
                "Event identity must not be null"
        );
        logger.info("!!! Got synchronization event");
        if (events.remove(identity) == null) {
            logger.info("!!! Putted synchronization event");
            events.put(identity, value);
        }

        if (flushTask == null) {
            flushTask = scheduler.schedule(this::flush, throttle.toSeconds(), TimeUnit.SECONDS);
        }
    }

    /**
     * Атомарно забирает текущую пачку и переключает буфер.
     */
    private synchronized LinkedHashMap<Object, V> drain() {
        final var batch = events;
        events = new LinkedHashMap<>();
        flushTask = null;

        return batch;
    }

    /**
     * Восстанавливает неотправленную пачку перед более новыми событиями.
     * Одинаковые identity при этом компенсируют друг друга.
     */
    private synchronized void restore(LinkedHashMap<Object, V> failedBatch) {
        LinkedHashMap<Object, V> merged = new LinkedHashMap<>(failedBatch);

        for (Map.Entry<Object, V> entry : events.entrySet()) {
            if (merged.remove(entry.getKey()) == null) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }

        events = merged;
    }

    /**
     * Выполняется исключительно в потоке scheduler.
     */
    private synchronized void flush() {
        LinkedHashMap<Object, V> batch = drain();

        if (batch.isEmpty()) {
            logger.info("!!! Empty synchronization batch");
            return;
        }


        try {
            logger.info("!!! Sending synchronization events");
            sender.send(List.copyOf(batch.values()));
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            restore(batch);
            reportError(e);
        }
    }

    private void reportError(Throwable error) {
        try {
            errorHandler.accept(error);
        } catch (RuntimeException handlerError) {
            System.getLogger(getClass().getName()).log(
                    System.Logger.Level.ERROR,
                    "Synchronization error handler failed",
                    handlerError
            );
        }
    }

    /**
     * Останавливает периодическую отправку и ставит финальный flush
     * в очередь того же рабочего потока.
     */
    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }

            closed = true;
        }

        flushTask.cancel(false);

        scheduler.execute(this::flush);
        scheduler.shutdown();
    }

    /**
     * Ожидает завершения текущей и финальной отправки.
     * Вызывать после close().
     */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");

        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }

        return scheduler.awaitTermination(
                timeout.toNanos(),
                TimeUnit.NANOSECONDS
        );
    }
}
