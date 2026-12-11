# JVM Aiwnios data heap prototype

This Aiwnios host component implements ordinary **data** allocations for
trusted generated JVM bytecode. AIR still owns bytecode generation and managed
call dispatch. The heap does not turn an arbitrary pointer into an allocation
or provide a native allocator for classfiles.

A JVM host creates a budgeted `aiwnios.runtime.DataHeap`, registers a heap
handle, and enters a scope assigning that handle as the current default.
`__MAlloc` and `__CAlloc` can be bound to `DataHeap.malloc` and
`DataHeap.calloc` with AIR's managed signature `JJ:J`. Bind `MSize` and
`Free` with `J:J`; the zero carrier from JVM `Free` is ignored. Zero handles
select the scoped default, corresponding to native `Fs->heap`; an explicit
nonzero handle must have been registered in the same Java host context. The
host integration must arrange any association with a task. Calls from another
thread or outside a live scope fail instead of guessing at native state.

The modeled 64-bit non-bounds-check layout has a 56-byte `CMemUnused`
header immediately before the returned base, including its registered heap
pointer at -40, caller locations at -32/-24, arena index 0 at -16, and total
block size at -8. The handle exposes the data-heap signature and live-use
counter at the applicable `CHeapCtrl` offsets. This is a layout subset, not
a fully initialized native CHeapCtrl. Requests of up to 968 bytes round their
header-inclusive size to a power of two; larger requests keep their exact
size. For example, an ordinary 3,126-byte request has `MSize=3126`. CAlloc's
requested bytes are zero. FFM also clears new storage for MAlloc and any
padding; native allocation does not promise these contents. Zero size
returns null, `Free(NULL)` is a no-op, `MSize(NULL)` is zero, and exhausting
the explicit byte budget returns null for allocation. The budget counts
control blocks, headers, alignment and live payload, not the JVM's own
bookkeeping overhead.

Only live base addresses owned by the active context are accepted by
`MSize` and `Free`; invalid or interior addresses are never dereferenced
by these routines. Scope closure restores the previous default; context
closure releases remaining allocations. Code heaps, native task-pointer
arguments, aligned aliases, native free/used queues, page statistics,
bounds-check-mode layout and thread migration are out of scope. An address
may be reused by an allocator after free. The registry does not make AIR's
raw loads and stores safe: generated code can still misuse stale addresses
or access memory outside a live block. Do not mix these pointers with
native Aiwnios allocators or run untrusted code.

The focused Linux x86-64 oracle compiles the actual `c/mem.c` and compares its
outputs with functions exported through the self-hosted HolyC tool. It
requires a JDK 22+ and an AIR tree with managed calls:

```sh
python3 tests/backend/jvm/test_data_heap.py ./aiwnios /path/to/boot /path/to/build
```

This checks 2,200 native-vs-JVM rows for size rounding, payload zeros, scoped
default and explicit heap selection, native header coordinates, cleanup and
invalid-pointer handling. The 3,126-byte fixture is a focused allocation
test, not evidence that the actual HCRT initializer ran.
