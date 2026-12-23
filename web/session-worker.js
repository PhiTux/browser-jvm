// The worker that runs one session's JVM, for session.js: a web worker in a
// browser, a worker thread in Node. Ending this worker ends the JVM and all
// its threads, whatever they are doing.
//
// As with runner.js, in a browser this is also the script of the JVM's
// threads, named "em-pthread", where java.js takes over.
"use strict";

const isBrowser = typeof importScripts === "function";
if (isBrowser) {
  const query = self.location.search;
  importScripts("java.js" + query);
  if (self.name !== "em-pthread") {
    importScripts("jvm-host.js" + query);
    session(self.JvmHost, self.createJava, (m, transfer) => self.postMessage(m, transfer), (f) => {
      self.onmessage = ({ data }) => f(data);
    });
  }
} else {
  const { parentPort, workerData } = require("worker_threads");
  session(require("./jvm-host.js"), require(workerData.launcher), (m, transfer) => parentPort.postMessage(m, transfer), (f) => {
    parentPort.on("message", f);
  });
}

function session(host, factory, post, receive) {
  const { WORK, parseBundle, readTree, runJava } = host;
  const DIR = "/session";

  // The JIT needs the serial GC, which also has just one thread. No perf data
  // file. The opened packages let inspect see into collections and the
  // like; they are open to the session's own module, not to the project.
  const ARGS = [
    "-XX:+UseSerialGC", "-XX:-UsePerfData",
    "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
    ...["java.lang", "java.math", "java.time", "java.util", "java.util.concurrent"].flatMap((p) =>
      ["--add-opens", "java.base/" + p + "=browserjvm.session"]),
    "--add-opens", "java.desktop/javax.swing=browserjvm.session",
    "--add-exports", "javafx.graphics/com.sun.javafx.application=browserjvm.session", // see Windows.java
    "-Dbrowserjvm.javafx.reuse=true",
    "--add-exports", "jdk.compiler/com.sun.tools.javac.api=browserjvm.session", // see Completer.java
    "--add-modules", "ALL-DEFAULT",
    "-p", DIR + "/session.jar",
    "-m", "browserjvm.session/browserjvm.session.Main",
    DIR + "/control", DIR + "/lib", WORK,
  ];

  let Module = null, input = null, toWindows = () => {};

  receive((m) => {
    if (m.type === "start") start(m);
    else if (m.type === "request") input.write(frame(m.text));
    else if (m.type === "files") file(m);
    else if (m.type.startsWith("awt-")) toWindows(m);
  });

  function start({ wasm, bundle, jar, jvmOptions, libraries, files, screen }) {
    runJava({
      factory,
      jdk: parseBundle(bundle),
      args: [...jvmOptions, ...ARGS],
      workspace: files,
      stdin: (i) => { input = i; },
      stdout: (data) => post({ type: "out", fd: 1, data }, [data.buffer]),
      stderr: (data) => post({ type: "out", fd: 2, data }, [data.buffer]),
      windows: screen && { screen, post, attach: (receive) => { toWindows = receive; } },
      setup(module, flush) {
        Module = module;
        const FS = Module.FS;
        FS.mkdir(DIR);
        FS.mkdir(DIR + "/lib");
        FS.writeFile(DIR + "/session.jar", jar);
        for (const [name, data] of libraries) FS.writeFile(DIR + "/lib/" + name, data);
        control(FS, DIR + "/control", (text) => {
          flush(); // what the project printed comes before the reply
          post({ type: "message", text });
        });
      },
      options: {
        instantiateWasm(imports, done) {
          WebAssembly.instantiate(wasm, imports).then((instance) => done(instance, wasm));
          return {};
        },
      },
    }).then(
      ({ code, workspace }) => post({ type: "exit", code, files: workspace }),
      (e) => post({ type: "crash", message: String(e && e.message || e), files: Module ? readTree(Module.FS, WORK) : [] }),
    );
  }

  // Requests, u32 length and JSON, on standard input.
  function frame(text) {
    const json = new TextEncoder().encode(text), bytes = new Uint8Array(4 + json.length);
    new DataView(bytes.buffer).setUint32(0, json.length);
    bytes.set(json, 4);
    return bytes;
  }

  // Replies, framed the same, on a device: a write to it lands here.
  function control(FS, path, message) {
    let pending = new Uint8Array(0);
    const device = FS.makedev(80, 0);
    FS.registerDevice(device, {
      open(stream) { stream.seekable = false; },
      write(stream, buffer, offset, length) {
        const bytes = new Uint8Array(pending.length + length);
        bytes.set(pending);
        bytes.set(buffer.subarray(offset, offset + length), pending.length);
        let at = 0;
        while (bytes.length - at >= 4) {
          const size = new DataView(bytes.buffer).getUint32(at);
          if (bytes.length - at - 4 < size) break;
          message(new TextDecoder().decode(bytes.subarray(at + 4, at + 4 + size)));
          at += 4 + size;
        }
        pending = bytes.slice(at);
        return length;
      },
    });
    FS.mkdev(path, 0o666, device);
  }

  // The project's directory, which its code reads and writes as it runs.
  function file({ id, op, path, data }) {
    const FS = Module.FS;
    let result = null;
    try {
      if (op === "list") result = readTree(FS, WORK);
      else {
        const full = WORK + "/" + path, exists = FS.analyzePath(full).exists;
        if (op === "write") {
          FS.mkdirTree(full.slice(0, full.lastIndexOf("/")));
          FS.writeFile(full, data);
        } else if (op === "read") result = exists ? FS.readFile(full) : null;
        else if (exists) FS.unlink(full);
      }
      post({ type: "files", id, result });
    } catch (e) {
      post({ type: "files", id, error: String(e && e.message || e) });
    }
  }
}
