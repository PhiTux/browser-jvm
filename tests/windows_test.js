// AWT and Swing with a stand-in for the page: this test plays the part of
// web/windows.js, looks at the pixels and works mouse and keyboard.
//
// usage: windows_test.js <site dir> <session.jar>
"use strict";

const assert = require("assert/strict");
const { JavaSession, loadNodeRuntime } = require("../web/session.js");

const [site, jar] = process.argv.slice(2);

const SOURCES = {
  "Fenster.java": `import java.awt.*;
import java.awt.event.*;
import javax.swing.*;

public class Fenster extends JFrame {
    private final JTextField feld = new JTextField("", 12);
    private final JButton knopf = new JButton("Los");
    private int klicks, ticks;
    private String antwort = "";

    public Fenster(String titel, int x) {
        super(titel);
        setLayout(new FlowLayout());
        add(feld);
        add(knopf);
        add(new JPanel() {
            { setPreferredSize(new Dimension(100, 60)); }
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                g.setColor(Color.RED);
                g.fillRect(0, 0, 100, 60);
            }
        });
        knopf.addActionListener(e -> {
            klicks++;
            if (feld.getText().equals("frage")) antwort = JOptionPane.showInputDialog(this, "Name?");
        });
        setBounds(x, 20, 260, 180);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setVisible(true);
    }

    private int[] mitte(Component c) {
        Point p = SwingUtilities.convertPoint(c, c.getWidth() / 2, c.getHeight() / 2, this);
        return new int[] {p.x, p.y};
    }

    public int[] knopf() { return mitte(knopf); }
    public int[] feld() { return mitte(feld); }
    public int getKlicks() { return klicks; }
    public int getTicks() { return ticks; }
    public String getText() { return feld.getText(); }
    public String getAntwort() { return antwort; }
    public boolean offen() { return isDisplayable(); }
    public String groesse() { return getX() + "," + getY() + "," + getWidth() + "," + getHeight(); }
    public void ticken() { new Timer(20, e -> ticks++).start(); }
    public void melden() { JOptionPane.showMessageDialog(this, "Fertig"); }
    public void haengen() { SwingUtilities.invokeLater(() -> { while (true) { } }); }
    public static boolean kopflos() { return GraphicsEnvironment.isHeadless(); }
}
`,
};

// What web/windows.js keeps of each window.
class Page {
  constructor() {
    this.screen = { width: 800, height: 600 };
    this.post = () => {};
    this.clear();
  }

  clear() {
    this.windows = new Map();
    this.clipboard = null;
  }

  receive(m) {
    if (m.type === "awt-pixels") {
      const w = this.windows.get(m.window);
      if (!w) return;
      if (!w.pixels || w.width !== m.width || w.height !== m.height) {
        Object.assign(w, { width: m.width, height: m.height, pixels: new Uint8Array(m.width * m.height * 4) });
      }
      for (let row = 0; row < m.h; row++) {
        w.pixels.set(m.data.subarray(row * m.w * 4, (row + 1) * m.w * 4), ((m.y + row) * m.width + m.x) * 4);
      }
      this.post({ type: "awt-presented", window: m.window });
      return;
    }
    const w = this.windows.get(m.window);
    if (m.op === 1) this.windows.set(m.window, { id: m.window, kind: m.a, owner: m.b });
    else if (m.op === 3) w.visible = !!m.a;
    else if (m.op === 4) w.title = m.text;
    else if (m.op === 5) this.windows.delete(m.window);
    else if (m.op === 8) w.active = !!m.a;
    else if (m.op === 15) this.clipboard = m.text;
  }

  titled(title) {
    return [...this.windows.values()].find((w) => w.title === title && w.visible);
  }

  // How many pixels have this colour.
  count(w, r, g, b) {
    let n = 0;
    for (let i = 0; w.pixels && i < w.pixels.length; i += 4) {
      if (w.pixels[i] === r && w.pixels[i + 1] === g && w.pixels[i + 2] === b && w.pixels[i + 3] === 255) n++;
    }
    return n;
  }

  event(...data) {
    this.post({ type: "awt-event", data });
  }

  click(w, x, y) {
    this.event(1, w.id, 503, 0, x, y, 0, 0, 0);
    this.event(1, w.id, 501, 1, x, y, 1024, 1, 0);
    this.event(1, w.id, 502, 1, x, y, 0, 1, 0);
  }

  type(w, text) {
    this.post({ type: "awt-event", data: [4, w.id], text });
  }

  key(w, code, modifiers = 0) {
    this.event(3, w.id, 401, code, 0xffff, modifiers, 1);
    this.event(3, w.id, 402, code, 0xffff, modifiers, 1);
  }
}

async function until(what, check, ms = 20000) {
  const end = Date.now() + ms;
  while (true) {
    const value = await check();
    if (value) return value;
    if (Date.now() > end) throw new Error("waited in vain: " + what);
    await new Promise((resolve) => setTimeout(resolve, 20));
  }
}

(async () => {
  const runtime = loadNodeRuntime(site, { jar });
  const page = new Page();
  let restarts = 0;
  const text = new TextDecoder();
  const session = await JavaSession.start({
    runtime, windows: page, onRestart: () => { restarts++; },
    onOutput: (fd, bytes) => process.stderr.write(text.decode(bytes)),
  });
  const step = async (name, run) => {
    const start = Date.now();
    await run();
    console.log(`ok  ${name} (${Date.now() - start} ms)`);
  };
  const result = async (...call) => (await session.invoke(...call)).value;
  const at = async (object, method) => {
    const { id } = await session.invoke(object, method);
    return (await session.inspect(id)).elements.map((e) => e.value);
  };
  let eins, zwei, w1, w2;

  await step("compiles", async () => {
    const { success, diagnostics } = await session.compile(SOURCES);
    assert.ok(success, JSON.stringify(diagnostics));
  });
  await step("shows two windows, painted by paintComponent", async () => {
    eins = await session.construct("Fenster", ["Eins", 10]);
    zwei = await session.construct("Fenster", ["Zwei", 300]);
    [w1, w2] = [page.titled("Eins"), page.titled("Zwei")];
    assert.ok(w1 && w2);
    await until("red panels", () => page.count(w1, 255, 0, 0) === 6000 && page.count(w2, 255, 0, 0) === 6000);
    await until("the second one is active", () => w2.active && !w1.active);
  });
  await step("types into a text field, umlauts too", async () => {
    page.click(w1, ...await at(eins, "feld"));
    await until("the first one is active", () => w1.active);
    page.type(w1, "Grüße €");
    await until("text", async () => await result(eins, "getText") === "Grüße €");
    page.key(w1, 8);
    page.type(w1, "\b");
    await until("backspace", async () => await result(eins, "getText") === "Grüße ");
    assert.equal(await result(zwei, "getText"), "");
  });
  await step("cuts to the clipboard and pastes from it", async () => {
    page.key(w1, 65, 128); // Ctrl+A
    page.key(w1, 88, 128); // Ctrl+X
    await until("cut", async () => page.clipboard === "Grüße " && await result(eins, "getText") === "");
    page.post({ type: "awt-event", data: [9, 0], text: "frage" });
    page.key(w1, 86, 128); // Ctrl+V
    await until("paste", async () => await result(eins, "getText") === "frage");
  });
  await step("clicks a button and answers a JOptionPane", async () => {
    page.click(w2, ...await at(zwei, "knopf"));
    await until("a click", async () => await result(zwei, "getKlicks") === 1);
    page.click(w1, ...await at(eins, "knopf"));
    const dialog = await until("the dialog", () => page.titled("Input"));
    assert.equal(dialog.owner, w1.id);
    await until("the dialog has the keyboard", () => dialog.active && dialog.pixels);
    page.type(dialog, "Ada");
    page.key(dialog, 10);
    await until("the answer", async () => await result(eins, "getAntwort") === "Ada");
    await until("the frame is active again", () => w1.active && !page.titled("Input"));
  });
  await step("moves, resizes and closes a window from its frame", async () => {
    page.event(6, w1.id, 40, 50, 320, 200);
    await until("bounds", async () => await result(eins, "groesse") === "40,50,320,200" && w1.width === 320);
    page.event(5, w1.id);
    await until("closed", async () => !page.windows.has(w1.id) && !await result(eins, "offen"));
  });
  await step("stop closes a dialog that a call waits for", async () => {
    const call = session.invoke(zwei, "melden");
    call.catch(() => {});
    await until("the dialog", () => page.titled("Message"));
    assert.deepEqual(await session.stop(), { restarted: false });
    await assert.rejects(call, { code: "stopped" });
    assert.equal(page.windows.size, 0);
    assert.equal(restarts, 0);
  });
  await step("stop ends Swing timers", async () => {
    await session.invoke(zwei, "ticken");
    await until("ticks", async () => await result(zwei, "getTicks") > 2);
    assert.deepEqual(await session.stop(), { restarted: false });
    const ticks = await result(zwei, "getTicks");
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.equal(await result(zwei, "getTicks"), ticks);
  });
  await step("opens windows again, and compiling closes them", async () => {
    await session.construct("Fenster", ["Drei", 10]);
    const w = page.titled("Drei");
    await until("painted", () => page.count(w, 255, 0, 0) === 6000);
    assert.ok((await session.compile(SOURCES)).success);
    assert.equal(page.windows.size, 0);
    assert.equal(restarts, 0);
  });
  await step("an endless loop in the event thread restarts the JVM", async () => {
    const vier = await session.construct("Fenster", ["Vier", 10]);
    await session.invoke(vier, "haengen");
    assert.deepEqual(await session.stop(), { restarted: true });
    assert.equal(page.windows.size, 0);
    await session.construct("Fenster", ["Fünf", 10]);
    assert.ok(page.titled("Fünf"));
  });
  session.close();

  await step("without a page AWT is headless", async () => {
    const other = await JavaSession.start({ runtime });
    await other.compile(SOURCES);
    assert.equal((await other.invoke("Fenster", "kopflos")).value, true);
    await assert.rejects(other.construct("Fenster", ["Sechs", 10]), (e) =>
      e.code === "exception" && e.exception.type === "java.awt.HeadlessException");
    other.close();
  });
})().then(() => process.exit(0), (e) => {
  console.error(e);
  process.exit(1);
});
