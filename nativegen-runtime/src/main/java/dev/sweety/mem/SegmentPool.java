package dev.sweety.mem;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;

/**
 * Self-contained thread-local pool of reusable off-heap {@link MemorySegment}s
 * backed by {@link Arena#ofAuto()}, keeping nativegen-runtime independent of sweety.
 */
public final class SegmentPool {
    private final int defaultSize;
    private final int maxPerThread;
    private final ThreadLocal<ArrayDeque<MemorySegment>> local = ThreadLocal.withInitial(ArrayDeque::new);

    public SegmentPool(int defaultSize, int maxPerThread) {
        this.defaultSize = Math.max(1, defaultSize);
        this.maxPerThread = Math.max(1, maxPerThread);
    }

    public Lease acquire() {
        return acquire(defaultSize);
    }

    public Lease acquire(int minSize) {
        int needed = Math.max(1, minSize);
        ArrayDeque<MemorySegment> q = local.get();
        MemorySegment seg = q.pollFirst();
        if (seg == null || seg.byteSize() < needed) {
            seg = Arena.ofAuto().allocate(needed, 64);
        }
        return new Lease(this, seg);
    }

    private void release(MemorySegment seg) {
        ArrayDeque<MemorySegment> q = local.get();
        if (q.size() < maxPerThread) {
            q.addFirst(seg);
        }
    }

    public static final class Lease implements AutoCloseable {
        private final SegmentPool owner;
        private final MemorySegment segment;
        private boolean released;

        private Lease(SegmentPool owner, MemorySegment segment) {
            this.owner = owner;
            this.segment = segment;
        }

        public MemorySegment segment() {
            return segment;
        }

        public int capacity() {
            return (int) segment.byteSize();
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                owner.release(segment);
            }
        }
    }
}
