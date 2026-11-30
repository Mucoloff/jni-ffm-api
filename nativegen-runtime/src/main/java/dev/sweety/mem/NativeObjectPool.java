package dev.sweety.mem;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Lightweight thread-local object pool internal to nativegen-runtime so
 * nativegen stays free of circular dependencies on sweety.
 */
public final class NativeObjectPool<T> {
    private final Supplier<T> factory;
    private final Consumer<T> reset;
    private final Consumer<T> onDiscard;
    private final int maxSize;
    private final ThreadLocal<ArrayDeque<T>> local = ThreadLocal.withInitial(ArrayDeque::new);

    private NativeObjectPool(Supplier<T> factory, Consumer<T> reset, Consumer<T> onDiscard, int maxSize) {
        this.factory = Objects.requireNonNull(factory, "factory");
        this.reset = reset;
        this.onDiscard = onDiscard;
        this.maxSize = Math.max(1, maxSize);
    }

    public static <T> Builder<T> threadLocal(Supplier<T> factory) {
        return new Builder<>(factory);
    }

    public T acquire() {
        ArrayDeque<T> q = local.get();
        T item = q.pollFirst();
        if (item == null) {
            return factory.get();
        }
        if (reset != null) {
            reset.accept(item);
        }
        return item;
    }

    public void release(T item) {
        if (item == null) {
            return;
        }
        ArrayDeque<T> q = local.get();
        if (q.size() >= maxSize) {
            if (onDiscard != null) {
                onDiscard.accept(item);
            }
            return;
        }
        q.addFirst(item);
    }

    public static final class Builder<T> {
        private final Supplier<T> factory;
        private Consumer<T> reset;
        private Consumer<T> onDiscard;
        private int maxSize = 16;

        private Builder(Supplier<T> factory) {
            this.factory = factory;
        }

        public Builder<T> reset(Consumer<T> reset) {
            this.reset = reset;
            return this;
        }

        public Builder<T> onDiscard(Consumer<T> onDiscard) {
            this.onDiscard = onDiscard;
            return this;
        }

        public Builder<T> maxSize(int maxSize) {
            this.maxSize = maxSize;
            return this;
        }

        public NativeObjectPool<T> build() {
            return new NativeObjectPool<>(factory, reset, onDiscard, maxSize);
        }
    }
}
