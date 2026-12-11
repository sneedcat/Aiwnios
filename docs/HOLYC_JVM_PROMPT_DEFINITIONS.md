# Definitions in a live HolyC JVM terminal

A terminal session can define a scalar function on one line and call it on
later lines. Each definition goes through the real HolyC type, function and
statement parsers. The live CIR becomes AIR and JVM bytecode. The original
`ExeCmdLine` and `UserTaskCont` still read commands and publish answers.

```holyc
I64 SquarePlus(I64 n){return n*n+3;}
SquarePlus(6);
I64 Both(I64 x){return SquarePlus(x)+7;}
Both(4);
```

The example returns 39 and 26. Functions can call earlier definitions or
themselves. The terminal keeps the callable and its typed signature across
compiler errors. If `UserTaskCont` replaces its compiler context, only the
committed signatures are restored in the new guest hash table; old source is
not reparsed, and no retired compiler memory is reused. Each Java class
imports the exact old method handles; there is no ambient native lookup.

The prompt currently accepts up to 24 new functions with I64/F64 signatures.
Redefinition, forward declaration, variadic/default arguments, and persistent
class/type declarations are outside this profile. Definitions belong to the
terminal session and disappear at EOF.
