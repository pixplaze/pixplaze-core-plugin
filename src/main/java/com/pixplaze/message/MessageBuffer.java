package com.pixplaze.message;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public final class MessageBuffer<T> {

    private final ArrayDeque<T> messages;
    private final int capacity;

    public MessageBuffer(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Message history capacity must be positive, got %d".formatted(capacity));
        }

        this.capacity = capacity;
        this.messages = new ArrayDeque<>(capacity);
    }

    public synchronized void add(T line) {
        if (messages.size() >= capacity) {
            messages.pollFirst();
        }

        messages.addLast(line);
    }

    /**
     * @return full history of messages.
     */
    public synchronized List<T> snapshot() {
        return new ArrayList<>(messages);
    }

    /**
     * @return the last {@code count} messages in the history.
     */
    public synchronized List<T> snapshot(int count) {
        final var all = new ArrayList<>(messages);

        if (count < 0) {
            count = all.size() + count;
        }

        if (count >= all.size()) {
            return all;
        }

        if (count <= 0) {
            return new ArrayList<>();
        }

        return new ArrayList<>(all.subList(all.size() - count, all.size()));
    }

    public synchronized int size() {
        return messages.size();
    }

    public int capacity() {
        return capacity;
    }
}
