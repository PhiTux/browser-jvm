---
title: Limitations
---

# Limitations

## Speed

Zero is an interpreter with no JIT, so Java code runs far slower than on a desktop JVM. Start-up is fast: the JVM is up in about 0.1 s, and `java -version` finishes in under 0.3 s. `javac` takes about 2 to 2.5 s on a small file in Chrome, because the compiler is itself interpreted and every command starts a fresh JVM.

## Modules

The browser JDK is a jlink image with these modules:

`java.base`, `java.compiler`, `java.desktop`, `java.instrument`, `java.logging`, `java.management`, `java.naming`, `java.net.http`, `java.prefs`, `java.scripting`, `java.sql`, `java.sql.rowset`, `java.transaction.xa`, `java.xml`, `java.xml.crypto`, `jdk.charsets`, `jdk.compiler`, `jdk.crypto.ec`, `jdk.httpserver`, `jdk.jartool`, `jdk.jdeps`, `jdk.jshell`, `jdk.localedata` (English only), `jdk.net`, `jdk.unsupported`, `jdk.zipfs`.

AWT and Swing work in the page, with some limits: see [Windows](windows.md).

## Platform

| Area | Behavior |
| :--- | :--- |
| Network | A page gets no raw sockets, so `java.net` socket connections fail. |
| Processes | There is no second process. `ProcessBuilder` and `Runtime.exec` throw `IOException`. |
| Threads | Each thread is a Web Worker. Threads need a cross-origin isolated page; the playground's service worker provides it. |
| Memory | Wasm memory starts at 256 MB and grows to at most 4 GB, the wasm32 limit. The default maximum heap is 1 GB. |
| Files | Each command gets a fresh in-memory filesystem. Only files under `/work` carry over to the next command. |
