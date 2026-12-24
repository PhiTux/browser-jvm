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
| `-XX:-WasmJITInline` | Do not compile small methods into their callers. |

## How it works with the interpreter

Compiled code uses the interpreter's own frame. It keeps values in WebAssembly's local variables, and writes what has changed to the frame before anything that can reach a safepoint, or that the interpreter takes over. Three things follow:

- The garbage collector, stack traces and exceptions see a normal interpreted frame. They need no change, and line numbers stay right.
- The code can go back to the interpreter at any bytecode. It does for all that is rare: a null reference, an index out of bounds, a division by zero, a failed cast, `athrow`, or a class that is not loaded yet. The interpreter executes that bytecode again and throws the exception.
- A loop can be entered in the middle of a running method.

## In the compiler

1. Basic blocks, dominators, and the types on the expression stack at the start of each block.
2. Which Java locals each block finds in WebAssembly locals, and which of them the frame does not have yet. Loops load what they need before they start. The length of an array in a local that a loop does not assign is kept as well, so a check of an index is one comparison.
3. WebAssembly has no `goto`. The dominator tree gives the nesting of its blocks and loops, as in Ramsey, *Beyond Relooper* (2022). A method whose control flow cannot be nested stays interpreted; `javac` produces none.

Allocation, field and array access, type checks, `Unsafe` and simple getters are inline. Small methods are compiled into their callers, see below. For other calls, see below.

Each thread is a worker with its own function table, so each instantiates a module when it first gets there. All tables have the same 12,000 slots for compiled code. They are not used again after a class is unloaded; when they run out, new code stays interpreted.

## Calls

Each method holds the function that compiled code has to call for it (`Method::_wasm_call`). That is `jit_call_any`, which can call everything, until the method is compiled. Then it is a second function in the method's module, which builds the frame, runs the code and takes the frame away. It leaves out what only the interpreter needs; `jit_finish_call` adds that when the code did not get to its end.

A module does not import the function table, because that can take V8 a millisecond. So a call goes through a small C++ function, `jit_call`. A method that calls itself does so directly.

An interface call remembers the last class and its method. Calls of method handles, and so of lambdas and string concatenation, go to their target without HotSpot's own code for them. `System.arraycopy` is one call into the VM if no element has to be checked.

## The browser's stack

The Java frames are in memory, but a WebAssembly function also has a frame on the browser's own stack. Chromium gives a worker 500 KB of that. There is no way to ask how much is left, and an overflow ends the JVM.

`ZeroStack::extend` finds out, with a function that calls itself until it has used a given amount or the browser throws an error. That takes a few microseconds, so it is not done for each call: Java's stack has a limit, which allows for eight times as much on the browser's stack, and only a call that would exceed the limit asks again. When nothing is left, there is a `StackOverflowError`. This holds for the interpreter as well.

## Small methods

A call of a small method that is not `synchronized` and has no exception handler becomes that method's code, followed by the ordinary call. The code has no frame of its own. When it meets something that it cannot do (allocation, a loop, a switch, a call of something larger) or that throws, it goes to the ordinary call, which starts the method again. That is right only while nothing has been stored, so a method that could store something first and then get there is not inlined. For a virtual or interface call the compiler takes the method that the interpreter last found there, and the code first compares the receiver's vtable, or its class.

Stack traces stay complete, because exceptions only come from the ordinary call.

## Long loops

Browsers begin with code that is made quickly and runs slowly. They replace a function that is used much, but not where it is running, so a loop that goes on and on would stay slow. Therefore a frame that is in the same code for 20 to 40 ms leaves it at the next round of a loop. The interpreter gets back in at the round after that. This happens at most three times for each module.

## Native methods

The interpreter called native methods through libffi, which goes through JavaScript in this port. Methods that take only words and `long` are now called directly.

## Tests

`tests/jit_test.js` runs `tests/JitCheck.java` interpreted, compiled, and with everything compiled at once, and compares what it prints.

## Outside the compiler

Patch 0006 changes three things in HotSpot that cost a lot in WebAssembly:

- An ordered load was a plain one with a full memory barrier. It now is an atomic load.
- JNI's functions that read a field of a number type do so without entering the VM, as they do on other platforms. Java2D's loops read about ten of them for each shape.
- WebAssembly memory never shrinks, but the serial collector lets the old generation grow for as long as the maximum allows. A full collection now comes first when the old generation has 1.5 times what was alive after the last one, plus 32 MB.
