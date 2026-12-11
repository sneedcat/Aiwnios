package aiwnios.runtime;

import air.runtime.NativeMemory;
import air.runtime.TaskContext;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** One Java-host scheduling turn for the first real child of initialized Adam.
 * Semantic pieces from HolyC remain guest bytecode. No native PC or stack is
 * restored by the JVM host. */
public final class HcrtSecondScheduler {
    private static final long FS = 0xf0, GS = 0xf8;
    private static final int OBSERVATIONS = 9;
    private final HcrtTaskRuntime runtime;
    private final Class<?> guest;
    private final MethodHandle entry;
    private final long adam, cpu;
    private final MethodHandle live;
    private final long liveNonce;

    private HcrtSecondScheduler(HcrtTaskRuntime runtime, MethodHandle live, long liveNonce)
            throws ReflectiveOperationException {
        this.runtime = runtime;
        this.live = live;
        this.liveNonce = liveNonce;
        guest = runtime.guest();
        adam = runtime.bootTask();
        cpu = TaskContext.load(1, GS);
        entry = MethodHandles.publicLookup().findStatic(guest, "SecondTask",
                MethodType.methodType(void.class, long.class));
    }

    public static void verify(HcrtTaskRuntime runtime, MethodHandle live, long liveNonce) throws Exception {
        try {
            new HcrtSecondScheduler(runtime, live, liveNonce).run();
        } catch (Exception e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Second task did not complete", t);
        }
    }

    private long inspect(long task, long field) throws ReflectiveOperationException {
        return (long)guest.getMethod("ScheduleInspect", long.class, long.class).invoke(null, task, field);
    }

    private void run() throws Throwable {
        same(TaskContext.load(0, FS), adam);
        same(inspect(adam, 0), adam);
        same(inspect(adam, 1), adam);
        long childSentinel = inspect(adam, 3);
        same(inspect(adam, 4), childSentinel);
        long parentHash = inspect(adam, 8), parentHeap = inspect(adam, 7);
        long sizeofTask = (long)guest.getMethod("Layout", long.class).invoke(null, 0L);
        long output = DataHeap.calloc(OBSERVATIONS*8L, adam);
        long child = DataHeap.calloc(sizeofTask, adam);
        if (child == 0 || output == 0 || child == adam) {
            if (child != adam) DataHeap.free(child);
            DataHeap.free(output);
            throw new AssertionError("Host could not allocate child");
        }
        try {
            guest.getMethod("SchedulePrepare", long.class, long.class, long.class, long.class)
                    .invoke(null, child, adam, cpu, output);
            long childStack;
            try (var state = runtime.initializeChild(child, 0)) {
                long fields = (long)guest.getMethod("TaskInspect", long.class).invoke(null, child);
                same(fields, (long)guest.getMethod("ExpectedCount").invoke(null));
                long childHeap = inspect(child, 7);
                childStack = inspect(child, 10);
                if (childHeap == parentHeap || childHeap == 0 || childStack == 0)
                    throw new AssertionError("Child lacks its own heap or stack");
                guest.getMethod("ScheduleLink", long.class, long.class).invoke(null, child, adam);
                long flagsOff = (long)guest.getMethod("Layout", long.class).invoke(null, 7L);
                long parentFlags = NativeMemory.load(adam+flagsOff, 4);
                boolean linkedChild = false, linkedRunQueue = false;
                try {
                    // Spawn holds an outer BreakLock across both queue inserts.
                    long lock = (long)guest.getMethod("BreakLock", long.class).invoke(null, adam);
                    try {
                        guest.getMethod("TaskQueInsChild", long.class).invoke(null, child);
                        linkedChild = true;
                        guest.getMethod("TaskQueIns", long.class, long.class).invoke(null, child, adam);
                        linkedRunQueue = true;
                    } finally {
                        if (lock != 0) HcrtTaskRuntime.breakUnlock(adam);
                    }
                    same(NativeMemory.load(adam+flagsOff, 4), parentFlags);
                    same(inspect(adam, 0), child);
                    same(inspect(adam, 1), child);
                    same(inspect(adam, 3), child);
                    same(inspect(adam, 4), child);
                    same(inspect(child, 0), adam);
                    same(inspect(child, 1), adam);
                    same(inspect(child, 2), adam);
                    same(inspect(child, 5), childSentinel);
                    same(inspect(child, 6), childSentinel);
                    same(inspect(child, 9), parentHash);
                    same(inspect(child, 12), cpu);
                    same(NativeMemory.load(output, 8), 0);
                    // Choose actual guest run-queue head and schedule its
                    // real compiled function on the same host thread.
                    long selected = inspect(adam, 0);
                    same(selected, child);
                    TaskDispatch.run(runtime.data(), FS, selected, GS, cpu, entry, output);
                    verifyRejectedOrThrowingTurn(selected);
                    if (live != null) verifyLiveEntry(selected, output);
                    same(TaskContext.load(0, FS), adam);
                    same(TaskContext.load(1, GS), cpu);
                    same(NativeMemory.load(output, 8), 1);
                    same(NativeMemory.load(output+8, 8), child);
                    same(NativeMemory.load(output+16, 8), cpu);
                    same(NativeMemory.load(output+24, 8), adam);
                    same(NativeMemory.load(output+32, 8), parentHash);
                    same(NativeMemory.load(output+40, 8), childHeap);
                    same(NativeMemory.load(output+48, 8), 72);
                    same(NativeMemory.load(output+56, 8), 1);
                    same(NativeMemory.load(output+64, 8), 0);
                    System.out.println("task-second 1 1 1 1 1 1 1 0 72");
                } finally {
                    if (linkedRunQueue) guest.getMethod("TaskQueRem", long.class).invoke(null, child);
                    if (linkedChild) guest.getMethod("ScheduleRemoveChild", long.class).invoke(null, child);
                }
                same(inspect(adam, 0), adam);
                same(inspect(adam, 1), adam);
                same(inspect(adam, 3), childSentinel);
                same(inspect(adam, 4), childSentinel);
                same(NativeMemory.load(adam+flagsOff, 4), parentFlags);
                System.out.printf("Second HolyC task ran exactly once: %d TaskInit checks, child heap, Adam links restored%n", fields);
            }
            try {
                DataHeap.msize(childStack);
                throw new AssertionError("Finished child stack allocation was not reclaimed");
            } catch (IllegalArgumentException expected) {}
        } finally {
            // The child-owned heap was retired after guest unlinking.
            // These two allocations belong to Adam's heap.
            DataHeap.free(output);
            DataHeap.free(child);
        }
    }

    private static void verifyLiveResult(long expected, long value) {
        same(value, expected);
    }

    private void verifyLiveEntry(long child, long argument) throws Throwable {
        MethodHandle expect = MethodHandles.lookup().findStatic(HcrtSecondScheduler.class,
                "verifyLiveResult", MethodType.methodType(void.class, long.class, long.class));
        MethodHandle check = MethodHandles.insertArguments(expect, 0, child ^ argument ^ liveNonce);
        TaskDispatch.run(runtime.data(), FS, child, GS, cpu,
                         MethodHandles.filterReturnValue(live, check), argument);
        System.out.println("live-child: the second task ran code compiled after JVM startup");
    }

    private static final IllegalStateException STOP = new IllegalStateException("test stop");

    private static void throwInTask(long expectedTask) {
        same(TaskContext.load(0, FS), expectedTask);
        throw STOP;
    }

    private void verifyRejectedOrThrowingTurn(long selected) throws Throwable {
        MethodHandle stop = MethodHandles.lookup().findStatic(HcrtSecondScheduler.class,
                "throwInTask", MethodType.methodType(void.class, long.class));
        try {
            TaskDispatch.run(runtime.data(), FS, selected, GS, cpu, stop, selected);
            throw new AssertionError("Expected guest exception");
        } catch (IllegalStateException failure) {
            if (failure != STOP) throw failure;
        }
        try {
            TaskDispatch.run(runtime.data(), FS, 1, GS, cpu, stop, 1);
            throw new AssertionError("Unregistered task was dispatched");
        } catch (IllegalArgumentException expected) {}
    }

    private static void same(long got, long expected) {
        if (got != expected) throw new AssertionError(got + " != " + expected);
    }
}
