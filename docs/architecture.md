---
title: How it works
---

# How it works

## The build

OpenJDK's configure and make run twice on the same patched source:

1. A native host JDK. Its `jlink` and build tools must match the wasm JDK's release exactly.
2. The wasm JDK: `--openjdk-target=wasm32-unknown-emscripten`, the Zero VM, a static image. `java.wasm` is the `java` launcher with HotSpot and every native library linked in.

| Piece | Role |
| :--- | :--- |
| `third_party/openjdk/patches/` | The changes to OpenJDK: build support for the target, Zero on 32-bit wasm, the `WASM32` architecture, `java.desktop` without X11, and where the interpreter enters compiled code. |
| `port/awt/` | AWT and Swing for a page, and the bridge that JavaFX uses too. See [Windows](windows.md). |
| `port/javafx/` | JavaFX: its build, and its part for a page. |
| `port/jit/` | Compiles hot methods to WebAssembly. See [Compiled code](jit.md). |
| `port/build.sh` | Runs configure and make for the host and the target. |
| `port/gen_dlfcn.py` | Generates `dlopen` and `dlsym` over every JNI and JVM entry point in the static libraries. wasm has no dynamic symbol table, so the JDK's lookups by name need this table. |
| `port/shim/` | Linux calls Emscripten lacks (`sysinfo`, CPU affinity, `sendfile`, ...), an `mmap` that supports HotSpot's reserve and commit, and standard input. |
| `port/pack_jdk.py` | Packs the files the JDK reads at run time into one compressed bundle. |
| `scripts/build-site.sh` | jlinks the browser module set and packs it with `java.wasm`, the license notices and the web files. |

## At run time

Each command gets a fresh WebAssembly instance:

1. The JDK files (`lib/modules`, `conf/`, security files and a few others) go into Emscripten's in-memory filesystem at `/jdk`. Each file is a slice of the downloaded bundle, not a copy.
2. The workspace is written to `/work`, the working directory.
3. `main` runs on a pthread. The instance's JavaScript thread stays free to start the JVM's other threads as Web Workers.
4. When the JVM exits, the files under `/work` become the new workspace.

The static image has a single launcher, `java`. The other tools run as `java -m`, for example `javac` as `java -m jdk.compiler/com.sun.tools.javac.Main`. `jshell` runs snippets in the same JVM (`--execution local`).

Threads need `SharedArrayBuffer`, which browsers allow only on cross-origin isolated pages. GitHub Pages cannot set the required headers, so a service worker adds `Cross-Origin-Opener-Policy` and `Cross-Origin-Embedder-Policy` to every response.

### Standard input

Emscripten performs system calls on one runtime thread. A read that waited there for the user to type would stall every other thread's file access. Instead, a shim replaces `read` on file descriptor 0: the reading thread waits on a condition variable, and the host pushes bytes in as they arrive.

## Files

| Path | Role |
| :--- | :--- |
| `web/index.html`, `app.js`, `style.css`, `highlight.js` | The playground page. |
| `web/runner.js` | The host worker: the shell, the workspace and the JVM runs. |
| `web/jvm-host.js` | Runs the JVM in a browser or Node. |
| `web/session.js`, `session-worker.js`, `session/java/` | One JVM that stays up, with access to its objects. See [A JVM that stays up](session.md). |
| `web/session.html`, `session-page.js` | A page to try that out. |
| `web/windows.js` | Shows AWT, Swing and JavaFX windows. |
| `web/sw.js` | Cross-origin isolation and caching. |
| `port/run-node.js` | The Node command-line host. |
