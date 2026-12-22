// A runtime for web/session.js that runs session.jar on a native JDK: the
// session's own code can be tried without a wasm build. Not everything is
// the same there, so tests/session_test.js counts only on the wasm JDK.
"use strict";

const { execFileSync, spawn } = require("child_process");
const fs = require("fs");
const os = require("os");
const path = require("path");

module.exports = function nativeRuntime(javaHome, jar) {
  return {
    launch({ libraries, files, onMessage }) {
      const dir = fs.mkdtempSync(path.join(os.tmpdir(), "session-"));
      const lib = path.join(dir, "lib"), work = path.join(dir, "work");
      const put = (name, data) => {
        fs.mkdirSync(path.dirname(name), { recursive: true });
        fs.writeFileSync(name, data);
      };
      fs.mkdirSync(lib);
      fs.mkdirSync(work);
      for (const [name, data] of libraries) put(path.join(lib, name), data);
      for (const [name, data] of files) put(path.join(work, name), data);
      const all = () => fs.readdirSync(work, { recursive: true, withFileTypes: true }).filter((e) => e.isFile())
        .map((e) => path.join(e.parentPath, e.name)).map((f) => [path.relative(work, f), new Uint8Array(fs.readFileSync(f))]);

      const env = { ...process.env };
      delete env.JAVA_TOOL_OPTIONS;
      delete env._JAVA_OPTIONS;
      const control = path.join(dir, "control");
      execFileSync("mkfifo", [control]);
      const java = spawn(path.join(javaHome, "bin/java"), [
        ...["java.lang", "java.math", "java.time", "java.util", "java.util.concurrent"].flatMap((p) =>
          ["--add-opens", "java.base/" + p + "=browserjvm.session"]),
        "-Dstdout.encoding=UTF-8", "--add-opens", "java.desktop/javax.swing=browserjvm.session",
        "--add-exports", "jdk.compiler/com.sun.tools.javac.api=browserjvm.session",
        "--add-modules", "ALL-DEFAULT",
        "-p", path.resolve(jar), "-m", "browserjvm.session/browserjvm.session.Main", control, lib, work,
      ], { cwd: work, env, stdio: "pipe" });
      java.stdin.on("error", () => {});
      java.stdout.on("data", (data) => onMessage({ type: "out", fd: 1, data }));
      java.stderr.on("data", (data) => onMessage({ type: "out", fd: 2, data }));
      let pending = Buffer.alloc(0);
      const replies = fs.createReadStream(control);
      replies.on("error", () => {});
      replies.on("data", (data) => {
        pending = Buffer.concat([pending, data]);
        while (pending.length >= 4 && pending.length >= 4 + pending.readUInt32BE(0)) {
          const end = 4 + pending.readUInt32BE(0), text = pending.toString("utf8", 4, end);
          pending = pending.subarray(end);
          // The other pipes may lag behind this one.
          setTimeout(() => onMessage({ type: "message", text }), 20);
        }
      });
      java.on("close", (code) => {
        setTimeout(() => {
          onMessage({ type: "exit", code, files: all() });
          fs.rmSync(dir, { recursive: true, force: true });
        }, 30);
      });
      return {
        post(m) {
          if (m.type === "request") {
            const json = Buffer.from(m.text), size = Buffer.alloc(4);
            size.writeUInt32BE(json.length);
            java.stdin.write(Buffer.concat([size, json]));
            return;
          }
          const file = m.path && path.join(work, m.path);
          let result = null;
          if (m.op === "list") result = all();
          else if (m.op === "write") put(file, m.data);
          else if (m.op === "read") result = fs.existsSync(file) ? new Uint8Array(fs.readFileSync(file)) : null;
          else fs.rmSync(file, { force: true });
          setTimeout(() => onMessage({ type: "files", id: m.id, result }), 0);
        },
        terminate: () => java.kill("SIGKILL"),
      };
    },
  };
};
