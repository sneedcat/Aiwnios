package aiwnios.runtime;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Cooperative single-CPU scheduler for trusted, managed HolyC task entries.
 * Each entry retains its own Java stack. Yield is an ordinary imported call;
 * the AIR emitter needs no stack copying or resumable-method transformation.
 * Runnable entries join a round-robin queue; parked entries are eligible
 * after their monotonic deadline. There is no preemption.
 */
public final class GuestScheduler {
    private static final MethodType SIGNATURE = MethodType.methodType(void.class, long.class);
    private static final ThreadLocal<Worker> ACTIVE = new ThreadLocal<>();
    private record Worker(GuestScheduler scheduler, Entry entry) {}
    private record Sleeper(Worker worker, long deadline, long order) {}
    // Signed subtraction orders nanoTime values within the supported window.
    private static final long NANOS_PER_MILLI = 1_000_000;
    private static final long MAX_SLEEP_MILLIS = Long.MAX_VALUE / 2 / NANOS_PER_MILLI;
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
    private final ArrayList<Thread> threads = new ArrayList<>();
    private final ArrayDeque<Worker> ready = new ArrayDeque<>();
    private final PriorityQueue<Sleeper> sleeping = new PriorityQueue<>((a,b) -> {
        int compare = Long.compare(a.deadline - b.deadline, 0);
        return compare == 0 ? Long.compare(a.order, b.order) : compare;
    });
    private long sleepOrder;
    private final HashSet<Long> live = new HashSet<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    // turn is a predicate protected by lock, not a notification token.
    private Worker turn;
    private Throwable failure;

    private GuestScheduler(DataHeap owner, long fsOffset, long gsOffset, long cpu) {
        this.owner = Objects.requireNonNull(owner);
        this.fsOffset = fsOffset;
        this.gsOffset = gsOffset;
        this.cpu = cpu;
    }

    /**
     * Run and join the roots and all tasks they spawn. An uncaught failure
     * cancels the rest at the scheduling boundary and is rethrown after their
     * scopes have unwound. Use DataHeap.shared and do not access guest objects
     * concurrently.
     */
    public static void run(DataHeap owner, long fsOffset, long gsOffset, long cpu,
                           List<Entry> roots) throws Throwable {
        new GuestScheduler(owner, fsOffset, gsOffset, cpu).runAll(List.copyOf(roots));
    }

    /** JVM import for HolyC U0 Yield(). A solitary runnable task continues. */
    public static void yieldTask() {
        var worker = active();
        worker.scheduler.handoff(worker);
    }

    /** Park the active guest instead of taking the cooperative CPU with it. */
    public static void sleepMillis(long milliseconds) {
        var worker = active();
        if (milliseconds <= 0) {
            worker.scheduler.handoff(worker);
            return;
        }
        if (milliseconds > MAX_SLEEP_MILLIS)
            throw new IllegalArgumentException("Guest sleep interval is too large");
        worker.scheduler.park(worker, milliseconds * NANOS_PER_MILLI);
    }

    /** Enqueue an initialized task on the current guest CPU, without yielding. */
    public static void spawn(Entry entry) {
        var worker = active();
        var scheduler = worker.scheduler;
        scheduler.lock.lock();
        try {
            if (scheduler.failure != null) throw new Cancelled();
            scheduler.launch(Objects.requireNonNull(entry));
        } finally { scheduler.lock.unlock(); }
    }

    private static Worker active() {
        var worker = ACTIVE.get();
        if (worker == null) throw new IllegalStateException("No active scheduled guest task");
        return worker;
    }

    // Only called under lock. A new task has no permit until selected by advance.
    private void launch(Entry entry) {
        if (!live.add(entry.task)) throw new IllegalArgumentException("Duplicate scheduled task");
        var worker = new Worker(this, entry);
        try {
            Thread thread = Thread.ofVirtual().name("HolyC-" + threads.size()).unstarted(() -> worker(worker));
            ready.addLast(worker);
            threads.add(thread);
            try {
                thread.start();
            } catch (Throwable t) {
                threads.removeLast();
                throw t;
            }
        } catch (Throwable t) {
            ready.removeLastOccurrence(worker);
            live.remove(entry.task);
            throw t;
        }
    }

    private void start(List<Entry> roots) {
        lock.lock();
        try {
            for (var entry : roots) launch(entry);
        } catch (Throwable t) {
            failure = t;
        } finally {
            advance();
            lock.unlock();
        }
    }

    private void runAll(List<Entry> roots) throws Throwable {
        start(roots);
        boolean interrupted = false;
        try {
            for (int i = 0;; i++) {
                Thread thread;
                lock.lock();
                try {
                    // Every task that could add another entry is joined now.
                    if (i == threads.size()) break;
                    thread = threads.get(i);
                } finally { lock.unlock(); }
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
    private void awaitTurn(Worker worker) {
        boolean interrupted = false;
        try {
            while (turn != worker) {
                if (turn != null || sleeping.isEmpty()) {
                    changed.awaitUninterruptibly();
                } else {
                    long remaining = sleeping.peek().deadline - System.nanoTime();
                    if (remaining <= 0) advance();
                    else try { changed.awaitNanos(remaining); }
                         catch (InterruptedException cleared) { interrupted = true; }
                }
            }
            if (failure != null) throw new Cancelled();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // Only called under lock. A failed worker releases all sleepers immediately
    // so each is chosen once to unwind, without running any more guest code.
    private void wakeReady() {
        long now = System.nanoTime();
        while (!sleeping.isEmpty() && (failure != null || sleeping.peek().deadline - now <= 0))
            ready.addLast(sleeping.poll().worker);
    }

    private void advance() {
        wakeReady();
        turn = ready.pollFirst();
        changed.signalAll();
    }

    private void handoff(Worker worker) {
        lock.lock();
        try {
            if (failure != null) throw new Cancelled();
            wakeReady();
            if (ready.isEmpty()) return;
            ready.addLast(worker);
            advance();
            awaitTurn(worker);
        } finally { lock.unlock(); }
    }

    private void park(Worker worker, long nanos) {
        lock.lock();
        try {
            if (failure != null) throw new Cancelled();
            sleeping.add(new Sleeper(worker, System.nanoTime() + nanos, sleepOrder++));
            advance();
            awaitTurn(worker);
        } finally { lock.unlock(); }
    }

    private void worker(Worker worker) {
        Throwable error = null;
        var entry = worker.entry;
        try {
            lock.lock();
            try { awaitTurn(worker); }
            finally { lock.unlock(); }
            ACTIVE.set(worker);
            try (var scope = owner.enterTask(entry.task)) {
                TaskDispatch.run(owner, fsOffset, entry.task, gsOffset, cpu, entry.body, entry.argument);
            } finally { ACTIVE.remove(); }
        } catch (Throwable t) {
            error = t;
        } finally {
            lock.lock();
            try {
                if (failure == null && error != null) failure = error;
                live.remove(entry.task);
                advance();
            } finally { lock.unlock(); }
        }
    }
}
