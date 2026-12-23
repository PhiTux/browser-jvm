// Shows the windows of Java programs (AWT, Swing and JavaFX) on a page. Each window
// is a canvas with the pixels the JVM drew, and a frame around it that is
// drawn here. What the user does with mouse and keyboard goes to the JVM.
//
// The other side is port/awt and port/javafx: sun.awt.wasm.WasmDisplay has the numbers of
// the commands and events. See docs/windows.md.
//
//   const windows = new JavaWindows();        // or: ({ container, onChange })
//   windows.receive(message)                  // from the JVM's worker
//   windows.post = (message) => ...           // to it
//   windows.screen                            // { width, height }
//   windows.clear()                           // the JVM has ended
(function (root) {
  "use strict";

  const CREATE = 1, BOUNDS = 2, SHOW = 3, TITLE = 4, DISPOSE = 5, FRONT = 6, BACK = 7, ACTIVE = 8, STATE = 9,
    RESIZABLE = 10, LIMITS = 11, ON_TOP = 12, CURSOR = 13, BEEP = 14, CLIPBOARD = 15, OPACITY = 16, BLOCKED = 17;
  const MOUSE = 1, WHEEL = 2, KEY = 3, TYPED = 4, CLOSE = 5, RESHAPE = 6, SET_STATE = 7, SCREEN = 8, PASTE = 9, FRAME = 10, LOST = 11;

  // java.awt.event.MouseEvent, KeyEvent and InputEvent
  const PRESSED = 501, RELEASED = 502, MOVED = 503, ENTERED = 504, EXITED = 505, DRAGGED = 506;
  const KEY_PRESSED = 401, KEY_RELEASED = 402, CHAR_UNDEFINED = 0xffff;
  const SHIFT = 64, CTRL = 128, META = 256, ALT = 512, BUTTON1 = 1024, BUTTON2 = 2048, BUTTON3 = 4096, ALT_GRAPH = 8192;
  // java.awt.Frame
  const ICONIFIED = 1, MAXIMIZED = 6;

  // The frame. sun.awt.wasm.WasmWindow has the same numbers as insets.
  const TITLE_HEIGHT = 28, BORDER = 4;

  const CURSORS = ["default", "crosshair", "text", "wait", "sw-resize", "se-resize", "nw-resize", "ne-resize",
    "n-resize", "s-resize", "w-resize", "e-resize", "pointer", "move", "grab", "grabbing"];

  const VK = {
    Enter: 10, Backspace: 8, Tab: 9, Shift: 16, Control: 17, Alt: 18, AltGraph: 65406, Pause: 19, CapsLock: 20,
    Escape: 27, " ": 32, PageUp: 33, PageDown: 34, End: 35, Home: 36, ArrowLeft: 37, ArrowUp: 38, ArrowRight: 39,
    ArrowDown: 40, Delete: 127, Insert: 155, PrintScreen: 154, Meta: 157, ContextMenu: 525, NumLock: 144, ScrollLock: 145,
    ",": 44, "-": 45, ".": 46, "/": 47, ";": 59, "=": 61, "[": 91, "\\": 92, "]": 93, "+": 521, "#": 520, "<": 153,
    ">": 160, "*": 151, ":": 513, "_": 523, "!": 517, "(": 519, ")": 522, "&": 150, "\"": 152, "'": 222, "`": 192,
    "{": 161, "}": 162, "^": 514, "$": 515, "€": 516, "@": 512, Dead: 0,
  };
  const NUMPAD = {
    NumpadAdd: 107, NumpadSubtract: 109, NumpadMultiply: 106, NumpadDivide: 111, NumpadDecimal: 110, NumpadEnter: 10,
  };
  // Keys without text of their own that still type a character in Java.
  const TYPES = { Enter: "\n", Backspace: "\b", Tab: "\t", Escape: "\x1b", Delete: "\x7f" };

  const IS_MAC = typeof navigator === "object" && /Mac|iPhone|iPad/.test(navigator.platform || "");

  function keyCode(e) {
    if (/^Numpad\d$/.test(e.code) && e.key.length === 1) return 96 + Number(e.code[6]);
    if (NUMPAD[e.code]) return NUMPAD[e.code];
    if (/^Digit\d$/.test(e.code)) return 48 + Number(e.code[5]);
    if (/^F\d+$/.test(e.key)) return 111 + Number(e.key.slice(1));
    if (e.key.length === 1) {
      const upper = e.key.toUpperCase();
      if (upper >= "A" && upper <= "Z") return upper.charCodeAt(0);
      if (!(e.key in VK)) return 0x1000000 + e.key.charCodeAt(0);
    }
    return VK[e.key] || 0;
  }

  function modifiers(e) {
    let m = 0;
    if (e.shiftKey) m |= SHIFT;
    if (e.getModifierState && e.getModifierState("AltGraph")) m |= ALT_GRAPH; // Windows adds Ctrl and Alt
    else {
      if (e.ctrlKey) m |= CTRL;
      if (e.altKey) m |= ALT;
      // Swing's shortcuts are with Ctrl here; on a Mac that is Command.
      if (e.metaKey) m |= IS_MAC ? CTRL : META;
    }
    if (e.buttons & 1) m |= BUTTON1;
    if (e.buttons & 4) m |= BUTTON2;
    if (e.buttons & 2) m |= BUTTON3;
    return m;
  }

  const STYLE = `
.java-windows { position: fixed; inset: 0; overflow: hidden; pointer-events: none; z-index: 1000; }
.java-window { position: absolute; pointer-events: auto; box-shadow: 0 4px 18px #0006; touch-action: none; user-select: none; -webkit-user-select: none; font: 13px system-ui, sans-serif; }
.java-window[hidden] { display: none; }
.java-window canvas { position: absolute; left: 0; top: 0; display: block; }
.java-window.bare { box-shadow: none; }
.java-window.framed { border-radius: 7px 7px 3px 3px; overflow: hidden; background: #eee; }
.java-frame { position: absolute; inset: 0; box-sizing: border-box; border: ${BORDER}px solid #8a93a0; border-top-width: ${TITLE_HEIGHT}px; border-radius: inherit; pointer-events: none; }
.java-title { position: absolute; left: 0; right: 0; top: 0; height: ${TITLE_HEIGHT}px; display: flex; align-items: center; gap: 2px; padding: 0 4px 0 10px; box-sizing: border-box; background: #8a93a0; color: #fff; cursor: default; }
.java-window.active .java-frame { border-color: #3f5f8a; }
.java-window.active .java-title { background: #3f5f8a; }
.java-title span { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
.java-title button { all: unset; width: 24px; height: 22px; text-align: center; border-radius: 4px; cursor: default; line-height: 22px; }
.java-title button[hidden] { display: none; }
.java-title button:hover { background: #fff4; }
.java-title button:last-child:hover { background: #d33; }
.java-edge { position: absolute; }
.java-icons { position: absolute; left: 8px; bottom: 8px; display: flex; flex-wrap: wrap; gap: 6px; }
.java-icons button { pointer-events: auto; max-width: 14rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 6px 12px; border: 0; border-radius: 6px; background: #3f5f8a; color: #fff; font: 13px system-ui, sans-serif; box-shadow: 0 2px 8px #0006; }
.java-keys { position: absolute; left: 0; top: 0; width: 1px; height: 1px; padding: 0; border: 0; outline: 0; resize: none; opacity: 0; font-size: 16px; pointer-events: none; }
`;

  function element(tag, className, parent) {
    const e = document.createElement(tag);
    e.className = className;
    if (parent) parent.append(e);
    return e;
  }

  class JavaWindows {
    // container: where the windows go, by default the whole page.
    // onChange(windows): [{ id, title, visible }], after one opens or closes.
    constructor({ container = document.body, onChange } = {}) {
      this.post = () => {};
      this._onChange = onChange || (() => {});
      this._windows = new Map();
      this._order = []; // back to front
      this._active = null;
      this._cursor = "default";
      if (!document.getElementById("java-windows-style")) {
        const style = element("style", "", document.head);
        style.id = "java-windows-style";
        style.textContent = STYLE;
      }
      this._layer = element("div", "java-windows", container);
      if (container !== document.body) this._layer.style.position = "absolute";
      this._icons = element("div", "java-icons", this._layer);
      this._setUpKeys();
      new ResizeObserver(() => {
        const { width, height } = this.screen;
        this._event([SCREEN, 0, width, height]);
        for (const w of this._windows.values()) this._keepReachable(w);
      }).observe(this._layer);
    }

    get screen() {
      return { width: Math.max(1, this._layer.clientWidth), height: Math.max(1, this._layer.clientHeight) };
    }

    receive(m) {
      if (m.type === "awt") this._command(m);
      else if (m.type === "awt-pixels") this._paint(m);
    }

    clear() {
      for (const w of this._windows.values()) {
        w.root.remove();
        if (w.icon) w.icon.remove();
      }
      this._windows.clear();
      this._order = [];
      this._active = null;
      this._cursor = "default";
      this._held.clear();
      this._onChange([]);
    }

    _event(data, text) {
      this.post({ type: "awt-event", data, text });
    }

    // ---- what the JVM asks for ----

    _command({ op, window: id, a, b, c, d, text }) {
      if (op === CREATE) return this._create(id, a, b);
      if (op === CURSOR) {
        this._cursor = a < 0 ? "none" : CURSORS[a] || "default";
        for (const w of this._windows.values()) w.canvas.style.cursor = this._cursor;
        return;
      }
      if (op === BEEP) return this._beep();
      if (op === CLIPBOARD) {
        // Only allowed shortly after the user did something, which is when programs copy.
        if (navigator.clipboard) navigator.clipboard.writeText(text).catch(() => {});
        return;
      }
      const w = this._windows.get(id);
      if (!w) return;
      switch (op) {
        case BOUNDS:
          Object.assign(w, { x: a, y: b, width: c, height: d });
          this._place(w);
          break;
        case SHOW:
          w.visible = !!a;
          this._place(w);
          if (w.visible) this._raise(w);
          this._changed();
          break;
        case TITLE:
          w.title = text || "";
          if (w.label) w.label.textContent = w.title;
          if (w.icon) w.icon.textContent = w.title || "Java";
          this._changed();
          break;
        case DISPOSE:
          w.root.remove();
          if (w.icon) w.icon.remove();
          this._windows.delete(id);
          this._order = this._order.filter((o) => o !== w);
          if (this._active === w) this._active = null;
          this._changed();
          break;
        case FRONT: this._raise(w); break;
        case BACK:
          this._order = [w, ...this._order.filter((o) => o !== w)];
          this._stack();
          break;
        case ACTIVE: this._activate(w, !!a); break;
        case STATE:
          w.state = a;
          this._place(w);
          break;
        case RESIZABLE:
          w.resizable = !!a;
          this._place(w);
          break;
        case LIMITS: w.limits = [a, b, c, d]; break;
        case ON_TOP:
          w.onTop = !!a;
          this._stack();
          break;
        case OPACITY: w.root.style.opacity = a / 255; break;
        case BLOCKED: w.blocked = !!a; break;
      }
    }

    _create(id, kind, owner) {
      const root = element("div", "java-window", this._layer);
      root.hidden = true;
      const w = {
        id, root, owner: this._windows.get(owner) || null, title: "", x: 0, y: 0, width: 1, height: 1, state: 0,
        visible: false, resizable: false, limits: [1, 1, 32767, 32767], onTop: false, blocked: false,
      };
      w.canvas = element("canvas", "", root);
      w.canvas.width = w.canvas.height = 1;
      w.canvas.style.cursor = this._cursor;
      if (kind === 3) root.classList.add("bare");
      else if (kind) this._frame(w, kind);
      this._mouse(w);
      this._windows.set(id, w);
      this._order.push(w);
    }

    _paint({ window: id, width, height, x, y, w, h, data }) {
      const win = this._windows.get(id);
      if (!win) return;
      if (win.canvas.width !== width || win.canvas.height !== height) {
        win.canvas.width = width;
        win.canvas.height = height;
      }
      win.canvas.getContext("2d").putImageData(new ImageData(data, w, h), x, y);
      // No more pictures than the browser shows, and none in a hidden tab.
      requestAnimationFrame(() => this.post({ type: "awt-presented", window: id }));
    }

    _place(w) {
      const { style } = w.root;
      style.left = w.x + "px";
      style.top = w.y + "px";
      style.width = w.width + "px";
      style.height = w.height + "px";
      const iconified = !!(w.state & ICONIFIED);
      w.root.hidden = !w.visible || iconified;
      if (w.edges) w.edges.hidden = !w.resizable || (w.state & MAXIMIZED) === MAXIMIZED;
      if (w.maximize) w.maximize.hidden = !w.resizable;
      if (iconified && w.visible && !w.icon) {
        w.icon = element("button", "", this._icons);
        w.icon.textContent = w.title || "Java";
        w.icon.onclick = () => this._event([SET_STATE, w.id, w.state & ~ICONIFIED]);
      } else if (w.icon && !(iconified && w.visible)) {
        w.icon.remove();
        w.icon = null;
      }
    }

    // A window that the page became too small for stays within reach.
    _keepReachable(w) {
      if (!w.frame || !w.visible) return;
      const { width, height } = this.screen;
      const x = Math.max(60 - w.width, Math.min(w.x, width - 60)), y = Math.max(0, Math.min(w.y, height - TITLE_HEIGHT));
      if (x !== w.x || y !== w.y) this._reshape(w, x, y, w.width, w.height);
    }

    _raise(w) {
      // The owner and all it owns come along, and stay in order.
      const top = (o) => { while (o.owner) o = o.owner; return o; };
      const owned = (o, by) => { for (; o; o = o.owner) if (o === by) return true; return false; };
      const rank = (o) => top(o) !== top(w) ? 0 : owned(o, w) ? 2 : 1;
      this._order = [0, 1, 2].flatMap((r) => this._order.filter((o) => rank(o) === r));
      this._stack();
    }

    _stack() {
      this._order.forEach((w, i) => { w.root.style.zIndex = i + 1 + (w.onTop ? 100000 : 0); });
      this._icons.style.zIndex = 200000;
    }

    _activate(w, active) {
      w.root.classList.toggle("active", active);
      if (!active) {
        if (this._active === w) this._active = null;
        return;
      }
      // A toolkit deactivates its own windows, but not the other one's.
      const before = this._active;
      if (before && before !== w) this._event([LOST, before.id]);
      this._active = w;
      // Takes the keyboard, unless the user is writing elsewhere on the page.
      const on = document.activeElement;
      if (!on || !on.matches("input, textarea, select, [contenteditable]")) this._takeKeys();
    }

    _changed() {
      this._onChange([...this._windows.values()].map(({ id, title, visible }) => ({ id, title, visible })));
    }

    _beep() {
      try {
        const audio = this._audio || (this._audio = new AudioContext());
        const tone = audio.createOscillator(), volume = audio.createGain();
        volume.gain.value = 0.1;
        tone.connect(volume).connect(audio.destination);
        tone.start();
        tone.stop(audio.currentTime + 0.12);
      } catch {
        // Silent, then.
      }
    }

    // ---- the frame ----

    _frame(w, kind) {
      w.root.classList.add("framed");
      w.frame = element("div", "java-frame", w.root);
      const title = element("div", "java-title", w.root);
      w.label = element("span", "", title);
      const button = (text, label, action) => {
        const b = element("button", "", title);
        b.textContent = text;
        b.setAttribute("aria-label", label);
        b.tabIndex = -1;
        b.onclick = () => { if (!w.blocked) action(); };
        return b;
      };
      const toggleMaximized = () => this._event([SET_STATE, w.id, w.state ^ MAXIMIZED]);
      if (kind === 1) {
        button("–", "Minimize", () => this._event([SET_STATE, w.id, w.state | ICONIFIED]));
        w.maximize = button("▢", "Maximize", toggleMaximized);
        title.ondblclick = (e) => { if (!e.target.closest("button") && w.resizable && !w.blocked) toggleMaximized(); };
      }
      button("✕", "Close", () => this._event([CLOSE, w.id]));
      this._drag(w, title, () => {
        if ((w.state & MAXIMIZED) === MAXIMIZED) return null;
        const { x, y } = w;
        return (dx, dy) => {
          const { width, height } = this.screen;
          this._reshape(w, Math.max(60 - w.width, Math.min(x + dx, width - 60)),
            Math.max(0, Math.min(y + dy, height - TITLE_HEIGHT)), w.width, w.height);
        };
      });

      w.edges = element("div", "", w.root);
      const size = "10px", edge = "5px";
      for (const [name, place] of Object.entries({
        n: { left: 0, right: 0, top: 0, height: "3px" }, s: { left: 0, right: 0, bottom: 0, height: edge },
        w: { top: 0, bottom: 0, left: 0, width: edge }, e: { top: 0, bottom: 0, right: 0, width: edge },
        nw: { left: 0, top: 0, width: edge, height: size }, ne: { right: 0, top: 0, width: edge, height: size },
        sw: { left: 0, bottom: 0, width: size, height: size }, se: { right: 0, bottom: 0, width: size, height: size },
      })) {
        const handle = element("div", "java-edge", w.edges);
        Object.assign(handle.style, place, { cursor: name + "-resize" });
        this._drag(w, handle, () => {
          const { x, y, width, height } = w, [minW, minH, maxW, maxH] = w.limits;
          const between = (v, low, high) => Math.max(low, Math.min(v, high));
          return (dx, dy) => {
            const nw = between(width + (name.includes("e") ? dx : name.includes("w") ? -dx : 0), Math.max(minW, 90), maxW);
            const nh = between(height + (name.includes("s") ? dy : name[0] === "n" ? -dy : 0), Math.max(minH, TITLE_HEIGHT + BORDER), maxH);
            this._reshape(w, name.includes("w") ? x + width - nw : x, name[0] === "n" ? Math.max(0, y + height - nh) : y, nw, nh);
          };
        });
      }
    }

    // begin() returns what to do with the distance moved, or null.
    _drag(w, handle, begin) {
      let move = null, startX, startY;
      handle.addEventListener("pointerdown", (e) => {
        if (e.button || e.target.closest("button")) return;
        this._takeKeys();
        this._event([FRAME, w.id]); // the window comes to the front
        if (w.blocked || !(move = begin())) return;
        [startX, startY] = [e.clientX, e.clientY];
        handle.setPointerCapture(e.pointerId);
      });
      handle.addEventListener("pointermove", (e) => {
        if (move) move(Math.round(e.clientX - startX), Math.round(e.clientY - startY));
      });
      handle.addEventListener("lostpointercapture", () => { move = null; });
      handle.addEventListener("mousedown", (e) => e.preventDefault()); // keeps the keyboard here
    }

    // By the user: shown at once, and the JVM told once a frame.
    _reshape(w, x, y, width, height) {
      Object.assign(w, { x, y, width, height });
      this._place(w);
      if (w.reshaping) return;
      w.reshaping = true;
      requestAnimationFrame(() => {
        w.reshaping = false;
        this._event([RESHAPE, w.id, w.x, w.y, w.width, w.height]);
      });
    }

    // ---- the mouse ----

    _mouse(w) {
      const { canvas } = w;
      let button = 0, clicks = 0, last = null;
      const send = (id, e, b, count, mods = modifiers(e)) => {
        const box = this._layer.getBoundingClientRect();
        this._event([MOUSE, w.id, id, b, Math.floor(e.clientX - box.left) - w.x, Math.floor(e.clientY - box.top) - w.y,
          mods, count, id === PRESSED && b === 3 ? 1 : 0]);
      };
      canvas.addEventListener("pointerenter", (e) => send(ENTERED, e, 0, 0));
      canvas.addEventListener("pointerleave", (e) => send(EXITED, e, 0, 0));
      // Further buttons, pressed while one is, come as pointermove; as
      // mouse events they come as such. A finger's come after the fact.
      canvas.addEventListener("pointerdown", (e) => {
        this._takeKeys();
        canvas.setPointerCapture(e.pointerId);
        if (e.pointerType === "touch") press(e);
      });
      canvas.addEventListener("pointerup", (e) => { if (e.pointerType === "touch") release(e); });
      canvas.addEventListener("pointercancel", (e) => { if (button) release(e); });
      canvas.addEventListener("pointermove", (e) => {
        if (button && last && Math.hypot(e.clientX - last.x, e.clientY - last.y) >= 5) last = null; // no click any more
        if (e.pointerType === "mouse" || e.pointerType === "pen" || button) send(button ? DRAGGED : MOVED, e, button, 0);
      });
      canvas.addEventListener("mousedown", (e) => {
        e.preventDefault();
        if (!touched(e)) press(e);
      });
      canvas.addEventListener("mouseup", (e) => { if (!touched(e)) release(e); });
      canvas.addEventListener("contextmenu", (e) => e.preventDefault());

      // The mouse events a browser makes up after a touch.
      let touch = -Infinity;
      const touched = (e) => e.timeStamp - touch < 1000;
      const press = (e) => {
        if (e.pointerType === "touch") touch = e.timeStamp;
        button = [1, 2, 3][Math.max(0, e.button)] || 1;
        const again = last && last.button === button && e.timeStamp - last.time < 500
          && Math.hypot(e.clientX - last.x, e.clientY - last.y) < 5;
        clicks = again ? clicks + 1 : 1;
        last = { button, time: e.timeStamp, x: e.clientX, y: e.clientY };
        send(PRESSED, e, button, clicks);
      };
      const release = (e) => {
        if (e.pointerType === "touch") touch = e.timeStamp;
        const released = [1, 2, 3][Math.max(0, e.button)] || 1;
        send(RELEASED, e, released, clicks);
        button = e.buttons & 1 ? 1 : e.buttons & 2 ? 3 : e.buttons & 4 ? 2 : 0;
      };

      canvas.addEventListener("wheel", (e) => {
        e.preventDefault();
        const box = this._layer.getBoundingClientRect();
        const by = e.deltaY || e.deltaX, notches = e.deltaMode === 0 ? by / 100 : e.deltaMode === 1 ? by / 3 : by;
        this._event([WHEEL, w.id, Math.floor(e.clientX - box.left) - w.x, Math.floor(e.clientY - box.top) - w.y,
          modifiers(e), Math.round(notches * 100)]);
      }, { passive: false });
    }

    // ---- the keyboard ----

    _takeKeys() {
      this._keys.focus({ preventScroll: true });
    }

    // A text field out of sight has the keyboard, for dead keys, input
    // methods and on-screen keyboards. What arrives in it goes to Java.
    _setUpKeys() {
      const keys = this._keys = element("textarea", "java-keys", this._layer);
      for (const [name, value] of Object.entries({
        autocomplete: "off", autocapitalize: "off", autocorrect: "off", spellcheck: "false", "aria-label": "Java", tabindex: "-1",
      })) keys.setAttribute(name, value);
      this._held = new Map(); // code: event data of the release to send
      let pasting = null;

      const typed = (text) => { if (text && this._active) this._event([TYPED, this._active.id], text); };
      const take = () => {
        typed(keys.value.replace(/\r\n?/g, "\n"));
        keys.value = "";
      };
      const key = (id, e, code) => {
        const char = e.key.length === 1 ? e.key.charCodeAt(0) : e.key in TYPES ? TYPES[e.key].charCodeAt(0) : CHAR_UNDEFINED;
        return [KEY, this._active.id, id, code, char, modifiers(e), e.location + 1];
      };
      const press = (e) => {
        const code = keyCode(e);
        this._event(key(KEY_PRESSED, e, code));
        this._held.set(e.code || e.key, key(KEY_RELEASED, e, code));
      };

      keys.addEventListener("keydown", (e) => {
        if (!this._active || e.isComposing || e.keyCode === 229) return;
        const command = modifiers(e) & (CTRL | META);
        if (/^F(5|11|12)$/.test(e.key) || command && e.shiftKey && /^[ijc]$/i.test(e.key)) return; // the browser's own
        if (command && e.key.toLowerCase() === "v") {
          // First what is to be pasted (the event below), then the key.
          pasting = () => { pasting = null; press(e); };
          setTimeout(() => { if (pasting) pasting(); }, 100);
          return;
        }
        press(e);
        if (e.key in TYPES) {
          e.preventDefault();
          if (!command) typed(TYPES[e.key]);
        } else if (e.key.length > 1 && e.key !== "Dead" || command || e.altKey && !(modifiers(e) & ALT_GRAPH) && !IS_MAC) {
          e.preventDefault();
        } // otherwise its text arrives as input
      });
      keys.addEventListener("keyup", (e) => {
        const held = this._held.get(e.code || e.key);
        this._held.delete(e.code || e.key);
        if (!held || !this._active) return;
        held[1] = this._active.id;
        held[5] = modifiers(e);
        this._event(held);
      });
      keys.addEventListener("input", (e) => { if (!e.isComposing) take(); });
      keys.addEventListener("compositionend", take);
      keys.addEventListener("paste", (e) => {
        e.preventDefault();
        this._event([PASTE, 0], e.clipboardData.getData("text/plain").replace(/\r\n?/g, "\n"));
        if (pasting) pasting();
      });
      keys.addEventListener("blur", () => {
        for (const held of this._held.values()) this._event(held);
        this._held.clear();
      });
    }
  }

  root.JavaWindows = JavaWindows;
})(typeof globalThis !== "undefined" ? globalThis : this);
