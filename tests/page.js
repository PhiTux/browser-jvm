// A stand-in for the page, for tests of windows: it plays the part of
// web/windows.js, looks at the pixels and works mouse and keyboard.
"use strict";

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

module.exports = { Page, until };
