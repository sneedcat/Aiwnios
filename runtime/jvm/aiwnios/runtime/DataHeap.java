package aiwnios.runtime;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashMap;
import java.util.Map;

/**
 * Thread-confined data-allocation host for trusted Aiwnios bytecode. Models
 * ordinary 64-bit CMemUnused blocks without the native allocator's page or
 * arena machinery. Heap pointers must belong to this explicit host context.
 */
public final class DataHeap implements AutoCloseable {
    private static final long HEADER = 56, ALIGNED_HEADER = 64;
    private static final long SIZE = 48, HEAP = 16;
    private static final long CTRL_BYTES = 1096, CTRL_SIGNATURE = 8, CTRL_USED = 32;
    private static final long SMALL_TOTAL = 1024;
    private static final ThreadLocal<Scope> current = new ThreadLocal<>();
    private final Arena controls;
    private final Map<Long, Heap> heaps = new HashMap<>();
    private final Map<Long, Block> blocks = new HashMap<>();
    private final Thread owner = Thread.currentThread();
    private final long limit;
    private long committed;
    private int scopes;
    private boolean closed;

    private static final class Heap {
        final MemorySegment control;
        long used;

        Heap(MemorySegment control) { this.control = control; }

        void account(long difference) {
            used += difference;
            control.set(ValueLayout.JAVA_LONG, CTRL_USED, used);
        }
    }

    private record Block(Arena arena, Heap heap, long total) {}

    /** Bound live allocation memory, including alignment and heap handles. */
    public DataHeap(long maxBytes) {
        if (maxBytes < CTRL_BYTES) throw new IllegalArgumentException("Data-heap budget is too small");
        controls = Arena.ofConfined();
        limit = maxBytes;
    }

    /** Create and register an Aiwnios data-heap handle in this context. */
    public long registerHeap() {
        checkOpen();
        if (limit - committed < CTRL_BYTES) throw new IllegalStateException("Data-heap budget exhausted");
        MemorySegment control = controls.allocate(CTRL_BYTES, 16);
        control.set(ValueLayout.JAVA_INT, CTRL_SIGNATURE, 'H');
        heaps.put(control.address(), new Heap(control));
        committed += CTRL_BYTES;
        return control.address();
    }

    /** Establish the registered heap that native t=0 would get from Fs. */
    public Scope enter(long defaultHeap) {
        checkOpen();
        if (!heaps.containsKey(defaultHeap)) throw new IllegalArgumentException("Unregistered default data heap");
        Scope scope = new Scope(this, defaultHeap, current.get());
        current.set(scope);
        ++scopes;
        return scope;
    }

    private void checkOpen() {
        if (Thread.currentThread() != owner || closed)
            throw new IllegalStateException("Inactive or wrong-thread Aiwnios data heap");
    }

    public static final class Scope implements AutoCloseable {
        private final DataHeap owner;
        private final long defaultHeap;
        private final Scope previous;

        private Scope(DataHeap owner, long defaultHeap, Scope previous) {
            this.owner = owner;
            this.defaultHeap = defaultHeap;
            this.previous = previous;
        }

        @Override public void close() {
            if (current.get() != this) throw new IllegalStateException("Data-heap scopes must close in reverse order");
            if (previous == null) current.remove();
            else current.set(previous);
            --owner.scopes;
        }
    }

    private static Scope active() {
        Scope scope = current.get();
        if (scope == null) throw new IllegalStateException("No active Aiwnios data heap");
        return scope;
    }

    private long allocate(long bytes, long handle) {
        Heap heap = heaps.get(handle);
        if (heap == null) throw new IllegalArgumentException("Unregistered Aiwnios data heap");
        if (bytes < 0) throw new IllegalArgumentException("Negative Aiwnios allocation size");
        if (bytes > Long.MAX_VALUE - ALIGNED_HEADER) return 0;
        long total = bytes + HEADER;
        if (total <= SMALL_TOTAL) total = Long.highestOneBit(total - 1) << 1;
        long reserved = total + ALIGNED_HEADER - HEADER;
        if (reserved > limit - committed) return 0;

        Arena arena = Arena.ofConfined();
        long ptr = 0;
        try {
            // FFM freshly initializes the storage to zero. CAlloc requires
            // exactly the requested span be zero; MAlloc and tail bytes are
            // unspecified. Keep the payload 16-byte aligned, prefix contiguous.
            MemorySegment raw = arena.allocate(reserved, 16);
            MemorySegment header = raw.asSlice(ALIGNED_HEADER - HEADER, HEADER);
            header.set(ValueLayout.JAVA_LONG, HEAP, handle);
            header.set(ValueLayout.JAVA_LONG, SIZE, total);
            ptr = raw.address() + ALIGNED_HEADER;
            blocks.put(ptr, new Block(arena, heap, total));
            heap.account(total);
            committed += reserved;
            return ptr;
        } catch (OutOfMemoryError e) {
            if (ptr != 0) blocks.remove(ptr);
            arena.close();
            return 0;
        }
    }

    public static long malloc(long bytes, long handle) {
        if (bytes == 0) return 0;
        Scope scope = active();
        return scope.owner.allocate(bytes, handle == 0 ? scope.defaultHeap : handle);
    }

    public static long calloc(long bytes, long handle) {
        return malloc(bytes, handle); // MemorySegment allocations are zeroed.
    }

    private Block lookup(long ptr) {
        Block block = blocks.get(ptr);
        if (block == null) throw new IllegalArgumentException("Not a live allocation base in this Aiwnios data heap");
        return block;
    }

    public static long msize(long ptr) {
        return ptr == 0 ? 0 : active().owner.lookup(ptr).total - HEADER;
    }

    /** Native Free returns no value; zero is the ignored JVM long carrier. */
    public static long free(long ptr) {
        if (ptr == 0) return 0;
        DataHeap owner = active().owner;
        Block block = owner.lookup(ptr);
        block.arena.close();
        owner.blocks.remove(ptr);
        block.heap.account(-block.total);
        owner.committed -= block.total + ALIGNED_HEADER - HEADER;
        return 0;
    }

    /** Release all live data blocks, then all registered control handles. */
    @Override public void close() {
        checkOpen();
        if (scopes != 0) throw new IllegalStateException("Close active data-heap scopes first");
        for (Block block : blocks.values()) block.arena.close();
        controls.close();
        blocks.clear();
        heaps.clear();
        closed = true;
    }
}
