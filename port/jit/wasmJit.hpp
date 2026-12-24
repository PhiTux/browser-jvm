/*
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation. The project designates this
 * file as subject to the "Classpath" exception as provided in the LICENSE
 * file that accompanied this code.
 */
#ifndef CPU_ZERO_WASMJIT_HPP
#define CPU_ZERO_WASMJIT_HPP

#include "interpreter/zero/bytecodeInterpreter.hpp"
#include "memory/allStatic.hpp"
#include "runtime/globals.hpp"

class ConstantPoolCache;
class InterpreterFrame;
class JavaThread;
class Method;

// One compiled entry of a method: its start, or a loop in it. The bytes are
// a WebAssembly module, which each thread instantiates when it first gets
// there. The index is a slot in every thread's function table.
struct WasmEntry {
  WasmEntry* next;
  int bci;
  int index;      // 0: not compiled, -1: cannot be
  int exits;      // how often the code met something not resolved in time
  int compiles;
  int leaves;     // to get into better code, see WasmJitTicker
  unsigned char* bytes;
  int length;

  // What a frame of the method needs, so that a call finds it in one place.
  int parameters;
  int extra_locals;
  int stack_words;
  int result_slots;
  struct WasmCallCache* caches;  // of its interface calls
  unsigned char* code_base;
  ConstantPoolCache* cache;
};

// Compiles hot methods and loops to WebAssembly.
//
// The compiled code works on the interpreter's frame. It keeps values in
// wasm locals, and writes what has changed, and its expression stack, to the
// frame before anything that can reach a safepoint. So a garbage
// collection, a stack trace or an exception sees an interpreted frame, and
// the code can return to the interpreter at any bytecode, which is what it
// does for all that is rare.
class WasmJit : AllStatic {
  static int _unloads;

 public:
  enum Result {
    resume    = 0,  // interpret on, from the frame's bcp
    exception = 1,  // there is a pending exception
    returned  = 2   // the result is at the bottom of the expression stack
  };

  static void initialize();

  // Runs a method whose frame is on top. False if the interpreter has to go
  // on, or begin, with the frame as it is.
  static bool enter(Method* method, InterpreterFrame* frame, JavaThread* thread);

  // Runs the loop at the frame's bcp. Gives a Result, or -1 without one.
  static int enter_loop(interpreterState istate);

  static void release(Method* method);

  // Changes whenever classes are unloaded, or a method is. The interpreter
  // notes the class of a call's receiver together with it.
  static int unloads() { return _unloads; }

  // Method::wasm_call for a method that is not compiled.
  static void* default_call();
};

#endif // CPU_ZERO_WASMJIT_HPP
