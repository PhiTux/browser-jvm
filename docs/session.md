---
title: A JVM that stays up
---

# A JVM that stays up

`web/session.js` keeps one JVM running and gives JavaScript access to a Java project in it: compile the sources, create objects, call their methods, look at their fields. It is the engine for an IDE in the style of BlueJ. The objects live in the JVM; JavaScript holds their ids.

`session.html`, next to the playground, tries it out by hand.

```js
const runtime = await loadRuntime();   // in Node: loadNodeRuntime("bazel-bin/site")
const session = await JavaSession.start({
  runtime,
  windows: new JavaWindows(),          // optional, in a page: shows AWT, Swing and JavaFX windows
  jvmOptions: [],                      // optional, for the java command: ["-XX:-UseWasmJIT"]
  onOutput: (fd, bytes) => { /* what the project prints */ },
});

const { success, diagnostics } = await session.compile({ "Konto.java": source });
const konto = await session.construct("Konto", ["Ada"]);     // { type: "Konto", id: 1 }
await session.invoke(konto, "einzahlen", [50]);              // { type: "void" }
await session.invoke(konto, "getStand");                     // { type: "double", value: 50 }
await session.inspect(konto);                                // { type, id, fields: [...] }
```

The page has to be cross-origin isolated (see [How it works](architecture.md)). In Node, `loadNodeRuntime` comes from `require("web/session.js")`.

## Operations

All return promises.

| Operation | Meaning |
| :--- | :--- |
| `compile(sources, { options })` | Compiles `{ path: text }`, all sources of the project. Gives `{ success, diagnostics, classFiles }`. |
| `loadClasses(classFiles)` | Loads classes compiled earlier, `{ binary name: bytes }`. |
| `listClasses()` | The project's classes: name, kind, modifiers, superclass, interfaces, and `javafx: true` for a JavaFX application. |
| `describeClass(name)` | The same with `constructors`, `methods` and `fields`. Takes JDK classes too. |
| `complete(sources, file, offset)` | What can be written at a place in a source that is still being typed. See [Completion](#completion). |
| `parameters(sources, file, offset)` | The call whose arguments that place is in. |
| `construct(class, args, { signature })` | Creates an object. |
| `invoke(target, method, args)` | Calls a method of an object, or a static one if `target` is a class name. `main` of a [JavaFX](windows.md#javafx) application need not be declared. |
| `inspect(target, { offset, limit })` | An object's fields with inherited and private ones, an array's elements, or a class's static fields. |
| `release(object)` | Forgets an object, so that it can be collected. |
| `reset()` | Drops all objects and static state, keeps the classes. |
| `stop()` | Ends what is running. Gives `{ restarted }`. |
| `record(on)` | Records each call from now on, or no longer. See [Recording](#recording). |
| `recording()`, `recordedStep(step)` | What was recorded. |
| `input(data)`, `endInput()` | Standard input. `endInput` applies to the call that is running. |
| `writeFile`, `readFile`, `deleteFile`, `readFiles` | The project's directory, where its code runs. See [Class files](#class-files). |
| `setLibraries({ name: bytes })` | Replaces the jars on the class path, and with them the JVM. |
| `close()` | Ends the JVM. |

A diagnostic has `kind` (`error`, `warning`, `note`), `file`, `line`, `column`, `start`, `end`, `code` and `message`.

`method` and `signature` are a signature from `describeClass`, such as `add(int,java.lang.String)`. `method` can also be just a name if only one method of that name takes as many arguments.

## Class files

`compile` also puts the class files into the project's directory, next to where the sources would be, for programs that look for their classes there. BlueJ does the same. They are the session's own:

- `readFiles` leaves them out. A program can still copy one, so whoever takes files over into a project should skip `.class`.
- Each successful `compile` replaces them, and removes those of classes that are gone.
- `loadClasses` puts nothing there. Tests loaded that way are not in the directory.

## Completion

`complete` takes all sources as they are now, whether they compile or not, and gives `{ start, context, items }`:

- `start` is where the word at `offset` begins, which an item replaces. The items are those whose name contains the part of the word before `offset`, whatever the case.
- An item has `name`, `kind` (`method`, `field`, `constant`, `variable`, `class`, `interface`, `enum`, `record`, `annotation`, `typeParameter`, `package`, `keyword`) and `distance`: the larger, the farther away it is declared. Methods also have `type` and `parameters` (`{ name, type }`; `name` is `null` where the JDK does not tell it), variables `type`. `owner`, `doc` (the Javadoc, for the project's own), `deprecated`, `abstract` and `package` are there if they apply.
- `context` says what fits besides the items. After a dot it is `member`: nothing else. Otherwise the host adds the names the JVM leaves out, because looking up all of them would take long: the JDK's types for `expression`, `new`, `type` and `body` (directly in a class), and keywords. The others are `annotation`, `package` (after `import`) and `none`: a new name is being written, for example.

`parameters` gives `{ start, active, signatures }`, or `null` outside of a call: `signatures` are items, `active` is the index of the argument at `offset`.

Both work while the project runs. The first one after a start takes one to two seconds, later ones about 0.1 s.

## Recording

A prototype for a debugger that goes back and forth in a run that is over, or still going on. Its interface may change.

`record(true)` loads the project's classes again, with calls of a recorder added to them, so objects and static state are gone. It stays on, also over `compile`, until `record(false)`. While it is off, the classes are unchanged and nothing gets slower. Each `construct` and `invoke` then starts a new recording. A step is a line of the project that is about to run.

`recording()` gives `{ steps, end, millis, files, file, line, depth }`. The last three have one number for each step: an index into `files`, the line, and how many methods are active, for stepping over or out of a method. `end` says why it ended:

| `end` | |
|---|---|
| `null` | It has not. |
| `finished` | The call has ended, also with an exception. |
| `steps`, `time`, `values` | A limit was reached. The program went on without being recorded. |

`stop` ends a call at its next line, so that the recording stays, also of an endless loop. Only if the code goes on after that is the JVM replaced.

The limits can be given: `record({ steps: 10000, millis: 5000, values: 2000000, elements: 1000 })`. `millis` counts the time spent recording. `elements` is how many of an array or a collection are recorded.

`recordedStep(step)` gives everything as it was before that line ran:

- `frames`: the active methods, innermost first, with `class`, `method`, `file`, `line` and `variables`.
- `statics`: the classes that have run so far, with their static `fields`. Constants are left out.
- `objects`: what these refer to, by ID. `kind` is `object` (with `fields`), `array`, `list` or `map` (with `length` and `elements`, of a map key and value in turn), `text` (with `text`, for enums and the like) or `other`, for objects of the library that are not looked into. The IDs are the recording's own, not those of `inspect`.
- `output`: how many bytes had been printed to file descriptors 1 and 2.

A variable has `name`, its `declared` type, and either `type` and `value` as in [Values](#values), with the box as the type of a primitive value, or `id`. Elements have the last part only. `changed` marks what the step before has changed: for variables since the last line of the same method, for elements as a list of their places.

Not recorded: threads other than the one the call runs on, so neither what a window does with a click nor a JavaFX application, and libraries. A method that has run its last line can be seen only in the line after it. Recursion ends earlier, because each call needs more stack.

## Values

| Java | Result | Argument |
| :--- | :--- | :--- |
| `int`, `short`, `byte`, `boolean`, finite `double` and `float`, and their boxes | `{ type, value }` | number or boolean |
| `long` | `{ type, value }` with `value` a string | number, `BigInt` or string |
| `char`, `String` | `{ type, value }` with `value` a string | string |
| NaN, infinities | `{ type, value }` with `value` a string | number |
| `null` | `{ type, value: null }` | `null` |
| other objects, arrays | `{ type, id }` | the result, or `{ id }`; an array can also be a JavaScript array |

An object has the same id each time it is returned, so equal ids mean the same object. An object the host has seen stays alive until `release`, `reset` or `compile`.

## What happens to the objects

- A successful `compile` puts the classes in a new class loader and drops every object. After a failed one, the old classes and objects are still there.
- `stop` first interrupts the project's threads. If they end within 0.2 s, the objects remain. An endless loop ignores the interrupt; then the JVM is replaced, and the objects are gone.
- `stop`, `reset` and `compile` close the windows the project opened (see [Windows](windows.md)).
- `System.exit` and a crash replace the JVM too. `reset` and `compile` do if threads of the project keep running.

A new JVM has the same classes, libraries and files. `onRestart({ reason })` reports it.

## Errors

A failed operation rejects with a `SessionError`. Its `code` is:

| Code | Meaning |
| :--- | :--- |
| `exception` | The project's code threw. `exception` has `type`, `message`, `frames` and `trace`. |
| `stopped`, `exited`, `crashed`, `closed` | The call ended with `stop`, with `System.exit` (see `exitCode`), with the JVM, or with `close`. |
| `busy` | The project is still running. One call runs at a time; `inspect`, `complete` and the other queries work meanwhile. |
| `bad-argument`, `no-such-class`, `no-such-member`, `no-such-object` | The request does not fit the project. |
| `threads`, `libraries` | The JVM was replaced for that reason during the operation. |
| `error` | Anything else. |

## How it works

`session-worker.js` runs the JVM in a worker of its own, so ending that worker ends the JVM whatever it is doing. In the JVM, the module in `session/java` reads requests from standard input and writes replies to a device file. The project's `System.in` is a separate stream, and its output goes to file descriptors 1 and 2 as always.

For a recording, `Instrumenter` changes the classes as they are loaded, with the JDK's `java.lang.classfile`. `Recorder` follows all objects that the variables refer to before each line, compares them with what it saw last, and keeps only the changes.

To try changes to `session/java` without a wasm build, run the tests on a native JDK 27:

```bash
javac -d /tmp/classes $(find session/java -name '*.java')
jar --create --file /tmp/session.jar -C /tmp/classes .
node tests/session_test.js --native "$JAVA_HOME" /tmp/session.jar
```
