// The page: editor, files, terminal. Commands run in runner.js, a worker,
// which runs the JDK; this side only shows things and passes input along.
"use strict";

const BUILD = document.querySelector('meta[name="build"]').content;
const $ = (id) => document.getElementById(id);
const ui = {
  status: $("status"), statusText: $("status-text"), progress: $("progress"),
  files: $("files"), upload: $("upload"), newFile: $("new-file"), reset: $("reset"),
  fileName: $("file-name"), args: $("args"), run: $("run"), runLabel: $("run-label"), busy: $("busy"), stop: $("stop"),
  editor: $("editor"), code: $("code"), highlight: $("highlight").firstChild, binary: $("binary"),
  output: $("output"), clear: $("clear"), promptLine: $("prompt-line"), prompt: $("prompt"), input: $("input"),
};

let worker = null;
let ready = false, running = false;
let files = []; // [[path, size]]
let current = localStorage.getItem("current") || "Main.java";
let opened = false; // the editor has shown a file since the page loaded
let dirty = false; // editor has changes the worker hasn't seen
let nextReadId = 1;
const reads = new Map();

// ---- terminal --------------------------------------------------------------

const decoders = { 1: new TextDecoder(), 2: new TextDecoder() };

function write(text, cls) {
  const atBottom = ui.output.scrollHeight - ui.output.scrollTop - ui.output.clientHeight < 40;
  const last = ui.output.lastChild;
  if (last && last.className === (cls || "") && last.textContent.length < 4096) last.textContent += text;
  else {
    const span = document.createElement("span");
    if (cls) span.className = cls;
    span.textContent = text;
    ui.output.append(span);
  }
  // Keep the terminal from growing without bound.
  while (ui.output.childNodes.length > 2000) ui.output.firstChild.remove();
  if (atBottom) ui.output.scrollTop = ui.output.scrollHeight;
}

function setStatus(text, state) {
  ui.statusText.textContent = text;
  ui.status.className = state || "";
}

// ---- stdin -----------------------------------------------------------------

// Bytes for the running program; null ends its input.
function sendStdin(bytes) {
  if (bytes) worker.postMessage({ type: "stdin", data: bytes }, [bytes.buffer]);
  else worker.postMessage({ type: "stdin", data: null });
}

// ---- the worker ------------------------------------------------------------

const windows = new JavaWindows();

function startWorker() {
  ready = false;
  worker = new Worker("runner.js?v=" + encodeURIComponent(BUILD));
  worker.onmessage = ({ data: m }) => handlers[m.type](m);
  worker.onerror = (e) => {
    setStatus("The worker failed: " + (e.message || "see the console"), "error");
  };
  windows.post = (m) => worker.postMessage(m);
  worker.postMessage({ type: "init", screen: windows.screen });
  setStatus("Loading");
}

const handlers = {
  awt: (m) => windows.receive(m),
  "awt-pixels": (m) => windows.receive(m),
  status: (m) => setStatus(m.text),
  phase(m) {
    busy(phaseText(m.tool, m.args), PHASE_LABELS[m.tool] || "Running");
  },
  progress(m) {
    ui.progress.hidden = false;
    if (m.total) {
      ui.progress.max = m.total;
      ui.progress.value = m.loaded;
    }
    setStatus("Downloading the JDK: " + mb(m.loaded) + (m.total ? " of " + mb(m.total) : ""));
  },
  ready() {
    ready = true;
    ui.progress.hidden = true;
    setStatus("Ready", "ready");
    updateButtons();
    if (dirty) save();
    ui.input.focus();
  },
  out(m) {
    write(decoders[m.fd].decode(m.data, { stream: true }), m.fd === 2 ? "err" : "");
  },
  done(m) {
    for (const fd of [1, 2]) {
      const rest = decoders[fd].decode();
      if (rest) write(rest, fd === 2 ? "err" : "");
    }
    windows.clear();
    if (m.code) write("[exit " + m.code + "]\n", "note");
    running = false;
    busy(null);
    setStatus("Ready", "ready");
    updateButtons();
    if (dirty) save();
  },
  files(m) {
    files = m.files;
    renderFiles();
    if (!opened && files.some(([p]) => p === current)) {
      opened = true;
      open(current);
    } else if (!files.some(([p]) => p === current) && !dirty) {
      opened = true;
      const java = files.find(([p]) => p.endsWith(".java"));
      open(java ? java[0] : files[0] ? files[0][0] : null);
    }
  },
  file(m) {
    const resolve = reads.get(m.id);
    reads.delete(m.id);
    resolve(m.data);
  },
  clear: () => { ui.output.textContent = ""; },
};

function readFile(path) {
  const id = nextReadId++;
  return new Promise((resolve) => {
    reads.set(id, resolve);
    worker.postMessage({ type: "read", id, path });
  });
}

function run(line) {
  if (!ready || running) return;
  running = true;
  updateButtons();
  busy("Running", "Running");
  write("$ " + line + "\n", "cmd");
  worker.postMessage({ type: "run", line });
}

// Stop a JVM: end the worker and every thread with it, then start over.
// The workspace is as the last finished command left it.
function stop() {
  if (!running) return;
  worker.terminate();
  windows.clear();
  running = false;
  busy(null);
  write("^C\n[stopped]\n", "note");
  startWorker();
  updateButtons();
}

// What the running command is doing, with the time it has taken so far,
// in the status and on the Run button; busy(null) when it's done.
const PHASE_LABELS = { javac: "Compiling", java: "Running", jar: "Packing", jshell: "jshell" };
let busyTimer = 0, busySince = 0, busyText = "";
function busy(text, label) {
  clearInterval(busyTimer);
  ui.busy.hidden = !text;
  ui.run.classList.toggle("busy", !!text);
  ui.runLabel.textContent = text ? label + "\u2026" : "Run";
  if (!text) return;
  busySince = performance.now(); // time per phase: compiling, then running
  busyText = text;
  const tick = () => {
    const s = (performance.now() - busySince) / 1000;
    setStatus(busyText + (s >= 0.5 ? " \u00b7 " + s.toFixed(1) + "s" : ""), "busy");
  };
  tick();
  busyTimer = setInterval(tick, 100);
}
function phaseText(tool, args) {
  if (tool === "javac") return "Compiling " + (args.filter((a) => a.endsWith(".java")).join(", ") || "with javac");
  if (tool === "java") {
    const jar = args.indexOf("-jar");
    const main = jar >= 0 ? args[jar + 1] : args.find((a, i) => !a.startsWith("-") && !["-cp", "-classpath", "--class-path", "-p", "--module-path"].includes(args[i - 1]));
    return "Running " + (main || "java");
  }
  return "Running " + tool;
}

function updateButtons() {
  ui.run.disabled = !ready || running || !runCommand();
  ui.stop.disabled = !running;
  ui.prompt.textContent = running ? ">" : "$";
  ui.prompt.className = running ? "stdin" : "";
  ui.input.placeholder = running ? "input for the program (Ctrl+D ends it)" : "javac Main.java && java Main";
}

// ---- files and the editor --------------------------------------------------

const TEXT = /\.(java|txt|md|properties|json|xml|csv|mf|html|css|js|kt|sh|yaml|yml|toml|gradle)$/i;
const encoder = new TextEncoder();

function renderFiles() {
  ui.files.textContent = "";
  for (const [path, size] of files) {
    const li = document.createElement("li");
    li.className = path === current ? "current" : "";
    li.title = path;
    const name = document.createElement("span");
    name.className = "name";
    name.textContent = path;
    const sz = document.createElement("span");
    sz.className = "size";
    sz.textContent = size < 1024 ? size + " B" : (size / 1024).toFixed(size < 10240 ? 1 : 0) + " KB";
    const down = document.createElement("button");
    down.textContent = "↓";
    down.title = "Download " + path;
    down.onclick = (e) => {
      e.stopPropagation();
      download(path);
    };
    const del = document.createElement("button");
    del.textContent = "×";
    del.title = "Delete " + path;
    del.onclick = (e) => {
      e.stopPropagation();
      if (path === current) {
        dirty = false;
        current = null;
      }
      worker.postMessage({ type: "delete", path });
    };
    li.append(name, sz, down, del);
    li.onclick = () => open(path);
    ui.files.append(li);
  }
}

async function open(path) {
  if (dirty) save();
  current = path;
  if (path) localStorage.setItem("current", path);
  ui.fileName.textContent = path || "No file";
  renderFiles();
  updateButtons();
  if (!path) {
    ui.code.hidden = true;
    ui.binary.hidden = true;
    return;
  }
  const size = (files.find(([p]) => p === path) || [])[1] || 0;
  if (TEXT.test(path) && size < 2 << 20) {
    const data = await readFile(path);
    if (current !== path) return;
    ui.editor.value = data ? new TextDecoder().decode(data) : "";
    paint();
    ui.code.hidden = false;
    ui.binary.hidden = true;
  } else {
    ui.code.hidden = true;
    ui.binary.hidden = false;
    ui.binary.innerHTML = "";
    const p = document.createElement("p");
    p.textContent = path + " is a binary file (" + size.toLocaleString() + " bytes).";
    ui.binary.append(p);
    if (path.endsWith(".jar")) {
      const hint = document.createElement("p");
      hint.innerHTML = "Run sets the arguments after <code></code>. You can also type commands in the terminal, for example <code></code>";
      hint.querySelectorAll("code")[0].textContent = "java -jar " + path;
      hint.querySelectorAll("code")[1].textContent = "jar tf " + path;
      ui.binary.append(hint);
    }
  }
}

function save() {
  if (!current || ui.code.hidden || !dirty) return;
  if (running) return; // sent when the command finishes
  dirty = false;
  worker.postMessage({ type: "write", path: current, data: encoder.encode(ui.editor.value) });
}

// Draw the highlighted copy of the text and keep it under the textarea's.
function paint() {
  // A trailing newline needs a line after it to take up height.
  ui.highlight.innerHTML = highlight(current, ui.editor.value) + "\n";
  scrolled();
}
function scrolled() {
  ui.highlight.style.transform = `translate(${-ui.editor.scrollLeft}px, ${-ui.editor.scrollTop}px)`;
}
ui.editor.addEventListener("scroll", scrolled);

let saveTimer = 0;
ui.editor.addEventListener("input", () => {
  paint();
  dirty = true;
  clearTimeout(saveTimer);
  saveTimer = setTimeout(save, 600);
});

ui.editor.addEventListener("keydown", (e) => {
  if (e.key === "Tab" && !e.metaKey && !e.ctrlKey) {
    e.preventDefault();
    document.execCommand("insertText", false, "    ");
  } else if (e.key === "Enter" && (e.metaKey || e.ctrlKey)) {
    e.preventDefault();
    ui.run.click();
  } else if (e.key === "s" && (e.metaKey || e.ctrlKey)) {
    e.preventDefault();
    save();
  }
});

// What Run does for the open file: compile and run a source file, run a jar.
function runCommand() {
  if (!current) return null;
  const args = ui.args.value.trim();
  const tail = args ? " " + args : "";
  if (current.endsWith(".java")) {
    const source = ui.editor.value;
    const pkg = (source.match(/^\s*package\s+([\w.]+)\s*;/m) || [])[1];
    const cls = current.split("/").pop().replace(/\.java$/, "");
    return "javac -d . " + quote(current) + " && java " + (pkg ? pkg + "." : "") + cls + tail;
  }
  if (current.endsWith(".jar")) return "java -jar " + quote(current) + tail;
  return null;
}

function quote(word) {
  return /^[\w./-]+$/.test(word) ? word : "'" + word.replace(/'/g, "'\\''") + "'";
}

ui.run.onclick = () => {
  const command = runCommand();
  if (!command) return;
  if (dirty) {
    dirty = false;
    worker.postMessage({ type: "write", path: current, data: encoder.encode(ui.editor.value) });
  }
  run(command);
};
ui.args.addEventListener("keydown", (e) => {
  if (e.key === "Enter") ui.run.click();
});
ui.args.value = localStorage.getItem("args") || "";
ui.args.addEventListener("input", () => localStorage.setItem("args", ui.args.value));
ui.stop.onclick = stop;
ui.clear.onclick = () => { ui.output.textContent = ""; };

ui.newFile.onclick = () => {
  const name = prompt("New file name", "Hello.java");
  if (!name) return;
  const cls = name.replace(/^.*\//, "").replace(/\.java$/, "");
  const text = name.endsWith(".java") && /^[A-Za-z_$][\w$]*$/.test(cls)
    ? "public class " + cls + " {\n    public static void main(String[] args) {\n        System.out.println(\"Hello from " + cls + "\");\n    }\n}\n"
    : "";
  if (dirty) save();
  dirty = false;
  current = name;
  worker.postMessage({ type: "write", path: name, data: encoder.encode(text) });
  open(name);
};

ui.upload.onchange = async () => {
  for (const file of ui.upload.files) {
    const data = new Uint8Array(await file.arrayBuffer());
    worker.postMessage({ type: "write", path: file.name, data }, [data.buffer]);
    write("uploaded " + file.name + " (" + data.length.toLocaleString() + " bytes)\n", "note");
  }
  const last = ui.upload.files[ui.upload.files.length - 1];
  ui.upload.value = "";
  if (last) setTimeout(() => open(last.name), 100);
};

ui.reset.onclick = () => {
  if (!confirm("Replace every file in the workspace with the example?")) return;
  dirty = false;
  current = "Main.java";
  worker.postMessage({ type: "reset" });
  setTimeout(() => open("Main.java"), 100);
};

async function download(path) {
  if (path === current && dirty) save();
  const data = await readFile(path);
  if (!data) return;
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([data]));
  a.download = path.split("/").pop();
  a.click();
  setTimeout(() => URL.revokeObjectURL(a.href), 1000);
}

// ---- the command line ------------------------------------------------------

const history = JSON.parse(localStorage.getItem("history") || "[]");
let historyAt = history.length;

ui.promptLine.onsubmit = (e) => {
  e.preventDefault();
  const line = ui.input.value;
  ui.input.value = "";
  if (running) {
    write(line + "\n", "cmd");
    sendStdin(encoder.encode(line + "\n"));
    return;
  }
  if (!line.trim()) return;
  if (history[history.length - 1] !== line) history.push(line);
  history.splice(0, history.length - 200);
  localStorage.setItem("history", JSON.stringify(history));
  historyAt = history.length;
  if (dirty) save();
  if (!ready) {
    write("The JDK is still loading.\n", "note");
    return;
  }
  run(line);
};

ui.input.addEventListener("keydown", (e) => {
  if (e.ctrlKey && e.key === "c" && running && !window.getSelection().toString()) {
    e.preventDefault();
    stop();
  } else if (e.ctrlKey && e.key === "d" && running) {
    e.preventDefault();
    if (ui.input.value) sendStdin(encoder.encode(ui.input.value));
    ui.input.value = "";
    sendStdin(null);
  } else if (e.ctrlKey && e.key === "l") {
    e.preventDefault();
    ui.output.textContent = "";
  } else if (!running && (e.key === "ArrowUp" || e.key === "ArrowDown")) {
    e.preventDefault();
    historyAt = Math.max(0, Math.min(history.length, historyAt + (e.key === "ArrowUp" ? -1 : 1)));
    ui.input.value = history[historyAt] || "";
  }
});

ui.output.addEventListener("click", () => {
  if (!window.getSelection().toString()) ui.input.focus();
});

function mb(bytes) {
  return (bytes / 1048576).toFixed(1) + " MB";
}

// ---- start -----------------------------------------------------------------

// Threads need cross-origin isolation, which sw.js provides. The first
// visit loads before the service worker controls the page: reload once.
async function isolate() {
  if (!("serviceWorker" in navigator)) return crossOriginIsolated;
  try {
    await navigator.serviceWorker.register("sw.js");
    await navigator.serviceWorker.ready;
  } catch (e) {
    console.warn("service worker:", e);
  }
  if (crossOriginIsolated) {
    sessionStorage.removeItem("isolating");
    return true;
  }
  if (!sessionStorage.getItem("isolating")) {
    sessionStorage.setItem("isolating", "1");
    location.reload();
    await new Promise(() => {});
  }
  return false;
}

(async () => {
  if (!(await isolate())) {
    setStatus("This browser won't give the page SharedArrayBuffer, which the JVM's threads need.", "error");
    write("Cross-origin isolation is unavailable here (private browsing can block service workers). Try a current Chrome, Edge, Firefox or Safari window.\n", "err");
    return;
  }
  write("OpenJDK 27 on WebAssembly. Type help for commands; Run compiles and runs the open file.\n", "note");
  startWorker();
})();
