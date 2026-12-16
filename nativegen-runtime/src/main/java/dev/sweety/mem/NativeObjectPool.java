package dev.sweety.mem;

import java.lang.ref.Cleaner;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Lock-free, bounded object pool internal to nativegen-runtime.
 * Safe for use with virtual threads (no ThreadLocals) and striped across
 * multiple queues to minimize contention under concurrent load.
 * Includes a Cleaner fallback so unclosed/leaked objects have their discard
 * hook invoked when garbage-collected.
 */
public final class NativeObjectPool<T> {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int STRIPE_COUNT = Math.max(1, Integer.highestOneBit(Runtime.getRuntime().availableProcessors()));
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;

    private final Supplier<T> factory;
    private final Consumer<T> reset;
    private final Consumer<T> onDiscard;
    private final int maxSize;
    private final ConcurrentLinkedQueue<T>[] stripes;
    private final AtomicInteger size = new AtomicInteger(0);

    @SuppressWarnings("unchecked")
    private NativeObjectPool(Supplier<T> factory, Consumer<T> reset, Consumer<T> onDiscard, int maxSize) {
        this.factory = Objects.requireNonNull(factory, "factory");
        this.reset = reset;
        this.onDiscard = onDiscard;
        this.maxSize = Math.max(1, maxSize);
        this.stripes = (ConcurrentLinkedQueue<T>[]) new ConcurrentLinkedQueue<?>[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ConcurrentLinkedQueue<>();
        }
    }

    public static <T> Builder<T> threadLocal(Supplier<T> factory) {
        return new Builder<>(factory);
    }

    public static <T> Builder<T> builder(Supplier<T> factory) {
        return new Builder<>(factory);
    }

    private static int stripeIndex() {
        long tid = Thread.currentThread().threadId();
        return (int) (tid ^ (tid >>> 16)) & STRIPE_MASK;
    }

    public T acquire() {
        int start = stripeIndex();
        T item = null;
        for (int i = 0; i < STRIPE_COUNT; i++) {
            int idx = (start + i) & STRIPE_MASK;
            item = stripes[idx].poll();
            if (item != null) {
                size.decrementAndGet();
                break;
            }
        }

        boolean fresh = false;
        if (item == null) {
            item = factory.get();
            fresh = true;
        } else if (reset != null) {
            reset.accept(item);
        }

        if (fresh && onDiscard != null) {
            T target = item;
            Consumer<T> discardHook = onDiscard;
            CLEANER.register(item, () -> discardHook.accept(target));
        }

        return item;
    }

    public void release(T item) {
        if (item == null) {
            return;
        }
        while (true) {
            int current = size.get();
            if (current >= maxSize) {
                if (onDiscard != null) {
                    onDiscard.accept(item);
                }
                return;
            }
            if (size.compareAndSet(current, current + 1)) {
                stripes[stripeIndex()].offer(item);
                return;
            }
        }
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
