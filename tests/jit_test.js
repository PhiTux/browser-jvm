// Compiles tests/JitCheck.java on the wasm JDK under Node, and runs it with
// the interpreter alone and with compiled code. Both have to print the same.
// The low thresholds let most of what runs be compiled, also in the class
// library. With a small stack an endless recursion must not end the JVM.
//
// usage: jit_test.js <run-node.js> <site> <JitCheck.java>
"use strict";

const { execFile } = require("child_process");
const fs = require("fs");
const path = require("path");

const [runNode, site, source] = process.argv.slice(2).map((p) => path.resolve(p));
const work = fs.mkdtempSync(path.join(process.env.TEST_TMPDIR || require("os").tmpdir(), "jit-"));
fs.copyFileSync(source, path.join(work, "JitCheck.java"));

function run(tool, ...args) {
  return runWith([], tool, ...args);
}

function runWith(nodeOptions, tool, ...args) {
  return new Promise((resolve, reject) => {
    execFile(process.execPath, [...nodeOptions, runNode, site, tool, ...args], { cwd: work, encoding: "utf8", timeout: 600000 },
      (error, stdout, stderr) => (error ? reject(new Error(`${error.message}\n${stdout}\n${stderr}`)) : resolve(stdout)));
  });
}

const modes = {
  "interpreter": ["-XX:-UseWasmJIT"],
  "defaults": ["-XX:+UseWasmJIT"],
  "early": ["-XX:+UseWasmJIT", "-XX:WasmJITCallThreshold=2", "-XX:WasmJITLoopThreshold=2", "-XX:WasmJITRecompileExits=2"],
  "small stack": ["-XX:+UseWasmJIT"],
  "small stack, interpreter": ["-XX:-UseWasmJIT"],
};
const smallStack = ["-r", path.join(__dirname, "small_stack.js")];

async function main() {
  await run("javac", "JitCheck.java");
  // Without any compiled code the comparison would say nothing.
  const log = await run("java", "-XX:+UseSerialGC", "-XX:+PrintWasmJIT", "JitCheck");
  const compiled = log.match(/^wasm jit: .* JitCheck\..*, \d+ bytecodes, \d+ bytes/gm) || [];
  if (compiled.length < 20 || log.includes("not valid")) throw new Error(`not compiled:\n${log.slice(-3000)}`);
  const names = Object.keys(modes);
  const outputs = await Promise.all(
    names.map((name) => runWith(name.startsWith("small") ? smallStack : [], "java", "-XX:+UseSerialGC", ...modes[name], "JitCheck")));
  if (!/^overflow /m.test(outputs[0])) throw new Error(`the program did not finish:\n${outputs[0]}`);
  for (let i = 1; i < names.length; i++) {
    if (outputs[i] !== outputs[0]) {
      throw new Error(`different:\n${names[0]}:\n${outputs[0]}\n${names[i]}:\n${outputs[i]}`);
    }
    console.log(`ok ${names[i]}`);
  }
}

main().catch((e) => {
  console.error(e.message);
  process.exit(1);
});
