---
title: Compiled code
---

# Compiled code

HotSpot's Zero is an interpreter. In this port it also has a small compiler, `port/jit/wasmJit.cpp`: methods and loops that run often become WebAssembly modules, which the browser then compiles to machine code. The interpreter runs everything else.

It is on by default and works with the serial collector only, so give `-XX:+UseSerialGC`, as the playground and sessions do.

| Option | Meaning |
| :--- | :--- |
| `-XX:-UseWasmJIT` | Interpret everything. |
| `-XX:+PrintWasmJIT` | Print each method and loop that is compiled. |
| `-XX:WasmJITCallThreshold=200` | Calls after which a method is compiled. |
| `-XX:WasmJITLoopThreshold=1000` | Backward branches after which a loop is compiled, while its method is still running. |
| `-XX:WasmJITRecompileExits=50` | How often code may meet something that had not been resolved when it was compiled, before it is compiled again. At most three times. |

## How it works with the interpreter

Compiled code uses the interpreter's own frame. It keeps values in WebAssembly's local variables, but also stores each Java local in the frame, and its expression stack before each call that can reach a safepoint. Three things follow:

- The garbage collector, stack traces and exceptions see a normal interpreted frame. They need no change, and line numbers stay right.
- The code can go back to the interpreter at any bytecode. It does for all that is rare: a null reference, an index out of bounds, a division by zero, a failed cast, `athrow`, or a class that is not loaded yet. The interpreter executes that bytecode again and throws the exception.
- A loop can be entered in the middle of a running method.

## In the compiler

1. Basic blocks, dominators, and the types on the expression stack at the start of each block.
2. Which Java locals each block finds in WebAssembly locals. Loops load what they need before they start.
3. WebAssembly has no `goto`. The dominator tree gives the nesting of its blocks and loops, as in Ramsey, *Beyond Relooper* (2022). A method whose control flow cannot be nested stays interpreted; `javac` produces none.

Allocation, field and array access, type checks, `Unsafe` and simple getters are inline. Other calls go through `jit_call`, which starts a compiled method without the interpreter.

Each thread is a worker with its own function table, so each instantiates a module when it first gets there. All tables have the same 12,000 slots for compiled code. They are not used again after a class is unloaded; when they run out, new code stays interpreted.

## Native methods

The interpreter called native methods through libffi, which goes through JavaScript in this port. Methods that take only words and `long` are now called directly.

## Tests

`tests/jit_test.js` runs `tests/JitCheck.java` interpreted, compiled, and with everything compiled at once, and compares what it prints.
