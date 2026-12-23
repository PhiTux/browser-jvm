---
title: Limitations
---

# Limitations

## Speed

Hot methods and loops are [compiled to WebAssembly](jit.md), all else is interpreted, so Java code still runs slower than on a desktop JVM. Each command starts a fresh JVM, which has to find out and compile what is hot again. In Chromium on a 4-core cloud machine, `java -version` takes 0.9 s and `javac` about 2 s for a small file. A [JVM that stays up](session.md) compiles again in under a second.

## Modules

The browser JDK is a jlink image with these modules:

`java.base`, `java.compiler`, `java.desktop`, `java.instrument`, `java.logging`, `java.management`, `java.naming`, `java.net.http`, `java.prefs`, `java.scripting`, `java.sql`, `java.sql.rowset`, `java.transaction.xa`, `java.xml`, `java.xml.crypto`, `jdk.charsets`, `jdk.compiler`, `jdk.crypto.ec`, `jdk.httpserver`, `jdk.jartool`, `jdk.jdeps`, `jdk.jshell`, `jdk.localedata` (English only), `jdk.net`, `jdk.unsupported`, `jdk.zipfs`.

AWT, Swing and JavaFX work in the page, with some limits: see [Windows](windows.md).

## Platform

| Area | Behavior |
| :--- | :--- |
| Network | A page gets no raw sockets, so `java.net` socket connections fail. |
| Processes | There is no second process. `ProcessBuilder` and `Runtime.exec` throw `IOException`. |
| Threads | Each thread is a Web Worker. Threads need a cross-origin isolated page; the playground's service worker provides it. |
| Memory | Wasm memory starts at 256 MB and grows to at most 4 GB, the wasm32 limit. The default maximum heap is 1 GB. |
| Files | Each command gets a fresh in-memory filesystem. Only files under `/work` carry over to the next command. |
