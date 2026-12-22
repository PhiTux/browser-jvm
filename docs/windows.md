---
title: Windows
---

# Windows: AWT and Swing

Programs with AWT and Swing windows run in the page. Each window is a canvas with a frame around it, which can be moved, resized, minimized and closed. Several can be open at once, dialogs block the windows they belong to, and the keyboard goes to the active one.

In the playground, windows open over the page. A page of your own shows them with `web/windows.js`:

```js
const session = await JavaSession.start({ runtime, windows: new JavaWindows() });
```

| | |
| :--- | :--- |
| `new JavaWindows({ container, onChange })` | `container` holds the windows, by default the whole page. `onChange([{ id, title, visible }])` reports windows that open, close or get another title. |
| no `windows`, as in Node | AWT is headless: opening a window throws a `HeadlessException`. Images and fonts still work. |

In a session, `stop`, `reset` and `compile` close the project's windows and stop its Swing timers. `EXIT_ON_CLOSE` ends the JVM, so the session starts a new one and the objects are gone; `DISPOSE_ON_CLOSE` keeps them.

## How it works

OpenJDK has a toolkit, LWAWT, that draws AWT's components itself and needs little from the system: windows, input and a screen. It was written for macOS, but only its lower half depends on it. The port takes LWAWT from OpenJDK's own source and supplies another lower half:

| Piece | Role |
| :--- | :--- |
| `port/awt/install.py` | Puts all of this into the OpenJDK source tree, with LWAWT, freed of its few references to macOS. |
| `port/awt/java.desktop/emscripten/classes/` | The toolkit, windows, screen and fonts, in `sun.awt.wasm`. |
| `port/awt/java.desktop/emscripten/native/` | Carries commands and pixels to the host's JavaScript, and events back. |
| `third_party/openjdk/patches/0004-…` | The build of `java.desktop` for the target, without X11, GTK, CUPS and ALSA. |
| `web/jvm-host.js` | Turns both into messages between the JVM's worker and the page. |
| `web/windows.js` | Draws the windows, and reads mouse and keyboard. |

Java2D draws each window into an image in memory. The toolkit's thread looks at most 60 times a second which images changed, compares them with what the page has, and sends the rectangle that differs. It sends a window's next picture only after the page has shown the last.

The keyboard is read through a text field out of sight, so that dead keys, input methods and on-screen keyboards work. The clipboard is the page's for text: what the user pastes comes from it, and what a program copies goes to it if the browser allows it.

## Limits

- Code is interpreted until it is hot, so a window takes a while to open the first time, and animations over a large area are slow.
- The fonts are DejaVu Sans, DejaVu Sans Mono and DejaVu Serif. A program that asks for another font gets one of these. They have no Chinese, Japanese or Korean characters.
- Windows are drawn at one pixel per CSS pixel, so they look soft on high-density displays.
- `FileDialog` and `JFileChooser` show the JVM's own files, not those of the computer.
- There is no sound (`javax.sound`), printing, drag and drop, `Robot`, system tray or `Desktop`. The GTK look and feel is missing; Metal, Nimbus and Motif are there.
