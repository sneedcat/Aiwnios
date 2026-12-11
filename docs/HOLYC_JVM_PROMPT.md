# Submit one command to the original HolyC prompt on the JVM

The bounded JVM prompt runs the original `CmdLinePmt`, `ExeCmdLine` and
`LexStmt2Bin` guest routines. The ordinary HolyC lexer requests terminal
input; `CmdLinePmt` prints its original `>` and pads the submitted line for
lexer lookahead. `LexStmt2Bin` invokes the actual statement parser and
appends the CIR return. At the native `COCCompile` boundary, the JVM host
lowers that **live CIR** to AIR, defines a new class, and publishes one
managed callable token. The guest `ExeCmdLine` invokes the token, updates
`Fs->answer`, its type and timing, then retires the token. No Java source
wrapper, second parser, precomputed input program or native compiler runs
at prompt time.

```sh
python3 tests/backend/jvm/prompt/probe.py /path/to/aiwnios /path/to/boot \
    --jdk "$JAVA_HOME" --output /tmp/holyc-prompt
printf '21*2+9;\n' |
    "$JAVA_HOME/bin/java" -Xverify:all --illegal-native-access=deny \
    -cp /tmp/holyc-prompt aiwnios.runtime.PromptOracle
```

The JVM signals readiness by printing the real guest prompt **before** the
test sends the command. Eleven fresh statements match a native offline
`ExePutS2` oracle, and the JVM verifies the task answer fields. The
verification JVM has an empty PATH, no HCRT image, no native access and
no compiler executable. The native compiler is used only while preparing
the existing HolyC bootstrap methods and running the offline oracle.

The host API is `PromptHost.runPrompt(GuestEnvironment)`, called with
a live `Fs` task in the current data heap and the environment's terminal I/O
scope already entered. It binds `CmdLineGetStr`, `PutS` and the monotonic
clock using the Java program linker. The returned record is an observation
of the real guest task state, not the command evaluator.

This is a bounded **single signed-word statement** session, not a fully
ported HolyC shell. It stops on the next prompt boundary; the original
`UserTaskCont` loop's exception handlers, recovery, general I/O formatting,
working-directory decoration, command definitions, persistent prompt symbols
and unsupported CIR operations are outside the profile. Bootstrap memory
still uses the existing trusted Unsafe guest path.
