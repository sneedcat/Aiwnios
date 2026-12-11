package aiwnios.runtime;

import java.nio.file.Files;
import java.nio.file.Path;

/** Standalone command-line entry for the bounded, trusted-source compiler. */
public final class HolyCJvmCli {
    private static final String USAGE = """
        Usage: java -jar AiwniosJvmCompiler.jar --list source.HC
           or: java -jar AiwniosJvmCompiler.jar --run source.HC function [I64 ...]
        """;

    public static void main(String[] args) throws Throwable {
        if(args.length==1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(USAGE);
            return;
        }
        try {
            boolean list=args.length==2 && "--list".equals(args[0]);
            boolean run=args.length>=3 && "--run".equals(args[0]);
            if(!list && !run) throw new IllegalArgumentException(USAGE.strip());
            long[] input=new long[run?args.length-3:0];
            for(int i=0;i<input.length;i++) input[i]=Long.parseLong(args[i+3]);
            byte[] source;
            try(var in=Files.newInputStream(Path.of(args[1]))) { source=in.readNBytes(4097); }
            var module=LoopHost.compile(source);
            if(list) {
                for(var f:module.exports()) System.out.printf("%s/%d%n",f.name(),f.arity());
            } else {
                System.out.println(module.invoke(args[2],input));
            }
        } catch(IllegalArgumentException | java.io.IOException | UnsupportedOperationException failure) {
            System.err.println(failure.getMessage());
            System.exit(2);
        }
    }
}
