package aiwnios.runtime;

import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

public final class SharedHeapOracle {
    private static void same(long have, long want) {
        if (have != want) throw new AssertionError(have + " != " + want);
    }

    private static void rejected(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Unexpected success");
        } catch (IllegalStateException expected) {}
    }

    private static void localFrames(DataHeap heap,long handle) throws Exception {
        try (var scope = heap.enter(handle)) {
            long outer=DataHeap.enterFrame(64);
            try {
                var cell=heap.allocation(outer);
                cell.set(ValueLayout.JAVA_LONG,0,51);
                if(!heap.containsRange(outer+56,8) || heap.containsRange(outer+57,8))
                    throw new AssertionError("Wrong frame extent");
                try {
                    DataHeap.free(outer);
                    throw new AssertionError("Guest Free accepted a local frame");
                } catch(IllegalArgumentException expected) {}
                try {
                    heap.bindTask(outer,handle);
                    throw new AssertionError("Guest task bound to local frame");
                } catch(IllegalArgumentException expected) {}
                long inner=DataHeap.enterFrame(24);
                var view=heap.allocationTail(inner+8);
                try {
                    try {
                        throw new ArithmeticException();
                    } finally {
                        DataHeap.leaveFrame(inner);
                    }
                } catch(ArithmeticException expected) {}
                if(view.scope().isAlive() || heap.containsRange(inner,1))
                    throw new AssertionError("Frame survived an exceptional return");
                AtomicReference<Throwable> error=new AtomicReference<>();
                Thread.ofVirtual().start(()->{
                    try(var peer=heap.enter(handle)) {
                        if(heap.containsRange(outer,8) || heap.allocationTail(outer)!=null)
                            throw new AssertionError("Peer borrowed a private frame");
                    } catch(Throwable t) { error.set(t); }
                }).join();
                if(error.get()!=null) throw new AssertionError(error.get());
                same(cell.get(ValueLayout.JAVA_LONG,0),51);
            } finally { DataHeap.leaveFrame(outer); }
            if(heap.containsRange(outer,1))
                throw new AssertionError("Released frame remained cached");
            same(heap.control(handle).get(ValueLayout.JAVA_LONG,32),0);
        }
    }

    public static void main(String[] args) throws Exception {
        try (var confined = new DataHeap(8192)) {
            long handle = confined.registerHeap();
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread.ofVirtual().start(() -> {
                try { rejected(() -> confined.enter(handle)); }
                catch (Throwable t) { error.set(t); }
            }).join();
            if (error.get() != null) throw new AssertionError(error.get());
        }

        try (var shared = DataHeap.shared(1 << 20)) {
            long parent = shared.registerHeap();
            long child = shared.registerHeap();
            localFrames(shared, parent);
            long task, payload;
            try (var scope = shared.enter(parent)) {
                task = DataHeap.calloc(64, 0);
                payload = DataHeap.calloc(8, 0);
                shared.allocation(task).set(ValueLayout.JAVA_LONG, 40, child);
            }
            try (var binding = shared.bindTask(task, child)) {
                AtomicReference<Throwable> error = new AtomicReference<>();
                var entered = new CountDownLatch(1);
                var resume = new CountDownLatch(1);
                var workers = new ArrayList<Thread>();
                for (int n = 0; n < 8; n++) {
                    final int worker = n;
                    workers.add(Thread.ofVirtual().start(() -> {
                        try (var scope = shared.enterTask(task)) {
                            if (worker == 0) {
                                rejected(shared::close);
                                shared.allocation(payload).set(ValueLayout.JAVA_LONG, 0, 0x1234);
                                entered.countDown();
                                resume.await();
                            }
                            for (int i = 0; i < 200; i++) {
                                long ptr = DataHeap.calloc(16, 0);
                                if (ptr == 0) throw new AssertionError("Allocator exhausted");
                                same(DataHeap.msize(ptr), 72);
                                shared.allocation(ptr).set(ValueLayout.JAVA_LONG, 0, worker);
                                same(shared.allocationTail(ptr + 8).byteSize(), 8);
                                DataHeap.free(ptr);
                            }
                        } catch (Throwable t) {
                            error.compareAndSet(null, t);
                            entered.countDown();
                        }
                    }));
                }
                entered.await();
                try {
                    if (error.get() == null) {
                        rejected(shared::close);
                        same(shared.allocation(payload).get(ValueLayout.JAVA_LONG, 0), 0x1234);
                    }
                } finally {
                    resume.countDown();
                }
                for (var worker : workers) worker.join();
                if (error.get() != null) throw new AssertionError(error.get());
                same(shared.control(child).get(ValueLayout.JAVA_LONG, 32), 0);
            }
            try (var scope = shared.enter(parent)) {
                DataHeap.free(payload);
                DataHeap.free(task);
            }
        }
        try (var owner = DataHeap.shared(8192)) {
            long parent = owner.registerHeap();
            long child = owner.registerHeap();
            long task;
            long childAllocation;
            var control = owner.control(child);
            try (var main = owner.enter(parent)) {
                task = DataHeap.calloc(64, 0);
                owner.allocation(task).set(ValueLayout.JAVA_LONG, 40, child);
                try (var binding = owner.bindTask(task, child)) {
                    rejected(() -> owner.retireHeap(child));
                    rejected(() -> owner.retireHeap(parent));
                    try (var scope = owner.enterTask(task)) {
                        childAllocation = DataHeap.calloc(4096, 0);
                        same(DataHeap.msize(childAllocation), 4096);
                        same(owner.allocationTail(childAllocation+1).byteSize(),4095);
                        rejected(() -> owner.retireHeap(child));
                    }
                }
                owner.retireHeap(child);
                if(owner.containsRange(childAllocation,1)) throw new AssertionError("Retired cache entry");
                if (control.scope().isAlive()) throw new AssertionError("Retired heap control remains alive");
                same(DataHeap.msize(task), 72);
                try {
                    DataHeap.msize(childAllocation);
                    throw new AssertionError("Child allocation survived retirement");
                } catch (IllegalArgumentException expected) {}
                same(owner.allocation(task).byteSize(), 64);
                long returnedBudget = DataHeap.calloc(4096, 0);
                if (returnedBudget == 0) throw new AssertionError("Heap budget was not reclaimed");
                DataHeap.free(returnedBudget);
                DataHeap.free(task);
            }
            owner.retireHeap(parent);
        }
        System.out.println("Shared JVM heap: 1,600 allocations, eight virtual threads, ownership, retirement and close checks passed");
    }
}
