package dev.sweety.mem;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.ref.Cleaner;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Self-contained bounded, lock-free pool of reusable off-heap {@link MemorySegment}s
 * backed by {@link Arena#ofAuto()}, safe for virtual threads and concurrent execution.
 * Includes Cleaner fallback to ensure lease cleanup on GC.
 */
public final class SegmentPool {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int STRIPE_COUNT = Math.max(1, Integer.highestOneBit(Runtime.getRuntime().availableProcessors()));
    private static final int STRIPE_MASK = STRIPE_COUNT - 1;

    private final int defaultSize;
    private final int maxCapacity;
    private final ConcurrentLinkedQueue<MemorySegment>[] stripes;
    private final AtomicInteger pooledCount = new AtomicInteger(0);

    @SuppressWarnings("unchecked")
    public SegmentPool(int defaultSize, int maxCapacity) {
        this.defaultSize = Math.max(1, defaultSize);
        this.maxCapacity = Math.max(1, maxCapacity);
        this.stripes = (ConcurrentLinkedQueue<MemorySegment>[]) new ConcurrentLinkedQueue<?>[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            this.stripes[i] = new ConcurrentLinkedQueue<>();
        }
    }

    private static int stripeIndex() {
        long tid = Thread.currentThread().threadId();
        return (int) (tid ^ (tid >>> 16)) & STRIPE_MASK;
    }

    public Lease acquire() {
        return acquire(defaultSize);
    }

    public Lease acquire(long minSize) {
        long needed = Math.max(1L, minSize);
        int start = stripeIndex();
        MemorySegment matched = null;

        // Try to find a segment that satisfies needed capacity
        for (int i = 0; i < STRIPE_COUNT; i++) {
            int idx = (start + i) & STRIPE_MASK;
            ConcurrentLinkedQueue<MemorySegment> q = stripes[idx];
            int qSize = q.size();
            for (int s = 0; s < qSize; s++) {
                MemorySegment seg = q.poll();
                if (seg == null) break;
                if (seg.byteSize() >= needed) {
                    matched = seg;
                    pooledCount.decrementAndGet();
                    break;
                } else {
                    // Put back segment into queue instead of discarding it unnecessarily
                    q.offer(seg);
                }
            }
            if (matched != null) break;
        }

        if (matched == null) {
            matched = Arena.ofAuto().allocate(needed, 64);
        }

        return new Lease(this, matched);
    }

    public Lease acquire(int minSize) {
        return acquire((long) minSize);
    }

    private void release(MemorySegment seg) {
        if (seg == null) return;
        while (true) {
            int count = pooledCount.get();
            if (count >= maxCapacity) {
                // Capacity exceeded, do not pool
                return;
            }
            if (pooledCount.compareAndSet(count, count + 1)) {
                stripes[stripeIndex()].offer(seg);
                return;
            }
        }
    }

    public static final class Lease implements AutoCloseable {
        private final SegmentPool owner;
        private final MemorySegment segment;
        private final Cleaner.Cleanable cleanable;
        private boolean released;

        private static final class State implements Runnable {
            private final SegmentPool owner;
            private final MemorySegment segment;

            State(SegmentPool owner, MemorySegment segment) {
                this.owner = owner;
                this.segment = segment;
            }

            @Override
            public void run() {
                owner.release(segment);
            }
        }

        private Lease(SegmentPool owner, MemorySegment segment) {
            this.owner = owner;
            this.segment = segment;
            this.cleanable = CLEANER.register(this, new State(owner, segment));
        }

        public MemorySegment segment() {
            return segment;
        }

        public long capacity() {
            return segment.byteSize();
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                cleanable.clean();
            }
        }
    }
}
