// session.html: tries out session.js by hand. Not the IDE, only its engine.
"use strict";

const KONTO = `import java.util.Scanner;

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

const FENSTER = `import java.awt.*;
import java.awt.event.*;
import java.util.ArrayList;
import java.util.List;
import javax.swing.*;

public class Fenster extends JFrame {
    private final JTextField name = new JTextField("Ada", 12);
    private final List<Point> punkte = new ArrayList<>();
    private Color farbe = new Color(200, 60, 40);
    private int klicks = 0;

    public Fenster(String titel) {
        super(titel);
        JButton gruss = new JButton("Grüßen");
        gruss.addActionListener(e -> {
            klicks++;
            JOptionPane.showMessageDialog(this, "Hallo " + name.getText() + "!");
        });
        JPanel oben = new JPanel();
        oben.add(new JLabel("Name:"));
        oben.add(name);
        oben.add(gruss);
        add(oben, BorderLayout.NORTH);
        add(new Leinwand(), BorderLayout.CENTER);
        setSize(420, 320);
        setLocation(60 + (int) (Math.random() * 300), 120);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setVisible(true);
    }

    public void setFarbe(int rot, int gruen, int blau) {
        farbe = new Color(rot, gruen, blau);
        repaint();
    }

    public int getKlicks() {
        return klicks;
    }

    /** Malt einen Kreis, wo die Maus gedrückt oder gezogen wird. */
    private class Leinwand extends JPanel {
        Leinwand() {
            setBackground(Color.WHITE);
            MouseAdapter maus = new MouseAdapter() {
                public void mousePressed(MouseEvent e) { mouseDragged(e); }
                public void mouseDragged(MouseEvent e) {
                    punkte.add(e.getPoint());
                    repaint();
                }
            };
            addMouseListener(maus);
            addMouseMotionListener(maus);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            g.setColor(Color.GRAY);
            g.drawString("Hier mit der Maus malen", 20, 30);
            g.setColor(farbe);
            for (Point p : punkte) {
                g.fillOval(p.x - 8, p.y - 8, 16, 16);
            }
        }
    }
}
`;
const JAVAFX = `import javafx.animation.AnimationTimer;
import javafx.application.Application;
import javafx.scene.Scene;
import javafx.scene.canvas.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;

public class Baelle extends Application {
    private final double[] x = new double[20], y = new double[20], vx = new double[20], vy = new double[20];
    private final Canvas canvas = new Canvas(480, 300);
    private final Slider tempo = new Slider(0, 5, 1);
    private final ColorPicker farbe = new ColorPicker(Color.TOMATO);

    @Override
    public void start(Stage stage) {
        for (int i = 0; i < x.length; i++) {
            x[i] = Math.random() * 460;
            y[i] = Math.random() * 280;
            vx[i] = Math.random() * 4 - 2;
            vy[i] = Math.random() * 4 - 2;
        }
        Button info = new Button("Info");
        info.setOnAction(e -> new Alert(Alert.AlertType.INFORMATION, x.length + " Bälle").showAndWait());
        HBox oben = new HBox(10, new Label("Tempo:"), tempo, farbe, info);
        oben.setStyle("-fx-padding: 10; -fx-alignment: center-left");
        stage.setScene(new Scene(new BorderPane(canvas, oben, null, null, null)));
        stage.setTitle("Bälle");
        stage.show();
        new AnimationTimer() {
            @Override
            public void handle(long now) {
                bewegen();
            }
        }.start();
    }

    private void bewegen() {
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.setFill(Color.WHITE);
        g.fillRect(0, 0, 480, 300);
        g.setFill(farbe.getValue());
        for (int i = 0; i < x.length; i++) {
            x[i] += vx[i] * tempo.getValue();
            y[i] += vy[i] * tempo.getValue();
            if (x[i] < 0 || x[i] > 460) vx[i] = x[i] < 0 ? Math.abs(vx[i]) : -Math.abs(vx[i]);
            if (y[i] < 0 || y[i] > 280) vy[i] = y[i] < 0 ? Math.abs(vy[i]) : -Math.abs(vy[i]);
            g.fillOval(x[i], y[i], 20, 20);
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
`;

const EXAMPLES = { Konto: KONTO, Fenster: FENSTER, JavaFX: JAVAFX };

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
      let args = member.signature === "main(java.lang.String[])" ? [[]] : [];
      if (parameters && !args.length) {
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

$("source").value = KONTO;
$("example").onchange = () => { $("source").value = EXAMPLES[$("example").value]; };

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
