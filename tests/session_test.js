// The session API, end to end: what an IDE does with one JVM that stays up.
//
// usage: session_test.js <site dir> <session.jar>
//        session_test.js --native <java home> <session.jar>   see native_runtime.js
"use strict";

const assert = require("assert/strict");
const { JavaSession, loadNodeRuntime } = require("../web/session.js");

const cases = require("./complete_cases.js");

const native = process.argv[2] === "--native";
const [where, jar] = process.argv.slice(native ? 3 : 2);

const SOURCES = {
  "Konto.java": `import java.util.ArrayList;
import java.util.List;

public class Konto {
    private static int anzahl = 0;
    private final String inhaber;
    private double stand;
    private long nummer = 9007199254740993L;
    private int[] zahlen = {1, 2, 3};
    private List<String> buchungen = new ArrayList<>();
    private Konto partner;

    public Konto(String inhaber, double stand) {
        this.inhaber = inhaber;
        this.stand = stand;
        anzahl++;
    }

    public void einzahlen(double betrag) {
        if (betrag <= 0) {
            throw new IllegalArgumentException("Betrag muss positiv sein");
        }
        stand += betrag;
        buchungen.add("+" + betrag);
        System.out.println("Eingezahlt für " + inhaber + ": " + betrag);
    }

    public double getStand() { return stand; }
    public void setPartner(Konto partner) { this.partner = partner; }
    public Konto getPartner() { return partner; }
    public static int getAnzahl() { return anzahl; }
    public int summe(int... werte) { int s = 0; for (int w : werte) s += w; return s; }
    public long plus(long a) { return nummer + a; }
    public char zeichen(char c) { return c; }
    public String art(int x) { return "int"; }
    public String art(String x) { return "String"; }
    private int geheim() { return 42; }
}
`,
  "Sparkonto.java": `public class Sparkonto extends Konto {
    private double zins = 1.5;
    public Sparkonto(String inhaber) { super(inhaber, 0); }
}
`,
  "form/Form.java": `package form;
public abstract class Form { public abstract double flaeche(); }
`,
  "Programm.java": `import java.nio.file.*;
import java.util.Scanner;

public class Programm {
    public static void main(String[] args) {
        System.out.print("Name? ");
        System.out.println("Hallo " + new Scanner(System.in).nextLine() + args.length);
    }
    public static void endlos() { while (true) { } }
    public static void schlafen() throws Exception { Thread.sleep(1000000); }
    public static void hintergrund() { new Thread(() -> { while (true) { } }).start(); }
    public static int aufraeumen() { System.gc(); return 1; }
    public static void ende() { System.exit(3); }
    public static int tief(int n) { return tief(n + 1) + 1; }
    public static void schreiben() throws Exception { Files.writeString(Path.of("daten.txt"), "Größe"); }
    public static String lesen() throws Exception { return Files.readString(Path.of("daten.txt")); }
}
`,
};

const timings = [];
async function timed(name, run) {
  const start = performance.now();
  const result = await run();
  timings.push(`${name}: ${Math.round(performance.now() - start)} ms`);
  return result;
}

const code = (expected) => (e) => {
  assert.equal(e.code, expected, String(e.stack));
  return true;
};

async function main() {
  const runtime = native ? require("./native_runtime.js")(where, jar) : loadNodeRuntime(where, { jar });
  let output = "";
  const restarts = [];
  const decoder = new TextDecoder();
  const s = await timed("start", () => JavaSession.start({
    runtime,
    onOutput: (fd, bytes) => { output += decoder.decode(bytes); },
    onRestart: ({ reason }) => restarts.push(reason),
  }).catch((e) => {
    console.error(output);
    throw e;
  }));
  const said = async (text) => {
    for (let i = 0; !output.includes(text); i++) {
      if (i > 500) throw new Error(`no ${JSON.stringify(text)} in ${JSON.stringify(output)}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  };

  const tests = {
    async "compile errors have a file and line"() {
      const broken = await timed("first compile", () => s.compile({ "A.java": "class A {\n  int x = \"text\";\n  void f() { g(); }\n}\n" }));
      assert.equal(broken.success, false);
      assert.deepEqual(broken.diagnostics.map((d) => [d.kind, d.file, d.line, d.column]), [["error", "A.java", 2, 11], ["error", "A.java", 3, 14]]);
      assert.match(broken.diagnostics[0].message, /incompatible types/);
    },
    async "compile and describe"() {
      const { success, diagnostics, classFiles } = await timed("compile", () => s.compile(SOURCES));
      assert.equal(success, true, JSON.stringify(diagnostics));
      assert.deepEqual(Object.keys(classFiles), ["Konto", "Programm", "Sparkonto", "form.Form"]);
      assert.equal(classFiles.Konto[0], 0xca);
      const classes = await s.listClasses();
      assert.deepEqual(classes.map((c) => [c.name, c.superclass]), [["Konto", "java.lang.Object"], ["Programm", "java.lang.Object"], ["Sparkonto", "Konto"], ["form.Form", "java.lang.Object"]]);
      assert.deepEqual(classes[3].modifiers, ["public", "abstract"]);
      const konto = await s.describeClass("Konto");
      assert.deepEqual(konto.constructors.map((k) => [k.signature, k.parameters.map((p) => p.name)]), [["Konto(java.lang.String,double)", ["inhaber", "stand"]]]);
      const method = (name) => konto.methods.find((m) => m.name === name);
      assert.deepEqual(method("getAnzahl").modifiers, ["public", "static"]);
      assert.deepEqual([method("summe").signature, method("summe").modifiers, method("summe").varArgs], ["summe(int[])", ["public"], true]);
      assert.equal(konto.fields.find((f) => f.name === "buchungen").genericType, "java.util.List<java.lang.String>");
      assert.ok((await s.describeClass("java.lang.Object")).methods.some((m) => m.name === "toString"));
      await assert.rejects(s.describeClass("Gibtsnicht"), code("no-such-class"));
    },
    async "objects, calls and arguments"() {
      const a = await timed("construct", () => s.construct("Konto", ["Ada", 100]));
      assert.equal(a.type, "Konto");
      output = "";
      assert.deepEqual(await timed("invoke", () => s.invoke(a, "einzahlen", [50.5])), { type: "void" });
      assert.equal(output, "Eingezahlt für Ada: 50.5\n");
      assert.deepEqual(await s.invoke(a, "getStand"), { type: "double", value: 150.5 });
      const b = await s.construct("Sparkonto", ["Grace"]);
      await s.invoke(a, "setPartner", [b]);
      assert.deepEqual(await s.invoke(a, "getPartner"), b);
      assert.deepEqual(await s.invoke("Konto", "getAnzahl"), { type: "int", value: 2 });
      assert.equal((await s.invoke(b, "geheim")).value, 42);
      assert.equal((await s.invoke(a, "summe", [[1, 2, 3]])).value, 6);
      assert.equal((await s.invoke(a, "plus", [2n])).value, "9007199254740995");
      assert.equal((await s.invoke(a, "zeichen", ["ß"])).value, "ß");
      assert.equal((await s.invoke(a, "art(java.lang.String)", ["x"])).value, "String");
      assert.match((await s.invoke(a, "toString")).value, /^Konto@/);
      await assert.rejects(s.invoke(a, "art", ["x"]), code("bad-argument"));
      await assert.rejects(s.invoke(a, "summe", [["x"]]), code("bad-argument"));
      await assert.rejects(s.invoke(a, "fehlt"), code("no-such-member"));
      await assert.rejects(s.construct("form.Form"), code("bad-argument"));
      await assert.rejects(s.invoke(a, "einzahlen", [-1]), (e) => {
        code("exception")(e);
        assert.equal(e.exception.type, "java.lang.IllegalArgumentException");
        assert.equal(e.exception.message, "Betrag muss positiv sein");
        assert.deepEqual(e.exception.frames, [{ class: "Konto", method: "einzahlen", file: "Konto.java", line: 21 }]);
        assert.equal(e.exception.trace.trim(), "java.lang.IllegalArgumentException: Betrag muss positiv sein\n\tat Konto.einzahlen(Konto.java:21)");
        return true;
      });
      s.a = a;
      s.b = b;
    },
    async "inspect"() {
      const { type, fields } = await timed("inspect", () => s.inspect(s.a));
      const value = (name) => fields.find((f) => f.name === name).value;
      assert.equal(type, "Konto");
      assert.deepEqual(value("inhaber"), { type: "java.lang.String", value: "Ada" });
      assert.deepEqual(fields.find((f) => f.name === "stand").modifiers, ["private"]);
      assert.equal(value("stand").value, 150.5);
      assert.equal(value("nummer").value, "9007199254740993");
      assert.equal(value("partner").id, s.b.id);
      assert.deepEqual((await s.inspect(value("zahlen"), { offset: 1, limit: 1 })).elements, [{ type: "int", value: 2 }]);
      const list = await s.inspect(value("buchungen"));
      assert.equal(list.fields.find((f) => f.name === "size").value.value, 1);
      assert.ok((await s.inspect(s.b)).fields.some((f) => f.name === "stand" && f.declaringClass === "Konto"));
      assert.deepEqual((await s.inspect("Konto")).fields.map((f) => [f.name, f.value.value]), [["anzahl", 2]]);
      assert.equal(await s.release(s.a), true);
      await assert.rejects(s.inspect(s.a), code("no-such-object"));
    },
    async "a failed compile keeps the objects, a good one drops them"() {
      assert.equal((await s.compile({ "Konto.java": "class Konto {" })).success, false);
      assert.equal((await s.invoke(s.b, "getStand")).value, 0);
      await timed("compile again", () => s.compile(SOURCES));
      await assert.rejects(s.invoke(s.b, "getStand"), code("no-such-object"));
      assert.equal((await s.invoke("Konto", "getAnzahl")).value, 0);
      await s.construct("Konto", ["x", 1]);
      await s.reset();
      assert.equal((await s.invoke("Konto", "getAnzahl")).value, 0);
    },
    async "standard input"() {
      output = "";
      const run = s.invoke("Programm", "main", [["a", "b"]]);
      await said("Name? ");
      await s.input("Jürgen\n");
      await run;
      assert.equal(output, "Name? Hallo Jürgen2\n");
      const ended = s.invoke("Programm", "main", [[]]);
      await s.endInput();
      await assert.rejects(ended, (e) => e.exception.type === "java.util.NoSuchElementException");
    },
    async "files"() {
      await s.invoke("Programm", "schreiben");
      assert.equal(new TextDecoder().decode(await s.readFile("daten.txt")), "Größe");
      await s.writeFile("daten.txt", "neu");
      assert.equal((await s.invoke("Programm", "lesen")).value, "neu");
      assert.deepEqual(Object.keys(await s.readFiles()), ["daten.txt"]);
      await assert.rejects(s.readFile("../session/session.jar"), code("bad-argument"));
    },
    async "class files are in the project's directory"() {
      const dir = (at = "") => s.invoke("Ordner", "liste", [at]).then(({ value }) => value);
      const own = { ...SOURCES, "Ordner.java": `public class Ordner {
    static class Innen {}
    public static String liste(String ort) {
        String[] namen = new java.io.File(System.getProperty("user.dir"), ort).list((d, n) -> n.endsWith(".class"));
        if (namen == null) return "";
        java.util.Arrays.sort(namen);
        return String.join(" ", namen);
    }
    public static void hintergrund() { new Thread(() -> { while (true) { } }).start(); }
}
` };
      const all = "Konto.class Ordner$Innen.class Ordner.class Programm.class Sparkonto.class";
      const { classFiles } = await timed("compile with one more class", () => s.compile(own));
      assert.deepEqual([await dir(), await dir("form")], [all, "Form.class"]);
      assert.deepEqual(await s.readFile("form/Form.class"), classFiles["form.Form"]);
      assert.deepEqual(Object.keys(await s.readFiles()), ["daten.txt"]);

      // Not those that were only loaded, also in the next JVM.
      const { classFiles: { Geheim } } = await s.compile({ ...own, "Geheim.java": "class Geheim { }" });
      await s.compile(own);
      await assert.rejects(s.describeClass("Geheim"), code("no-such-class"));
      await s.loadClasses({ ...classFiles, Geheim });
      assert.equal((await s.describeClass("Geheim")).name, "Geheim");
      assert.equal(await dir(), all);
      await s.setLibraries({});
      assert.equal((await s.describeClass("Geheim")).name, "Geheim");
      assert.deepEqual([await dir(), await dir("form")], [all, "Form.class"]);
      assert.deepEqual(Object.keys(await s.readFiles()), ["daten.txt"]);

      // Gone with their classes, also if that takes another JVM.
      await s.invoke("Ordner", "hintergrund");
      const { "Sparkonto.java": _, "form/Form.java": __, ...fewer } = own;
      await s.compile(fewer);
      assert.deepEqual(restarts.splice(0), ["libraries", "threads"]);
      assert.deepEqual([await dir(), await dir("form")], [all.replace(" Sparkonto.class", ""), ""]);
      await assert.rejects(s.describeClass("form.Form"), code("no-such-class"));
      assert.equal((await s.compile({ "A.java": "class A {" })).success, false);
      assert.equal(await dir(), all.replace(" Sparkonto.class", ""));

      // A file in the way of a package does not stop anything.
      await s.writeFile("paket", "x");
      assert.equal((await s.compile({ ...SOURCES, "paket/P.java": "package paket; public class P { public static int f() { return 5; } }" })).success, true);
      assert.equal((await s.invoke("paket.P", "f")).value, 5);
      await s.setLibraries({});
      assert.deepEqual(restarts.splice(0), ["libraries"]);
      assert.equal((await s.invoke("paket.P", "f")).value, 5);
      await s.deleteFile("paket");
      await s.compile(SOURCES);
      assert.deepEqual(Object.keys(await s.readFiles()), ["daten.txt"]);
    },
    async "stop by interrupt keeps the objects"() {
      const k = await s.construct("Konto", ["Ada", 7]);
      const sleeping = assert.rejects(s.invoke("Programm", "schlafen"), code("stopped"));
      await assert.rejects(s.invoke(k, "getStand"), code("busy"));
      await assert.rejects(s.compile(SOURCES), code("busy"));
      assert.equal((await s.inspect(k)).fields.length > 5, true);
      assert.deepEqual(await timed("stop by interrupt", () => s.stop()), { restarted: false });
      await sleeping;
      assert.equal((await s.invoke(k, "getStand")).value, 7);
      assert.deepEqual(restarts, []);
    },
    async "stop an endless loop"() {
      const k = await s.construct("Konto", ["Ada", 7]);
      const endless = assert.rejects(s.invoke("Programm", "endlos"), code("stopped"));
      await new Promise((r) => setTimeout(r, 300));
      assert.deepEqual(await timed("stop an endless loop", () => s.stop()), { restarted: true });
      await endless;
      assert.deepEqual(restarts.splice(0), ["stopped"]);
      await assert.rejects(s.inspect(k), code("no-such-object"));
      assert.equal((await s.invoke("Programm", "lesen")).value, "neu");
    },
    async "a thread left running does not outlive a reset"() {
      await s.invoke("Programm", "hintergrund");
      // A collection has to stop that loop too, although it calls no method.
      await s.invoke("Programm", "aufraeumen");
      await s.reset();
      assert.deepEqual(restarts.splice(0), ["threads"]);
      assert.equal((await s.listClasses()).length, 4);
    },
    async "System.exit"() {
      await assert.rejects(s.invoke("Programm", "ende"), (e) => code("exited")(e) && e.exitCode === 3);
      assert.equal((await s.invoke("Konto", "getAnzahl")).value, 0);
      assert.deepEqual(restarts.splice(0), ["exited"]);
    },
    async "endless recursion"() {
      await assert.rejects(s.invoke("Programm", "tief", [0]), (e) => code("exception")(e) && e.exception.type === "java.lang.StackOverflowError");
      assert.equal((await s.invoke("Konto", "getAnzahl")).value, 0);
      assert.deepEqual(restarts.splice(0), []);
    },
    async "names that fit at the cursor"() {
      const wrong = [];
      const place = (code) => [{ ...cases.OTHERS, "Hier.java": code.replace("|", "") }, "Hier.java", code.indexOf("|")];
      for (const [name, { code, context, has = [], not = [] }] of Object.entries(cases.complete)) {
        const result = await timed("complete " + name, () => s.complete(...place(code)));
        const found = new Set(result.items.map((item) => item.name));
        const bad = [...has.filter((x) => !found.has(x)), ...not.filter((x) => found.has(x)).map((x) => "not " + x)];
        if (context && result.context !== context) bad.push(`context ${result.context}, not ${context}`);
        if (bad.length) wrong.push(`${name}: ${bad.join(", ")}`);
      }
      for (const [name, { code, active, signatures, none }] of Object.entries(cases.parameters)) {
        const result = await s.parameters(...place(code));
        const found = result && [result.active, ...result.signatures.map((m) => `${m.name}(${m.parameters.map((p) => `${p.type} ${p.name}`).join(", ")})`)];
        const wanted = none ? null : [active, ...signatures];
        if (JSON.stringify(found) !== JSON.stringify(wanted)) wrong.push(`parameters, ${name}: ${JSON.stringify(found)}`);
      }
      assert.deepEqual(wrong, []);
    },
    async "names while the project runs"() {
      const endless = assert.rejects(s.invoke("Programm", "endlos"), code("stopped"));
      const { items } = await s.complete(cases.OTHERS, "Lampe.java", cases.OTHERS["Lampe.java"].indexOf("an = neu"));
      const schalte = items.find((item) => item.name === "schalte");
      assert.equal(schalte.doc, "Schaltet sie an oder aus.");
      assert.equal(schalte.type, "void");
      await s.stop();
      await endless;
      restarts.length = 0;
      await assert.rejects(s.complete({}, "Fehlt.java", 0), code("bad-argument"));
    },
    async "a run is recorded"() {
      const lines = `import java.util.*;
class Lauf {
    static int summe;
    int[] werte = {3, 1};
    Lauf naechster;
    Lauf() {
        super();
        naechster = this;
    }
    static int doppelt(int n) {
        return n * 2;
    }
    void tausche() {
        int merker = werte[0];
        werte[0] = werte[1];
        werte[1] = merker;
    }
    static int start() {
        Lauf lauf = new Lauf();
        lauf.tausche();
        summe = Math.max(doppelt(1), doppelt(2));
        System.out.println("ä");
        List<Object> liste = new ArrayList<>(List.of("x"));
        liste.add(lauf);
        return summe;
    }
    static void endlos() {
        while (true)
            summe++;
    }
    static void stur() {
        for (;;) try { while (true) summe++; } catch (Throwable t) { }
    }
    static void fragen() {
        String name = new Scanner(System.in).nextLine();
        summe = 1 / (name.length() - 3);
    }
}`;
      assert.ok((await s.compile({ "Lauf.java": lines })).success);
      await assert.rejects(s.recording(), code("bad-argument"));
      await s.record({ steps: 50 });
      assert.equal((await s.invoke("Lauf", "start")).value, 4);
      const run = await s.recording();
      assert.equal(run.end, "finished");
      assert.deepEqual(run.files, ["Lauf.java"]);
      const at = (line, from = 0) => run.line.indexOf(line, from);
      assert.deepEqual(run.line.slice(at(19)), [19, 7, 4, 8, 9, 20, 14, 15, 16, 17, 21, 11, 11, 22, 23, 24, 25]);
      assert.deepEqual(run.depth.slice(at(19)), [1, 2, 2, 2, 2, 1, 2, 2, 2, 2, 1, 2, 2, 1, 1, 1, 1]);

      const inside = await s.recordedStep(at(16));
      assert.deepEqual(inside.frames.map((f) => [f.method, f.line]), [["tausche", 16], ["start", 20]]);
      const [self, merker] = inside.frames[0].variables;
      assert.deepEqual([self.name, merker], ["this", { name: "merker", declared: "int", type: "java.lang.Integer", value: 3, changed: false }]);
      const lauf = inside.objects[self.id];
      assert.equal(lauf.type, "Lauf");
      const werte = inside.objects[lauf.fields[0].id];
      assert.deepEqual([werte.elements.map((e) => e.value), werte.changed], [[1, 1], [0]]);
      assert.equal(lauf.fields[1].id, self.id); // it refers to itself
      assert.deepEqual((await s.recordedStep(at(15))).objects[lauf.fields[0].id].elements.map((e) => e.value), [3, 1]);

      const last = await s.recordedStep(run.steps - 1);
      assert.deepEqual(last.output, [3, 0]);
      assert.equal(last.statics[0].fields[0].value, 4);
      const liste = last.frames[0].variables.find((v) => v.name === "liste");
      assert.deepEqual(last.objects[liste.id].elements, [{ type: "java.lang.String", value: "x" }, { id: self.id }]);
      await assert.rejects(s.recordedStep(run.steps), code("bad-argument"));

      // It goes on without being recorded.
      const endless = assert.rejects(s.invoke("Lauf", "endlos"), code("stopped"));
      let some;
      do some = await s.recording(); while (some.end !== "steps");
      assert.equal(some.steps, 50);
      // It can still be looked at after that has been stopped.
      assert.deepEqual(await s.stop(), { restarted: false });
      await endless;
      assert.deepEqual([(await s.recording()).steps, (await s.recordedStep(49)).frames[0].method], [50, "endlos"]);

      const stubborn = assert.rejects(s.invoke("Lauf", "stur"), code("stopped"));
      do some = await s.recording(); while (some.end !== "steps");
      assert.deepEqual(await s.stop(), { restarted: true });
      await stubborn;
      restarts.length = 0;

      // Also in the next JVM, and while it waits.
      const asking = assert.rejects(s.invoke("Lauf", "fragen"), code("exception"));
      do some = await s.recording(); while (!some.line.includes(35));
      assert.equal(some.end, null);
      await s.input("Ada\n");
      await asking;
      assert.ok((await s.recording()).line.includes(36));

      await s.record(false);
      await s.invoke("Lauf", "start");
      await assert.rejects(s.recording(), code("bad-argument"));
    },
    async "close"() {
      s.close();
      await assert.rejects(s.listClasses(), code("closed"));
    },
  };

  let failed = 0;
  for (const [name, test] of Object.entries(tests)) {
    try {
      await test();
      console.log("ok      " + name);
    } catch (e) {
      failed++;
      console.log("FAILED  " + name + "\n" + e.stack + "\noutput: " + JSON.stringify(output.slice(-2000)));
      restarts.length = 0;
    }
  }
  console.log(timings.join("\n"));
  process.exit(failed ? 1 : 0);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
