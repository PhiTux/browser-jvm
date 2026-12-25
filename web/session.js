// A JVM that stays up: compile a project, create its objects, call their
// methods and look inside them. See docs/session.md.
//
// Works in a page and in Node. The JVM runs in session-worker.js; the other
// side of the requests is session/java.
(function (root) {
  "use strict";

  const isNode = typeof process === "object" && !!(process.versions && process.versions.node);

  // How long a JVM has to answer when asked to stop, or for its files,
  // before it is ended without.
  const ANSWER_MS = 1000;

  // code: "exception" (the project threw; see exception), "stopped",
  // "exited" (System.exit; see exitCode), "crashed", "busy", "closed",
  // "bad-argument", "no-such-class", "no-such-member", "no-such-object" or
  // "error".
  class SessionError extends Error {
    constructor(code, message, more) {
      super(message);
      this.name = "SessionError";
      this.code = code;
      Object.assign(this, more);
    }
  }

  // ---- the JDK, loaded once for any number of JVMs --------------------------

  // Shared, so that starting a JVM does not copy it.
  function shared(bytes) {
    const buffer = new SharedArrayBuffer(bytes.byteLength);
    new Uint8Array(buffer).set(new Uint8Array(bytes));
    return buffer;
  }

  // base: the URL of the directory with java.js, java.wasm, jdk.bundle.gz,
  // session.jar and these scripts. query: added to each URL, "?v=<build>".
  async function loadRuntime({ base = "", query = "", onProgress } = {}) {
    const get = async (name) => {
      const response = await fetch(base + name + query);
      if (!response.ok) throw new Error(name + ": " + response.status);
      return response;
    };
    const compile = async () => {
      try {
        return await WebAssembly.compileStreaming(get("java.wasm"));
      } catch {
        return WebAssembly.compile(await (await get("java.wasm")).arrayBuffer());
      }
    };
    const bundle = async () => {
      const response = await get("jdk.bundle.gz");
      const total = Number(response.headers.get("content-length")) || 0;
      let loaded = 0;
      const counted = response.body.pipeThrough(new TransformStream({
        transform(chunk, controller) {
          loaded += chunk.byteLength;
          if (onProgress) onProgress(loaded, total);
          controller.enqueue(chunk);
        },
      }));
      return shared(await new Response(counted.pipeThrough(new DecompressionStream("gzip"))).arrayBuffer());
    };
    const [wasm, jdk, jar] = await Promise.all([
      compile(), bundle(), get("session.jar").then((r) => r.arrayBuffer()).then((b) => new Uint8Array(b)),
    ]);
    return {
      launch({ jvmOptions, libraries, files, screen, onMessage }) {
        const worker = new Worker(base + "session-worker.js" + query);
        worker.onmessage = ({ data }) => onMessage(data);
        worker.onerror = (e) => {
          e.preventDefault();
          onMessage({ type: "crash", message: e.message || "the worker failed" });
        };
        worker.postMessage({ type: "start", wasm, bundle: jdk, jar, jvmOptions, libraries, files, screen });
        return { post: (m) => worker.postMessage(m), terminate: () => worker.terminate() };
      },
    };
  }

  // The same in Node, from a site directory. jar: session.jar, if elsewhere.
  function loadNodeRuntime(site, { jar } = {}) {
    const fs = require("fs"), path = require("path"), { Worker } = require("worker_threads");
    const wasm = new WebAssembly.Module(fs.readFileSync(path.join(site, "java.wasm")));
    const bundle = shared(require("zlib").gunzipSync(fs.readFileSync(path.join(site, "jdk.bundle.gz"))));
    const jarBytes = new Uint8Array(fs.readFileSync(jar || path.join(site, "session.jar")));
    return {
      launch({ jvmOptions, libraries, files, screen, onMessage }) {
        const worker = new Worker(path.join(__dirname, "session-worker.js"), {
          workerData: { launcher: path.resolve(site, "java.js") },
        });
        worker.on("message", onMessage);
        worker.on("error", (e) => onMessage({ type: "crash", message: String(e && e.message || e) }));
        worker.postMessage({ type: "start", wasm, bundle, jar: jarBytes, jvmOptions, libraries, files, screen });
        return { post: (m) => worker.postMessage(m), terminate: () => worker.terminate() };
      },
    };
  }

  // ---- values ----------------------------------------------------------------

  const toBytes = (data) => typeof data === "string" ? new TextEncoder().encode(data) : new Uint8Array(data);

  function toBase64(bytes) {
    let text = "";
    for (let i = 0; i < bytes.length; i += 0x8000) text += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
    return btoa(text);
  }

  const fromBase64 = (text) => Uint8Array.from(atob(text), (c) => c.charCodeAt(0));

  // An argument as the JVM reads it: JSON, with an object as { id }.
  function argument(value) {
    if (value === undefined) throw new SessionError("bad-argument", "an argument is undefined");
    if (typeof value === "bigint" || typeof value === "number" && !Number.isFinite(value)) return String(value);
    if (Array.isArray(value)) return value.map(argument);
    if (value && typeof value === "object") {
      if (Number.isInteger(value.id)) return { id: value.id };
      if ("value" in value) return argument(value.value); // a result, passed on
      throw new SessionError("bad-argument", "an argument is neither a value nor an object of the session");
    }
    return value;
  }

  const objectId = (object) => typeof object === "object" && object ? object.id : object;

  const entries = (map) => map instanceof Map ? [...map] : Object.entries(map || {});

  // ---- the session -------------------------------------------------------------

  class JavaSession {
    // options:
    //   runtime      from loadRuntime or loadNodeRuntime
    //   libraries    { name.jar: bytes } on the project's class path
    //   files        { path: bytes or text } in the project's directory
    //   windows      a JavaWindows (windows.js) to show AWT and Swing windows;
    //                without it, programs that open one get a HeadlessException
    //   onOutput(fd, bytes)  what the project prints; fd is 1 or 2
    //   onRestart({ reason, message, exitCode })  the JVM was replaced: every
    //                object is gone, the classes are there again
    static async start(options) {
      const session = new JavaSession(options);
      session._launch();
      await session._ready;
      return session;
    }

    constructor({ runtime, jvmOptions, libraries, files, windows, onOutput, onRestart }) {
      this._runtime = runtime;
      this._jvmOptions = jvmOptions || [];
      this._libraries = entries(libraries).map(([name, data]) => [name, toBytes(data)]);
      this._files = entries(files).map(([path, data]) => [path, toBytes(data)]);
      this._windows = windows || null;
      this._onOutput = onOutput || (() => {});
      this._onRestart = onRestart || (() => {});
      this._classFiles = {}; // name: base64, to load into the next JVM
      this._stored = new Map(); // path: base64, the class files in the project's directory
      this._limits = null; // of recordings; null: there are none
      this._nextId = 1;
      this._jvm = null;
      this._closed = false;
    }

    // sources: { path: text }, all of the project's. options: more for javac.
    // Resolves with { success, diagnostics, classFiles }. On success every
    // object is gone; otherwise the classes and objects stay as they were.
    async compile(sources, { options = [] } = {}) {
      const result = await this._request("compile", { sources: Object.fromEntries(entries(sources)), options });
      const { success, diagnostics } = result;
      if (!success) return { success, diagnostics, classFiles: {} };
      this._classFiles = result.classFiles;
      await this._store(new Map(entries(result.classFiles).map(([name, data]) => [classPath(name), data])));
      if (result.threads) await this._replace("threads", "threads of the old classes were still running");
      return { success, diagnostics, classFiles: this._decodedClassFiles() };
    }

    // Classes compiled earlier: { binary name: bytes }. They are not put into
    // the project's directory, where its code could find them: they may be
    // tests that nobody is meant to see.
    async loadClasses(classFiles) {
      const encoded = Object.fromEntries(entries(classFiles).map(([name, data]) => [name, toBase64(toBytes(data))]));
      const { threads } = await this._request("load", { classFiles: encoded });
      this._classFiles = encoded;
      const loaded = new Map(entries(encoded).map(([name, data]) => [classPath(name), data]));
      await this._store(new Map([...this._stored].filter(([path, data]) => loaded.get(path) === data)));
      if (threads) await this._replace("threads", "threads of the old classes were still running");
    }

    // Records every call from now on, line by line. Off with false. Loads the
    // classes again, so objects and static state are gone. See docs/session.md.
    async record(on = true) {
      const { steps = 10000, millis = 5000, values = 2000000, elements = 1000 } = on || {};
      const limits = on ? { steps, millis, values, elements } : null;
      const { threads } = await this._request("record", { limits });
      this._limits = limits;
      if (threads) await this._replace("threads", "threads were still running");
    }

    // The last call's recording, or the running one's so far: { steps, end,
    // files, file, line, depth }.
    recording() {
      return this._request("recording");
    }

    // Everything as it was before a step ran: { frames, statics, objects,
    // output }.
    recordedStep(step) {
      return this._request("step", { step });
    }

    listClasses() {
      return this._request("listClasses");
    }

    describeClass(name) {
      return this._request("describeClass", { class: name });
    }

    // What can be written at offset in one of the sources, which need not
    // compile: { start, context, items }. Also while the project runs.
    complete(sources, file, offset) {
      return this._request("complete", { sources: Object.fromEntries(entries(sources)), file, offset });
    }

    // The call whose arguments offset is in: { start, active, signatures },
    // or null.
    parameters(sources, file, offset) {
      return this._request("parameters", { sources: Object.fromEntries(entries(sources)), file, offset });
    }

    // signature: from describeClass; needed if two constructors take as
    // many arguments. Resolves with { type, id }.
    async construct(className, args = [], { signature = null } = {}) {
      return this._request("construct", { class: className, signature, args: argument(args) });
    }

    // target: an object, its id, or a class name for a static method.
    // method: a name, or a signature from describeClass.
    async invoke(target, method, args = []) {
      const on = typeof target === "string" ? { class: target } : { object: objectId(target) };
      return this._request("invoke", { ...on, method, args: argument(args) });
    }

    // An object's fields, an array's elements, or a class's static fields.
    async inspect(target, { offset = 0, limit = 100 } = {}) {
      if (typeof target === "string") return this._request("inspectClass", { class: target });
      return this._request("inspect", { object: objectId(target), offset, limit });
    }

    release(object) {
      return this._request("release", { object: objectId(object) });
    }

    // Drops every object and all static state; keeps the classes.
    async reset() {
      const { threads } = await this._request("reset");
      if (threads) await this._replace("threads", "threads were still running");
    }

    // Ends what is running: first by interrupting it, which keeps the
    // objects, and if that does not do it by replacing the JVM.
    // Resolves with { restarted }.
    async stop() {
      await this._settled();
      const jvm = this._jvm;
      let answer = null;
      try {
        answer = await within(ANSWER_MS, this._request("stop"));
      } catch (e) {
        if (this._closed) throw e; // otherwise the JVM ended by itself
      }
      if (answer && answer.threads === 0) return { restarted: false };
      if (this._jvm === jvm) await this._replace("stopped", "stopped");
      else await this._settled();
      return { restarted: true };
    }

    // Standard input for the project.
    input(data) {
      return this._request("input", { data: toBase64(toBytes(data)) });
    }

    // End of input, for the call that is running.
    endInput() {
      return this._request("endInput");
    }

    // The project's directory, where its code runs. Paths are relative.
    async writeFile(path, data) {
      await this._file("write", path, toBytes(data));
    }

    readFile(path) {
      return this._file("read", path);
    }

    async deleteFile(path) {
      await this._file("delete", path);
    }

    // Without the class files that compile put there.
    async readFiles() {
      return Object.fromEntries(this._ownFiles(await this._file("list")));
    }

    // Replaces the libraries, and so the JVM.
    async setLibraries(libraries) {
      await this._settled();
      this._libraries = entries(libraries).map(([name, data]) => [name, toBytes(data)]);
      await this._replace("libraries", "the libraries changed");
    }

    close() {
      if (this._closed) return;
      this._closed = true;
      this._end(new SessionError("closed", "the session is closed"));
      this._ready = Promise.reject(new SessionError("closed", "the session is closed"));
      this._ready.catch(() => {});
    }

    // ---- requests ----

    // Waits out a restart, and any other that begins meanwhile.
    async _settled() {
      for (let ready = null; ready !== this._ready;) await (ready = this._ready);
    }

    async _request(op, params) {
      await this._settled();
      return this._send(this._jvm, op, params);
    }

    _send(jvm, op, params) {
      return new Promise((resolve, reject) => {
        const id = this._nextId++;
        jvm.pending.set(id, { resolve, reject });
        jvm.post({ type: "request", text: JSON.stringify({ id, op, ...params }) });
      });
    }

    async _file(op, path, data) {
      if (path !== undefined && !/^(?!\/)(?!(.*\/)?\.\.(\/|$)).+/.test(path)) {
        throw new SessionError("bad-argument", "not a path in the project: " + path);
      }
      await this._settled();
      return this._sendFile(this._jvm, op, path, data);
    }

    _sendFile(jvm, op, path, data) {
      return new Promise((resolve, reject) => {
        const id = this._nextId++;
        jvm.pending.set(id, { resolve, reject });
        jvm.post({ type: "files", id, op, path, data });
      });
    }

    // Programs that look for their classes in the directory find them there,
    // as in BlueJ. Those of classes that are gone have to go too: the class
    // loader would still find them.
    async _store(files) {
      const jvm = this._jvm, old = this._stored;
      const changes = [...old.keys()].filter((path) => !files.has(path)).map((path) => ["delete", path]);
      for (const [path, data] of files) if (old.get(path) !== data) changes.push(["write", path, fromBase64(data)]);
      this._stored = new Map([...old, ...files]);
      // One that cannot be written, as a file has the name of its package, is
      // only missing there. If the JVM ended, the next one starts with them.
      if (jvm) await Promise.all(changes.map((change) => this._sendFile(jvm, ...change).catch(() => {})));
      this._stored = files;
    }

    // For the next JVM, which does not start if one cannot be written.
    _storedFiles() {
      const own = new Set(this._files.map(([path]) => path));
      const blocked = (path) => path.split("/").some((_, i, parts) => own.has(parts.slice(0, i).join("/")));
      return [...this._stored].filter(([path]) => !blocked(path)).map(([path, data]) => [path, fromBase64(data)]);
    }

    _ownFiles(files) {
      return files.filter(([path]) => !this._stored.has(path));
    }

    // ---- the JVM ----

    _launch() {
      const jvm = { pending: new Map() };
      this._jvm = jvm;
      this._ready = new Promise((resolve, reject) => {
        jvm.started = resolve;
        jvm.failed = reject;
      }).then(() => this._limits && this._send(jvm, "record", { limits: this._limits }))
        .then(() => Object.keys(this._classFiles).length ? this._send(jvm, "load", { classFiles: this._classFiles }) : null);
      this._ready.catch(() => {});
      Object.assign(jvm, this._runtime.launch({
        jvmOptions: this._jvmOptions,
        libraries: this._libraries,
        files: [...this._files, ...this._storedFiles()],
        screen: this._windows && this._windows.screen,
        onMessage: (m) => { if (this._jvm === jvm) this._message(jvm, m); },
      }));
      if (this._windows) this._windows.post = (m) => jvm.post(m);
    }

    _message(jvm, m) {
      if (m.type === "out") this._onOutput(m.fd, m.data);
      else if (m.type.startsWith("awt")) this._windows.receive(m);
      else if (m.type === "message") {
        const { id, result, error, event } = JSON.parse(m.text);
        if (event === "ready") {
          jvm.up = true;
          return jvm.started();
        }
        if (error) this._settle(jvm, id, "reject", new SessionError(error.code, error.message, error.exception && { exception: error.exception }));
        else this._settle(jvm, id, "resolve", result);
      } else if (m.type === "files") {
        if (m.error) this._settle(jvm, m.id, "reject", new SessionError("error", m.error));
        else this._settle(jvm, m.id, "resolve", m.result);
      } else if (m.type === "exit" || m.type === "crash") {
        if (m.files) this._files = this._ownFiles(m.files);
        const exited = m.type === "exit";
        const error = exited ? new SessionError("exited", "the program exited with code " + m.code, { exitCode: m.code })
          : new SessionError("crashed", "the JVM crashed: " + m.message);
        // One that never came up would not the next time either.
        if (!jvm.up) {
          this._end(error);
          jvm.failed(error);
        } else this._restart(error);
      }
    }

    _settle(jvm, id, how, value) {
      const request = jvm.pending.get(id);
      jvm.pending.delete(id);
      if (request) request[how](value);
    }

    // Ends the JVM; what was asked of it fails with error.
    _end(error) {
      const jvm = this._jvm;
      this._jvm = null;
      if (!jvm) return;
      jvm.terminate();
      if (this._windows) {
        this._windows.post = () => {};
        this._windows.clear();
      }
      for (const request of jvm.pending.values()) request.reject(error);
      jvm.pending.clear();
    }

    _restart(error) {
      this._end(error);
      this._launch();
      this._onRestart({ reason: error.code, message: error.message, exitCode: error.exitCode });
      return this._ready;
    }

    // Ends a JVM that is up, but takes over its files.
    async _replace(reason, message) {
      const jvm = this._jvm;
      const files = await within(ANSWER_MS, this._sendFile(jvm, "list")).catch(() => null);
      if (this._jvm !== jvm) return this._settled(); // it ended meanwhile
      if (files) this._files = this._ownFiles(files);
      await this._restart(new SessionError(reason, message));
    }

    _decodedClassFiles() {
      return Object.fromEntries(entries(this._classFiles).map(([name, data]) => [name, fromBase64(data)]));
    }
  }

  function classPath(name) {
    return name.replaceAll(".", "/") + ".class";
  }

  // The promise's value, or null if it takes longer than ms.
  function within(ms, promise) {
    let timer;
    const late = new Promise((resolve) => { timer = setTimeout(resolve, ms, null); });
    promise.catch(() => {});
    return Promise.race([promise, late]).finally(() => clearTimeout(timer));
  }

  const api = { JavaSession, SessionError, loadRuntime };
  if (isNode && typeof module === "object") module.exports = { ...api, loadNodeRuntime };
  else Object.assign(root, api);
})(typeof globalThis !== "undefined" ? globalThis : this);
