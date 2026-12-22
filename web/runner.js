// The site's host worker: owns the workspace and runs commands on the
// wasm JDK, one java.wasm instance per JVM.
//
// This script is also the script of the JVM's threads. Emscripten starts
// each pthread as a worker running the script that loaded java.js, named
// "em-pthread"; there, java.js takes over and nothing else here runs.
"use strict";

const query = self.location.search; // ?v=<build>: cached until the next build
importScripts("java.js" + query);

if (self.name !== "em-pthread") {
  importScripts("jvm-host.js" + query);
  host();
}

function host() {
  const { runJava, fetchBundle, toolArgs, TOOLS } = self.JvmHost;

  // Zero has no JIT, so there is little to tune: one GC thread instead of
  // one per core (each thread is a worker), and no perf data file.
  const JVM_OPTIONS = ["-XX:+UseSerialGC", "-XX:-UsePerfData"];

  const post = (message, transfer) => self.postMessage(message, transfer || []);
  const encoder = new TextEncoder();
  // Standard output goes to the page, or to a file while a command's
  // output is redirected (capture holds the chunks).
  let capture = null;
  const out = (data, fd = 1) => {
    if (fd === 1 && capture) capture.push(data);
    else post({ type: "out", fd, data }, [data.buffer]);
  };
  const print = (text, fd = 1) => out(encoder.encode(text), fd);

  let factory, jdk, wasm;
  let files = new Map(); // workspace: path -> Uint8Array
  let screen = null, toWindows = () => {}; // AWT's windows, on the page
  let input = null; // standard input of the running JVM

  // One message at a time, in order: a write sent while the workspace is
  // still loading lands after it. Input for a running JVM goes straight
  // to it.
  let queue = Promise.resolve();
  self.onmessage = ({ data }) => {
    if (data.type === "stdin") {
      if (input) data.data ? input.write(data.data) : input.end();
    } else if (data.type.startsWith("awt-")) {
      if (data.data && data.data[0] === 8) screen = { width: data.data[2], height: data.data[3] };
      toWindows(data);
    } else queue = queue.then(() => handle(data));
  };

  async function handle(m) {
    try {
      if (m.type === "init") await init(m);
      else if (m.type === "run") await run(m.line);
      else if (m.type === "write") {
        files.set(m.path, m.data);
        await changed();
      } else if (m.type === "delete") {
        files.delete(m.path);
        await changed();
      } else if (m.type === "read") post({ type: "file", id: m.id, path: m.path, data: files.get(m.path) || null });
      else if (m.type === "reset") {
        files = new Map(DEFAULT_FILES.map(([p, t]) => [p, encoder.encode(t)]));
        await changed();
      }
    } catch (e) {
      print(String(e && e.stack || e) + "\n", 2);
      if (m.type === "run") post({ type: "done", code: 1 });
    }
  }

  async function init(m) {
    screen = m.screen;
    files = await loadWorkspace();
    if (!files.size) files = new Map(DEFAULT_FILES.map(([p, t]) => [p, encoder.encode(t)]));
    await changed();

    post({ type: "status", text: "Downloading the JDK" });
    factory = self.createJava;
    const compiled = WebAssembly.compileStreaming(fetch("java.wasm" + query)).catch(async () =>
      WebAssembly.compile(await (await fetch("java.wasm" + query)).arrayBuffer()));
    [wasm, jdk] = await Promise.all([
      compiled,
      fetchBundle("jdk.bundle.gz" + query, (loaded, total) => post({ type: "progress", loaded, total })),
    ]);
    post({ type: "ready" });
  }

  // ---- the shell ---------------------------------------------------------

  async function run(line) {
    let code = 0;
    try {
      for (const [op, words] of parse(line)) {
        if (op === "&&" && code !== 0) continue;
        if (op === "||" && code === 0) continue;
        code = await redirected(words);
      }
    } finally {
      post({ type: "done", code });
    }
  }

  // A command with > file or >> file after it: its standard output goes
  // to the file.
  async function redirected(words) {
    const at = words.findIndex((w) => w === REDIRECT || w === APPEND);
    if (at < 0) return command(words.flatMap(glob));
    const target = words[at + 1];
    if (!target || target === REDIRECT || target === APPEND) {
      print("syntax error: no file after " + (words[at] === APPEND ? ">>" : ">") + "\n", 2);
      return 2;
    }
    const before = words[at] === APPEND && files.get(target) || new Uint8Array(0);
    capture = [before];
    let code;
    try {
      code = await command([...words.slice(0, at), ...words.slice(at + 2)].flatMap(glob));
    } finally {
      const chunks = capture;
      capture = null;
      const data = new Uint8Array(chunks.reduce((n, c) => n + c.length, 0));
      let offset = 0;
      for (const c of chunks) data.set(c, (offset += c.length) - c.length);
      files.set(target, data);
      await changed();
    }
    return code;
  }

  async function command(words) {
    const [name, ...args] = words;
    if (!name) return 0;
    if (name === "java" || TOOLS[name]) {
      post({ type: "phase", tool: name, args });
      return jvm(toolArgs(name, args, JVM_OPTIONS));
    }
    const builtin = BUILTINS[name];
    if (builtin) return builtin(args);
    print(name + ": command not found (try help)\n", 2);
    return 127;
  }

  async function jvm(args) {
    const result = await runJava({
      factory,
      jdk,
      args,
      workspace: [...files],
      stdin: (i) => { input = i; },
      stdout: (data) => out(data, 1),
      stderr: (data) => out(data, 2),
      windows: { screen, post, attach: (receive) => { toWindows = receive; } },
      options: {
        instantiateWasm(imports, done) {
          WebAssembly.instantiate(wasm, imports).then((instance) => done(instance, wasm));
          return {};
        },
      },
    });
    input = null;
    toWindows = () => {};
    files = new Map(result.workspace);
    await changed();
    return result.code;
  }

  const decoder = new TextDecoder();
  const BUILTINS = {
    help() {
      print([
        "The JDK tools run on OpenJDK compiled to WebAssembly:",
        "  java, javac, jar, javap, jdeps, jshell",
        "Files: ls, cat, rm, mv, cp, echo, clear",
        "Combine with && || ;  Redirect with > and >>.  Quote with ' or \".",
        "* matches file names.",
        "Upload jars with the Upload button, then: java -jar app.jar args",
        "",
      ].join("\n"));
      return 0;
    },
    ls(args) {
      const long = args.includes("-l");
      const dirs = args.filter((a) => !a.startsWith("-"));
      const names = [...files.keys()].filter((p) => !dirs.length || dirs.some((d) => p === d || p.startsWith(d.replace(/\/$/, "") + "/"))).sort();
      for (const p of names) print(long ? String(files.get(p).length).padStart(10) + "  " + p + "\n" : p + "\n");
      return 0;
    },
    cat(args) {
      let code = 0;
      for (const p of args) {
        if (files.has(p)) print(decoder.decode(files.get(p)));
        else {
          print("cat: " + p + ": No such file\n", 2);
          code = 1;
        }
      }
      return code;
    },
    async rm(args) {
      const recursive = args.some((a) => /^-[a-z]*r/.test(a));
      for (const p of args.filter((a) => !a.startsWith("-"))) {
        files.delete(p);
        if (recursive) for (const k of [...files.keys()]) if (k.startsWith(p.replace(/\/$/, "") + "/")) files.delete(k);
      }
      await changed();
      return 0;
    },
    async mv([from, to]) {
      if (!files.has(from)) return print("mv: " + from + ": No such file\n", 2), 1;
      files.set(to, files.get(from));
      files.delete(from);
      await changed();
      return 0;
    },
    async cp([from, to]) {
      if (!files.has(from)) return print("cp: " + from + ": No such file\n", 2), 1;
      files.set(to, files.get(from).slice());
      await changed();
      return 0;
    },
    echo(args) {
      print(args.join(" ") + "\n");
      return 0;
    },
    clear() {
      post({ type: "clear" });
      return 0;
    },
  };

  // Redirection markers in a command's words; parse never makes these from
  // text, where control characters can't appear unquoted.
  const REDIRECT = "\u0001>", APPEND = "\u0001>>";

  // Words and operators of a command line: [[op, words]], where op is how
  // the command joins the one before it ("&&", "||" or ";").
  function parse(line) {
    const commands = [];
    let words = [], word = null, quote = null, op = ";";
    const end = () => {
      if (word !== null) words.push(word);
      word = null;
    };
    for (let i = 0; i < line.length; i++) {
      const c = line[i];
      if (quote) {
        if (c === quote) quote = null;
        else if (c === "\\" && quote === '"' && i + 1 < line.length) word += line[++i];
        else word += c;
      } else if (c === "'" || c === '"') {
        quote = c;
        word = word || "";
      } else if (c === "\\" && i + 1 < line.length) word = (word || "") + line[++i];
      else if (/\s/.test(c)) end();
      else if (c === ">") {
        end();
        if (line[i + 1] === ">") i++, words.push(APPEND);
        else words.push(REDIRECT);
      }
      else if ((c === "&" || c === "|") && line[i + 1] === c || c === ";") {
        end();
        commands.push([op, words]);
        words = [];
        op = c === ";" ? ";" : c + c;
        if (c !== ";") i++;
      } else word = (word || "") + (c === "*" ? "\0" : c);
    }
    end();
    commands.push([op, words]);
    return commands;
  }

  // An unquoted * (marked \0 by parse) matches within a path segment.
  function glob(word) {
    if (!word.includes("\0")) return [word];
    const re = new RegExp("^" + word.split("\0").map((s) => s.replace(/[.+?^${}()|[\]\\]/g, "\\$&")).join("[^/]*") + "$");
    const matches = [...files.keys()].filter((p) => re.test(p)).sort();
    return matches.length ? matches : [word.replace(/\0/g, "*")];
  }

  // ---- the workspace, kept in IndexedDB ------------------------------------

  async function changed() {
    post({ type: "files", files: [...files].map(([p, d]) => [p, d.length]).sort() });
    await saveWorkspace(files);
  }

  function db() {
    return new Promise((resolve, reject) => {
      const open = indexedDB.open("browser-jvm", 1);
      open.onupgradeneeded = () => open.result.createObjectStore("files");
      open.onsuccess = () => resolve(open.result);
      open.onerror = () => reject(open.error);
    });
  }

  async function loadWorkspace() {
    try {
      const store = (await db()).transaction("files").objectStore("files");
      const [keys, values] = await Promise.all([request(store.getAllKeys()), request(store.getAll())]);
      return new Map(keys.map((k, i) => [k, values[i]]));
    } catch {
      return new Map();
    }
  }

  async function saveWorkspace(files) {
    try {
      const tx = (await db()).transaction("files", "readwrite");
      const store = tx.objectStore("files");
      store.clear();
      for (const [p, d] of files) store.put(d, p);
      await new Promise((resolve, reject) => {
        tx.oncomplete = resolve;
        tx.onerror = () => reject(tx.error);
      });
    } catch {
      // Private browsing, or storage refused: the workspace lasts the visit.
    }
  }

  function request(r) {
    return new Promise((resolve, reject) => {
      r.onsuccess = () => resolve(r.result);
      r.onerror = () => reject(r.error);
    });
  }
}

const DEFAULT_FILES = [["Main.java", `import java.util.Arrays;
import java.util.Scanner;
import java.util.stream.IntStream;

public class Main {
    public static void main(String[] args) {
        System.out.println("Hello from " + System.getProperty("java.vm.name")
            + " " + System.getProperty("java.version")
            + " on " + System.getProperty("os.arch"));
        System.out.println("args: " + Arrays.toString(args));

        var primes = IntStream.rangeClosed(2, 50)
            .filter(n -> IntStream.rangeClosed(2, (int) Math.sqrt(n)).noneMatch(d -> n % d == 0))
            .boxed().toList();
        System.out.println("primes: " + primes);

        System.out.print("What's your name? ");
        Scanner in = new Scanner(System.in);
        if (in.hasNextLine()) {
            System.out.println("Hi, " + in.nextLine() + "!");
        }
    }
}
`]];
