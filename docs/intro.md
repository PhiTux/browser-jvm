---
slug: /
title: Introduction
---

# browser-jvm

browser-jvm is the real OpenJDK 27 compiled to WebAssembly. It runs `java`, `javac`, `jar`, `javap`, `jdeps` and `jshell` in a browser tab or under Node, with no server.

It is not a JVM written from scratch. The VM is HotSpot's Zero interpreter, the class library and tools are OpenJDK's, and the build is OpenJDK's own configure and make, targeting `wasm32-unknown-emscripten`. A few patches teach OpenJDK the target. C shims supply the system calls Emscripten lacks.

[Open the playground](pathname:///playground/) to try it.

## What you can do

- Write Java in the editor and press **Run**. It compiles with `javac` and runs with `java`.
- Upload a jar and run it with any arguments.
- Type into standard input while a program runs.
- Use `jshell`.
- Chain commands in the terminal: `javac -d out *.java && jar cfe app.jar Main -C out . && java -jar app.jar`.
- Run the same JDK under Node.

## Versions

| Component | Version |
| :--- | :--- |
| OpenJDK | 27.0.1.1 (`jdk-27.0.1.1-ga` from jdk27u) |
| VM | Zero, with a [compiler to WebAssembly](jit.md) for hot code |
| Emscripten | 7.0.1 |

## Next

- [Using the playground](playground.md)
- [Running jars](running-jars.md)
- [Running under Node](node.md)
- [Windows: AWT, Swing and JavaFX](windows.md)
- [Compiled code](jit.md)
- [Limitations](limitations.md)
- [How it works](architecture.md)
- [Building](building.md)
