package aiwnios.runtime;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cooperative single-CPU scheduler for trusted, managed HolyC task entries.
 * Each entry retains its own Java stack. Yield is an ordinary imported call;
 * the AIR emitter needs no stack copying or resumable-method transformation.
 * This bounded runner schedules a fixed runnable list in round-robin order,
 * without timers, native context switching, or an OS task-exit handler.
 */
public final class GuestScheduler {
    private static final MethodType SIGNATURE = MethodType.methodType(void.class, long.class);
    private static final ThreadLocal<Worker> ACTIVE = new ThreadLocal<>();
    private record Worker(GuestScheduler scheduler, int index) {}
    private static final class Cancelled extends RuntimeException {
        Cancelled() { super("Another guest task failed", null, false, false); }
    }

    /** The task and all raw pointers it uses must stay live until run returns. */
    public record Entry(long task, MethodHandle body, long argument) {
        public Entry {
            if (task == 0 || !SIGNATURE.equals(Objects.requireNonNull(body).type()))
                throw new IllegalArgumentException("Expected a live task and a (long)void entry");
        }
    }

    private final DataHeap owner;
    private final long fsOffset, gsOffset, cpu;
    private final List<Entry> tasks;
    private final Thread[] threads;
    private final boolean[] done;
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    // turn is a predicate protected by lock, not a notification token.
    private int turn = -1;
    private Throwable failure;

    private GuestScheduler(DataHeap owner, long fsOffset, long gsOffset, long cpu, List<Entry> entries) {
        this.owner = Objects.requireNonNull(owner);
        this.fsOffset = fsOffset;
        this.gsOffset = gsOffset;
        this.cpu = cpu;
        tasks = List.copyOf(entries);
        var ids = new HashSet<Long>();
        for (var entry : tasks)
            if (!ids.add(entry.task)) throw new IllegalArgumentException("Duplicate scheduled task");
        threads = new Thread[tasks.size()];
        done = new boolean[tasks.size()];
    }

    /**
     * Run and join all tasks; an uncaught failure cancels the rest at the
     * scheduling boundary and is rethrown after their scopes have unwound.
     * Use DataHeap.shared and do not access guest objects concurrently.
     */
    public static void run(DataHeap owner, long fsOffset, long gsOffset, long cpu,
                           List<Entry> entries) throws Throwable {
        new GuestScheduler(owner, fsOffset, gsOffset, cpu, entries).runAll();
    }

    /** JVM import for HolyC U0 Yield(). A solitary runnable task continues. */
    public static void yieldTask() {
        var worker = ACTIVE.get();
        if (worker == null) throw new IllegalStateException("Yield outside a scheduled guest task");
        worker.scheduler.handoff(worker.index);
    }

    private void start() {
        lock.lock();
        int i = 0;
        try {
            for (; i < threads.length; ++i) {
                final int index = i;
                threads[i] = Thread.ofVirtual().name("HolyC-" + i).start(() -> worker(index));
            }
        } catch (Throwable t) {
            failure = t;
            for (int j = i; j < done.length; j++) done[j] = true;
        } finally {
            turn = i == 0 ? -1 : 0;
            changed.signalAll();
            lock.unlock();
        }
    }

    private void runAll() throws Throwable {
        start();
        boolean interrupted = false;
        try {
            for (var thread : threads) {
                if (thread == null) break;
                for (;;) {
                    try { thread.join(); break; }
                    catch (InterruptedException e) { interrupted = true; }
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
        if (failure != null) throw failure;
    }

    // Only the owner of the announced turn may enter, execute or unwind guest
    // code. Spurious wakeups and thread interrupts are not scheduling events.
    private void awaitTurn(int index) {
        while (turn != index) changed.awaitUninterruptibly();
        if (failure != null) throw new Cancelled();
    }

    private void advance(int index) {
        int next = index;
        do {
            next = (next + 1) % done.length;
            if (!done[next]) { turn = next; changed.signalAll(); return; }
        } while (next != index);
        turn = -1;
    }

    private void handoff(int index) {
        lock.lock();
        try {
            if (failure != null) throw new Cancelled();
            advance(index);
            awaitTurn(index);
        } finally { lock.unlock(); }
    }

    private void worker(int index) {
        Throwable error = null;
        try {
            lock.lock();
            try { awaitTurn(index); }
            finally { lock.unlock(); }
            var entry = tasks.get(index);
            ACTIVE.set(new Worker(this, index));
            try (var scope = owner.enterTask(entry.task)) {
                TaskDispatch.run(owner, fsOffset, entry.task, gsOffset, cpu, entry.body, entry.argument);
            } finally { ACTIVE.remove(); }
        } catch (Throwable t) {
            error = t;
        } finally {
            lock.lock();
            try {
                if (failure == null && error != null) failure = error;
                done[index] = true;
                advance(index);
            } finally { lock.unlock(); }
        }
    }
}
