package com.pixplaze.message;

import com.pixplaze.api.ext.data.message.MinecraftMessageInfo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Relays messages to its handlers.
 * Additionally, it stores a history of relayed messages.
 */
public abstract class MessageRelay {

    private final MessageBuffer<MinecraftMessageInfo> history;
    private final List<Consumer<MinecraftMessageInfo>> handlers = new CopyOnWriteArrayList<>();

    protected MessageRelay(int capacity) {
        this.history = new MessageBuffer<>(capacity);
    }
    
    public abstract void attach();
    
    public void detach() {
        handlers.clear();
    }
    
    
    public void add(MinecraftMessageInfo message) {
        history.add(message);
        handlers.forEach(handler -> handler.accept(message));
    }

    public void addHandler(Consumer<MinecraftMessageInfo> handler) {
        handlers.add(handler);
    }

    /**
     * @return full history of messages.
     */
    public List<MinecraftMessageInfo> getHistory() {
        return history.snapshot();
    }

    /**
     * @return the last {@code count} messages in the history.
     */
    public List<MinecraftMessageInfo> getHistory(int size) {
        return history.snapshot(size);
    }
}
