/*
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation. The project designates this
 * file as subject to the "Classpath" exception as provided in the LICENSE
 * file that accompanied this code.
 */

// Bytecode to WebAssembly. See wasmJit.hpp for how compiled code and the
// interpreter work together, and docs/jit.md for the whole.

#include "wasmJit.hpp"

#include "gc/shared/barrierSet.hpp"
#include "gc/shared/cardTable.hpp"
#include "gc/shared/cardTableBarrierSet.inline.hpp"
#include "gc/shared/threadLocalAllocBuffer.inline.hpp"
#include "classfile/classLoaderData.inline.hpp"
#include "classfile/javaClasses.inline.hpp"
#include "interpreter/bytecodes.hpp"
#include "interpreter/interpreter.hpp"
#include "interpreter/interpreterRuntime.hpp"
#include "memory/universe.hpp"
#include "oops/constantPool.inline.hpp"
#include "oops/cpCache.inline.hpp"
#include "oops/instanceKlass.inline.hpp"
#include "oops/klass.inline.hpp"
#include "oops/klassVtable.hpp"
#include "oops/method.inline.hpp"
#include "oops/objArrayKlass.hpp"
#include "oops/objArrayOop.hpp"
#include "oops/oop.inline.hpp"
#include "oops/resolvedFieldEntry.hpp"
#include "oops/resolvedIndyEntry.hpp"
#include "oops/resolvedMethodEntry.hpp"
#include "oops/typeArrayOop.hpp"
#include "prims/jvmtiExport.hpp"
#include "runtime/frame.inline.hpp"
#include "runtime/interfaceSupport.inline.hpp"
#include "runtime/javaThread.inline.hpp"
#include "runtime/safepointMechanism.inline.hpp"
#include "runtime/task.hpp"
#include "runtime/threadSMR.inline.hpp"
#include "runtime/vm_version.hpp"
#include "stack_zero.inline.hpp"
#include "utilities/copy.hpp"
#include "utilities/bytes.hpp"
#include "utilities/ostream.hpp"

#include <emscripten.h>
#include <math.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

typedef unsigned char byte_t;

// ---- the host -------------------------------------------------------------

// Every thread is a worker with a function table of its own. Compiled code
// has the same slots in all of them, from `start` on: `count` for code, and as
// many for its fast entries. A slot holds `missing` or `missing_call` until the
// thread installs the code.
EM_JS(int, wasm_jit_table_start, (), {
  // Room for functions that others add at the end of the table.
  return wasmTable.length + 4096;
});

EM_JS(int, wasm_jit_prepare, (int start, int count, int missing, int missing_call, int helpers, int helper_count), {
  try {
    // What modules import: the memory, and functions by number. The table
    // would do for those, but V8 can take a millisecond to import a large one.
    const imports = { m: wasmMemory };
    for (let i = 0; i < helper_count; i++) {
      imports[String.fromCharCode(65 + i)] = wasmTable.get(HEAPU32[(helpers >>> 2) + i]);
    }
    globalThis.wasmJitImports = { e: imports };
    if (wasmTable.length >= start + 2 * count) return 1;  // the worker had a thread before
    if (wasmTable.length > start) return 0;
    wasmTable.grow(start - wasmTable.length + count, wasmTable.get(missing));
    wasmTable.grow(count, wasmTable.get(missing_call));
    return 1;
  } catch (e) {
    return 0;
  }
});

EM_JS(int, wasm_jit_install, (int index, int bytes, int length, int call_index), {
  try {
    const module = new WebAssembly.Module(HEAPU8.slice(bytes >>> 0, (bytes >>> 0) + length));
    const instance = new WebAssembly.Instance(module, globalThis.wasmJitImports);
    wasmTable.set(index, instance.exports.f);
    if (instance.exports.g) wasmTable.set(call_index, instance.exports.g);
    return 1;
  } catch (e) {
    err("wasm jit: " + e);
    return 0;
  }
});

// ---- what compiled code calls ---------------------------------------------

typedef int (*CompiledCode)(interpreterState istate, int bci);

// How compiled code calls a method: jit_call_any, or the method's own code.
// Gives whether there is a pending exception.
typedef int (*CompiledCall)(interpreterState istate, Method* callee);

#define VM_CALL(thread, call)        \
  (thread)->set_last_Java_frame();   \
  call;                              \
  (thread)->reset_last_Java_frame();

JRT_ENTRY(static void, wasm_jit_at_safepoint(JavaThread* current)) {}
JRT_END

// Browsers begin with quickly made, slow code and replace a function that
// is used much, but not where it is running: a loop that goes on and on would
// stay slow. So a frame that is in the same code at two ticks in a row leaves
// it. The interpreter gets back in at the loop's next round.
class WasmJitTicker : public PeriodicTask {
 public:
  static const int interval = 20, most_leaves = 3;
  static volatile int ticks;
  WasmJitTicker() : PeriodicTask(interval) {}
  void task() {
    ticks = ticks + 1;
    ThreadsListHandle threads;
    for (JavaThread* thread : threads) {
      // It finds that there is nothing to do, and disarms the poll.
      if (thread->thread_state() == _thread_in_Java) SafepointMechanism::arm_local_poll(thread);
    }
  }
};

volatile int WasmJitTicker::ticks = 0;

void WasmJit::initialize() {
  if (UseWasmJIT) (new WasmJitTicker())->enroll();
}

static thread_local struct {
  interpreterState istate;
  WasmEntry* entry;
  int tick;
} last_tick;

// Gives 0 to go on, 1 for an exception, 2 to leave the code.
static int jit_safepoint(interpreterState istate, int at) {
  JavaThread* thread = istate->thread();
  VM_CALL(thread, wasm_jit_at_safepoint(thread));
  if (thread->has_pending_exception()) return 1;
  WasmEntry* entry = (WasmEntry*) (intptr_t) at;
  int tick = WasmJitTicker::ticks;
  if (last_tick.tick == tick) return 0;
  bool again = last_tick.istate == istate && last_tick.entry == entry && last_tick.tick == tick - 1;
  last_tick.istate = istate;
  last_tick.entry = again ? nullptr : entry;
  last_tick.tick = tick;
  if (!again || entry->leaves >= WasmJitTicker::most_leaves) return 0;
  entry->leaves++;
  return 2;
}

struct FrameType : ZeroFrame {
  enum { interpreter = INTERPRETER_FRAME };
};

// Builds the frame of a compiled method, as InterpreterFrame::build does,
// runs it and takes the frame away.
static void call_compiled(Method* method, WasmEntry* entry, ZeroStack* stack, JavaThread* thread) {
  const int header_words = 2 + sizeof(BytecodeInterpreter) / wordSize;
  const int stack_words = AtomicAccess::load(&entry->stack_words);  // compiling again changes it
  stack->overflow_check(entry->extra_locals + header_words + stack_words, thread);
  if (thread->has_pending_exception()) return;
  intptr_t* sp = stack->sp();
  intptr_t* locals = sp + entry->parameters - 1;
  for (int i = 0; i < entry->extra_locals; i++) *--sp = 0;
  ZeroFrame* frame = (ZeroFrame*) --sp;
  *--sp = FrameType::interpreter;
  sp -= sizeof(BytecodeInterpreter) / wordSize;
  interpreterState istate = (interpreterState) sp;
  istate->set_locals(locals);
  istate->set_method(method);
  istate->set_mirror(method->method_holder()->java_mirror());
  istate->set_self_link(istate);
  istate->set_prev_link(nullptr);
  istate->set_thread(thread);
  istate->set_bcp(entry->code_base);
  istate->set_constants(entry->cache);
  istate->set_msg(BytecodeInterpreter::method_entry);
  istate->set_oop_temp(nullptr);
  istate->set_callee(nullptr);
  istate->set_monitor_base((BasicObjectLock*) sp);
  istate->set_stack_base(sp);
  istate->set_stack(sp - 1);
  sp -= stack_words;
  istate->set_stack_limit(sp - 1);
  stack->set_sp(sp);
  thread->push_zero_frame(frame);

  int result = ((CompiledCode) entry->index)(istate, 0);
  if (result == WasmJit::returned) {
    thread->pop_zero_frame();
    for (int i = entry->result_slots; i > 0; i--) locals[1 - i] = ((intptr_t*) istate)[-i];
    return;
  }
  istate->set_msg(result == WasmJit::exception ? BytecodeInterpreter::method_resume
                                               : BytecodeInterpreter::deopt_resume2);
  ZeroInterpreter::main_loop(0, thread);
}

// What a method handle's invokeBasic, linkToStatic and so on call, with the
// arguments as that takes them. Null: leave it to HotSpot's own code.
static Method* handle_target(interpreterState istate, Method* intrinsic) {
  intptr_t* stack = istate->stack();
  switch (intrinsic->intrinsic_id()) {
    case vmIntrinsics::_invokeBasic: {
      oop handle = cast_to_oop(stack[intrinsic->size_of_parameters()]);
      if (handle == nullptr) return nullptr;
      oop member = java_lang_invoke_LambdaForm::vmentry(java_lang_invoke_MethodHandle::form(handle));
      return (Method*) java_lang_invoke_MemberName::vmtarget(member);
    }
    case vmIntrinsics::_linkToStatic:
    case vmIntrinsics::_linkToSpecial: {
      Method* target = (Method*) java_lang_invoke_MemberName::vmtarget(cast_to_oop(stack[1]));
      istate->set_stack(stack + 1);
      return target;
    }
    default:
      return nullptr;
  }
}

static void compile(Method* method, int bci);

// The arguments are on the frame's expression stack; the result takes their
// place. Like the frame manager's main loop.
static int jit_call_any(interpreterState istate, Method* callee) {
  if (callee->is_method_handle_intrinsic()) {
    Method* target = handle_target(istate, callee);
    if (target != nullptr) return ((CompiledCall) target->wasm_call())(istate, target);
  }
  JavaThread* thread = istate->thread();
  ZeroStack* stack = thread->zero_stack();
  ZeroStackLimitMark mark(stack);
  thread->reset_last_Java_frame();
  stack->set_sp(istate->stack() + 1);
  WasmEntry* entry = callee->wasm_entries();
  if (JvmtiExport::has_redefined_a_class()) {
    // Code that was running has the old address.
    if (callee->is_old()) callee = callee->get_new_method();
    entry = nullptr;
  }
  if (entry != nullptr && entry->bci == 0 && entry->index > 0 && entry->exits < WasmJITRecompileExits &&
      !callee->is_synchronized()) {
    call_compiled(callee, entry, stack, thread);
    stack->set_sp(istate->stack_limit() + 1);
    return thread->has_pending_exception();
  }
  if (entry == nullptr && (callee->is_getter() || callee->is_setter() || callee->is_empty_method()) &&
      ++*callee->wasm_calls_addr() >= WasmJITCallThreshold) {
    // The interpreter has entries of its own for these, which do not count.
    compile(callee, 0);
  }
  Interpreter::invoke_method(callee, callee->from_interpreted_entry(), thread);
  stack->set_sp(istate->stack_limit() + 1);
  return thread->has_pending_exception();
}

static int jit_call(interpreterState istate, Method* callee) {
  return ((CompiledCall) callee->wasm_call())(istate, callee);
}

void* WasmJit::default_call() { return (void*) jit_call_any; }

// Goes on with a method that was called by its fast entry, which left out what
// only the interpreter needs. See emit_fast_entry.
static int jit_finish_call(interpreterState istate, int result) {
  JavaThread* thread = istate->thread();
  Method* method = istate->method();
  istate->set_constants(method->constants()->cache());
  istate->set_prev_link(nullptr);
  istate->set_callee(nullptr);
  istate->set_msg(result == WasmJit::exception ? BytecodeInterpreter::method_resume
                                               : BytecodeInterpreter::deopt_resume2);
  // The next call finds that it has to be compiled again.
  if (method->wasm_entries()->exits >= WasmJITRecompileExits) method->set_wasm_call(WasmJit::default_call());
  ZeroInterpreter::main_loop(0, thread);
  interpreterState caller = thread->top_zero_frame()->as_interpreter_frame()->interpreter_state();
  thread->zero_stack()->set_sp(caller->stack_limit() + 1);
  return thread->has_pending_exception();
}

// Whether code of this method may have the address of the class: it must not
// be unloaded before the method is.
static bool lives_as_long(Klass* klass, Method* method) {
  ClassLoaderData* data = klass->class_loader_data();
  return data == method->method_holder()->class_loader_data() || data->is_permanent_class_loader_data();
}

// What an interface call reaches for a receiver of this class, or null if the
// interpreter has to throw an exception.
static Method* interface_target(ResolvedMethodEntry* entry, Klass* klass) {
  if (entry->is_forced_virtual()) {
    return entry->is_vfinal() ? entry->method() : klass->method_at_vtable(entry->table_index());
  }
  if (entry->is_vfinal()) {
    return klass->is_subtype_of(entry->interface_klass()) ? entry->method() : nullptr;
  }
  Method* method = entry->method();
  InstanceKlass* holder = method->method_holder();
  InstanceKlass* refc = entry->interface_klass();
  itableOffsetEntry* found = nullptr;
  bool implements = false;
  for (itableOffsetEntry* e = (itableOffsetEntry*) ((InstanceKlass*) klass)->start_of_itable();
       e->interface_klass() != nullptr; e++) {
    if (e->interface_klass() == refc) implements = true;
    if (e->interface_klass() == holder) found = e;
    if (implements && found != nullptr) return found->first_method_entry(klass)[method->itable_index()].method();
  }
  return nullptr;
}

// Each interface call has one of these: the last class and its method, in
// one word for the code that compares them.
struct WasmCallCache {
  volatile int64_t target;  // the class below, the method above
  WasmCallCache* next;
};

static int jit_find_interface(interpreterState istate, int index, int cache) {
  ResolvedMethodEntry* entry = istate->method()->constants()->cache()->resolved_method_entry_at(index);
  oop receiver = cast_to_oop(istate->stack()[entry->number_of_parameters()]);
  Klass* klass = receiver->klass();
  Method* callee = interface_target(entry, klass);
  if (callee != nullptr && lives_as_long(klass, istate->method())) {
    int64_t target = ((int64_t) (intptr_t) callee << 32) | (uint32_t) (intptr_t) klass;
    AtomicAccess::store(&((WasmCallCache*) cache)->target, target);
  }
  return (int) (intptr_t) callee;
}

// These two give a WasmJit::Result, or -1 to go on.
static inline int call_result(int exception) { return exception ? WasmJit::exception : -1; }

static int jit_call_handle(interpreterState istate, int index) {
  ResolvedMethodEntry* entry = istate->method()->constants()->cache()->resolved_method_entry_at(index);
  if (entry->has_appendix()) {
    *istate->stack() = cast_from_oop<intptr_t>(istate->method()->constants()->cache()->appendix_if_resolved(entry));
    istate->set_stack(istate->stack() - 1);
  }
  return call_result(jit_call(istate, entry->method()));
}

static int jit_call_dynamic(interpreterState istate, int index) {
  ResolvedIndyEntry* entry = istate->method()->constants()->cache()->resolved_indy_entry_at(index);
  if (entry->has_appendix()) {
    *istate->stack() = cast_from_oop<intptr_t>(istate->method()->constants()->resolved_reference_from_indy(index));
    istate->set_stack(istate->stack() - 1);
  }
  return call_result(jit_call(istate, entry->method()));
}

// Allocation gives the object, or null with a pending exception.
static inline oopDesc* take_result(JavaThread* thread) {
  if (thread->has_pending_exception()) return nullptr;
  oop result = thread->vm_result_oop();
  thread->set_vm_result_oop(nullptr);
  return (oopDesc*) result;
}

static int jit_new(interpreterState istate, int index) {
  JavaThread* thread = istate->thread();
  VM_CALL(thread, InterpreterRuntime::_new(thread, istate->method()->constants(), index));
  return (int) (intptr_t) take_result(thread);
}

static int jit_newarray(interpreterState istate, int type, int length) {
  JavaThread* thread = istate->thread();
  VM_CALL(thread, InterpreterRuntime::newarray(thread, (BasicType) type, length));
  return (int) (intptr_t) take_result(thread);
}

static int jit_anewarray(interpreterState istate, int index, int length) {
  JavaThread* thread = istate->thread();
  VM_CALL(thread, InterpreterRuntime::anewarray(thread, istate->method()->constants(), index, length));
  return (int) (intptr_t) take_result(thread);
}

static int jit_is_subtype(Klass* klass, int of) {
  Klass* super = (Klass*) (intptr_t) of;
  if (!klass->is_subtype_of(super)) return 0;
  // Compiled code looks there first.
  if (!super->can_be_primary_super()) klass->set_secondary_super_cache(super);
  return 1;
}

// System.arraycopy for what it does not have to check element by element.
// Gives whether it is done; otherwise nothing has been.
static int jit_arraycopy(oopDesc* from, int from_index, oopDesc* to, int to_index, int length) {
  if (from == nullptr || to == nullptr || (from_index | to_index | length) < 0) return 0;
  Klass* klass = from->klass();
  if (!klass->is_array_klass()) return 0;
  if (klass != to->klass()) {
    if (!klass->is_objArray_klass() || !to->klass()->is_objArray_klass()) return 0;
    if (!ObjArrayKlass::cast(klass)->element_klass()->is_subtype_of(ObjArrayKlass::cast(to->klass())->element_klass())) return 0;
  }
  arrayOop source = arrayOop(from), target = arrayOop(to);
  if ((unsigned) from_index + (unsigned) length > (unsigned) source->length() ||
      (unsigned) to_index + (unsigned) length > (unsigned) target->length()) return 0;
  if (length == 0) return 1;
  int shift = Klass::layout_helper_log2_element_size(klass->layout_helper());
  int base = Klass::layout_helper_header_size(klass->layout_helper());
  address start = (address) to + base + ((size_t) to_index << shift);
  address origin = (address) from + base + ((size_t) from_index << shift);
  if (shift == 0) {
    memmove(start, origin, length);
  } else {
    // Other threads must not see half an element.
    Copy::conjoint_memory_atomic(origin, start, (size_t) length << shift);
  }
  if (klass->is_objArray_klass()) {
    CardTableBarrierSet::barrier_set()->write_ref_array((HeapWord*) start, length);
  }
  return 1;
}

// The object is on top of the expression stack. Gives whether there is a
// pending exception.
static int jit_monitorenter(interpreterState istate, int) {
  JavaThread* thread = istate->thread();
  oop lockee = cast_to_oop(istate->stack()[1]);
  BasicObjectLock* entry = nullptr;
  for (BasicObjectLock* lock = (BasicObjectLock*) istate->stack_base(); lock != istate->monitor_base(); lock++) {
    if (lock->obj() == nullptr) entry = lock;
    else if (lock->obj() == lockee) break;
  }
  if (entry == nullptr) {
    // Another monitor, as in the frame manager's main loop.
    ZeroStack* stack = thread->zero_stack();
    int words = frame::interpreter_frame_monitor_size();
    thread->reset_last_Java_frame();
    stack->overflow_check(words, thread);
    if (thread->has_pending_exception()) return 1;
    stack->alloc(words * wordSize);
    for (intptr_t* p = istate->stack() + 1; p < istate->stack_base(); p++) *(p - words) = *p;
    istate->set_stack_limit(istate->stack_limit() - words);
    istate->set_stack(istate->stack() - words);
    istate->set_stack_base(istate->stack_base() - words);
    entry = (BasicObjectLock*) istate->stack_base();
  }
  entry->set_obj(lockee);
  VM_CALL(thread, InterpreterRuntime::monitorenter(thread, entry));
  return thread->has_pending_exception();
}

// Gives whether the object was locked in this frame.
static int jit_monitorexit(interpreterState istate, int object) {
  for (BasicObjectLock* lock = (BasicObjectLock*) istate->stack_base(); lock != istate->monitor_base(); lock++) {
    if (cast_from_oop<int>(lock->obj()) == object) {
      InterpreterRuntime::monitorexit(lock);
      return 1;
    }
  }
  return 0;
}

static float jit_frem(float a, float b) { return fmodf(a, b); }
static double jit_drem(double a, double b) { return fmod(a, b); }

namespace {

// All of the above, and their types in a module.
enum Helper {
  help_safepoint, help_call, help_find_interface, help_call_handle, help_call_dynamic, help_new, help_newarray,
  help_anewarray, help_is_subtype, help_monitorenter, help_monitorexit, help_frem, help_drem,
  help_call_any, help_finish_call, help_arraycopy, helper_count
};

static void* const helpers[] = {
  (void*) jit_safepoint, (void*) jit_call, (void*) jit_find_interface, (void*) jit_call_handle,
  (void*) jit_call_dynamic, (void*) jit_new, (void*) jit_newarray, (void*) jit_anewarray, (void*) jit_is_subtype,
  (void*) jit_monitorenter, (void*) jit_monitorexit, (void*) jit_frem, (void*) jit_drem,
  (void*) jit_call_any, (void*) jit_finish_call, (void*) jit_arraycopy
};

// ---- a list ---------------------------------------------------------------

template <typename T> class List {
  T* _data;
  int _length, _capacity;

 public:
  List() : _data(nullptr), _length(0), _capacity(0) {}
  ~List() { os::free(_data); }
  NONCOPYABLE(List);

  int length() const { return _length; }
  T* data() { return _data; }
  T& operator[](int i) { return _data[i]; }
  T& last(int i = 0) { return _data[_length - 1 - i]; }
  void clear() { _length = 0; }
  void truncate(int length) { _length = length; }

  void add(T value) {
    if (_length == _capacity) {
      _capacity = _capacity == 0 ? 16 : _capacity * 2;
      _data = (T*) os::realloc((void*) _data, _capacity * sizeof(T), mtCompiler);
      if (_data == nullptr) fatal("out of memory in the wasm jit");
    }
    _data[_length++] = value;
  }
  void add_all(List<T>& other) {
    for (int i = 0; i < other._length; i++) add(other._data[i]);
  }
  void fill(int length, T value) {
    _length = 0;
    for (int i = 0; i < length; i++) add(value);
  }
  T* give_away() {
    T* data = _data;
    _data = nullptr;
    _length = _capacity = 0;
    return data;
  }
};

// ---- WebAssembly ----------------------------------------------------------

enum Type { I, L, F, D, A, type_count };  // int, long, float, double, object

static const byte_t wasm_type[] = { 0x7f, 0x7e, 0x7d, 0x7c, 0x7f };
static inline int slots(int type) { return type == L || type == D ? 2 : 1; }

enum Op {
  op_unreachable = 0x00, op_block = 0x02, op_loop = 0x03, op_if = 0x04, op_else = 0x05, op_end = 0x0b,
  op_br = 0x0c, op_br_if = 0x0d, op_br_table = 0x0e, op_return = 0x0f, op_call = 0x10,
  op_drop = 0x1a, op_select = 0x1b, op_get = 0x20, op_set = 0x21, op_tee = 0x22,
  op_i32_load = 0x28, op_i64_load = 0x29, op_f32_load = 0x2a, op_f64_load = 0x2b,
  op_i32_load8_s = 0x2c, op_i32_load8_u = 0x2d, op_i32_load16_s = 0x2e, op_i32_load16_u = 0x2f,
  op_i32_store = 0x36, op_i64_store = 0x37, op_f32_store = 0x38, op_f64_store = 0x39,
  op_i32_store8 = 0x3a, op_i32_store16 = 0x3b,
  op_i32_const = 0x41, op_i64_const = 0x42, op_f32_const = 0x43, op_f64_const = 0x44,
  op_i32_eqz = 0x45, op_i32_eq = 0x46, op_i32_ne = 0x47, op_i32_lt_s = 0x48, op_i32_lt_u = 0x49,
  op_i32_gt_s = 0x4a, op_i32_gt_u = 0x4b, op_i32_le_s = 0x4c, op_i32_ge_s = 0x4e, op_i32_ge_u = 0x4f,
  op_i64_eq = 0x51, op_i64_ne = 0x52, op_i64_lt_s = 0x53, op_i64_gt_s = 0x55, op_i64_le_s = 0x57, op_i64_ge_s = 0x59,
  op_i64_eqz = 0x50,
  op_f32_eq = 0x5b, op_f32_ne = 0x5c, op_f32_lt = 0x5d, op_f32_gt = 0x5e, op_f32_le = 0x5f, op_f32_ge = 0x60,
  op_f64_eq = 0x61, op_f64_ne = 0x62, op_f64_lt = 0x63, op_f64_gt = 0x64, op_f64_le = 0x65, op_f64_ge = 0x66,
  op_i32_add = 0x6a, op_i32_sub = 0x6b, op_i32_mul = 0x6c, op_i32_div_s = 0x6d, op_i32_rem_s = 0x6f,
  op_i32_and = 0x71, op_i32_or = 0x72, op_i32_xor = 0x73, op_i32_shl = 0x74, op_i32_shr_s = 0x75, op_i32_shr_u = 0x76,
  op_i64_add = 0x7c, op_i64_sub = 0x7d, op_i64_mul = 0x7e, op_i64_div_s = 0x7f, op_i64_rem_s = 0x81,
  op_i64_and = 0x83, op_i64_or = 0x84, op_i64_xor = 0x85, op_i64_shl = 0x86, op_i64_shr_s = 0x87, op_i64_shr_u = 0x88,
  op_f32_neg = 0x8c, op_f32_add = 0x92, op_f32_sub = 0x93, op_f32_mul = 0x94, op_f32_div = 0x95,
  op_f64_abs = 0x99, op_f64_neg = 0x9a, op_f64_sqrt = 0x9f,
  op_f64_add = 0xa0, op_f64_sub = 0xa1, op_f64_mul = 0xa2, op_f64_div = 0xa3,
  op_i32_wrap = 0xa7, op_i64_extend_s = 0xac, op_i64_extend_u = 0xad,
  op_i32_from_f32 = 0xbc, op_i64_from_f64 = 0xbd, op_f32_from_bits = 0xbe, op_f64_from_bits = 0xbf,
  op_f32_from_i32 = 0xb2, op_f32_from_i64 = 0xb4, op_f32_demote = 0xb6,
  op_f64_from_i32 = 0xb7, op_f64_from_i64 = 0xb9, op_f64_promote = 0xbb,
  op_i32_extend8 = 0xc0, op_i32_extend16 = 0xc1, op_prefix = 0xfc, op_atomic = 0xfe
};

static const byte_t load_op[]  = { op_i32_load, op_i64_load, op_f32_load, op_f64_load, op_i32_load };
static const byte_t store_op[] = { op_i32_store, op_i64_store, op_f32_store, op_f64_store, op_i32_store };

// Types of functions that compiled code calls, by their place in the module.
enum CallType { sig_ii_i, sig_iii_i, sig_ff_f, sig_dd_d, sig_iiiii_i };
static const byte_t signatures[] = {
  5,
  0x60, 2, 0x7f, 0x7f, 1, 0x7f,
  0x60, 3, 0x7f, 0x7f, 0x7f, 1, 0x7f,
  0x60, 2, 0x7d, 0x7d, 1, 0x7d,
  0x60, 2, 0x7c, 0x7c, 1, 0x7c,
  0x60, 5, 0x7f, 0x7f, 0x7f, 0x7f, 0x7f, 1, 0x7f
};

static const byte_t helper_types[] = {
  sig_ii_i, sig_ii_i, sig_iii_i, sig_ii_i, sig_ii_i, sig_ii_i, sig_iii_i, sig_iii_i, sig_ii_i, sig_ii_i, sig_ii_i,
  sig_ff_f, sig_dd_d, sig_ii_i, sig_ii_i, sig_iiiii_i
};

class Code : public List<byte_t> {
 public:
  void unsigned_leb(uint32_t v) {
    do {
      byte_t b = v & 0x7f;
      v >>= 7;
      add(v != 0 ? b | 0x80 : b);
    } while (v != 0);
  }
  void signed_leb(int64_t v) {
    while (true) {
      byte_t b = v & 0x7f;
      v >>= 7;
      if ((v == 0 && !(b & 0x40)) || (v == -1 && (b & 0x40))) {
        add(b);
        return;
      }
      add(b | 0x80);
    }
  }
  void bytes(const void* p, int n) {
    for (int i = 0; i < n; i++) add(((const byte_t*) p)[i]);
  }
  void section(int id, Code& content) {
    add(id);
    unsigned_leb(content.length());
    add_all(content);
  }
};

// ---- the compiler ---------------------------------------------------------

typedef uint64_t Vars;                 // a set of variables, by id
static const int max_tracked = 64;
static const int max_code_size = 8000; // as HotSpot's HugeMethodLimit
static const int max_blocks = 1500;

// A value on the expression stack, while compiling.
struct Value {
  byte_t type;
  enum Kind : byte_t { local, constant, memory } kind;
  bool in_memory;  // the frame has it too
  bool non_null;
  int index;       // of the wasm local
  int position;    // on the stack, in slots from the bottom
  int64_t bits;    // of the constant
};

// Which variables are in wasm locals, for a block: what it finds and leaves,
// and what of its own that takes.
struct Flow {
  Vars in, out;
  Vars gen, kill;  // has at the end, no longer has
  Vars use, live;  // loads what it found, or a later block does

  Flow() : in(0), out(0), gen(0), kill(0), use(0), live(0) {}
};

struct Block {
  int start, end;
  int order;       // in reverse postorder, -1: not reached
  int dominator;
  int forward;     // branches to it that go forward
  bool is_loop, needs_label, has_stack;
  List<int> successors;  // each distinct one once
  List<Value> stack;     // types on entry
  Flow vars, lengths;    // the values, and the lengths of arrays
  Vars dirty, written, cleaned;

  Block() : start(0), end(0), order(-1), dominator(-1), forward(0), is_loop(false), needs_label(false),
            has_stack(false), dirty(0), written(0), cleaned(0) {}
};

}  // namespace

class WasmCompiler {
  Method* _method;
  ConstantPool* _pool;
  ConstantPoolCache* _cache;
  WasmEntry* _entry;
  address _base;
  int _size;
  bool _returns_directly;     // else the interpreter executes the return
  const char* _failure;

  List<byte_t> _own_raw;      // opcodes as they were when compilation began
  byte_t* _raw;               // the same, or those of the method that is being inlined
  List<byte_t> _leader;       // 1: a block starts here
  List<byte_t> _exit;         // 1: left to the interpreter
  List<int> _block_at;
  Block* _blocks;
  int _block_count;
  List<int> _order;           // blocks in reverse postorder

  Code _code;                 // the function's instructions
  List<byte_t> _locals;       // wasm types, after the parameters
  List<int> _stack_local;     // for stack position and type
  List<int> _java_local;      // for java slot and type: id, or -1
  List<int> _var_local;       // for id: wasm local
  List<int> _var_slot;
  List<byte_t> _var_type;
  List<int> _var_length;      // wasm local for the length of the array, or 0
  List<int> _temps[type_count];
  int _temps_used[type_count];
  List<int> _labels;          // what is open: block, ~block for a loop, or no_label
  static const int no_label = 0x7fffffff;

  List<int> _imported;        // helpers, in the order of the module's functions
  int _helper_index[helper_count];
  List<int> _own_calls;       // where the code calls the method's fast entry

  int _thread, _sb;           // wasm locals
  int _depth;                 // stack slots in use
  List<Value> _stack;
  Vars _available, _killed, _gen_use, _non_null;
  Vars _dirty, _cleaned;      // not in the frame yet, or was written to it
  Vars _lengths, _lengths_killed, _lengths_use;
  Vars _object_vars;
  bool _this_is_constant;
  int _bci, _next;
  Block* _block;
  bool _ended;                // the block's rest is unreachable

  // The method that is being inlined, if any.
  static const int slow_label = 0x40000000;  // and after it, where methods end
  static const int max_inline_depth = 6;
  static const int max_inline_size = 70;     // bytes of a method
  static const int max_inline_work = 160;    // bytecodes for one call
  static const int max_inline_total = 3000;  // and for a whole compilation
  static const int inline_stack = 64;        // slots that the frame does not have
  int _inline_depth, _inline_work, _inline_total;
  bool _inline_failed;
  bool _stored;               // it has changed something on this path
  bool _return_stored;        // or on one that returned
  int _returns, _result;
  BasicType _result_type;
  List<Value>* _inline_locals;
  List<int> _inline_pool[type_count];
  int _inline_used[type_count];

  // ---- bytecodes ----
  address at(int bci) const { return _base + bci; }
  Bytecodes::Code raw(int bci) { return (Bytecodes::Code) _raw[bci]; }
  Bytecodes::Code code(int bci) { return Bytecodes::java_code(raw(bci)); }
  int s2(int bci) const { return (int16_t) Bytes::get_Java_u2(at(bci)); }
  int u2_at(int bci) const { return Bytes::get_Java_u2(at(bci)); }
  int s4(int bci) const { return (int32_t) Bytes::get_Java_u4(at(bci)); }
  int cache_index(int bci) const { return Bytes::get_native_u2(at(bci + 1)); }
  int length_at(int bci);

  // ---- emitting ----
  void op(int o) { _code.add(o); }
  void op_index(int o, int i) { _code.add(o); _code.unsigned_leb(i); }
  void get(int l) { op_index(op_get, l); }
  void set(int l) { op_index(op_set, l); }
  void tee(int l) { op_index(op_tee, l); }
  void i32(int v) { op(op_i32_const); _code.signed_leb(v); }
  void i32(const void* p) { i32((int) (intptr_t) p); }
  void i64(int64_t v) { op(op_i64_const); _code.signed_leb(v); }
  void access(int o, int offset, int align = 2) { op(o); _code.unsigned_leb(align); _code.unsigned_leb(offset); }
  void atomic(int o, int offset, int align) { op(op_atomic); access(o, offset, align); }
  void begin(int o, int type = 0x40, int label = no_label) { op(o); op(type); _labels.add(label); }
  void otherwise() { op(op_else); }
  void end() { op(op_end); _labels.truncate(_labels.length() - 1); }
  void branch(int o, int label) { op_index(o, label_depth(label)); }
  int label_depth(int label);
  void call(Helper helper) {
    op_index(op_call, call_index(helper));
  }
  int call_index(Helper helper) {
    int& index = _helper_index[helper];
    if (index < 0) {
      index = _imported.length();
      _imported.add(helper);
    }
    return index;
  }
  void add_function(Code& bodies);
  void call_method(Method* callee);
  int new_local(int type) { _locals.add(wasm_type[type]); return _locals.length() + 1; }
  int temp(int type) {
    if (_temps_used[type] == _temps[type].length()) _temps[type].add(new_local(type));
    return _temps[type][_temps_used[type]++];
  }

  // ---- the frame ----
  int frame_size() const { return (int) sizeof(BytecodeInterpreter); }
  int locals_offset(int slot) const {
    // InterpreterFrame::build: locals, next frame, frame type, state.
    return frame_size() + 2 * wordSize + (_method->max_locals() - 1 - slot) * wordSize;
  }
  int local_offset(int slot, int type) const { return locals_offset(slot + slots(type) - 1); }
  int stack_offset(int position) const {  // of the slot at this position, from _sb
    return (_method->max_stack() + 2 - position - 1) * wordSize;
  }
  int value_offset(const Value& v) const { return stack_offset(v.position + slots(v.type) - 1); }
  void load_stack_base();

  // ---- the expression stack ----
  void push(int type, bool non_null = false);  // from the wasm stack
  void push_value(Value v);
  void push_local(int type, int index, bool non_null);
  void push_constant(int type, int64_t bits);
  void push_memory(int type);
  Value pop();
  Value& peek(int i = 0) { return _stack.last(i); }
  void use(const Value& v);
  void pop_use() { Value v = pop(); use(v); }
  int in_local(const Value& v);
  bool is_used(int local);
  void settle();                          // every value in its own local
  void write_stack(bool remember);
  void write_state(int bci, bool remember);
  void after_safepoint();
  void reload();                          // the same, in one branch of the code

  // ---- Java locals ----
  int variable(int slot, int type);
  static Vars bit(int id) { return id < max_tracked ? (Vars) 1 << id : 0; }
  void forget(int slot);
  void forget_objects();
  void load_variables(Vars vars);
  void load_lengths(Vars vars);
  void write_variables(Vars vars);
  int array_variable(const Value& v);
  int known_length(const Value& v);
  int array_length(const Value& v);
  void set_length(int id);
  void load_local(int slot, int type);
  void store_local(int slot, int type);
  void increment(int slot, int by);

  // ---- leaving ----
  void leave(int bci, bool count = false);
  void leave_if() {
    if (_inline_depth > 0) return slow(op_br_if);
    begin(op_if);
    leave(_bci);
    end();
  }
  void check_exception() { begin(op_if); i32(WasmJit::exception); op(op_return); end(); }
  void null_check(int depth);
  void is_not_null(int depth);
  void check_index(int array_depth, int index);

  // ---- translation ----
  bool must_exit(int bci);
  bool find_blocks();
  void find_successors(int b);
  void add_successor(int b, int bci);
  bool order_blocks();
  int intersect(int a, int b);
  bool dominates(int a, int b);
  bool is_back(int from, int to) { return _blocks[to].order <= _blocks[from].order; }
  void solve();
  void solve(Flow Block::* flow);
  void solve_dirty();
  void start_block(int b);
  void finish_block(int b);
  void emit_block(int b);
  void emit_tree(int b);
  void emit_within(int b, List<int>& merges, int i);
  void emit_edge(int from, int bci);
  void emit_poll(int target_bci);
  void emit_end_of_block(int b);
  void emit_branch(int b);
  void emit_switch(int b);
  void emit_cases(int b, List<int>& keys, List<int>& targets, int from, int to, int key, int otherwise_bci);
  void condition();
  void instruction();
  void constant_at(int bci);
  void binary(int type, int o);
  void unary(int from, int o, int to);
  void shift(int type, int o);
  void divide(int type, bool remainder);
  void compare(int type, bool greater);
  void truncate(int o, int from, int to);
  void array_load(int type, int o, int shift, int offset);
  void array_store(int type, int o, int shift, int offset);
  void object_store();
  void field(bool is_static, bool is_put);
  void card_mark(int address_local, int offset);
  void invoke();
  bool inline_call(Method* callee, int parameters);
  bool inline_unsafe(Method* callee);
  void memory_access(int tos, bool is_volatile, bool is_put, int object, int offset, const Value& value);
  void after_call(int parameters, int tos);
  void allocate();
  void allocate_array();
  void subtype(int klass_local, Klass* of);
  void check_cast(bool is_test);
  void monitor(bool enter);
  void return_value();
  void emit_fast_entry();
  void stack_op();

  // ---- small methods in their callers ----
  bool is_small(Method* callee);
  Method* declared_target(int vtable_index);
  void load_target(const Value& receiver, int vtable_index);
  bool inline_small(Method* callee, int parameters, int tos, int vtable_index, Klass* klass);
  bool inline_method(Method* callee, int parameters, int vtable_index, Klass* klass);
  bool inline_arraycopy();
  Klass* seen_class(ResolvedMethodEntry* entry);
  Method* seen_target(ResolvedMethodEntry* entry, Klass* klass);
  void call_target(Method* callee, int parameters, int vtable_index);
  void inline_path(int bci, int bottom);
  bool inline_invoke();
  void inline_return();
  void slow(int branch_op);
  int inline_local(int type) {
    if (_inline_used[type] == _inline_pool[type].length()) _inline_pool[type].add(new_local(type));
    return _inline_pool[type][_inline_used[type]++];
  }

  static int type_of(int tos) {
    switch (tos) {
      case ltos: return L;
      case ftos: return F;
      case dtos: return D;
      case atos: return A;
      default:   return I;
    }
  }
  bool fail(const char* why) { if (_failure == nullptr) _failure = why; return false; }

 public:
  WasmCompiler(Method* method, WasmEntry* entry);
  ~WasmCompiler() {
    for (int i = 0; _blocks != nullptr && i < _block_count; i++) _blocks[i].~Block();
    os::free(_blocks);
  }
  bool compile();
  static bool has_fast_entry(Method* method, int bci) { return bci == 0 && !method->is_synchronized(); }
  const char* failure() const { return _failure; }
};

WasmCompiler::WasmCompiler(Method* method, WasmEntry* entry)
  : _method(method), _pool(method->constants()), _cache(method->constants()->cache()), _entry(entry),
    _base(method->code_base()), _size(method->code_size()), _failure(nullptr), _raw(nullptr), _blocks(nullptr), _block_count(0),
    _thread(0), _sb(0), _depth(0), _available(0), _killed(0), _gen_use(0), _non_null(0),
    _dirty(0), _cleaned(0), _lengths(0), _lengths_killed(0), _lengths_use(0), _object_vars(0),
    _this_is_constant(!method->is_static()), _bci(0), _next(0), _block(nullptr), _ended(false),
    _inline_depth(0), _inline_work(0), _inline_total(0), _inline_failed(false), _stored(false), _return_stored(false),
    _returns(0), _result(0), _result_type(T_VOID), _inline_locals(nullptr) {
  _returns_directly = entry->bci == 0 && !method->has_monitors();
  for (int i = 0; i < type_count; i++) _temps_used[i] = 0;
  for (int i = 0; i < helper_count; i++) _helper_index[i] = -1;
}

int WasmCompiler::length_at(int bci) {
  return Bytecodes::length_for_code_at(code(bci), at(bci));
}

// The frame, and maybe the method if it is not known, are on the wasm stack.
void WasmCompiler::call_method(Method* callee) {
  if (callee == nullptr) return call(help_call);
  if (callee != _method || !has_fast_entry(callee, _entry->bci)) {
    i32(callee);
    return call(help_call);
  }
  i32(callee);
  op(op_call);
  // The number of functions before it is not known yet.
  _own_calls.add(_code.length());
  for (int i = 0; i < 5; i++) op(0);
}

int WasmCompiler::label_depth(int label) {
  for (int i = 0; i < _labels.length(); i++) {
    if (_labels.last(i) == label) return i;
  }
  fail("no such label");
  return 0;
}

void WasmCompiler::load_stack_base() {
  get(0);
  if (_method->has_monitors()) {
    access(op_i32_load, in_bytes(byte_offset_of(BytecodeInterpreter, _stack_base)));
    i32((_method->max_stack() + 2) * wordSize);
  } else {
    i32((_method->max_stack() + 2) * wordSize);
  }
  op(op_i32_sub);
  set(_sb);
}

// ---- the expression stack ----

void WasmCompiler::push_value(Value v) {
  v.position = _depth;
  _depth += slots(v.type);
  _stack.add(v);
}

bool WasmCompiler::is_used(int local) {
  for (int i = 0; i < _stack.length(); i++) {
    if (_stack[i].kind == Value::local && _stack[i].index == local) return true;
  }
  return false;
}

void WasmCompiler::push(int type, bool non_null) {
  int& own = _stack_local[_depth * type_count + type];
  if (own == 0) own = new_local(type);
  int local = own;
  // A value from here may have moved down the stack.
  if (is_used(local)) local = new_local(type);
  set(local);
  push_local(type, local, non_null);
}

void WasmCompiler::push_local(int type, int index, bool non_null) {
  Value v = { (byte_t) type, Value::local, false, non_null, index, 0, 0 };
  push_value(v);
}

void WasmCompiler::push_constant(int type, int64_t bits) {
  Value v = { (byte_t) type, Value::constant, false, false, 0, 0, bits };
  push_value(v);
}

void WasmCompiler::push_memory(int type) {
  Value v = { (byte_t) type, Value::memory, true, false, 0, 0, 0 };
  push_value(v);
}

Value WasmCompiler::pop() {
  Value v = _stack.last();
  _stack.truncate(_stack.length() - 1);
  _depth = v.position;
  return v;
}

void WasmCompiler::use(const Value& v) {
  switch (v.kind) {
    case Value::local:
      get(v.index);
      break;
    case Value::memory:
      get(_sb);
      access(load_op[v.type], value_offset(v));
      break;
    case Value::constant:
      switch (v.type) {
        case I: case A: i32((int) v.bits); break;
        case L: i64(v.bits); break;
        case F: { int bits = (int) v.bits; op(op_f32_const); _code.bytes(&bits, 4); break; }
        case D: op(op_f64_const); _code.bytes(&v.bits, 8); break;
      }
      break;
  }
}

int WasmCompiler::in_local(const Value& v) {
  if (v.kind == Value::local) return v.index;
  int local = temp(v.type);
  use(v);
  set(local);
  return local;
}

void WasmCompiler::settle() {
  int moved = 0;
  for (int i = 0; i < _stack.length(); i++) {
    Value& v = _stack[i];
    int& own = _stack_local[v.position * type_count + v.type];
    if (own == 0) own = new_local(v.type);
    if (v.kind == Value::local && v.index == own) continue;
    use(v);
    moved++;
  }
  for (int i = _stack.length() - 1; moved > 0; i--) {
    Value& v = _stack[i];
    int own = _stack_local[v.position * type_count + v.type];
    if (v.kind == Value::local && v.index == own) continue;
    set(own);
    v.kind = Value::local;
    v.index = own;
    moved--;
  }
}

void WasmCompiler::write_stack(bool remember) {
  for (int i = 0; i < _stack.length(); i++) {
    Value& v = _stack[i];
    if (v.in_memory) continue;
    get(_sb);
    use(v);
    access(store_op[v.type], value_offset(v));
    if (remember) v.in_memory = true;
  }
}

// The frame as the interpreter would have it before this bytecode.
void WasmCompiler::write_state(int bci, bool remember) {
  write_stack(remember);
  write_variables(_dirty);
  if (remember) {
    _dirty = 0;
    _cleaned = ~(Vars) 0;
  }
  get(0);
  get(_sb);
  i32(stack_offset(_depth));
  op(op_i32_add);
  access(op_i32_store, in_bytes(byte_offset_of(BytecodeInterpreter, _stack)));
  get(0);
  i32(at(bci));
  access(op_i32_store, in_bytes(byte_offset_of(BytecodeInterpreter, _bcp)));
}

// Objects may have moved. The frame has their new addresses.
void WasmCompiler::after_safepoint() {
  for (int i = 0; i < _stack.length(); i++) {
    Value& v = _stack[i];
    if (v.type == A && v.kind == Value::local) v.kind = Value::memory;
  }
  forget_objects();
}

void WasmCompiler::reload() {
  for (int i = 0; i < _stack.length(); i++) {
    Value& v = _stack[i];
    if (v.type != A || v.kind != Value::local) continue;
    get(_sb);
    access(op_i32_load, value_offset(v));
    set(v.index);
  }
  load_variables(_available & _object_vars);
}

// ---- Java locals ----

int WasmCompiler::variable(int slot, int type) {
  int& id = _java_local[slot * type_count + type];
  if (id < 0) {
    id = _var_local.length();
    _var_local.add(new_local(type));
    _var_slot.add(slot);
    _var_type.add(type);
    _var_length.add(0);
    if (type == A) _object_vars |= bit(id);
  }
  return id;
}

void WasmCompiler::forget(int slot) {
  for (int t = 0; t < type_count; t++) {
    int id = _java_local[slot * type_count + t];
    if (id >= 0) {
      _available &= ~bit(id);
      _non_null &= ~bit(id);
      _killed |= bit(id);
      _lengths &= ~bit(id);
      _lengths_killed |= bit(id);
      _dirty &= ~bit(id);
      _cleaned |= bit(id);
    }
    if (slot > 0 && slots(t) == 2) {
      id = _java_local[(slot - 1) * type_count + t];
      if (id >= 0) {
        _available &= ~bit(id);
        _killed |= bit(id);
        _dirty &= ~bit(id);
        _cleaned |= bit(id);
      }
    }
  }
}

void WasmCompiler::forget_objects() {
  _available &= ~_object_vars;
  _killed |= _object_vars;
}

void WasmCompiler::load_variables(Vars vars) {
  for (int id = 0; vars != 0; id++, vars >>= 1) {
    if (!(vars & 1)) continue;
    get(0);
    access(load_op[_var_type[id]], local_offset(_var_slot[id], _var_type[id]));
    set(_var_local[id]);
  }
}

// To the frame.
void WasmCompiler::write_variables(Vars vars) {
  for (int id = 0; vars != 0; id++, vars >>= 1) {
    if (!(vars & 1)) continue;
    get(0);
    get(_var_local[id]);
    access(store_op[_var_type[id]], local_offset(_var_slot[id], _var_type[id]));
  }
}

// ---- lengths of arrays ----

// An array never changes its length, so that stays known for as long as a
// variable has the array, also when a collection moves it. For null it is 0,
// so that no index is within bounds.

// The variable that a value is in, or -1.
int WasmCompiler::array_variable(const Value& v) {
  if (v.kind != Value::local || v.type != A) return -1;
  for (int id = 0; id < _var_local.length() && id < max_tracked; id++) {
    if (_var_local[id] == v.index) return (_available & bit(id)) ? id : -1;
  }
  return -1;
}

int WasmCompiler::known_length(const Value& v) {
  int id = array_variable(v);
  return id >= 0 && (_lengths & bit(id)) ? _var_length[id] : -1;
}

// From the wasm stack to the local that has it.
void WasmCompiler::set_length(int id) {
  int& local = _var_length[id];
  if (local == 0) local = new_local(I);
  if (is_used(local)) {
    // On the expression stack is the length of an earlier array.
    int copy = new_local(I);
    get(local);
    set(copy);
    for (int i = 0; i < _stack.length(); i++) {
      if (_stack[i].kind == Value::local && _stack[i].index == local) _stack[i].index = copy;
    }
  }
  set(local);
}

// Of an array that is not null: a wasm local.
int WasmCompiler::array_length(const Value& v) {
  int length = known_length(v);
  if (length >= 0) return length;
  int id = array_variable(v);
  use(v);
  access(op_i32_load, arrayOopDesc::length_offset_in_bytes());
  // What is found out in an inlined method may be so on one path only.
  if (id < 0 || _inline_depth > 0) {
    int local = temp(I);
    set(local);
    return local;
  }
  if (!(_lengths_killed & bit(id))) _lengths_use |= bit(id);
  set_length(id);
  _lengths |= bit(id);
  return _var_length[id];
}

// Before a loop that needs them. Its variable may be null, or if a cast comes
// first no array at all; then nothing will use what this reads.
void WasmCompiler::load_lengths(Vars vars) {
  for (int id = 0; vars != 0; id++, vars >>= 1) {
    if (!(vars & 1)) continue;
    int object = _var_local[id];
    if (!(_available & bit(id))) {
      object = temp(A);
      get(0);
      access(op_i32_load, local_offset(_var_slot[id], A));
      set(object);
    }
    get(object);
    access(op_i32_load, arrayOopDesc::length_offset_in_bytes());
    i32(0);
    get(object);
    op(op_select);
    set_length(id);
  }
}

void WasmCompiler::load_local(int slot, int type) {
  if (_inline_depth > 0) return push_value((*_inline_locals)[slot]);
  int id = variable(slot, type);
  bool non_null = type == A && ((_non_null & bit(id)) != 0 || (slot == 0 && _this_is_constant));
  if (bit(id) == 0) {
    get(0);
    access(load_op[type], local_offset(slot, type));
    push(type, non_null);
    return;
  }
  if (!(_available & bit(id))) {
    if (!(_killed & bit(id))) _gen_use |= bit(id);
    // The local may still hold an older value that is on the stack.
    int local = _var_local[id];
    if (is_used(local)) {
      get(0);
      access(load_op[type], local_offset(slot, type));
      push(type, non_null);
      return;
    }
    load_variables(bit(id));
    _available |= bit(id);
  }
  push_local(type, _var_local[id], non_null);
}

void WasmCompiler::store_local(int slot, int type) {
  if (_inline_depth > 0) {
    Value v = pop();
    if (v.kind != Value::constant) {
      // Not where another value of the expression stack may go.
      use(v);
      v.kind = Value::local;
      v.index = inline_local(type);
      set(v.index);
    }
    (*_inline_locals)[slot] = v;
    return;
  }
  int id = variable(slot, type);
  int local = _var_local[id];
  Value v = pop();
  // Values that were loaded from it stay as they were.
  if (is_used(local)) {
    int copy = new_local(type);
    get(local);
    set(copy);
    for (int i = 0; i < _stack.length(); i++) {
      if (_stack[i].kind == Value::local && _stack[i].index == local) _stack[i].index = copy;
    }
  }
  use(v);
  set(local);
  forget(slot);
  if (slots(type) == 2) forget(slot + 1);
  _available |= bit(id);
  _dirty |= bit(id);
  if (bit(id) == 0) {
    get(0);
    get(local);
    access(store_op[type], local_offset(slot, type));
  }
  if (v.non_null) _non_null |= bit(id);
}

void WasmCompiler::increment(int slot, int by) {
  load_local(slot, I);
  pop_use();
  i32(by);
  op(op_i32_add);
  push(I);
  store_local(slot, I);
}

// ---- leaving ----

void WasmCompiler::leave(int bci, bool count) {
  if (_inline_depth > 0) return slow(op_br);
  write_state(bci, false);
  if (count) {
    i32(&_entry->exits);
    i32(&_entry->exits);
    access(op_i32_load, 0);
    i32(1);
    op(op_i32_add);
    access(op_i32_store, 0);
  }
  i32(WasmJit::resume);
  op(op_return);
}

void WasmCompiler::null_check(int depth) {
  Value& v = peek(depth);
  if (v.non_null) return;
  use(v);
  op(op_i32_eqz);
  leave_if();
  is_not_null(depth);
}

void WasmCompiler::is_not_null(int depth) {
  Value& v = peek(depth);
  v.non_null = true;
  if (_inline_depth > 0) {
    // Only for the method: its caller may have passed null.
    for (int i = 0; v.kind == Value::local && i < _inline_locals->length(); i++) {
      Value& l = (*_inline_locals)[i];
      if (l.type == A && l.kind == Value::local && l.index == v.index) l.non_null = true;
    }
    return;
  }
  if (v.kind != Value::local) return;
  for (int i = 0; i < _stack.length(); i++) {
    if (_stack[i].kind == Value::local && _stack[i].index == v.index) _stack[i].non_null = true;
  }
  for (int id = 0; id < _var_local.length() && id < max_tracked; id++) {
    if (_var_local[id] == v.index && (_available & bit(id))) _non_null |= bit(id);
  }
}

// ---- control flow ---------------------------------------------------------

// Whether the interpreter has to execute this bytecode: because it is rare,
// or because the interpreter has not resolved what it refers to yet.
bool WasmCompiler::must_exit(int bci) {
  Bytecodes::Code c = code(bci);
  switch (c) {
    case Bytecodes::_athrow:
    case Bytecodes::_multianewarray:
    case Bytecodes::_jsr:
    case Bytecodes::_jsr_w:
    case Bytecodes::_ret:
      return true;
    case Bytecodes::_ldc:
    case Bytecodes::_ldc_w:
    case Bytecodes::_ldc2_w: {
      if (raw(bci) == Bytecodes::_fast_aldc || raw(bci) == Bytecodes::_fast_aldc_w) {
        int index = raw(bci) == Bytecodes::_fast_aldc ? *at(bci + 1) : Bytes::get_native_u2(at(bci + 1));
        return _pool->resolved_reference_at(index) == nullptr;
      }
      constantTag tag = _pool->tag_at(c == Bytecodes::_ldc ? *at(bci + 1) : u2_at(bci + 1));
      return !(tag.is_int() || tag.is_float() || tag.is_long() || tag.is_double() || tag.is_klass());
    }
    case Bytecodes::_getstatic:
    case Bytecodes::_putstatic:
    case Bytecodes::_getfield:
    case Bytecodes::_putfield: {
      ResolvedFieldEntry* entry = _cache->resolved_field_entry_at(cache_index(bci));
      if (!entry->is_resolved(c)) return true;
      return (c == Bytecodes::_getstatic || c == Bytecodes::_putstatic) && !entry->field_holder()->is_initialized();
    }
    case Bytecodes::_invokevirtual:
    case Bytecodes::_invokespecial:
    case Bytecodes::_invokestatic:
    case Bytecodes::_invokeinterface: {
      ResolvedMethodEntry* entry = _cache->resolved_method_entry_at(cache_index(bci));
      if (raw(bci) == Bytecodes::_invokehandle) return !entry->is_resolved(Bytecodes::_invokehandle);
      if (!entry->is_resolved(c)) return true;
      return c == Bytecodes::_invokestatic && !entry->method()->method_holder()->is_initialized();
    }
    case Bytecodes::_invokedynamic:
      return !_cache->resolved_indy_entry_at(Bytes::get_native_u4(at(bci + 1)))->is_resolved();
    case Bytecodes::_new:
    case Bytecodes::_anewarray:
    case Bytecodes::_checkcast:
    case Bytecodes::_instanceof: {
      int index = u2_at(bci + 1);
      if (!_pool->tag_at(index).is_klass()) return true;
      return c == Bytecodes::_new && !InstanceKlass::cast(_pool->resolved_klass_at(index))->is_initialized();
    }
    default:
      return false;
  }
}

static bool is_return(Bytecodes::Code c) { return c >= Bytecodes::_ireturn && c <= Bytecodes::_return; }
static bool is_switch(Bytecodes::Code c) { return c == Bytecodes::_tableswitch || c == Bytecodes::_lookupswitch; }
static bool is_goto(Bytecodes::Code c) { return c == Bytecodes::_goto || c == Bytecodes::_goto_w; }
static bool is_if(Bytecodes::Code c) {
  return (c >= Bytecodes::_ifeq && c <= Bytecodes::_if_acmpne) || c == Bytecodes::_ifnull || c == Bytecodes::_ifnonnull;
}

bool WasmCompiler::find_blocks() {
  _own_raw.fill(_size, 0);
  _raw = _own_raw.data();
  _leader.fill(_size + 1, 0);
  _exit.fill(_size, 0);
  _block_at.fill(_size + 1, -1);
  for (int bci = 0; bci < _size; ) {
    _raw[bci] = *(volatile byte_t*) at(bci);
    if (raw(bci) == Bytecodes::_breakpoint) return fail("breakpoint");
    int length = length_at(bci);
    if (length <= 0) return fail("bad bytecode");
    bci += length;
  }
  _leader[_entry->bci] = 1;
  for (int bci = 0; bci < _size; ) {
    int next = bci + length_at(bci);
    Bytecodes::Code c = code(bci);
    _exit[bci] = must_exit(bci);
    // A store to slot 0 is rare enough to be the end of `this` for good.
    int slot = -1;
    if (c == Bytecodes::_istore || c == Bytecodes::_fstore || c == Bytecodes::_astore ||
        c == Bytecodes::_lstore || c == Bytecodes::_dstore) slot = *at(bci + 1);
    if (c == Bytecodes::_wide) slot = u2_at(bci + 2);
    if (slot == 0 || c == Bytecodes::_istore_0 || c == Bytecodes::_lstore_0 || c == Bytecodes::_fstore_0 ||
        c == Bytecodes::_dstore_0 || c == Bytecodes::_astore_0) _this_is_constant = false;
    bool ends = true;
    if (is_if(c)) _leader[bci + s2(bci + 1)] = 1;
    else if (c == Bytecodes::_goto) _leader[bci + s2(bci + 1)] = 1;
    else if (c == Bytecodes::_goto_w) _leader[bci + s4(bci + 1)] = 1;
    else if (is_switch(c)) {
      int p = bci + 1 + (3 - (bci & 3));  // aligned from the start of the code
      _leader[bci + s4(p)] = 1;
      if (c == Bytecodes::_tableswitch) {
        int count = s4(p + 8) - s4(p + 4) + 1;
        for (int i = 0; i < count; i++) _leader[bci + s4(p + 12 + 4 * i)] = 1;
      } else {
        int count = s4(p + 4);
        for (int i = 0; i < count; i++) _leader[bci + s4(p + 12 + 8 * i)] = 1;
      }
    }
    else ends = is_return(c) || _exit[bci];
    if (ends) _leader[next] = 1;
    bci = next;
  }
  for (int bci = 0; bci < _size; bci++) _block_count += _leader[bci];
  if (_block_count > max_blocks) return fail("too many blocks");
  _blocks = (Block*) os::malloc(_block_count * sizeof(Block), mtCompiler);
  if (_blocks == nullptr) return fail("out of memory");
  for (int i = 0; i < _block_count; i++) ::new (&_blocks[i]) Block();
  int b = -1;
  for (int bci = 0; bci < _size; bci++) {
    if (!_leader[bci]) continue;
    if (b >= 0) _blocks[b].end = bci;
    _blocks[++b].start = bci;
    _block_at[bci] = b;
  }
  if (b >= 0) _blocks[b].end = _size;
  for (int i = 0; i < _block_count; i++) find_successors(i);
  return true;
}

void WasmCompiler::add_successor(int b, int bci) {
  int to = _block_at[bci];
  Block& block = _blocks[b];
  for (int i = 0; i < block.successors.length(); i++) {
    if (block.successors[i] == to) return;
  }
  block.successors.add(to);
}

void WasmCompiler::find_successors(int b) {
  int bci = _blocks[b].start;
  while (true) {
    Bytecodes::Code c = code(bci);
    int next = bci + length_at(bci);
    if (_exit[bci] || is_return(c)) return;
    if (is_goto(c)) return add_successor(b, bci + (c == Bytecodes::_goto ? s2(bci + 1) : s4(bci + 1)));
    if (is_if(c)) {
      add_successor(b, bci + s2(bci + 1));
      return add_successor(b, next);
    }
    if (is_switch(c)) {
      int p = bci + 1 + (3 - (bci & 3));
      if (c == Bytecodes::_tableswitch) {
        int count = s4(p + 8) - s4(p + 4) + 1;
        for (int i = 0; i < count; i++) add_successor(b, bci + s4(p + 12 + 4 * i));
      } else {
        int count = s4(p + 4);
        for (int i = 0; i < count; i++) add_successor(b, bci + s4(p + 12 + 8 * i));
      }
      return add_successor(b, bci + s4(p));
    }
    if (next >= _blocks[b].end) {
      if (next < _size) add_successor(b, next);
      return;
    }
    bci = next;
  }
}

int WasmCompiler::intersect(int a, int b) {
  while (a != b) {
    while (_blocks[a].order > _blocks[b].order) a = _blocks[a].dominator;
    while (_blocks[b].order > _blocks[a].order) b = _blocks[b].dominator;
  }
  return a;
}

bool WasmCompiler::dominates(int a, int b) {
  while (_blocks[b].order > _blocks[a].order) b = _blocks[b].dominator;
  return a == b;
}

bool WasmCompiler::order_blocks() {
  int root = _block_at[_entry->bci];
  List<int> path, position, post;
  List<byte_t> seen;
  seen.fill(_block_count, 0);
  path.add(root);
  position.add(0);
  seen[root] = 1;
  while (path.length() > 0) {
    int b = path.last();
    if (position.last() < _blocks[b].successors.length()) {
      int s = _blocks[b].successors[position.last()++];
      if (!seen[s]) {
        seen[s] = 1;
        path.add(s);
        position.add(0);
      }
    } else {
      post.add(b);
      path.truncate(path.length() - 1);
      position.truncate(position.length() - 1);
    }
  }
  for (int i = post.length() - 1; i >= 0; i--) {
    _blocks[post[i]].order = _order.length();
    _order.add(post[i]);
  }
  // Dominators: Cooper, Harvey and Kennedy, "A Simple, Fast Dominance
  // Algorithm".
  _blocks[root].dominator = root;
  for (bool changed = true; changed; ) {
    changed = false;
    for (int i = 0; i < _order.length(); i++) {
      int b = _order[i];
      if (_blocks[b].dominator < 0) continue;
      for (int j = 0; j < _blocks[b].successors.length(); j++) {
        int s = _blocks[b].successors[j];
        if (s == root) continue;
        int d = _blocks[s].dominator < 0 ? b : intersect(b, _blocks[s].dominator);
        if (d != _blocks[s].dominator) {
          _blocks[s].dominator = d;
          changed = true;
        }
      }
    }
  }
  for (int i = 0; i < _order.length(); i++) {
    int b = _order[i];
    Block& block = _blocks[b];
    bool from_switch = false;
    for (int bci = block.start; bci < block.end; bci += length_at(bci)) from_switch = is_switch(code(bci));
    for (int j = 0; j < block.successors.length(); j++) {
      int s = block.successors[j];
      if (is_back(b, s)) {
        if (!dominates(s, b)) return fail("irreducible");
        _blocks[s].is_loop = true;
      } else {
        _blocks[s].forward++;
        if (from_switch || _blocks[s].forward > 1) _blocks[s].needs_label = true;
      }
    }
  }
  return true;
}

// Which variables are in their wasm locals at the start of each block.
void WasmCompiler::solve(Flow Block::* flow) {
  // Backward: those whose value in the frame will be loaded.
  for (bool changed = true; changed; ) {
    changed = false;
    for (int i = _order.length() - 1; i >= 0; i--) {
      Flow& b = _blocks[_order[i]].*flow;
      List<int>& successors = _blocks[_order[i]].successors;
      Vars live = 0;
      for (int j = 0; j < successors.length(); j++) live |= (_blocks[successors[j]].*flow).live;
      live = b.use | (live & ~b.kill & ~b.gen);
      if (live != b.live) {
        b.live = live;
        changed = true;
      }
    }
  }
  // Forward: those that each way there has loaded or stored. The way into a
  // loop loads what the loop will.
  for (int i = 0; i < _order.length(); i++) (_blocks[_order[i]].*flow).in = ~(Vars) 0;
  for (bool changed = true; changed; ) {
    changed = false;
    for (int i = 0; i < _order.length(); i++) {
      Flow& b = _blocks[_order[i]].*flow;
      if (i == 0) {
        if (b.in & ~b.live) {
          b.in &= b.live;
          changed = true;
        }
      }
      List<int>& successors = _blocks[_order[i]].successors;
      Vars out = (b.in & ~b.kill) | b.gen;
      b.out = out;
      for (int j = 0; j < successors.length(); j++) {
        Flow& s = _blocks[successors[j]].*flow;
        Vars in = out;
        if (_blocks[successors[j]].is_loop && !is_back(_order[i], successors[j])) in |= s.live;
        in &= s.in;
        if (in != s.in) {
          s.in = in;
          changed = true;
        }
      }
    }
  }
}

// Which of them may be newer than the frame. One that is not is just written
// once more than it has to be.
void WasmCompiler::solve_dirty() {
  for (bool changed = true; changed; ) {
    changed = false;
    for (int i = 0; i < _order.length(); i++) {
      Block& b = _blocks[_order[i]];
      Vars out = (b.dirty & ~b.cleaned) | b.written;
      for (int j = 0; j < b.successors.length(); j++) {
        Block& s = _blocks[b.successors[j]];
        Vars dirty = s.dirty | (out & s.vars.in);
        if (dirty != s.dirty) {
          s.dirty = dirty;
          changed = true;
        }
      }
    }
  }
}

void WasmCompiler::solve() {
  solve(&Block::vars);
  solve(&Block::lengths);
  solve_dirty();
}

// ---- blocks ----

void WasmCompiler::start_block(int b) {
  _block = &_blocks[b];
  _stack.clear();
  _depth = 0;
  for (int i = 0; i < _block->stack.length(); i++) {
    Value v = _block->stack[i];
    int& own = _stack_local[v.position * type_count + v.type];
    if (own == 0) own = new_local(v.type);
    push_local(v.type, own, false);
  }
  _available = _block->vars.in;
  _lengths = _block->lengths.in;
  _dirty = _block->dirty;
  _killed = _gen_use = _non_null = _cleaned = _lengths_killed = _lengths_use = 0;
  _ended = false;
}

void WasmCompiler::emit_block(int b) {
  Block& block = _blocks[b];
  for (_bci = block.start; _bci < block.end && !_ended && _failure == nullptr; _bci = _next) {
    _next = _bci + length_at(_bci);
    for (int i = 0; i < type_count; i++) _temps_used[i] = 0;
    Bytecodes::Code c = code(_bci);
    if (_exit[_bci]) {
      leave(_bci, c != Bytecodes::_athrow);
      _ended = true;
    } else if (is_goto(c) || is_if(c) || is_switch(c)) {
      return;  // emit_end_of_block has these
    } else {
      instruction();
    }
  }
}

// The types that a block leaves on the stack, for those after it.
void WasmCompiler::finish_block(int b) {
  Block& block = _blocks[b];
  block.vars.gen = _available;
  block.vars.kill = _killed;
  block.vars.use = _gen_use;
  block.lengths.gen = _lengths;
  block.lengths.kill = _lengths_killed;
  block.lengths.use = _lengths_use;
  block.written = _dirty;
  block.cleaned = _cleaned;
  if (_ended) return;
  // What the branch at the end takes.
  if (_bci < block.end) {
    Bytecodes::Code c = code(_bci);
    if (is_if(c)) {
      pop();
      if (c >= Bytecodes::_if_icmpeq && c <= Bytecodes::_if_acmpne) pop();
    } else if (is_switch(c)) {
      pop();
    }
  }
  for (int i = 0; i < block.successors.length(); i++) {
    Block& s = _blocks[block.successors[i]];
    if (s.has_stack) continue;
    s.has_stack = true;
    for (int j = 0; j < _stack.length(); j++) s.stack.add(_stack[j]);
  }
}

// From WebAssembly's structured control flow back to front: a block's code,
// then, each behind a label, the blocks it dominates that are reached in
// more than one way. The others are written where the branch to them is.
// See Ramsey, "Beyond Relooper" (2022).
void WasmCompiler::emit_tree(int b) {
  Block& block = _blocks[b];
  if (block.is_loop) {
    op(op_loop);
    op(0x40);
    _labels.add(~b);
  }
  List<int> merges;  // in order
  for (int i = block.order + 1; i < _order.length(); i++) {
    Block& other = _blocks[_order[i]];
    if (other.dominator == b && other.needs_label) merges.add(_order[i]);
  }
  emit_within(b, merges, merges.length() - 1);
  if (block.is_loop) {
    op(op_unreachable);
    end();
  }
}

void WasmCompiler::emit_within(int b, List<int>& merges, int i) {
  if (_failure != nullptr) return;
  if (i < 0) {
    start_block(b);
    emit_block(b);
    if (!_ended) emit_end_of_block(b);
    return;
  }
  op(op_block);
  op(0x40);
  _labels.add(merges[i]);
  emit_within(b, merges, i - 1);
  op(op_unreachable);
  end();
  emit_tree(merges[i]);
}

void WasmCompiler::emit_poll(int target_bci) {
  get(_thread);
  access(op_i32_load, in_bytes(JavaThread::polling_word_offset()));
  i32((int) SafepointMechanism::poll_bit());
  op(op_i32_and);
  begin(op_if);
  write_state(target_bci, false);
  get(0);
  i32(_entry);
  call(help_safepoint);
  int result = temp(I);
  tee(result);
  begin(op_if);
  get(result);
  i32(1);
  op(op_i32_and);  // WasmJit::exception or resume
  op(op_return);
  end();
  reload();
  end();
}

// Goes to a block. The stack is settled, and stays so for the other branch.
void WasmCompiler::emit_edge(int from, int bci) {
  int to = _block_at[bci];
  Block& target = _blocks[to];
  write_variables(_dirty & ~target.dirty);
  _dirty &= target.dirty;
  if (is_back(from, to)) emit_poll(bci);
  // None, except on the way into a loop.
  load_variables(target.vars.in & ~_available);
  _available |= target.vars.in;
  load_lengths(target.lengths.in & ~_lengths);
  if (is_back(from, to)) return branch(op_br, ~to);
  if (target.needs_label) branch(op_br, to);
  else emit_tree(to);
}

void WasmCompiler::emit_end_of_block(int b) {
  Block& block = _blocks[b];
  if (_bci >= block.end) {
    settle();
    return emit_edge(b, block.end);
  }
  Bytecodes::Code c = code(_bci);
  if (is_goto(c)) {
    settle();
    return emit_edge(b, _bci + (c == Bytecodes::_goto ? s2(_bci + 1) : s4(_bci + 1)));
  }
  if (is_switch(c)) return emit_switch(b);
  emit_branch(b);
}

// The condition of the branch at _bci, on the wasm stack.
void WasmCompiler::condition() {
  Bytecodes::Code c = code(_bci);
  static const byte_t int_ops[] = { op_i32_eq, op_i32_ne, op_i32_lt_s, op_i32_ge_s, op_i32_gt_s, op_i32_le_s };
  if (c == Bytecodes::_ifnull || c == Bytecodes::_ifnonnull) {
    pop_use();
    op(op_i32_eqz);
    if (c == Bytecodes::_ifnonnull) op(op_i32_eqz);
  } else if (c >= Bytecodes::_if_icmpeq) {
    Value right = pop(), left = pop();
    use(left);
    use(right);
    op(c >= Bytecodes::_if_acmpeq ? int_ops[c - Bytecodes::_if_acmpeq] : int_ops[c - Bytecodes::_if_icmpeq]);
  } else {
    pop_use();
    if (c == Bytecodes::_ifeq) {
      op(op_i32_eqz);
    } else if (c == Bytecodes::_ifne) {
      op(op_i32_eqz);
      op(op_i32_eqz);
    } else {
      i32(0);
      op(int_ops[c - Bytecodes::_ifeq]);
    }
  }
}

void WasmCompiler::emit_branch(int b) {
  int taken = _bci + s2(_bci + 1), next = _next;
  condition();
  settle();
  if (taken == next) {
    op(op_drop);
    return emit_edge(b, taken);
  }
  // Both branches start from the same state.
  Vars available = _available, lengths = _lengths, dirty = _dirty;
  int depth = _depth;
  List<Value> stack;
  stack.add_all(_stack);
  begin(op_if);
  emit_edge(b, taken);
  _available = available;
  _lengths = lengths;
  _dirty = dirty;
  _depth = depth;
  _stack.clear();
  _stack.add_all(stack);
  otherwise();
  emit_edge(b, next);
  end();
}

void WasmCompiler::emit_switch(int b) {
  Bytecodes::Code c = code(_bci);
  int p = _bci + 1 + (3 - (_bci & 3));
  int otherwise_bci = _bci + s4(p);
  Block& block = _blocks[b];
  // One poll, and one load of variables, for all targets.
  bool polls = false;
  Vars wanted = 0, lengths = 0, dirty = ~(Vars) 0;
  for (int i = 0; i < block.successors.length(); i++) {
    int s = block.successors[i];
    if (is_back(b, s)) polls = true;
    wanted |= _blocks[s].vars.in;
    lengths |= _blocks[s].lengths.in;
    dirty &= _blocks[s].dirty;
  }
  if (polls) emit_poll(_bci);
  int key = temp(I);
  pop_use();
  set(key);
  settle();
  write_variables(_dirty & ~dirty);
  load_variables(wanted & ~_available);
  _available |= wanted;
  load_lengths(lengths & ~_lengths);
  List<int> keys, targets;
  if (c == Bytecodes::_tableswitch) {
    int low = s4(p + 4), high = s4(p + 8);
    for (int i = 0; i <= high - low; i++) {
      keys.add(low + i);
      targets.add(_bci + s4(p + 12 + 4 * i));
    }
  } else {
    int count = s4(p + 4);
    for (int i = 0; i < count; i++) {
      keys.add(s4(p + 8 + 8 * i));
      targets.add(_bci + s4(p + 12 + 8 * i));
    }
  }
  emit_cases(b, keys, targets, 0, keys.length(), key, otherwise_bci);
}

void WasmCompiler::emit_cases(int b, List<int>& keys, List<int>& targets, int from, int to, int key, int otherwise_bci) {
  #define LABEL(bci) (is_back(b, _block_at[bci]) ? ~_block_at[bci] : _block_at[bci])
  int count = to - from;
  int64_t span = count == 0 ? 0 : (int64_t) keys[to - 1] - keys[from] + 1;
  if (count >= 4 && span <= 3 * (int64_t) count + 8) {
    get(key);
    i32(keys[from]);
    op(op_i32_sub);
    op_index(op_br_table, (int) span);
    int next = from;
    for (int64_t i = 0; i < span; i++) {
      int bci = otherwise_bci;
      if (keys[next] == keys[from] + i) bci = targets[next++];
      _code.unsigned_leb(label_depth(LABEL(bci)));
    }
    _code.unsigned_leb(label_depth(LABEL(otherwise_bci)));
  } else if (count <= 4) {
    for (int i = from; i < to; i++) {
      get(key);
      i32(keys[i]);
      op(op_i32_eq);
      branch(op_br_if, LABEL(targets[i]));
    }
    branch(op_br, LABEL(otherwise_bci));
  } else {
    int middle = from + count / 2;
    get(key);
    i32(keys[middle]);
    op(op_i32_lt_s);
    begin(op_if);
    emit_cases(b, keys, targets, from, middle, key, otherwise_bci);
    otherwise();
    emit_cases(b, keys, targets, middle, to, key, otherwise_bci);
    end();
  }
  #undef LABEL
}

// ---- instructions ---------------------------------------------------------

void WasmCompiler::binary(int type, int o) {
  Value right = pop(), left = pop();
  use(left);
  use(right);
  op(o);
  push(type);
}

void WasmCompiler::unary(int from, int o, int to) {
  pop_use();
  op(o);
  push(to);
}

void WasmCompiler::shift(int type, int o) {
  Value count = pop(), value = pop();
  use(value);
  use(count);
  if (type == L) op(op_i64_extend_u);
  op(o);
  push(type);
}

void WasmCompiler::divide(int type, bool remainder) {
  Value& divisor = peek(0);
  bool known = divisor.kind == Value::constant && divisor.bits != 0 && divisor.bits != -1;
  int b = known ? 0 : in_local(divisor);
  if (!known) {
    get(b);
    op(type == L ? op_i64_eqz : op_i32_eqz);
    leave_if();
  }
  Value right = pop(), left = pop();
  if (known) {
    use(left);
    use(right);
    op(type == L ? (remainder ? op_i64_rem_s : op_i64_div_s) : (remainder ? op_i32_rem_s : op_i32_div_s));
  } else if (remainder) {
    use(left);
    get(b);
    op(type == L ? op_i64_rem_s : op_i32_rem_s);
  } else {
    // The smallest value divided by -1 would trap.
    get(b);
    if (type == L) i64(-1); else i32(-1);
    op(type == L ? op_i64_eq : op_i32_eq);
    begin(op_if, wasm_type[type]);
    if (type == L) i64(0); else i32(0);
    use(left);
    op(type == L ? op_i64_sub : op_i32_sub);
    otherwise();
    use(left);
    get(b);
    op(type == L ? op_i64_div_s : op_i32_div_s);
    end();
  }
  push(type);
}

// lcmp, and the others with the result for NaN.
void WasmCompiler::compare(int type, bool greater) {
  static const byte_t ops[][6] = {  // eq ne lt ge gt le
    { op_i64_eq, op_i64_ne, op_i64_lt_s, op_i64_ge_s, op_i64_gt_s, op_i64_le_s },
    { op_f32_eq, op_f32_ne, op_f32_lt, op_f32_ge, op_f32_gt, op_f32_le },
    { op_f64_eq, op_f64_ne, op_f64_lt, op_f64_ge, op_f64_gt, op_f64_le }
  };
  enum { eq, ne, lt, ge, gt, le };
  const byte_t* o = ops[type - L];
  Value right = pop(), left = pop();
  int l = in_local(left), r = in_local(right);
  #define COMPARE(x) get(l); get(r); op(o[x]);
  // greater than: 1, or for NaN with `greater`
  if (type != L && greater) { COMPARE(le); op(op_i32_eqz); } else { COMPARE(gt); }
  // less than: 1, or for NaN without
  if (type != L && !greater) { COMPARE(ge); op(op_i32_eqz); } else { COMPARE(lt); }
  #undef COMPARE
  op(op_i32_sub);
  push(I);
}

void WasmCompiler::truncate(int o, int from, int to) {
  pop_use();
  op(op_prefix);  // saturating, and 0 for NaN, as in Java
  op(o);
  push(to);
}

// ---- arrays ----

void WasmCompiler::check_index(int depth, int index) {
  int length = known_length(peek(depth));
  if (length < 0) {
    null_check(depth);
    length = array_length(peek(depth));
  }
  get(index);
  get(length);
  op(op_i32_ge_u);
  leave_if();
  is_not_null(depth);
}

void WasmCompiler::array_load(int type, int o, int shift, int offset) {
  int index = in_local(peek(0));
  int array = in_local(peek(1));
  check_index(1, index);
  pop();
  pop();
  get(array);
  get(index);
  if (shift > 0) {
    i32(shift);
    op(op_i32_shl);
  }
  op(op_i32_add);
  access(o, offset, shift);
  push(type);
}

void WasmCompiler::array_store(int type, int o, int shift, int offset) {
  int index = in_local(peek(1));
  int array = in_local(peek(2));
  check_index(2, index);
  Value value = pop();
  pop();
  pop();
  get(array);
  get(index);
  if (shift > 0) {
    i32(shift);
    op(op_i32_shl);
  }
  op(op_i32_add);
  use(value);
  if (o == op_i32_store8 && !(value.kind == Value::constant && (value.bits & ~1) == 0)) {
    // A boolean array takes the lowest bit only.
    i32(1);
    i32(-1);
    get(array);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    i32(Universe::boolArrayKlass());
    op(op_i32_eq);
    op(op_select);
    op(op_i32_and);
  }
  access(o, offset, shift);
}

void WasmCompiler::card_mark(int address_local, int offset) {
  CardTable* table = CardTableBarrierSet::barrier_set()->card_table();
  get(address_local);
  if (offset != 0) {
    i32(offset);
    op(op_i32_add);
  }
  i32((int) CardTable::card_shift());
  op(op_i32_shr_u);
  i32((void*) table->byte_map_base());
  op(op_i32_add);
  i32(CardTable::dirty_card_val());
  access(op_i32_store8, 0, 0);
}

void WasmCompiler::object_store() {
  int value = in_local(peek(0));
  int index = in_local(peek(1));
  int array = in_local(peek(2));
  check_index(2, index);
  if (!(peek(0).kind == Value::constant)) {
    int element = temp(I), klass = temp(I);
    begin(op_block);
    get(value);
    op(op_i32_eqz);
    op_index(op_br_if, 0);
    get(array);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    access(op_i32_load, in_bytes(ObjArrayKlass::element_klass_offset()));
    tee(element);
    get(value);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    tee(klass);
    op(op_i32_eq);
    op_index(op_br_if, 0);
    get(klass);
    get(element);
    access(op_i32_load, in_bytes(Klass::super_check_offset_offset()));
    op(op_i32_add);
    access(op_i32_load, 0);
    get(element);
    op(op_i32_eq);
    op_index(op_br_if, 0);
    get(klass);
    get(element);
    call(help_is_subtype);
    op_index(op_br_if, 0);
    leave(_bci);
    end();
  }
  pop();
  pop();
  pop();
  int address = temp(I);
  get(array);
  get(index);
  i32(2);
  op(op_i32_shl);
  op(op_i32_add);
  tee(address);
  get(value);
  access(op_i32_store, objArrayOopDesc::base_offset_in_bytes());
  card_mark(address, objArrayOopDesc::base_offset_in_bytes());
}

// ---- fields ----

void WasmCompiler::field(bool is_static, bool is_put) {
  ResolvedFieldEntry* entry = _cache->resolved_field_entry_at(cache_index(_bci));
  int tos = entry->tos_state();
  int offset = entry->field_offset();
  bool is_volatile = entry->is_volatile();
  if (!is_static) null_check(is_put ? 1 : 0);
  Value value = {};
  if (is_put) value = pop();
  int object;
  if (is_static) {
    object = temp(A);
    i32(entry->field_holder());
    access(op_i32_load, in_bytes(Klass::java_mirror_offset()));
    access(op_i32_load, 0);
    set(object);
  } else {
    object = in_local(pop());
  }
  memory_access(tos, is_volatile, is_put, object, offset, value);
}

// Reads a value, or writes one, at an offset from a local.
void WasmCompiler::memory_access(int tos, bool is_volatile, bool is_put, int object, int offset, const Value& value) {
  int type = type_of(tos);
  static const byte_t loads[]  = { op_i32_load8_s, op_i32_load8_s, op_i32_load16_u, op_i32_load16_s, op_i32_load,
                                   op_i64_load, op_f32_load, op_f64_load, op_i32_load };
  static const byte_t stores[] = { op_i32_store8, op_i32_store8, op_i32_store16, op_i32_store16, op_i32_store,
                                   op_i64_store, op_f32_store, op_f64_store, op_i32_store };
  static const byte_t aligns[] = { 0, 0, 1, 1, 2, 3, 2, 3, 2 };
  int align = aligns[tos];
  if (!is_put) {
    get(object);
    if (!is_volatile) {
      access(loads[tos], offset, align);
    } else if (type == L || type == D) {
      atomic(0x11, offset, 3);
      if (type == D) op(op_f64_from_bits);
    } else {
      atomic(align == 0 ? 0x12 : align == 1 ? 0x13 : 0x10, offset, align);
      if (align == 0) op(op_i32_extend8);
      if (tos == stos) op(op_i32_extend16);
      if (type == F) op(op_f32_from_bits);
    }
    push(type);
    return;
  }
  get(object);
  use(value);
  if (tos == ztos) {
    i32(1);
    op(op_i32_and);
  }
  if (!is_volatile) {
    access(stores[tos], offset, align);
  } else if (type == L || type == D) {
    if (type == D) op(op_i64_from_f64);
    atomic(0x18, offset, 3);
  } else {
    if (type == F) op(op_i32_from_f32);
    atomic(align == 0 ? 0x19 : align == 1 ? 0x1a : 0x17, offset, align);
  }
  if (type == A) card_mark(object, offset);
}

// ---- calls ----

void WasmCompiler::after_call(int parameters, int tos) {
  while (parameters > 0) parameters -= slots(pop().type);
  after_safepoint();
  if (tos != vtos) push_memory(type_of(tos));
}

// Unsafe's native methods that access memory. The address is that of an object
// and an offset, or of no object and the whole address.
bool WasmCompiler::inline_unsafe(Method* callee) {
  if (_inline_depth > 0) return false;  // see slow()
  int tos;
  bool is_put = false, is_volatile = false, is_exchange = false;
  switch (callee->intrinsic_id()) {
    #define ACCESS(name, state)                                                                \
      case vmIntrinsics::_get##name:         tos = state; break;                               \
      case vmIntrinsics::_put##name:         tos = state; is_put = true; break;                \
      case vmIntrinsics::_get##name##Volatile: tos = state; is_volatile = true; break;         \
      case vmIntrinsics::_put##name##Volatile: tos = state; is_volatile = is_put = true; break;
    ACCESS(Boolean, ztos)
    ACCESS(Byte, btos)
    ACCESS(Char, ctos)
    ACCESS(Short, stos)
    ACCESS(Int, itos)
    ACCESS(Long, ltos)
    ACCESS(Float, ftos)
    ACCESS(Double, dtos)
    ACCESS(Reference, atos)
    #undef ACCESS
    case vmIntrinsics::_compareAndSetInt:       tos = itos; is_exchange = true; break;
    case vmIntrinsics::_compareAndSetLong:      tos = ltos; is_exchange = true; break;
    case vmIntrinsics::_compareAndSetReference: tos = atos; is_exchange = true; break;
    case vmIntrinsics::_loadFence:
    case vmIntrinsics::_storeFence:
    case vmIntrinsics::_fullFence:
      pop();
      op(op_atomic);
      op(0x03);
      op(0);
      return true;
    default:
      return false;
  }
  // This would have to make the byte 0 or 1.
  if (tos == ztos && !is_put) return false;
  int type = type_of(tos);
  Value value = {}, expected = {};
  if (is_put || is_exchange) value = pop();
  if (is_exchange) expected = pop();
  Value offset = pop();
  Value object = pop();
  pop();
  int address = temp(I);
  use(object);
  use(offset);
  op(op_i32_wrap);
  op(op_i32_add);
  set(address);
  if (!is_exchange) {
    memory_access(tos, is_volatile, is_put, address, 0, value);
    return true;
  }
  int succeeded = temp(I), before = temp(type), old = temp(type);
  use(expected);
  set(before);
  get(address);
  get(before);
  use(value);
  atomic(type == L ? 0x49 : 0x48, 0, type == L ? 3 : 2);
  tee(old);
  get(before);
  op(type == L ? op_i64_eq : op_i32_eq);
  set(succeeded);
  if (type == A) card_mark(address, 0);
  get(succeeded);
  push(I);
  return true;
}

bool WasmCompiler::inline_arraycopy() {
  Method* callee = _cache->resolved_method_entry_at(cache_index(_bci))->method();
  if (_inline_depth == 0) begin(op_block);
  for (int i = 4; i >= 0; i--) use(peek(i));
  call(help_arraycopy);
  if (_inline_depth > 0) {
    op(op_i32_eqz);
    slow(op_br_if);
    _stored = true;
  } else {
    op_index(op_br_if, 0);
    write_state(_bci, false);
    call_target(callee, 5, -1);
    reload();
    end();
  }
  for (int i = 0; i < 5; i++) pop();
  return true;
}

// What is not worth a call. Null checks are done.
bool WasmCompiler::inline_call(Method* callee, int parameters) {
  switch (callee->intrinsic_id()) {
    case vmIntrinsics::_dsqrt:
    case vmIntrinsics::_dsqrt_strict: unary(D, op_f64_sqrt, D); return true;
    case vmIntrinsics::_dabs:         unary(D, op_f64_abs, D); return true;
    case vmIntrinsics::_floatToRawIntBits:   unary(F, op_i32_from_f32, I); return true;
    case vmIntrinsics::_intBitsToFloat:      unary(I, op_f32_from_bits, F); return true;
    case vmIntrinsics::_doubleToRawLongBits: unary(D, op_i64_from_f64, L); return true;
    case vmIntrinsics::_longBitsToDouble:    unary(L, op_f64_from_bits, D); return true;
    case vmIntrinsics::_getClass:
      pop_use();
      access(op_i32_load, oopDesc::klass_offset_in_bytes());
      access(op_i32_load, in_bytes(Klass::java_mirror_offset()));
      access(op_i32_load, 0);
      push(A, true);
      return true;
    case vmIntrinsics::_currentThread:
      get(_thread);
      access(op_i32_load, in_bytes(JavaThread::vthread_offset()));
      access(op_i32_load, 0);
      push(A, true);
      return true;
    default: break;
  }
  if (callee->intrinsic_id() == vmIntrinsics::_arraycopy) return inline_arraycopy();
  if (callee->is_native() && inline_unsafe(callee)) return true;
  if (callee->is_native() || callee->is_abstract() || callee->is_synchronized()) return false;
  address code = callee->code_base();
  if (callee->is_object_initializer() && callee->method_holder()->super() == nullptr) {
    // Object's constructor registers objects that have a finalizer.
    use(peek(0));
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    access(op_i32_load8_u, in_bytes(Klass::misc_flags_offset()), 0);
    i32(KlassFlags::_misc_has_finalizer);
    op(op_i32_and);
    leave_if();
    pop();
    return true;
  }
  if (callee->code_size() == 1 && *code == Bytecodes::_return) {
    while (parameters > 0) parameters -= slots(pop().type);
    return true;
  }
  // return this.field
  if (!callee->is_static() && parameters == 1 && callee->code_size() == 5) {
    Bytecodes::Code first = Bytecodes::java_code((Bytecodes::Code) code[0]);
    Bytecodes::Code second = Bytecodes::java_code((Bytecodes::Code) code[1]);
    Bytecodes::Code third = (Bytecodes::Code) code[4];
    if (first == Bytecodes::_aload_0 && second == Bytecodes::_getfield && is_return(third) &&
        third != Bytecodes::_return) {
      ResolvedFieldEntry* entry =
        callee->constants()->cache()->resolved_field_entry_at(Bytes::get_native_u2(code + 2));
      int tos = entry->tos_state();
      if (!entry->is_resolved(Bytecodes::_getfield) || entry->is_volatile()) return false;
      if (as_TosState(callee->result_type()) != tos) return false;
      static const byte_t loads[] = { op_i32_load8_s, op_i32_load8_s, op_i32_load16_u, op_i32_load16_s, op_i32_load,
                                      op_i64_load, op_f32_load, op_f64_load, op_i32_load };
      pop_use();
      access(loads[tos], entry->field_offset(), 0);
      push(type_of(tos));
      return true;
    }
  }
  return false;
}

void WasmCompiler::invoke() {
  Bytecodes::Code c = code(_bci);
  if (c == Bytecodes::_invokedynamic || raw(_bci) == Bytecodes::_invokehandle) {
    bool dynamic = c == Bytecodes::_invokedynamic;
    int index = dynamic ? Bytes::get_native_u4(at(_bci + 1)) : cache_index(_bci);
    int parameters, tos;
    if (dynamic) {
      ResolvedIndyEntry* entry = _cache->resolved_indy_entry_at(index);
      parameters = entry->num_parameters() - (entry->has_appendix() ? 1 : 0);
      tos = as_TosState(entry->method()->result_type());
    } else {
      ResolvedMethodEntry* entry = _cache->resolved_method_entry_at(index);
      parameters = entry->number_of_parameters() - (entry->has_appendix() ? 1 : 0);
      tos = as_TosState(entry->method()->result_type());
    }
    write_state(_bci, true);
    int result = temp(I);
    get(0);
    i32(index);
    call(dynamic ? help_call_dynamic : help_call_handle);
    tee(result);
    i32(0);
    op(op_i32_ge_s);
    begin(op_if);
    get(result);
    op(op_return);
    end();
    // The adapter's result may be wider than the call's.
    after_call(parameters, tos);
    return;
  }
  int index = cache_index(_bci);
  ResolvedMethodEntry* entry = _cache->resolved_method_entry_at(index);
  int parameters = entry->number_of_parameters();
  int tos = entry->tos_state();
  if (c != Bytecodes::_invokestatic) {
    int above = parameters - 1, receiver = 0;
    while (above > 0) above -= slots(peek(receiver++).type);
    null_check(receiver);
  }
  Method* callee = nullptr;
  if (c == Bytecodes::_invokestatic || c == Bytecodes::_invokespecial ||
      (c == Bytecodes::_invokevirtual && entry->is_vfinal())) {
    callee = entry->method();
    if (inline_call(callee, parameters)) return;
  }
  int vtable_index = -1;
  Klass* klass = nullptr;
  Method* likely = callee;
  if (callee == nullptr) {
    klass = seen_class(entry);
    likely = klass == nullptr ? nullptr : seen_target(entry, klass);
    if (c == Bytecodes::_invokevirtual) {
      vtable_index = entry->table_index();
      if (likely == nullptr) likely = declared_target(vtable_index);
      klass = nullptr;  // the vtable tells
    }
  }
  if (WasmJITInline && inline_small(likely, parameters, tos, vtable_index, klass)) return;
  write_state(_bci, true);
  call_target(callee, parameters, vtable_index);
  after_call(parameters, tos);
}

// The ordinary call, with the frame written. It is an interface's if there is
// neither a method nor an index.
void WasmCompiler::call_target(Method* callee, int parameters, int vtable_index) {
  Value receiver = { A, Value::memory, true, true, 0, _depth - parameters, 0 };
  if (callee != nullptr) {
    get(0);
    call_method(callee);
  } else if (vtable_index >= 0 && has_fast_entry(_method, _entry->bci) &&
             _method->has_vtable_index() && _method->vtable_index() == vtable_index) {
    // Likely a recursion.
    int target = temp(I);
    load_target(receiver, vtable_index);
    tee(target);
    i32(_method);
    op(op_i32_eq);
    begin(op_if, wasm_type[I]);
    get(0);
    call_method(_method);
    otherwise();
    get(0);
    get(target);
    call_method(nullptr);
    end();
  } else if (vtable_index >= 0) {
    get(0);
    load_target(receiver, vtable_index);
    call_method(nullptr);
  } else {
    WasmCallCache* cache = (WasmCallCache*) os::malloc(sizeof(WasmCallCache), mtCompiler);
    if (cache == nullptr) fatal("out of memory in the wasm jit");
    cache->target = 0;
    cache->next = _entry->caches;
    _entry->caches = cache;
    int target = temp(L), found = temp(I);
    get(0);
    i32(cache);
    atomic(0x11, 0, 3);
    tee(target);
    op(op_i32_wrap);
    use(receiver);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    op(op_i32_eq);
    begin(op_if, wasm_type[I]);
    get(target);
    i64(32);
    op(op_i64_shr_u);
    op(op_i32_wrap);
    otherwise();
    get(0);
    i32(cache_index(_bci));
    i32(cache);
    call(help_find_interface);
    tee(found);
    op(op_i32_eqz);
    begin(op_if);
    i32(WasmJit::resume);
    op(op_return);
    end();
    get(found);
    end();
    call_method(nullptr);
  }
  check_exception();
}

// ---- small methods ---------------------------------------------------------

// A call becomes
//
//   block end
//     block slow
//       the method's code, with "set the result, br end" where it returns
//     end
//     the ordinary call
//   end
//
// The method's code has no frame and no safepoint. Where it meets something
// that it cannot do, or that throws an exception, it goes to the ordinary
// call, which begins again. By then it must not have changed anything; where
// it would have, the method is not inlined. Its branches only go forward, and
// what follows a branch is there once for each side.

void WasmCompiler::slow(int branch_op) {
  if (_stored) _inline_failed = true;
  branch(branch_op, slow_label);
}

bool WasmCompiler::is_small(Method* callee) {
  if (callee == nullptr || callee->is_native() || callee->is_abstract() || callee->is_synchronized() ||
      callee->has_exception_handler() || callee->has_monitors() || callee->code_size() > max_inline_size) {
    return false;
  }
  InstanceKlass* holder = callee->method_holder();
  if (!holder->is_linked() || callee->constants()->cache() == nullptr) return false;
  if (callee->is_static() && !holder->is_initialized()) return false;
  if (callee->is_object_initializer() && holder->super() == nullptr) return false;  // see inline_call
  return _depth + callee->max_stack() <= _method->max_stack() + inline_stack;
}

// What a virtual call reaches if the receiver's class does not override it.
Method* WasmCompiler::declared_target(int vtable_index) {
  ResolvedMethodEntry* entry = _cache->resolved_method_entry_at(cache_index(_bci));
  int index = _pool->uncached_klass_ref_index_at(entry->constant_pool_index());
  if (!_pool->tag_at(index).is_klass()) return nullptr;
  Klass* klass = _pool->resolved_klass_at(index);
  if (!klass->is_instance_klass() || vtable_index >= klass->vtable_length()) return nullptr;
  return klass->method_at_vtable(vtable_index);
}

void WasmCompiler::load_target(const Value& receiver, int vtable_index) {
  use(receiver);
  access(op_i32_load, oopDesc::klass_offset_in_bytes());
  access(op_i32_load, in_bytes(Klass::vtable_start_offset()) + vtable_index * vtableEntry::size_in_bytes() +
                      in_bytes(vtableEntry::method_offset()));
}

// The class of the receiver when the interpreter last was here, if code can
// rely on it.
Klass* WasmCompiler::seen_class(ResolvedMethodEntry* entry) {
  Klass* klass = entry->seen_class(WasmJit::unloads());
  if (klass == nullptr || !klass->is_instance_klass() || !lives_as_long(klass, _method)) return nullptr;
  return klass;
}

Method* WasmCompiler::seen_target(ResolvedMethodEntry* entry, Klass* klass) {
  if (entry->is_resolved(Bytecodes::_invokevirtual) && code(_bci) == Bytecodes::_invokevirtual) {
    return klass->method_at_vtable(entry->table_index());
  }
  // Object's methods, and private ones, are rare here.
  if (entry->is_forced_virtual() || entry->is_vfinal()) return nullptr;
  return interface_target(entry, klass);
}

// Gives whether the call is done. What decides if it is this method is the
// receiver's vtable, or its class; without either it always is.
bool WasmCompiler::inline_small(Method* callee, int parameters, int tos, int vtable_index, Klass* klass) {
  if (!is_small(callee) || _inline_total > max_inline_total) return false;

  // The ordinary call takes the arguments from the stack, so they stay there.
  int first = _stack.length();
  for (int n = parameters; n > 0; ) {
    Value& v = _stack[--first];
    n -= slots(v.type);
    if (v.kind != Value::memory) continue;
    int local = temp(v.type);
    use(v);
    set(local);
    v.kind = Value::local;
    v.index = local;
  }
  Value arguments[256];
  int count = _stack.length() - first, depth = _depth;
  for (int i = 0; i < count; i++) arguments[i] = _stack[first + i];
  int code_length = _code.length(), labels = _labels.length();
  int result = tos == vtos ? 0 : temp(type_of(tos));
  _inline_failed = _stored = false;
  _inline_work = 0;
  for (int i = 0; i < type_count; i++) _inline_used[i] = 0;

  begin(op_block, 0x40, slow_label + 1);
  begin(op_block, 0x40, slow_label);
  bool done = inline_method(callee, parameters, vtable_index, klass);
  _inline_total += _inline_work;
  if (done) {
    if (tos != vtos) {
      pop_use();
      set(result);
    }
    branch(op_br, slow_label + 1);
    end();
  } else {
    _code.truncate(code_length);
    _labels.truncate(labels);
  }
  // Back to before the call.
  _stack.truncate(first);
  for (int i = 0; i < count; i++) _stack.add(arguments[i]);
  _depth = depth;
  if (!done) return false;

  write_state(_bci, false);
  call_target(vtable_index < 0 && klass == nullptr ? callee : nullptr, parameters, vtable_index);
  while (parameters > 0) parameters -= slots(pop().type);
  if (tos != vtos) {
    push_memory(type_of(tos));
    pop_use();
    set(result);
  }
  reload();
  end();
  if (tos != vtos) {
    get(result);
    push(type_of(tos));
  }
  return true;
}

// The method's code, with the arguments on the stack. They make way for the
// result. False: the ordinary call has to do it.
bool WasmCompiler::inline_method(Method* callee, int parameters, int vtable_index, Klass* klass) {
  int first = _stack.length();
  for (int n = parameters; n > 0; ) n -= slots(_stack[--first].type);
  if (vtable_index >= 0) {
    load_target(_stack[first], vtable_index);
    i32(callee);
    op(op_i32_ne);
    slow(op_br_if);
  } else if (klass != nullptr) {
    use(_stack[first]);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    i32(klass);
    op(op_i32_ne);
    slow(op_br_if);
  }

  // This now is the method.
  ConstantPool* pool = _pool;
  ConstantPoolCache* cache = _cache;
  address base = _base;
  byte_t* caller_raw = _raw;
  List<Value>* caller_locals = _inline_locals;
  int bci = _bci, next = _next, returns = _returns, caller_result = _result, depth = _depth;
  bool return_stored = _return_stored;
  BasicType caller_type = _result_type;

  List<byte_t> raw;
  List<Value> locals;
  Value none = {};
  locals.fill(callee->max_locals() + 1, none);
  int slot = 0;
  for (int i = first; i < _stack.length(); i++) {
    Value v = _stack[i];
    v.in_memory = false;
    if (slot == 0 && !callee->is_static()) v.non_null = true;
    locals[slot] = v;
    slot += slots(v.type);
  }
  for (int i = 0; i < callee->code_size(); i++) raw.add(callee->code_base()[i]);
  _pool = callee->constants();
  _cache = _pool->cache();
  _base = callee->code_base();
  _raw = raw.data();
  _inline_locals = &locals;
  _result_type = callee->result_type();
  int type = type_of(as_TosState(_result_type));
  _result = _result_type == T_VOID ? 0 : inline_local(type);
  _returns = 0;
  _return_stored = false;
  _inline_depth++;
  begin(op_block, 0x40, slow_label + 1 + _inline_depth);
  inline_path(0, _stack.length());
  end();
  _inline_depth--;
  bool done = !_inline_failed && _returns > 0;
  _stack.truncate(first);
  _depth = depth - parameters;
  if (done && _result_type != T_VOID) push_local(type, _result, false);

  _stored = _return_stored;
  _pool = pool;
  _cache = cache;
  _base = base;
  _raw = caller_raw;
  _inline_locals = caller_locals;
  _bci = bci;
  _next = next;
  _returns = returns;
  _result = caller_result;
  _return_stored = return_stored;
  _result_type = caller_type;
  return done;
}

void WasmCompiler::inline_return() {
  if (_result_type != T_VOID) {
    pop_use();
    switch (_result_type) {
      case T_BOOLEAN: i32(1); op(op_i32_and); break;
      case T_BYTE:    op(op_i32_extend8); break;
      case T_SHORT:   op(op_i32_extend16); break;
      case T_CHAR:    i32(0xffff); op(op_i32_and); break;
      default: break;
    }
    set(_result);
  }
  _returns++;
  _return_stored |= _stored;
  branch(op_br, slow_label + 1 + _inline_depth);
}

// From this bytecode to all ends. The method's expression stack begins at
// `bottom` in _stack.
void WasmCompiler::inline_path(int bci, int bottom) {
  while (!_inline_failed) {
    if (++_inline_work > max_inline_work) {
      _inline_failed = true;
      return;
    }
    _bci = bci;
    _next = bci + length_at(bci);
    Bytecodes::Code c = code(bci);
    if (must_exit(bci)) return slow(op_br);
    if (is_return(c)) return raw(bci) == Bytecodes::_return_register_finalizer ? slow(op_br) : inline_return();
    if (is_goto(c) || is_if(c)) {
      int target = bci + (c == Bytecodes::_goto_w ? s4(bci + 1) : s2(bci + 1));
      if (target <= bci) return slow(op_br);
      if (is_goto(c)) {
        bci = target;
        continue;
      }
      condition();
      List<Value> stack, locals;
      for (int i = bottom; i < _stack.length(); i++) stack.add(_stack[i]);
      locals.add_all(*_inline_locals);
      int depth = _depth;
      bool stored = _stored;
      begin(op_if);
      inline_path(target, bottom);
      end();
      _stack.truncate(bottom);
      _stack.add_all(stack);
      _inline_locals->clear();
      _inline_locals->add_all(locals);
      _depth = depth;
      _stored = stored;
      bci = bci + length_at(bci);
      continue;
    }
    switch (c) {
      case Bytecodes::_invokevirtual: case Bytecodes::_invokespecial: case Bytecodes::_invokestatic:
      case Bytecodes::_invokeinterface:
        if (!inline_invoke()) return;
        break;
      case Bytecodes::_invokedynamic:
      case Bytecodes::_new: case Bytecodes::_newarray: case Bytecodes::_anewarray:
      case Bytecodes::_monitorenter: case Bytecodes::_monitorexit:
      case Bytecodes::_tableswitch: case Bytecodes::_lookupswitch: case Bytecodes::_wide:
        return slow(op_br);
      case Bytecodes::_putfield: case Bytecodes::_putstatic:
      case Bytecodes::_iastore: case Bytecodes::_lastore: case Bytecodes::_fastore: case Bytecodes::_dastore:
      case Bytecodes::_aastore: case Bytecodes::_bastore: case Bytecodes::_castore: case Bytecodes::_sastore:
        instruction();
        _stored = true;
        break;
      default:
        instruction();
    }
    bci = _next;
  }
}

// A call in a method that is being inlined. False: the path ends here.
bool WasmCompiler::inline_invoke() {
  Bytecodes::Code c = code(_bci);
  ResolvedMethodEntry* entry = _cache->resolved_method_entry_at(cache_index(_bci));
  if (raw(_bci) == Bytecodes::_invokehandle) {
    slow(op_br);
    return false;
  }
  int parameters = entry->number_of_parameters();
  if (c != Bytecodes::_invokestatic) {
    int above = parameters - 1, receiver = 0;
    while (above > 0) above -= slots(peek(receiver++).type);
    null_check(receiver);
  }
  Method* callee;
  int vtable_index = -1;
  Klass* klass = nullptr;
  if (c != Bytecodes::_invokeinterface && (c != Bytecodes::_invokevirtual || entry->is_vfinal())) {
    callee = entry->method();
    if (inline_call(callee, parameters)) return true;
  } else {
    klass = seen_class(entry);
    callee = klass == nullptr ? nullptr : seen_target(entry, klass);
    if (c == Bytecodes::_invokevirtual) {
      vtable_index = entry->table_index();
      if (callee == nullptr) callee = declared_target(vtable_index);
      klass = nullptr;
    }
  }
  if (_inline_depth == max_inline_depth || !is_small(callee)) {
    slow(op_br);
    return false;
  }
  return inline_method(callee, parameters, vtable_index, klass);
}

// ---- objects ----

void WasmCompiler::allocate() {
  int index = u2_at(_bci + 1);
  InstanceKlass* klass = InstanceKlass::cast(_pool->resolved_klass_at(index));
  int result = temp(A);
  bool fast = UseTLAB && klass->can_be_fastpath_allocated();
  if (fast) {
    int size = (int) (klass->size_helper() * HeapWordSize);
    int top = temp(I);
    get(_thread);
    access(op_i32_load, in_bytes(JavaThread::tlab_top_offset()));
    tee(result);
    i32(size);
    op(op_i32_add);
    tee(top);
    get(_thread);
    access(op_i32_load, in_bytes(JavaThread::tlab_end_offset()));
    op(op_i32_gt_u);
    begin(op_if);
  }
  write_state(_bci, false);
  get(0);
  i32(index);
  call(help_new);
  tee(result);
  op(op_i32_eqz);
  check_exception();
  if (fast) {
    int size = (int) (klass->size_helper() * HeapWordSize);
    int header = oopDesc::header_size() * HeapWordSize;
    reload();
    otherwise();
    get(_thread);
    get(result);
    i32(size);
    op(op_i32_add);
    access(op_i32_store, in_bytes(JavaThread::tlab_top_offset()));
    if (!ZeroTLAB) {
      if (size - header > 128) {
        get(result);
        i32(header);
        op(op_i32_add);
        i32(0);
        i32(size - header);
        op(op_prefix);
        op(0x0b);
        op(0);
      } else {
        int at = header;
        for (; at + 8 <= size; at += 8) {
          get(result);
          i64(0);
          access(op_i64_store, at);
        }
        if (at < size) {
          get(result);
          i32(0);
          access(op_i32_store, at);
        }
      }
    }
    get(result);
    i32((int) markWord::prototype().value());
    access(op_i32_store, oopDesc::mark_offset_in_bytes());
    get(result);
    i32(klass);
    access(op_i32_store, oopDesc::klass_offset_in_bytes());
    end();
  } else {
    reload();
  }
  get(result);
  push(A, true);
}

void WasmCompiler::allocate_array() {
  bool objects = code(_bci) == Bytecodes::_anewarray;
  BasicType element = objects ? T_OBJECT : (BasicType) *at(_bci + 1);
  Klass* klass = objects ? _pool->resolved_klass_at(u2_at(_bci + 1))->array_klass_or_null()
                         : Universe::typeArrayKlass(element);
  int result = temp(A);
  int length = in_local(peek(0));
  bool fast = UseTLAB && klass != nullptr;
  if (fast) {
    // Short ones here, as the allocator would.
    const int max_bytes = 512;
    int shift = exact_log2(type2aelembytes(element));
    int base = arrayOopDesc::base_offset_in_bytes(element), at = oopDesc::header_size() * HeapWordSize;
    int top = temp(I), p = temp(I);
    begin(op_block);
    begin(op_block);
    get(length);
    i32(max_bytes >> shift);
    op(op_i32_gt_u);
    op_index(op_br_if, 0);
    get(_thread);
    access(op_i32_load, in_bytes(JavaThread::tlab_top_offset()));
    tee(result);
    get(length);
    i32(shift);
    op(op_i32_shl);
    i32(base + MinObjAlignmentInBytesMask);
    op(op_i32_add);
    i32(~MinObjAlignmentInBytesMask);
    op(op_i32_and);
    op(op_i32_add);
    tee(top);
    get(_thread);
    access(op_i32_load, in_bytes(JavaThread::tlab_end_offset()));
    op(op_i32_gt_u);
    op_index(op_br_if, 0);
    get(_thread);
    get(top);
    access(op_i32_store, in_bytes(JavaThread::tlab_top_offset()));
    get(result);
    set(p);
    begin(op_loop);
    get(p);
    i64(0);
    access(op_i64_store, at);
    get(p);
    i32(8);
    op(op_i32_add);
    tee(p);
    i32(at);
    op(op_i32_add);
    get(top);
    op(op_i32_lt_u);
    op_index(op_br_if, 0);
    end();
    get(result);
    i32((int) markWord::prototype().value());
    access(op_i32_store, oopDesc::mark_offset_in_bytes());
    get(result);
    i32(klass);
    access(op_i32_store, oopDesc::klass_offset_in_bytes());
    get(result);
    get(length);
    access(op_i32_store, arrayOopDesc::length_offset_in_bytes());
    op_index(op_br, 1);
    end();
  }
  write_state(_bci, false);
  get(0);
  i32(objects ? u2_at(_bci + 1) : *this->at(_bci + 1));
  get(length);
  call(objects ? help_anewarray : help_newarray);
  tee(result);
  op(op_i32_eqz);
  check_exception();
  reload();
  if (fast) end();
  pop();
  get(result);
  push(A, true);
}

// Whether the class is a subtype, on the wasm stack.
void WasmCompiler::subtype(int klass, Klass* of) {
  get(klass);
  i32(of);
  op(op_i32_eq);
  if (of->is_instance_klass() && InstanceKlass::cast(of)->is_final()) return;
  begin(op_if, wasm_type[I]);
  i32(1);
  otherwise();
  if (of->can_be_primary_super()) {
    get(klass);
    access(op_i32_load, of->super_check_offset());
    i32(of);
    op(op_i32_eq);
  } else {
    get(klass);
    access(op_i32_load, in_bytes(Klass::secondary_super_cache_offset()));
    i32(of);
    op(op_i32_eq);
    begin(op_if, wasm_type[I]);
    i32(1);
    otherwise();
    get(klass);
    i32(of);
    call(help_is_subtype);
    end();
  }
  end();
}

void WasmCompiler::check_cast(bool is_test) {
  Klass* of = _pool->resolved_klass_at(u2_at(_bci + 1));
  int object = in_local(peek(0));
  int klass = temp(I);
  if (is_test) {
    pop();
    get(object);
    begin(op_if, wasm_type[I]);
    get(object);
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    set(klass);
    subtype(klass, of);
    otherwise();
    i32(0);
    end();
    push(I);
    return;
  }
  get(object);
  begin(op_if);
  get(object);
  access(op_i32_load, oopDesc::klass_offset_in_bytes());
  set(klass);
  subtype(klass, of);
  op(op_i32_eqz);
  leave_if();
  end();
}

void WasmCompiler::monitor(bool enter) {
  null_check(0);
  if (enter) {
    write_state(_bci, true);
    get(0);
    i32(0);
    call(help_monitorenter);
    check_exception();
    load_stack_base();
    pop();
    after_safepoint();
  } else {
    get(0);
    use(peek(0));
    call(help_monitorexit);
    op(op_i32_eqz);
    leave_if();
    pop();
  }
}

void WasmCompiler::return_value() {
  _ended = true;
  if (!_returns_directly) {
    leave(_bci);
    return;
  }
  if (raw(_bci) == Bytecodes::_return_register_finalizer) {
    load_local(0, A);
    pop_use();
    access(op_i32_load, oopDesc::klass_offset_in_bytes());
    access(op_i32_load8_u, in_bytes(Klass::misc_flags_offset()), 0);
    i32(KlassFlags::_misc_has_finalizer);
    op(op_i32_and);
    leave_if();
  }
  emit_poll(_bci);
  if (code(_bci) != Bytecodes::_return) {
    Value v = pop();
    // At the bottom of the expression stack, where enter() takes it from.
    get(_sb);
    use(v);
    switch (_method->result_type()) {
      case T_BOOLEAN: i32(1); op(op_i32_and); break;
      case T_BYTE:    op(op_i32_extend8); break;
      case T_SHORT:   op(op_i32_extend16); break;
      case T_CHAR:    i32(0xffff); op(op_i32_and); break;
      default: break;
    }
    access(store_op[v.type], stack_offset(slots(v.type) - 1));
  }
  i32(WasmJit::returned);
  op(op_return);
}

// ---- the rest ----

void WasmCompiler::stack_op() {
  Bytecodes::Code c = code(_bci);
  // By values. A long or double is one that takes two slots.
  Value a = pop();
  bool wide = slots(a.type) == 2;
  switch (c) {
    case Bytecodes::_pop:
      return;
    case Bytecodes::_pop2:
      if (!wide) pop();
      return;
    default:
      break;
  }
  #define PUSH(x) { Value v = x; if (v.kind == Value::memory) { v.index = m_##x; v.kind = Value::local; } v.in_memory = false; push_value(v); }
  #define KEEP(x) int m_##x = 0; if (x.kind == Value::memory) { m_##x = new_local(x.type); use(x); set(m_##x); }
  KEEP(a);
  switch (c) {
    case Bytecodes::_dup:
      PUSH(a); PUSH(a);
      break;
    case Bytecodes::_dup_x1: {
      Value b = pop(); KEEP(b);
      PUSH(a); PUSH(b); PUSH(a);
      break;
    }
    case Bytecodes::_dup_x2: {
      Value b = pop(); KEEP(b);
      if (slots(b.type) == 2) {
        PUSH(a); PUSH(b); PUSH(a);
      } else {
        Value d = pop(); KEEP(d);
        PUSH(a); PUSH(d); PUSH(b); PUSH(a);
      }
      break;
    }
    case Bytecodes::_dup2:
      if (wide) {
        PUSH(a); PUSH(a);
      } else {
        Value b = pop(); KEEP(b);
        PUSH(b); PUSH(a); PUSH(b); PUSH(a);
      }
      break;
    case Bytecodes::_dup2_x1: {
      Value b = pop(); KEEP(b);
      if (wide) {
        PUSH(a); PUSH(b); PUSH(a);
      } else {
        Value d = pop(); KEEP(d);
        PUSH(b); PUSH(a); PUSH(d); PUSH(b); PUSH(a);
      }
      break;
    }
    case Bytecodes::_dup2_x2: {
      Value b = pop(); KEEP(b);
      if (wide) {
        if (slots(b.type) == 2) {
          PUSH(a); PUSH(b); PUSH(a);
        } else {
          Value d = pop(); KEEP(d);
          PUSH(a); PUSH(d); PUSH(b); PUSH(a);
        }
      } else {
        Value d = pop(); KEEP(d);
        if (slots(d.type) == 2) {
          PUSH(b); PUSH(a); PUSH(d); PUSH(b); PUSH(a);
        } else {
          Value e = pop(); KEEP(e);
          PUSH(b); PUSH(a); PUSH(e); PUSH(d); PUSH(b); PUSH(a);
        }
      }
      break;
    }
    case Bytecodes::_swap: {
      Value b = pop(); KEEP(b);
      PUSH(a); PUSH(b);
      break;
    }
    default:
      fail("stack");
  }
  #undef PUSH
  #undef KEEP
}

void WasmCompiler::constant_at(int bci) {
  Bytecodes::Code c = code(bci);
  Bytecodes::Code r = raw(bci);
  if (r == Bytecodes::_fast_aldc || r == Bytecodes::_fast_aldc_w) {
    int index = r == Bytecodes::_fast_aldc ? *at(bci + 1) : Bytes::get_native_u2(at(bci + 1));
    if (_pool->resolved_reference_at(index) == Universe::the_null_sentinel()) {
      push_constant(A, 0);
      return;
    }
    i32(_cache);
    access(op_i32_load, in_bytes(ConstantPoolCache::resolved_references_offset()));
    access(op_i32_load, 0);
    access(op_i32_load, objArrayOopDesc::base_offset_in_bytes() + index * heapOopSize);
    push(A, true);
    return;
  }
  int index = c == Bytecodes::_ldc ? *at(bci + 1) : u2_at(bci + 1);
  constantTag tag = _pool->tag_at(index);
  if (tag.is_int()) {
    push_constant(I, _pool->int_at(index));
  } else if (tag.is_float()) {
    jfloat f = _pool->float_at(index);
    int bits;
    memcpy(&bits, &f, 4);
    push_constant(F, bits);
  } else if (tag.is_long()) {
    push_constant(L, _pool->long_at(index));
  } else if (tag.is_double()) {
    jdouble d = _pool->double_at(index);
    int64_t bits;
    memcpy(&bits, &d, 8);
    push_constant(D, bits);
  } else {
    i32(_pool->resolved_klass_at(index));
    access(op_i32_load, in_bytes(Klass::java_mirror_offset()));
    access(op_i32_load, 0);
    push(A, true);
  }
}

void WasmCompiler::instruction() {
  Bytecodes::Code c = code(_bci);
  // Loads and stores of locals come in fives of four.
  static const byte_t types[] = { I, L, F, D, A };
  if (c >= Bytecodes::_iload && c <= Bytecodes::_aload) return load_local(*at(_bci + 1), types[c - Bytecodes::_iload]);
  if (c >= Bytecodes::_istore && c <= Bytecodes::_astore) return store_local(*at(_bci + 1), types[c - Bytecodes::_istore]);
  if (c >= Bytecodes::_iload_0 && c <= Bytecodes::_aload_3) {
    int n = c - Bytecodes::_iload_0;
    return load_local(n & 3, types[n >> 2]);
  }
  if (c >= Bytecodes::_istore_0 && c <= Bytecodes::_astore_3) {
    int n = c - Bytecodes::_istore_0;
    return store_local(n & 3, types[n >> 2]);
  }
  if (is_return(c)) return return_value();
  #define BASE(t) arrayOopDesc::base_offset_in_bytes(t)
  switch (c) {
    case Bytecodes::_nop: break;
    case Bytecodes::_aconst_null: push_constant(A, 0); break;
    case Bytecodes::_iconst_m1: case Bytecodes::_iconst_0: case Bytecodes::_iconst_1: case Bytecodes::_iconst_2:
    case Bytecodes::_iconst_3: case Bytecodes::_iconst_4: case Bytecodes::_iconst_5:
      push_constant(I, c - Bytecodes::_iconst_0); break;
    case Bytecodes::_lconst_0: case Bytecodes::_lconst_1: push_constant(L, c - Bytecodes::_lconst_0); break;
    case Bytecodes::_fconst_0: push_constant(F, 0); break;
    case Bytecodes::_fconst_1: push_constant(F, 0x3f800000); break;
    case Bytecodes::_fconst_2: push_constant(F, 0x40000000); break;
    case Bytecodes::_dconst_0: push_constant(D, 0); break;
    case Bytecodes::_dconst_1: push_constant(D, 0x3ff0000000000000LL); break;
    case Bytecodes::_bipush: push_constant(I, (int8_t) *at(_bci + 1)); break;
    case Bytecodes::_sipush: push_constant(I, s2(_bci + 1)); break;
    case Bytecodes::_ldc: case Bytecodes::_ldc_w: case Bytecodes::_ldc2_w: constant_at(_bci); break;

    case Bytecodes::_wide: {
      int slot = u2_at(_bci + 2);
      Bytecodes::Code w = (Bytecodes::Code) *at(_bci + 1);
      if (w == Bytecodes::_iinc) increment(slot, s2(_bci + 4));
      else if (w >= Bytecodes::_iload && w <= Bytecodes::_aload) load_local(slot, types[w - Bytecodes::_iload]);
      else if (w >= Bytecodes::_istore && w <= Bytecodes::_astore) store_local(slot, types[w - Bytecodes::_istore]);
      else fail("wide");
      break;
    }
    case Bytecodes::_iinc: increment(*at(_bci + 1), (int8_t) *at(_bci + 2)); break;

    case Bytecodes::_iaload: array_load(I, op_i32_load, 2, BASE(T_INT)); break;
    case Bytecodes::_laload: array_load(L, op_i64_load, 3, BASE(T_LONG)); break;
    case Bytecodes::_faload: array_load(F, op_f32_load, 2, BASE(T_FLOAT)); break;
    case Bytecodes::_daload: array_load(D, op_f64_load, 3, BASE(T_DOUBLE)); break;
    case Bytecodes::_aaload: array_load(A, op_i32_load, 2, BASE(T_OBJECT)); break;
    case Bytecodes::_baload: array_load(I, op_i32_load8_s, 0, BASE(T_BYTE)); break;
    case Bytecodes::_caload: array_load(I, op_i32_load16_u, 1, BASE(T_CHAR)); break;
    case Bytecodes::_saload: array_load(I, op_i32_load16_s, 1, BASE(T_SHORT)); break;
    case Bytecodes::_iastore: array_store(I, op_i32_store, 2, BASE(T_INT)); break;
    case Bytecodes::_lastore: array_store(L, op_i64_store, 3, BASE(T_LONG)); break;
    case Bytecodes::_fastore: array_store(F, op_f32_store, 2, BASE(T_FLOAT)); break;
    case Bytecodes::_dastore: array_store(D, op_f64_store, 3, BASE(T_DOUBLE)); break;
    case Bytecodes::_aastore: object_store(); break;
    case Bytecodes::_bastore: array_store(I, op_i32_store8, 0, BASE(T_BYTE)); break;
    case Bytecodes::_castore: array_store(I, op_i32_store16, 1, BASE(T_CHAR)); break;
    case Bytecodes::_sastore: array_store(I, op_i32_store16, 1, BASE(T_SHORT)); break;

    case Bytecodes::_pop: case Bytecodes::_pop2: case Bytecodes::_dup: case Bytecodes::_dup_x1:
    case Bytecodes::_dup_x2: case Bytecodes::_dup2: case Bytecodes::_dup2_x1: case Bytecodes::_dup2_x2:
    case Bytecodes::_swap: stack_op(); break;

    case Bytecodes::_iadd: binary(I, op_i32_add); break;
    case Bytecodes::_ladd: binary(L, op_i64_add); break;
    case Bytecodes::_fadd: binary(F, op_f32_add); break;
    case Bytecodes::_dadd: binary(D, op_f64_add); break;
    case Bytecodes::_isub: binary(I, op_i32_sub); break;
    case Bytecodes::_lsub: binary(L, op_i64_sub); break;
    case Bytecodes::_fsub: binary(F, op_f32_sub); break;
    case Bytecodes::_dsub: binary(D, op_f64_sub); break;
    case Bytecodes::_imul: binary(I, op_i32_mul); break;
    case Bytecodes::_lmul: binary(L, op_i64_mul); break;
    case Bytecodes::_fmul: binary(F, op_f32_mul); break;
    case Bytecodes::_dmul: binary(D, op_f64_mul); break;
    case Bytecodes::_idiv: divide(I, false); break;
    case Bytecodes::_ldiv: divide(L, false); break;
    case Bytecodes::_fdiv: binary(F, op_f32_div); break;
    case Bytecodes::_ddiv: binary(D, op_f64_div); break;
    case Bytecodes::_irem: divide(I, true); break;
    case Bytecodes::_lrem: divide(L, true); break;
    case Bytecodes::_frem: case Bytecodes::_drem: {
      bool is_float = c == Bytecodes::_frem;
      Value right = pop(), left = pop();
      use(left);
      use(right);
      call(is_float ? help_frem : help_drem);
      push(is_float ? F : D);
      break;
    }
    case Bytecodes::_ineg: {
      Value v = pop();
      i32(0);
      use(v);
      op(op_i32_sub);
      push(I);
      break;
    }
    case Bytecodes::_lneg: {
      Value v = pop();
      i64(0);
      use(v);
      op(op_i64_sub);
      push(L);
      break;
    }
    case Bytecodes::_fneg: unary(F, op_f32_neg, F); break;
    case Bytecodes::_dneg: unary(D, op_f64_neg, D); break;
    case Bytecodes::_ishl: shift(I, op_i32_shl); break;
    case Bytecodes::_lshl: shift(L, op_i64_shl); break;
    case Bytecodes::_ishr: shift(I, op_i32_shr_s); break;
    case Bytecodes::_lshr: shift(L, op_i64_shr_s); break;
    case Bytecodes::_iushr: shift(I, op_i32_shr_u); break;
    case Bytecodes::_lushr: shift(L, op_i64_shr_u); break;
    case Bytecodes::_iand: binary(I, op_i32_and); break;
    case Bytecodes::_land: binary(L, op_i64_and); break;
    case Bytecodes::_ior: binary(I, op_i32_or); break;
    case Bytecodes::_lor: binary(L, op_i64_or); break;
    case Bytecodes::_ixor: binary(I, op_i32_xor); break;
    case Bytecodes::_lxor: binary(L, op_i64_xor); break;

    case Bytecodes::_i2l: unary(I, op_i64_extend_s, L); break;
    case Bytecodes::_i2f: unary(I, op_f32_from_i32, F); break;
    case Bytecodes::_i2d: unary(I, op_f64_from_i32, D); break;
    case Bytecodes::_l2i: unary(L, op_i32_wrap, I); break;
    case Bytecodes::_l2f: unary(L, op_f32_from_i64, F); break;
    case Bytecodes::_l2d: unary(L, op_f64_from_i64, D); break;
    case Bytecodes::_f2i: truncate(0, F, I); break;
    case Bytecodes::_f2l: truncate(4, F, L); break;
    case Bytecodes::_f2d: unary(F, op_f64_promote, D); break;
    case Bytecodes::_d2i: truncate(2, D, I); break;
    case Bytecodes::_d2l: truncate(6, D, L); break;
    case Bytecodes::_d2f: unary(D, op_f32_demote, F); break;
    case Bytecodes::_i2b: unary(I, op_i32_extend8, I); break;
    case Bytecodes::_i2s: unary(I, op_i32_extend16, I); break;
    case Bytecodes::_i2c: pop_use(); i32(0xffff); op(op_i32_and); push(I); break;

    case Bytecodes::_lcmp: compare(L, false); break;
    case Bytecodes::_fcmpl: compare(F, false); break;
    case Bytecodes::_fcmpg: compare(F, true); break;
    case Bytecodes::_dcmpl: compare(D, false); break;
    case Bytecodes::_dcmpg: compare(D, true); break;

    case Bytecodes::_getstatic: field(true, false); break;
    case Bytecodes::_putstatic: field(true, true); break;
    case Bytecodes::_getfield: field(false, false); break;
    case Bytecodes::_putfield: field(false, true); break;
    case Bytecodes::_invokevirtual: case Bytecodes::_invokespecial: case Bytecodes::_invokestatic:
    case Bytecodes::_invokeinterface: case Bytecodes::_invokedynamic: invoke(); break;

    case Bytecodes::_new: allocate(); break;
    case Bytecodes::_newarray: case Bytecodes::_anewarray: allocate_array(); break;
    case Bytecodes::_arraylength: {
      null_check(0);
      int length = array_length(peek(0));
      pop();
      get(length);
      push(I);
      break;
    }
    case Bytecodes::_checkcast: check_cast(false); break;
    case Bytecodes::_instanceof: check_cast(true); break;
    case Bytecodes::_monitorenter: monitor(true); break;
    case Bytecodes::_monitorexit: monitor(false); break;
    default: fail(Bytecodes::name(c));
  }
  #undef BASE
}

// The function in _code and _locals, as the module has it.
void WasmCompiler::add_function(Code& bodies) {
  Code groups, body;
  int count = 0;
  for (int i = 0; i < _locals.length(); ) {
    int n = 1;
    while (i + n < _locals.length() && _locals[i + n] == _locals[i]) n++;
    groups.unsigned_leb(n);
    groups.add(_locals[i]);
    count++;
    i += n;
  }
  body.unsigned_leb(count);
  body.add_all(groups);
  body.add_all(_code);
  bodies.unsigned_leb(body.length());
  bodies.add_all(body);
}

// How other compiled code calls the method: a function (caller's frame, method)
// that builds the method's frame, as call_compiled does, but with all of it
// known. What only the interpreter needs is left out, see jit_finish_call; the
// bcp and the stack pointer are written before anyone looks at the frame.
void WasmCompiler::emit_fast_entry() {
  #define STATE(field) in_bytes(byte_offset_of(BytecodeInterpreter, field))
  const int state = (int) sizeof(BytecodeInterpreter), extra = _entry->extra_locals * wordSize;
  const int top_frame = in_bytes(JavaThread::top_zero_frame_offset());
  const int stack = in_bytes(JavaThread::zero_stack_offset());
  const int frame_bytes = extra + 2 * wordSize + state + _entry->stack_words * wordSize;
  const int frame_word = state + wordSize;  // from the state: ZeroFrame, with the next one
  int thread = new_local(I), sp = new_local(I), istate = new_local(I), result = new_local(I);
  // The caller's expression stack, with the arguments on top.
  get(0);
  access(op_i32_load, STATE(_stack));
  i32(wordSize);
  op(op_i32_add);
  set(sp);
  // No room, or other code than this: the slow way.
  i32(&JvmtiExport::_redefinition_count);
  access(op_i32_load, 0);
  get(sp);
  get(0);
  access(op_i32_load, STATE(_thread));
  tee(thread);
  access(op_i32_load, stack + in_bytes(ZeroStack::limit_offset()));
  op(op_i32_sub);
  i32(frame_bytes);
  op(op_i32_lt_s);
  op(op_i32_or);
  begin(op_if);
  get(0);
  get(1);
  call(help_call_any);
  op(op_return);
  end();

  get(sp);
  i32(extra + 2 * wordSize + state);
  op(op_i32_sub);
  set(istate);
  int at = 0;
  for (; at + 8 <= extra; at += 8) {
    get(istate);
    i64(0);
    access(op_i64_store, frame_word + wordSize + at);
  }
  if (at < extra) {
    get(istate);
    i32(0);
    access(op_i32_store, frame_word + wordSize + at);
  }
  get(istate);
  get(thread);
  access(op_i32_load, top_frame);
  access(op_i32_store, frame_word);
  get(istate);
  i32(FrameType::interpreter);
  access(op_i32_store, state);
  get(istate);
  get(thread);
  access(op_i32_store, STATE(_thread));
  get(istate);
  get(sp);
  i32((_entry->parameters - 1) * wordSize);
  op(op_i32_add);
  access(op_i32_store, STATE(_locals));
  get(istate);
  i32(_method);
  access(op_i32_store, STATE(_method));
  get(istate);
  i32(_method->method_holder());
  access(op_i32_load, in_bytes(Klass::java_mirror_offset()));
  access(op_i32_load, 0);
  access(op_i32_store, STATE(_mirror));
  get(istate);
  i32(0);
  access(op_i32_store, STATE(_oop_temp));
  static const int here[] = { STATE(_self_link), STATE(_stack_base), STATE(_monitor_base) };
  for (int i = 0; i < 3; i++) {
    get(istate);
    get(istate);
    access(op_i32_store, here[i]);
  }
  get(istate);
  get(istate);
  i32(_entry->stack_words * wordSize + wordSize);
  op(op_i32_sub);
  access(op_i32_store, STATE(_stack_limit));
  get(thread);
  get(istate);
  i32(_entry->stack_words * wordSize);
  op(op_i32_sub);
  access(op_i32_store, stack + in_bytes(ZeroStack::sp_offset()));
  get(thread);
  get(istate);
  i32(frame_word);
  op(op_i32_add);
  access(op_i32_store, top_frame);

  get(istate);
  i32(0);
  op_index(op_call, _imported.length());
  tee(result);
  i32(WasmJit::returned);
  op(op_i32_ne);
  begin(op_if);
  get(istate);
  get(result);
  call(help_finish_call);
  op(op_return);
  end();

  // Take the frame away, and put the result where the arguments were.
  get(thread);
  get(istate);
  access(op_i32_load, frame_word);
  access(op_i32_store, top_frame);
  if (_entry->result_slots > 0) {
    int size = _entry->result_slots * wordSize;
    // Its last word is where the first argument's was.
    get(sp);
    i32(_entry->parameters * wordSize - size);
    op(op_i32_add);
    get(istate);
    i32(size);
    op(op_i32_sub);
    access(size == 8 ? op_i64_load : op_i32_load, 0);
    access(size == 8 ? op_i64_store : op_i32_store, 0);
  }
  get(thread);
  get(0);
  access(op_i32_load, STATE(_stack_limit));
  i32(wordSize);
  op(op_i32_add);
  access(op_i32_store, stack + in_bytes(ZeroStack::sp_offset()));
  i32(0);
  op(op_end);
  #undef STATE
}

bool WasmCompiler::compile() {
  if (_size > max_code_size) return fail("too large");
  if (!find_blocks() || !order_blocks()) return false;
  int max_locals = _method->max_locals() + 1;
  _stack_local.fill((_method->max_stack() + 2 + inline_stack) * type_count, 0);
  _java_local.fill((max_locals + 1) * type_count, -1);
  _thread = new_local(I);
  _sb = new_local(I);

  // Once to learn each block's stack and variables, then for good.
  for (int i = 0; i < _order.length() && _failure == nullptr; i++) {
    start_block(_order[i]);
    emit_block(_order[i]);
    finish_block(_order[i]);
  }
  if (_failure != nullptr) return false;
  solve();
  _code.clear();
  _own_calls.clear();
  get(0);
  access(op_i32_load, in_bytes(byte_offset_of(BytecodeInterpreter, _thread)));
  set(_thread);
  load_stack_base();
  int root = _order[0];
  _available = _blocks[root].vars.in;
  load_variables(_available);
  load_lengths(_blocks[root].lengths.in);
  emit_tree(root);
  op(op_unreachable);
  op(op_end);
  if (_failure != nullptr) return false;

  Code module, content, bodies;
  bool fast_entry = has_fast_entry(_method, _entry->bci);
  if (fast_entry) {
    call_index(help_call_any);
    call_index(help_finish_call);
  }
  for (int i = 0; i < _own_calls.length(); i++) {
    int function = _imported.length() + 1, at = _own_calls[i];
    for (int j = 0; j < 5; j++) _code[at + j] = ((function >> (7 * j)) & 0x7f) | (j < 4 ? 0x80 : 0);
  }
  add_function(bodies);
  if (_entry->bci == 0) {
    // What a browser's quickly made code takes at most for the call: all the
    // locals, what is on the wasm stack, and the functions in between. The
    // frame is to be large enough for that, see ZeroStack::native_ratio.
    int native_bytes = (_locals.length() + 24) * 8 + 350;
    int others = (int) sizeof(BytecodeInterpreter) + (_entry->extra_locals + 2) * wordSize;
    int words = (native_bytes / ZeroStack::native_ratio - others) / wordSize;
    if (words > _entry->stack_words) AtomicAccess::store(&_entry->stack_words, words);
  }
  if (fast_entry) {
    _code.clear();
    _locals.clear();
    emit_fast_entry();
    add_function(bodies);
  }
  static const byte_t magic[] = { 0, 'a', 's', 'm', 1, 0, 0, 0 };
  module.bytes(magic, 8);
  content.bytes(signatures, sizeof(signatures));
  module.section(1, content);
  content.clear();
  // The memory: shared, at most 4 GB. See wasm_jit_prepare for the names.
  static const byte_t memory[] = { 1, 'e', 1, 'm', 2, 3, 0, 0x80, 0x80, 0x04 };
  content.unsigned_leb(_imported.length() + 1);
  content.bytes(memory, sizeof(memory));
  for (int i = 0; i < _imported.length(); i++) {
    int helper = _imported[i];
    const byte_t function[] = { 1, 'e', 1, (byte_t) ('A' + helper), 0, helper_types[helper] };
    content.bytes(function, sizeof(function));
  }
  module.section(2, content);
  content.clear();
  content.add(fast_entry ? 2 : 1);
  content.add(sig_ii_i);
  if (fast_entry) content.add(sig_ii_i);
  module.section(3, content);
  content.clear();
  content.add(fast_entry ? 2 : 1);
  for (int i = 0; i < (fast_entry ? 2 : 1); i++) {
    const byte_t name[] = { 1, (byte_t) ('f' + i), 0 };
    content.bytes(name, sizeof(name));
    content.unsigned_leb(_imported.length() + i);
  }
  module.section(7, content);
  content.clear();
  content.add(fast_entry ? 2 : 1);
  content.add_all(bodies);
  module.section(10, content);
  if (PrintWasmJIT) {
    // For the browser's profiler.
    ResourceMark rm;
    const char* name = _method->external_name();
    int length = MIN2((int) strlen(name), 200);
    Code names;
    names.add(fast_entry ? 2 : 1);
    for (int i = 0; i < (fast_entry ? 2 : 1); i++) {
      names.unsigned_leb(_imported.length() + i);
      names.unsigned_leb(length + 2);
      names.bytes(name, length);
      names.bytes(i == 0 ? " f" : " g", 2);
    }
    content.clear();
    content.add(4);
    content.bytes("name", 4);
    content.section(1, names);
    module.section(0, content);
  }
  _entry->length = module.length();
  _entry->bytes = module.give_away();
  return true;
}

// ---- entries --------------------------------------------------------------

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static const int max_entries = 12000;
static int table_start = 0;
static int entry_count = 0;
static thread_local bool thread_is_ready = false;
static thread_local bool thread_failed = false;

class Locker {
 public:
  Locker() { pthread_mutex_lock(&lock); }
  ~Locker() { pthread_mutex_unlock(&lock); }
};

static WasmEntry* find_entry(Method* method, int bci) {
  WasmEntry* e = AtomicAccess::load_acquire(method->wasm_entries_addr());
  while (e != nullptr && e->bci != bci) e = e->next;
  return e;
}

// Gives the index, or 0 if the code cannot be used.
static int install(Method* method, int bci) {
  WasmEntry* entry = find_entry(method, bci);
  Locker locker;
  int index = entry->index;
  if (index <= 0) return 0;
  if (wasm_jit_install(index, (int) (intptr_t) entry->bytes, entry->length, index + max_entries)) return index;
  if (PrintWasmJIT) {
    ResourceMark rm;
    tty->print_cr("wasm jit: not valid: %s @%d", method->external_name(), bci);
  }
  entry->index = -1;
  if (bci == 0) method->set_wasm_call(WasmJit::default_call());
  return 0;
}

// In the slot of code that this thread does not have yet.
static int install_and_run(interpreterState istate, int bci) {
  int index = install(istate->method(), bci);
  return index == 0 ? (int) WasmJit::resume : ((CompiledCode) index)(istate, bci);
}

// The same for the fast entry.
static int install_and_call(interpreterState istate, Method* callee) {
  int index = install(callee, 0);
  return ((CompiledCall) (index == 0 ? WasmJit::default_call() : (void*) (index + max_entries)))(istate, callee);
}

static bool prepare_thread() {
  if (thread_failed) return false;
  Locker locker;
  if (table_start == 0) table_start = wasm_jit_table_start();
  thread_is_ready = wasm_jit_prepare(table_start, max_entries, (int) (intptr_t) install_and_run,
                                     (int) (intptr_t) install_and_call,
                                     (int) (intptr_t) helpers, helper_count);
  thread_failed = !thread_is_ready;
  return thread_is_ready;
}

static void compile(Method* method, int bci) {
  if (!ZeroStack::native_stack_has(160 * K)) {
    // The compiler is recursive itself. Later, when less is going on.
    *method->wasm_calls_addr() = 0;
    *method->wasm_loops_addr() = 0;
    return;
  }
  Locker locker;
  WasmEntry* entry = find_entry(method, bci);
  if (entry == nullptr) {
    entry = (WasmEntry*) os::malloc(sizeof(WasmEntry), mtCompiler);
    if (entry == nullptr) return;
    memset(entry, 0, sizeof(WasmEntry));
    entry->bci = bci;
    entry->parameters = method->size_of_parameters();
    entry->extra_locals = method->max_locals() - method->size_of_parameters();
    entry->stack_words = method->max_stack();
    entry->result_slots = type2size[method->result_type()];
    entry->code_base = method->code_base();
    entry->cache = method->constants()->cache();
    // The method's own entry comes first, for enter().
    WasmEntry* first = method->wasm_entries();
    if (bci != 0 && first != nullptr && first->bci == 0) {
      entry->next = first->next;
      AtomicAccess::release_store(&first->next, entry);
    } else {
      entry->next = first;
      AtomicAccess::release_store(method->wasm_entries_addr(), entry);
    }
  } else if (entry->index != 0 && entry->exits < WasmJITRecompileExits) {
    return;  // another thread was here
  }
  if (entry_count == max_entries || !UseSerialGC || JvmtiExport::can_post_interpreter_events()) {
    entry->index = entry->index > 0 ? entry->index : -1;
    entry->exits = min_jint;
    return;
  }
  jlong start = PrintWasmJIT ? os::javaTimeNanos() : 0;
  unsigned char* old = entry->bytes;
  WasmCompiler compiler(method, entry);
  bool done = compiler.compile();
  if (done) {
    os::free(old);
    entry->compiles++;
    // The last version may leave as often as it likes.
    entry->exits = entry->compiles < 4 ? 0 : min_jint;
    int index = table_start + entry_count++;
    AtomicAccess::release_store(&entry->index, index);
    if (WasmCompiler::has_fast_entry(method, bci)) method->set_wasm_call((void*) (index + max_entries));
  } else {
    entry->exits = min_jint;
    if (entry->index == 0) entry->index = -1;
  }
  if (PrintWasmJIT) {
    ResourceMark rm;
    tty->print_cr("wasm jit: %s @%d, %d bytecodes, %s%d bytes, %d us", method->external_name(), bci,
                  method->code_size(), done ? "" : compiler.failure(), done ? entry->length : 0,
                  (int) ((os::javaTimeNanos() - start) / 1000));
  }
}

bool WasmJit::enter(Method* method, InterpreterFrame* frame, JavaThread* thread) {
  // Code has the addresses of other methods, and parts of them. When a class
  // has been redefined, all is left to the interpreter.
  if (JvmtiExport::has_redefined_a_class()) return false;
  WasmEntry* entry = method->wasm_entries();
  if (entry == nullptr || entry->bci != 0) {
    if (++*method->wasm_calls_addr() < WasmJITCallThreshold) return false;
    if (!thread_is_ready && !prepare_thread()) return false;
    compile(method, 0);
    entry = find_entry(method, 0);
    if (entry == nullptr) return false;
  } else if (entry->exits >= WasmJITRecompileExits) {
    compile(method, 0);
  }
  int index = entry->index;
  if (index <= 0) return false;
  if (!thread_is_ready && !prepare_thread()) return false;

  interpreterState istate = frame->interpreter_state();
  if (method->is_synchronized()) {
    // As the interpreter does on entry.
    thread->set_do_not_unlock_if_synchronized(true);
    BasicObjectLock* monitor = &istate->monitor_base()[-1];
    VM_CALL(thread, InterpreterRuntime::monitorenter(thread, monitor));
    if (thread->has_pending_exception()) {
      istate->set_msg(BytecodeInterpreter::method_resume);
      return false;
    }
    thread->set_do_not_unlock_if_synchronized(false);
  }
  int result = ((CompiledCode) index)(istate, 0);
  if (result == returned) {
    int slots = type2size[method->result_type()];
    intptr_t* value = istate->stack_base() - slots;
    intptr_t* sp = istate->locals() + 1 - slots;
    thread->pop_zero_frame();
    thread->zero_stack()->set_sp(sp);
    for (int i = slots - 1; i >= 0; i--) sp[i] = value[i];
    return true;
  }
  // Both messages continue at the bcp. The first looks for an exception.
  istate->set_msg(result == exception ? BytecodeInterpreter::method_resume : BytecodeInterpreter::deopt_resume2);
  return false;
}

int WasmJit::enter_loop(interpreterState istate) {
  Method* method = istate->method();
  int bci = (int) (istate->bcp() - method->code_base());
  // The code begins with an empty stack. At bci 0 it is the method's own,
  // which returns differently.
  if (bci == 0 || istate->stack() != istate->stack_base() - 1 || JvmtiExport::has_redefined_a_class()) {
    *method->wasm_loops_addr() = 0;
    return -1;
  }
  if (!thread_is_ready && !prepare_thread()) return -1;
  WasmEntry* entry = find_entry(method, bci);
  if (entry == nullptr || entry->exits >= WasmJITRecompileExits) {
    compile(method, bci);
    entry = find_entry(method, bci);
  }
  if (entry == nullptr || entry->index <= 0) {
    *method->wasm_loops_addr() = 0;  // not again so soon
    return -1;
  }
  int result = ((CompiledCode) entry->index)(istate, bci);
  // The interpreter keeps the anchor while it runs, compiled code does not.
  istate->thread()->set_last_Java_frame();
  return result;
}

int WasmJit::_unloads = 0;

void WasmJit::release(Method* method) {
  _unloads++;
  Locker locker;
  WasmEntry* e = method->wasm_entries();
  method->set_wasm_entries(nullptr);
  method->set_wasm_call(default_call());
  while (e != nullptr) {
    WasmEntry* next = e->next;
    os::free(e->bytes);
    while (e->caches != nullptr) {
      WasmCallCache* cache = e->caches;
      e->caches = cache->next;
      os::free(cache);
    }
    os::free(e);
    e = next;
  }
}
