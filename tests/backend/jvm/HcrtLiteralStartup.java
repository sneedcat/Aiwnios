import air.runtime.NativeMemory;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class HcrtLiteralStartup {
    private static final int CANARY = 0x7d, PAD = 8;
    private static final boolean LE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private record Table(int bytes, int start) {}
    private record Write(String name, int at, int width, long bits) {}

    private static void runTables(Path manifest) throws Exception {
        Map<String,Table> tables = new HashMap<>();
        List<Write> writes = new ArrayList<>();
        int imageSize = PAD;
        for (String line : Files.readAllLines(manifest)) {
            String[] fields = line.split(" ", -1);
            if (fields.length != 6) throw new IllegalArgumentException("Invalid manifest row");
            int offset = Integer.parseInt(fields[2]), width = Integer.parseInt(fields[3]);
            long bits = Long.parseUnsignedLong(fields[4], 16);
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
            writes.add(new Write(fields[0], table.start() + offset, width, bits));
        }
        byte[] expected = new byte[imageSize];
        Arrays.fill(expected, (byte) CANARY);
        long storage = NativeMemory.allocate(imageSize);
        try {
            long cell = NativeMemory.allocate(8);
            try {
                for (int i = 0; i < imageSize; ++i) NativeMemory.store(storage+i, CANARY, 1);
                for (Write write : writes) {
                    long target = storage + write.at();
                    NativeMemory.store(cell, target, 8);
                    Class.forName(write.name()).getMethod("run", long.class).invoke(null, cell);
                    for (int i = 0; i < write.width(); ++i) {
                        int shift = 8 * (LE ? i : write.width()-1-i);
                        expected[write.at()+i] = (byte) (write.bits() >>> shift);
                    }
                    // Verify every table byte and every intervening canary after every write.
                    for (int i = 0; i < imageSize; ++i)
                        if (NativeMemory.load(storage+i, 1) != Byte.toUnsignedInt(expected[i]))
                            throw new AssertionError(write.name() + " touched unexpected byte " + i);
                    if (NativeMemory.load(cell, 8) != target)
                        throw new AssertionError("Initializer overwrote its relocation cell");
                }
            } finally { NativeMemory.free(cell); }
        } finally { NativeMemory.free(storage); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 15) throw new IllegalArgumentException("Need 14 startup entries and table manifest");
        Path manifest = Path.of(args[14]);
        HcrtHeapStartup.run(Arrays.copyOf(args, 14), () -> runTables(manifest));
        int n = Files.readAllLines(manifest).size();
        System.out.printf("JVM HCRT initializers: %d/%d; %d date/charset writes matched source with byte canaries%n",
                14+n, 14+n, n);
    }
}
