---
title: Using the playground
---

# Using the playground

The [playground](pathname:///playground/) has three panes: files, an editor and a terminal. The first visit downloads the JDK, about 25 MB of `jdk.bundle.gz` and a 7 MB `java.wasm`. The browser caches both until the next build, so later visits start at once.

## Files

The workspace holds your files. It lives in the browser's IndexedDB and survives reloads. Every command runs with the workspace as its working directory, `/work`.

| Control | Action |
| :--- | :--- |
| **New** | Asks for a name and creates the file. A `.java` name gets a class with a `main` method. A name with `/` creates the file in that directory. |
| **Upload** | Adds files from your computer to the top of the workspace. |
| Click a file | Opens it. Text files open in the editor; jars and other binary files show their size. |
| ↓ and × on hover | Download or delete the file. |
| **Reset workspace** | Replaces every file with the example `Main.java`, after you confirm. |

## Editor and Run

**Run** acts on the open file:

| Open file | Command |
| :--- | :--- |
| `Main.java` | `javac -d . Main.java && java Main <args>` |
| `pkg/App.java` with `package pkg;` | `javac -d . pkg/App.java && java pkg.App <args>` |
| `app.jar` | `java -jar app.jar <args>` |

The box next to the file name holds the program arguments, quoted as in a shell. Press Enter in it to run. While a command runs, the Run button shows its phase (compiling, running) and the status shows the elapsed time. **Stop** ends the JVM; the workspace stays as the last finished command left it.

| Key | Action |
| :--- | :--- |
| Ctrl+Enter / Cmd+Enter | Run |
| Ctrl+S / Cmd+S | Save |
| Tab | Insert four spaces |

The editor also saves on its own shortly after you stop typing.

## Terminal

The terminal runs commands in a small shell.

| Command | Action |
| :--- | :--- |
| `java`, `javac`, `jar`, `javap`, `jdeps`, `jshell` | Run a JDK tool |
| `ls [-l] [dir]` | List files, with sizes under `-l` |
| `cat`, `rm [-r]`, `mv`, `cp`, `echo` | Work with files |
| `clear` | Clear the terminal |
| `help` | List the commands |

The shell joins commands with `&&`, `||` and `;`, and redirects standard output with `>` and `>>`. It understands single and double quotes and backslash escapes. An unquoted `*` matches file names within one directory. There are no pipes and no environment variables.

While a program runs, the prompt changes to `>` and each line you type goes to its standard input.

| Key | Action |
| :--- | :--- |
| Ctrl+C | Stop the running program |
| Ctrl+D | End standard input |
| Ctrl+L | Clear the terminal |
| Up / Down | Step through command history |

## jshell

`jshell` runs in local execution mode: snippets run in the same JVM, since there is no second process to run them in. Type `/exit` to leave.
