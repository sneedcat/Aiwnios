# The HolyC terminal session on the JVM

Run the optional terminal after the original HolyC `KMain`:

```sh
python3 tests/backend/jvm/probe.py --run /path/to/offline/aiwnios \
    --jdk "$JAVA_HOME" --heap --tables --strings --task-init \
    --compiler-tables --compiler-init --keyboard --mouse --kmain --prompt \
    --bundle /tmp/AiwniosJvmPrompt.jar
"$JAVA_HOME/bin/java" -Xverify:all --illegal-native-access=deny \
    -jar /tmp/AiwniosJvmPrompt.jar --prompt
```

At the prompt, enter `21*2+9;`, `1 + ;`, then `5*17;` on separate
lines. One session prints `51`, reports the compiler error without
exiting, then prints `85`. EOF closes the session; blank lines do not.

The generated `UserTaskCont` retains its HolyC loop, compiler queue,
`Lex`, `ExeCmdLine` and catch block. The offline JVM profile lowers
the native setjmp/longjmp *region* to a Java catch for typed compiler
diagnostics and re-enters the original guest catch. The interrupted
compiler context and any temporary callable are retired before the next
iteration. Unexpected host failures are not swallowed as source errors.

The original `CmdLinePmt` prints the answer and prompts for input. Its
ordinary lexer pads the line for lookahead; `LexStmt2Bin` invokes the
actual statement parser and appends the CIR return. At the native
`COCCompile` boundary, the JVM host lowers that **live CIR** to AIR,
defines a class, and publishes one managed callable token. The guest
`ExeCmdLine` invokes the token, updates `Fs->answer` and retires it.
The terminal is not a second parser or a Java command loop.

The host API is `PromptHost.runSession(GuestEnvironment)`. It requires
an entered terminal I/O scope and a live HolyC task with its initialized
compiler queue. `runPrompt` remains the single-command oracle entry.
The test submits each command after the running JVM has printed the
actual guest prompt. It also checks 11 statements against a native
`ExePutS2` oracle and stresses 256 recovery cycles in one JVM. Native
Aiwnios is used only for the offline cross-export and comparison; the
packaged session runs entirely in the JVM, without a native compiler.

This is still the signed-word compiler profile. It does not expose
persistent interactive definitions, arbitrary HCRT calls, DolDoc
editing/recovery, wider types or all CIR instructions. It uses isolated
compiler tables and the existing trusted guest memory path, not a
sandbox for untrusted HolyC. Full JVM lowering for arbitrary HolyC
`try/catch` is separate from the scoped `UserTaskCont` adapter.
