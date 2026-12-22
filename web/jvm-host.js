// Runs the wasm JDK, the same way in a browser worker and in Node.
//
// Each command gets a fresh instance of java.wasm: the JVM exits the
// process when it is done, and a new instance is cheap next to JVM start-up.
// The instance's in-memory filesystem holds the JDK at /jdk (slices of
// one bundle, shared across runs without copying) and the workspace at
// /work, which the host keeps between runs.
(function (root) {
  "use strict";

  const JAVA_HOME = "/jdk";
  const WORK = "/work";

  // Bundle written by port/pack_jdk.py: "JDKB", u32 manifest length,
  // manifest JSON of [path, offset, size], then the file data. The buffer may
  // be shared; TextDecoder needs a copy then.
  function parseBundle(buffer) {
    const bytes = new Uint8Array(buffer);
    const magic = String.fromCharCode(...bytes.subarray(0, 4));
    if (magic !== "JDKB") throw new Error("not a JDK bundle");
    const length = new DataView(buffer).getUint32(4, true);
    const manifest = JSON.parse(new TextDecoder().decode(bytes.slice(8, 8 + length)));
    const base = 8 + length;
    return manifest.map(([path, offset, size]) => [path, bytes.subarray(base + offset, base + offset + size)]);
  }

  async function fetchBundle(url, onProgress) {
    const response = await fetch(url);
    if (!response.ok) throw new Error(url + ": " + response.status);
    const total = Number(response.headers.get("content-length")) || 0;
    let loaded = 0;
    const counted = response.body.pipeThrough(new TransformStream({
      transform(chunk, controller) {
        loaded += chunk.byteLength;
        if (onProgress) onProgress(loaded, total);
        controller.enqueue(chunk);
      },
    }));
    const unpacked = counted.pipeThrough(new DecompressionStream("gzip"));
    return parseBundle(await new Response(unpacked).arrayBuffer());
  }

  function mkdirp(FS, path) {
    let at = "";
    for (const part of path.split("/").filter(Boolean)) {
      at += "/" + part;
      if (!FS.analyzePath(at).exists) FS.mkdir(at);
    }
  }

  function dirname(path) {
    return path.slice(0, path.lastIndexOf("/")) || "/";
  }

  // files: [[path relative to dir, Uint8Array]]. canOwn makes MEMFS use the
  // array as the file's storage instead of copying it.
  function writeTree(FS, dir, files) {
    for (const [rel, data] of files) {
      const path = dir + "/" + rel;
      mkdirp(FS, dirname(path));
      FS.writeFile(path, data, { canOwn: true });
    }
  }

  function readTree(FS, dir) {
    const files = [];
    (function walk(path, rel) {
      for (const name of FS.readdir(path)) {
        if (name === "." || name === "..") continue;
        const full = path + "/" + name, sub = rel ? rel + "/" + name : name;
        const mode = FS.stat(full).mode;
        if (FS.isDir(mode)) walk(full, sub);
        else if (FS.isFile(mode)) files.push([sub, FS.readFile(full)]);
      }
    })(dir, "");
    return files;
  }

  // Runs one JVM. Resolves with { code, workspace } when it exits.
  //   factory    createJava from java.js
  //   jdk        parsed bundle
  //   args       java's arguments
  //   workspace  [[path, bytes]] to put in /work; read back after the run
  //   stdin(input)  called with { write(bytes), end() } to feed standard
  //                 input as it arrives; without it, standard input is empty
  //   stdout(bytes), stderr(bytes)  Uint8Array chunks
  //   setup(Module, flush)  called before main, to add to the filesystem;
  //                 flush() hands on output that is still buffered
  //   windows    { screen, post(message, transfer), attach(receive) } to show
  //                 AWT's windows (web/windows.js); without it, AWT is headless
  //   options    extra Module settings (wasm module, script URL, mounts)
  function runJava({ factory, jdk, args, cwd = WORK, workspace = [], env = {}, stdin, stdout, stderr, setup, windows, options = {} }) {
    return new Promise((resolve, reject) => {
      const out = stream(stdout), err = stream(stderr);
      let input = null, display = null;
      const Module = Object.assign({
        arguments: args,
        thisProgram: JAVA_HOME + "/bin/java",
        preRun: [() => {
          const FS = Module.FS;
          writeTree(FS, JAVA_HOME, jdk);
          // The launcher is java.wasm itself, but HotSpot finds java.home
          // by resolving the program path, which must exist.
          mkdirp(FS, dirname(Module.thisProgram));
          FS.writeFile(Module.thisProgram, "");
          FS.chmod(Module.thisProgram, 0o755);
          mkdirp(FS, WORK);
          writeTree(FS, WORK, workspace);
          if (setup) setup(Module, () => { out.flush(); err.flush(); });
          mkdirp(FS, cwd);
          FS.chdir(cwd);
          mkdirp(FS, "/home/java");
          Object.assign(Module.ENV, { HOME: "/home/java", USER: "java", LANG: "C.UTF-8" }, env);
          FS.init(() => null, out.put, err.put);
          if (stdin) stdin(input = attachStdin(Module));
          if (windows) display = attachWindows(Module, windows);
        }],
        onExit(code) {
          if (input) input.close();
          if (display) display.close();
          out.flush();
          err.flush();
          resolve({ code, workspace: readTree(Module.FS, WORK) });
        },
        onAbort(what) {
          out.flush();
          err.flush();
          reject(new Error("java.wasm aborted: " + what));
        },
      }, options);
      factory(Module).catch(reject);
    });
  }

  const FIONREAD = 0x541b;

  // Standard input from port/shim/stdin.c: reads of fd 0 wait on the JVM
  // thread that reads, for bytes pushed in here, so this thread stays free
  // for the other threads' system calls. FileInputStream.available asks
  // ioctl FIONREAD, which ends up here, on the device's stream.
  function attachStdin(Module) {
    Module._jvm_stdin_attach();
    const stream = Module.FS.getStream(0);
    stream.stream_ops = Object.assign({}, stream.stream_ops, {
      ioctl(stream, cmd, argp) {
        if (cmd === FIONREAD) new DataView(Module.wasmMemory.buffer).setInt32(argp, Module._jvm_stdin_available(), true);
        return 0;
      },
    });
    const inbox = Module._jvm_stdin_inbox(), size = Module._jvm_stdin_inbox_size();
    let open = true;
    return {
      close() {
        open = false;
      },
      write(bytes) {
        for (let at = 0; open && at < bytes.length; at += size) {
          const chunk = bytes.subarray(at, at + size);
          new Uint8Array(Module.wasmMemory.buffer, inbox, chunk.length).set(chunk);
          Module._jvm_stdin_push(chunk.length);
        }
      },
      end() {
        if (open) Module._jvm_stdin_push(-1);
      },
    };
  }

  // AWT's windows, for port/awt/java.desktop/emscripten/native: commands and
  // pixels go out as messages, the user's input comes in as such.
  function attachWindows(Module, { screen, post, attach }) {
    let open = true;
    Module.awt = {
      screen: () => screen.width << 16 | screen.height,
      send(op, window, a, b, c, d, text) {
        post({ type: "awt", op, window, a, b, c, d, text }, []);
      },
      present(window, address, stride, width, height, x, y, w, h) {
        const data = new Uint8ClampedArray(w * h * 4), memory = new Uint8Array(Module.wasmMemory.buffer);
        for (let row = 0; row < h; row++) {
          const at = address + (y + row) * stride + x * 4;
          data.set(memory.subarray(at, at + w * 4), row * w * 4);
        }
        post({ type: "awt-pixels", window, width, height, x, y, w, h, data }, [data.buffer]);
      },
    };
    attach((m) => {
      if (!open) return;
      if (m.type === "awt-presented") return Module._awt_presented(m.window);
      const [type, window, a = 0, b = 0, c = 0, d = 0, e = 0, f = 0, g = 0] = m.data;
      if (m.text) {
        const units = new Uint16Array(Module.wasmMemory.buffer, Module._awt_text(m.text.length), m.text.length);
        for (let i = 0; i < units.length; i++) units[i] = m.text.charCodeAt(i);
      }
      Module._awt_event(type, window, a, b, c, d, e, f, g);
    });
    return { close() { open = false; } };
  }

  // Bytes from FS device callbacks, handed on in chunks: at each newline,
  // and at the end of the current task for output without one.
  function stream(sink) {
    let buf = new Uint8Array(4096), len = 0, scheduled = false;
    function flush() {
      scheduled = false;
      if (len && sink) sink(buf.slice(0, len));
      len = 0;
    }
    function put(byte) {
      if (byte === null || byte === undefined) return;
      if (len === buf.length) flush();
      buf[len++] = byte;
      if (byte === 10) flush();
      else if (!scheduled) {
        scheduled = true;
        setTimeout(flush, 0);
      }
    }
    return { put, flush };
  }

  // The JDK's command-line tools are modules with a main class; the static
  // image has one launcher, java, so each tool runs as java -m.
  const TOOLS = {
    javac: "jdk.compiler/com.sun.tools.javac.Main",
    jar: "jdk.jartool/sun.tools.jar.Main",
    javap: "jdk.jdeps/com.sun.tools.javap.Main",
    jdeps: "jdk.jdeps/com.sun.tools.jdeps.Main",
    jshell: "jdk.jshell/jdk.internal.jshell.tool.JShellToolProvider",
  };

  // jshell normally runs snippets in a second JVM over JDI; here they run
  // in the same JVM.
  const TOOL_ARGS = { jshell: ["--execution", "local"] };

  // Arguments for java that run the named tool, or null if it is not one.
  function toolArgs(name, args, jvmOptions = []) {
    if (name === "java") return [...jvmOptions, ...args];
    if (!TOOLS[name]) return null;
    return [...jvmOptions, "-m", TOOLS[name], ...(TOOL_ARGS[name] || []), ...args];
  }

  const api = { JAVA_HOME, WORK, TOOLS, parseBundle, fetchBundle, runJava, readTree, toolArgs };
  if (typeof module === "object" && module.exports) module.exports = api;
  else root.JvmHost = api;
})(typeof globalThis !== "undefined" ? globalThis : this);
