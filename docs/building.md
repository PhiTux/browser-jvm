---
title: Building
---

# Building

Bazel builds everything from pinned sources. `MODULE.bazel` lists them, and every tool reaches the build through a toolchain:

| Tool | From |
| :--- | :--- |
| Emscripten (LLVM, binaryen, its system libraries) | the `emsdk` module's C/C++ toolchain for `@emsdk//:platform_wasm` |
| Node.js, Python | `rules_nodejs` and `rules_python` toolchains |
| GNU make, m4 | `rules_foreign_cc`, built from source |
| autoconf, libffi | `configure_make`, from source; libffi is cross-compiled for wasm |
| Boot JDK (Temurin 27.0.1.1) | `//bazel/toolchains:boot_jdk`, one per host |
| Website packages | `rules_js`, locked by `website/pnpm-lock.yaml` |

```bash
scripts/bazel build //:pages        # the website, with the playground at /playground/
scripts/bazel build //:site         # the playground alone
scripts/bazel test //tests/...      # javac compiles and java runs a program, under Node
scripts/bazel run //:serve          # the website at http://localhost:8000/browser-jvm/
```

`scripts/bazel` runs Bazelisk, downloading it on first use.

## Targets

| Target | What it is |
| :--- | :--- |
| `//:host_jdk` | A native JDK of the same source. The wasm build runs its tools, and jlink only links modules of its own release. |
| `//:javafx` | JavaFX for the wasm JDK: its modules, and a library that is linked into `java.wasm` |
| `//:wasm_jdk` | The wasm JDK: `java.js`, `java.wasm` and a jmod for each module |
| `//:jdk_image` | The runtime image the playground runs, linked by jlink |
| `//:jdk_bundle` | That image's run-time files in one bundle, `jdk.bundle.gz` |
| `//:site` | The playground |
| `//website` | The documentation website, built by Docusaurus |
| `//:pages` | What GitHub Pages serves |

The rules live in `bazel/openjdk.bzl`. Each OpenJDK build is one action that runs OpenJDK's own `configure` and `make` through `port/build.sh`. Those two actions run outside Bazel's sandbox for speed, with their inputs and outputs declared.

## Requirements

- macOS on Apple silicon, or Linux on arm64 or x86_64. No Temurin 27 is published for Intel Macs.
- clang and clang++ for the host. OpenJDK's native build tools are compiled with them.
- Perl and the usual POSIX tools (`bash`, `sed`, `zip`, `unzip`, `file`).
- On Linux, the headers a native JDK build needs:

  ```bash
  sudo apt-get install clang file zip unzip libasound2-dev libcups2-dev \
    libfontconfig1-dev libx11-dev libxext-dev libxrender-dev libxrandr-dev libxtst-dev libxt-dev
  ```

The first build compiles OpenJDK twice and takes a while. Bazel caches each step, so later builds redo only what changed. A change to the port rebuilds the whole wasm JDK. For quicker iteration on the port, run `port/build.sh` by hand against a build directory you keep. `port/javafx/build.sh` builds JavaFX in the same way, and `port/build.sh` links it in if `JVM_PORT_LIBS` names its library. The scripts' headers list the variables they read.

## Deployment

`.github/workflows/pages.yml` runs `scripts/bazel build //:pages` on every push to `main`, with a disk cache kept between runs, and deploys the result to GitHub Pages.
