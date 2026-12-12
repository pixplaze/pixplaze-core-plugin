package com.pixplaze.util.concurrent;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

public class DaemonThreadFactory implements ThreadFactory {
    private static final AtomicInteger poolNumber = new AtomicInteger(1);
    private final ThreadGroup group;
    private final AtomicInteger threadNumber = new AtomicInteger(1);
    private final String namePrefix;

    public DaemonThreadFactory() {
        this("daemon-pool", "thread");
    }

    public DaemonThreadFactory(String poolName, String threadName) {
        group = Thread.currentThread().getThreadGroup();
        namePrefix = poolName + "-" +
                poolNumber.getAndIncrement() +
                "-" + threadName + "-";
    }

    @Override
    public Thread newThread(@NotNull Runnable runnable) {
        Thread t = new Thread(
                group,
                runnable,
                namePrefix + threadNumber.getAndIncrement()
        );
        if (t.isDaemon())
            t.setDaemon(true);
        if (t.getPriority() != Thread.NORM_PRIORITY)
            t.setPriority(Thread.NORM_PRIORITY);
        return t;
    }
}