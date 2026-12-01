package dev.sweety.mem;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Reusable off-heap memory segment pool.
 */
public final class SegmentPool {
    private final int defaultSize;
    private final ThreadLocal<Deque<MemorySegment>> pool = ThreadLocal.withInitial(ArrayDeque::new);

    public SegmentPool(int defaultSize, int maxPerThread) {
        this.defaultSize = defaultSize;
    }

    public Lease acquire() {
        return acquire(defaultSize);
    }

    public Lease acquire(int minSize) {
        Deque<MemorySegment> deque = pool.get();
        MemorySegment seg = deque.poll();
        if (seg == null || seg.byteSize() < minSize) {
            seg = Arena.ofAuto().allocate(minSize);
        }
        return new Lease(seg, pool);
    }

    public static final class Lease implements AutoCloseable {
        private final MemorySegment segment;
        private final ThreadLocal<Deque<MemorySegment>> owner;

        private Lease(MemorySegment segment, ThreadLocal<Deque<MemorySegment>> owner) {
            this.segment = segment;
            this.owner = owner;
        }

        public MemorySegment segment() {
            return segment;
        }

        public long capacity() {
            return segment.byteSize();
        }

        @Override
        public void close() {
            owner.get().offer(segment);
        }
    }
}
