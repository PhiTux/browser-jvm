# browser-jvm

browser-jvm is the real OpenJDK 27 compiled to WebAssembly. It runs `java`, `javac`, `jar`, `javap`, `jdeps` and `jshell` in a browser tab or under Node, with no server.

It is not a reimplementation in the style of CheerpJ, Doppio or TeaVM. The VM is HotSpot's Zero interpreter, the class library and tools are OpenJDK's, and the build is OpenJDK's own configure and make, targeting `wasm32-unknown-emscripten`. A few patches ([`third_party/openjdk/patches/`](third_party/openjdk/patches/)) teach OpenJDK the target, and C shims ([`port/shim/`](port/shim/)) supply the system calls Emscripten lacks.

Playground: https://phitux.github.io/browser-jvm/playground/  
2nd Playground: https://phitux.github.io/browser-jvm/playground/session.html

Full documentation: https://phitux.github.io/browser-jvm/docs/

## Example

A session in the playground's terminal. The workspace starts with a `Main.java` that prints a few system properties and reads a line from standard input:

```console
$ java -version
openjdk version "27.0.1.1" 2026-11-17
OpenJDK Runtime Environment (build 27.0.1.1)
OpenJDK Zero VM (build 27.0.1.1, interpreted mode, static)
$ javac -d . Main.java && java Main Ada
Hello from OpenJDK Zero VM 27.0.1.1 on wasm32
args: [Ada]
primes: [2, 3, 5, 7, 11, 13, 17, 19, 23, 29, 31, 37, 41, 43, 47]
What's your name? Grace
Hi, Grace!
$ jshell
|  Welcome to JShell -- Version 27.0.1.1
|  For an introduction type: /help intro

jshell> System.getProperty("os.arch")
$1 ==> "wasm32"
```

Each command runs in a fresh JVM. Ctrl+C stops it and Ctrl+D ends its input.

## Build

```bash
scripts/bazel build //:pages     # host JDK, wasm JDK, playground, docs
scripts/bazel test //tests/...   # javac and java on the wasm JDK, under Node
scripts/bazel run //:serve       # http://localhost:8000/browser-jvm/
```

Bazel fetches every pinned toolchain and source listed in `MODULE.bazel`, and each tool comes through a toolchain. The host needs clang and Perl. The build runs on Apple-silicon macOS and on arm64 or x86_64 Linux. The first build compiles OpenJDK twice. See [docs/building.md](docs/building.md).

## Usage

In the playground, press **Run** (Ctrl+Enter) to compile the open file with `javac` and run it with `java`, or to run an uploaded jar with `java -jar`. The terminal accepts any command line:

| Command | Meaning |
| :--- | :--- |
| `java`, `javac`, `jar`, `javap`, `jdeps`, `jshell` | JDK tools, each run on the wasm JVM. |
| `ls`, `cat`, `rm`, `mv`, `cp`, `echo`, `clear`, `help` | Workspace file commands. |
| `&&`, `\|\|`, `;`, `>`, `>>`, `*` | Chaining, redirection and globbing. |

The workspace persists in IndexedDB.

Under Node, `port/run-node.js` runs the built JDK with the current directory mounted:

```bash
node port/run-node.js bazel-bin/site javac Hello.java
node port/run-node.js bazel-bin/site java Hello
```

## Learn more

- [Introduction](docs/intro.md)
- [Using the playground](docs/playground.md)
- [Running jars](docs/running-jars.md)
- [Running under Node](docs/node.md)
- [A JVM that stays up](docs/session.md), for an IDE
- [Windows: AWT, Swing and JavaFX](docs/windows.md)
- [Compiled code](docs/jit.md)
- [Limitations](docs/limitations.md)
- [How it works](docs/architecture.md)
- [Building](docs/building.md)

## License

GPLv2 with the Classpath Exception, the same terms as OpenJDK: this repository patches OpenJDK, and the `java.wasm` it builds links the shims into HotSpot. [LICENSE](LICENSE) is OpenJDK's license file, copied verbatim.

The site ships the license notices of everything in `java.wasm` (OpenJDK's per-module notices, JavaFX, Emscripten, musl and libffi) under `/playground/legal/`.
