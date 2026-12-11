import air.runtime.NativeMemory;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

class HcrtLiteralStartup {
    private static final int CANARY = 0x7d, PAD = 8;
    private static final boolean LE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private record Table(int bytes, int start) {}
    private record Write(String name, int at, int width, long bits, byte[] blob) {}
    private record Blob(long base, byte[] guarded, int field) {}
    interface BlobOwner { long blob(byte[] bytes, int align); }

    interface Tail { void run() throws Exception; }
    interface AtTask { void run(Tail rest) throws Exception; }
    private static final String TASK = "#task-init";
    static void runTables(Path manifest, BlobOwner owner) throws Exception {
        runTables(manifest, owner, Tail::run);
    }
    static void runTables(Path manifest, BlobOwner owner, AtTask task) throws Exception {
        Map<String,Table> tables = new HashMap<>();
        List<Write> writes = new ArrayList<>();
        int imageSize = PAD;
        int split = -1;
        for (String line : Files.readAllLines(manifest)) {
            if (line.equals(TASK)) {
                if (split != -1) throw new IllegalArgumentException("Repeated task boundary");
                split = writes.size();
                continue;
            }
            String[] fields = line.split(" ", -1);
            if (fields.length != 6) throw new IllegalArgumentException("Invalid manifest row");
            int offset = Integer.parseInt(fields[2]), width = Integer.parseInt(fields[3]);
            byte[] blob = fields[4].startsWith("@") ? HexFormat.of().parseHex(fields[4].substring(1)) : null;
            if (blob != null && (owner == null || width != 8 || blob.length == 0 || blob[blob.length-1] != 0))
                throw new IllegalArgumentException("Invalid static data manifest row");
            long bits = blob == null ? Long.parseUnsignedLong(fields[4], 16) : 0;
            int bytes = Integer.parseInt(fields[5]);
            if ((width != 1 && width != 2 && width != 4 && width != 8) ||
                offset < 0 || bytes < width || offset > bytes - width)
                throw new IllegalArgumentException("Out-of-range startup literal");
            Table table = tables.get(fields[1]);
            if (table == null) {
                table = new Table(bytes, imageSize);
                tables.put(fields[1], table);
                imageSize = Math.addExact(imageSize, Math.addExact(bytes, PAD));
            } else if (bytes != table.bytes()) throw new IllegalArgumentException("Conflicting table sizes");
            writes.add(new Write(fields[0], table.start() + offset, width, bits, blob));
        }
        List<Blob> active = new ArrayList<>();
        byte[] expected = new byte[imageSize];
        Arrays.fill(expected, (byte) CANARY);
        long storage = NativeMemory.allocate(imageSize);
        try {
            long cell = NativeMemory.allocate(8);
            try {
                for (int i = 0; i < imageSize; ++i) NativeMemory.store(storage+i, CANARY, 1);
                // Both sets of writes share a single global image. The continuation
                // runs inside setTask while Fs, both heaps and the original task live.
                int boundary = split < 0 ? writes.size() : split;
                runWrites(writes.subList(0, boundary), storage, cell, expected, owner, active);
                boolean[] continued = {false};
                task.run(() -> {
                    if (continued[0]) throw new AssertionError("Startup continuation ran twice");
                    continued[0] = true;
                    runWrites(writes.subList(boundary, writes.size()), storage, cell, expected, owner, active);
                });
                if (!continued[0]) throw new AssertionError("Startup continuation was skipped");
                for (Blob blob : active)
                    if (NativeMemory.load(storage+blob.field(), 8) != blob.base()+PAD)
                        throw new AssertionError("Lost a static pointer after installing Fs");
            } finally { NativeMemory.free(cell); }
        } finally { NativeMemory.free(storage); }
    }

    private static void runWrites(List<Write> writes, long storage, long cell, byte[] expected,
                                  BlobOwner owner, List<Blob> active) throws Exception {
        for (Write write : writes) {
            long target = storage + write.at();
            NativeMemory.store(cell, target, 8);
            Class<?> init = Class.forName(write.name());
            long bits = write.bits();
            if (write.blob() == null) {
                init.getMethod("run", long.class).invoke(null, cell);
            } else {
                byte[] guarded = new byte[write.blob().length + 2 * PAD];
                Arrays.fill(guarded, (byte) CANARY);
                System.arraycopy(write.blob(), 0, guarded, PAD, write.blob().length);
                long base = owner.blob(guarded, 1);
                bits = base + PAD;
                init.getMethod("run", long.class, long.class).invoke(null, cell, bits);
                active.add(new Blob(base, guarded, write.at()));
            }
            for (int i = 0; i < write.width(); ++i) {
                int shift = 8 * (LE ? i : write.width()-1-i);
                expected[write.at()+i] = (byte) (bits >>> shift);
            }
            // Verify every table byte and every intervening canary after every write.
            for (int i = 0; i < expected.length; ++i)
                if (NativeMemory.load(storage+i, 1) != Byte.toUnsignedInt(expected[i]))
                    throw new AssertionError(write.name() + " touched unexpected byte " + i);
            // Read every escaped pointer after its initializer returned, and after
            // every later initializer, through the actual stored global value.
            for (Blob blob : active) {
                long pointer = NativeMemory.load(storage+blob.field(), 8);
                if (pointer != blob.base()+PAD)
                    throw new AssertionError("Static data pointer did not survive its initializer");
                for (int i = 0; i < blob.guarded().length; ++i)
                    if (NativeMemory.load(pointer-PAD+i, 1) != Byte.toUnsignedInt(blob.guarded()[i]))
                        throw new AssertionError("Changed static payload or guard byte " + i);
            }
            if (NativeMemory.load(cell, 8) != target)
                throw new AssertionError("Initializer overwrote its relocation cell");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 15) throw new IllegalArgumentException("Need 14 startup entries and table manifest");
        Path manifest = Path.of(args[14]);
        HcrtHeapStartup.run(Arrays.copyOf(args, 14), (bootCell, counts) -> runTables(manifest, null));
        report(manifest, 0);
    }

    static void report(Path manifest, int extra) throws Exception {
        var lines = Files.readAllLines(manifest);
        long blobs = lines.stream().filter(s -> s.contains(" @")).count();
        int n = (int)lines.stream().filter(s -> !s.equals(TASK)).count();
        System.out.printf("JVM HCRT initializers: %d/%d; %d scalar literal stores and %d persistent blob pointers matched source%n",
                14+n+extra, 14+n+extra, n-blobs, blobs);
    }
}
