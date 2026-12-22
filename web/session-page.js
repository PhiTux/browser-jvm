// session.html: tries out session.js by hand. Not the IDE, only its engine.
"use strict";

const EXAMPLE = `import java.util.Scanner;

public class Konto {
    private static int anzahl = 0;
    private final String inhaber;
    private double stand;

    public Konto(String inhaber) {
        this.inhaber = inhaber;
        anzahl++;
    }

    public void einzahlen(double betrag) {
        if (betrag <= 0) {
            throw new IllegalArgumentException("Betrag muss positiv sein");
        }
        stand += betrag;
        System.out.println(inhaber + " hat jetzt " + stand);
    }

    public double getStand() {
        return stand;
    }

    public void ueberweisen(Konto ziel, double betrag) {
        stand -= betrag;
        ziel.einzahlen(betrag);
    }

    public void fragen() {
        System.out.print("Wie viel? ");
        einzahlen(new Scanner(System.in).nextDouble());
    }

    public void endlos() {
        while (true) { }
    }

    public static int getAnzahl() {
        return anzahl;
    }
}
`;

const $ = (id) => document.getElementById(id);
const decoders = { 1: new TextDecoder(), 2: new TextDecoder() };
let session;
const objects = new Map(); // id: { name, type }

function element(tag, text, more) {
  return Object.assign(document.createElement(tag), { textContent: text }, more);
}

function print(text, error) {
  const out = $("output");
  out.append(element("span", text, { className: error ? "error" : "" }));
  out.scrollTop = out.scrollHeight;
}

const status = (text) => { $("status").textContent = text; };

// Runs an action; what goes wrong is printed.
async function attempt(what, action) {
  const start = performance.now();
  status(what + " …");
  try {
    await action();
    status(`${what}: ${Math.round(performance.now() - start)} ms`);
  } catch (e) {
    print((e.exception ? e.exception.trace.trimEnd() : `${e.code || e.name}: ${e.message}`) + "\n", true);
    status(`${what}: ${e.code || "Fehler"}`);
  }
}

const show = (v) => v === null ? "(nicht lesbar)" : "id" in v ? `${v.type} #${v.id}`
  : "value" in v ? (v.type === "java.lang.String" || v.type === "char") && v.value !== null ? JSON.stringify(v.value) : String(v.value) : "void";

// "text", 'c', true, null, numbers, and names of objects on this page.
function parseArguments(text) {
  const words = text.match(/"(?:[^"\\]|\\.)*"|'[^']*'|[^,\s]+/g) || [];
  return words.map((w) => {
    if (w[0] === "'") return w.slice(1, -1);
    for (const [id, o] of objects) if (o.name === w) return { id };
    if (/^-?\d{16,}$/.test(w)) return BigInt(w);
    return JSON.parse(w);
  });
}

// A button per constructor or method, asking for arguments if it takes any.
function button(member, run) {
  const parameters = member.parameters.map((p) => `${p.genericType} ${p.name}`).join(", ");
  return element("button", `${member.name}(${parameters})`, {
    onclick() {
      let args = [];
      if (parameters) {
        const text = prompt(`${parameters}\n\nMit Komma getrennt, Text in "…", Objekte mit ihrem Namen:`);
        if (text === null) return;
        try {
          args = parseArguments(text);
        } catch {
          return print("Argumente nicht verstanden: " + text + "\n", true);
        }
      }
      attempt(member.name, () => run(member.signature, args));
    },
  });
}

const isStatic = (m) => m.modifiers.includes("static");
const isPrivate = (m) => m.modifiers.includes("private");

async function call(target, signature, args) {
  const result = await session.invoke(target, signature, args);
  if (result.type !== "void") print(`→ ${show(result)}\n`);
  if (result.id) add(result);
}

function add({ id, type }) {
  if (!objects.has(id)) objects.set(id, { name: type.replace(/.*[.$]/, "").replace(/\W/g, "").toLowerCase() + id, type });
  drawObjects();
}

async function drawObjects() {
  const rows = [];
  for (const [id, { name, type }] of [...objects]) {
    const row = element("div", "", { className: "item" });
    row.append(element("b", `${name}: ${type}`));
    row.append(element("button", "Inspizieren", { onclick: () => attempt("Inspizieren", () => inspect(id)) }));
    row.append(element("button", "Entfernen", {
      onclick: () => attempt("Entfernen", async () => {
        await session.release(id);
        objects.delete(id);
        drawObjects();
      }),
    }));
    if (!type.endsWith("[]")) {
      const { methods } = await session.describeClass(type);
      for (const m of methods) if (!isStatic(m) && !isPrivate(m)) row.append(button(m, (s, a) => call(id, s, a)));
    }
    rows.push(row);
  }
  $("objects").replaceChildren(...rows);
}

async function inspect(target) {
  const { type, fields, elements } = await session.inspect(target);
  const table = element("table", "");
  const rows = fields ? fields.map((f) => [`${f.modifiers.join(" ")} ${f.genericType} ${f.name}`, f.value])
    : elements.map((v, i) => [`[${i}]`, v]);
  for (const [name, value] of rows) {
    const row = table.insertRow();
    row.insertCell().textContent = name;
    const cell = row.insertCell();
    cell.textContent = show(value);
    if (value && value.id) cell.append(" ", element("button", "→", { onclick: () => attempt("Inspizieren", () => inspect(value.id)) }));
  }
  $("inspector").replaceChildren(element("b", type), table);
}

async function drawClasses() {
  const rows = [];
  for (const { name } of await session.listClasses()) {
    const c = await session.describeClass(name);
    const row = element("div", "", { className: "item" });
    row.append(element("b", name));
    if (!c.modifiers.includes("abstract")) {
      for (const k of c.constructors) {
        const b = button(k, async (signature, args) => add(await session.construct(name, args, { signature })));
        b.prepend("new ");
        row.append(b);
      }
    }
    for (const m of c.methods) if (isStatic(m) && !isPrivate(m)) row.append(button(m, (s, a) => call(name, s, a)));
    row.append(element("button", "Statische Felder", { onclick: () => attempt("Inspizieren", () => inspect(name)) }));
    rows.push(row);
  }
  $("classes").replaceChildren(...rows);
}

function forgetObjects() {
  objects.clear();
  $("objects").replaceChildren();
  $("inspector").replaceChildren();
}

$("source").value = EXAMPLE;

$("compile").onclick = () => attempt("Übersetzen", async () => {
  const text = $("source").value;
  const name = (text.match(/\b(?:class|interface|enum|record)\s+(\w+)/) || [, "Main"])[1];
  const { success, diagnostics } = await session.compile({ [name + ".java"]: text });
  for (const d of diagnostics) print(`${d.file || ""}:${d.line || ""}: ${d.kind}: ${d.message}\n`, d.kind === "error");
  if (!success) return;
  forgetObjects();
  await drawClasses();
});

$("stop").onclick = () => attempt("Stopp", async () => {
  const { restarted } = await session.stop();
  print(restarted ? "[JVM neu gestartet, Objekte verworfen]\n" : "[gestoppt, Objekte erhalten]\n");
});

$("reset").onclick = () => attempt("Zurücksetzen", async () => {
  await session.reset();
  forgetObjects();
});

$("input").onsubmit = (e) => {
  e.preventDefault();
  const line = $("line").value + "\n";
  $("line").value = "";
  print(line);
  session.input(line).catch((e) => print(e.message + "\n", true));
};

// Threads need cross-origin isolation, which sw.js provides after a reload.
async function isolate() {
  if (crossOriginIsolated) return true;
  if (!navigator.serviceWorker) return false;
  await navigator.serviceWorker.register("sw.js");
  await navigator.serviceWorker.ready;
  if (sessionStorage.getItem("isolating")) return false;
  sessionStorage.setItem("isolating", "1");
  location.reload();
  return new Promise(() => {});
}

(async () => {
  try {
    if (!await isolate()) throw new Error("Die Seite ist nicht cross-origin-isoliert; ohne das gibt es keine Threads.");
    sessionStorage.removeItem("isolating");
    const start = performance.now();
    const runtime = await loadRuntime({
      onProgress: (loaded) => status(`JDK wird geladen: ${(loaded / 1e6).toFixed(1)} MB`),
    });
    const loaded = performance.now();
    session = await JavaSession.start({
      runtime,
      windows: new JavaWindows(),
      onOutput: (fd, bytes) => print(decoders[fd].decode(bytes, { stream: true }), fd === 2),
      onRestart: forgetObjects,
    });
    status(`Bereit. Laden ${Math.round(loaded - start)} ms, JVM-Start ${Math.round(performance.now() - loaded)} ms`);
    for (const id of ["compile", "stop", "reset"]) $(id).disabled = false;
  } catch (e) {
    status("Fehler: " + e.message);
  }
})();
