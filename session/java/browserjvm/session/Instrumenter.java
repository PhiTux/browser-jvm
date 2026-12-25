package browserjvm.session;

import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.LocalVariableInfo;
import java.lang.classfile.attribute.SourceFileAttribute;
import java.lang.classfile.Attributes;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LineNumber;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.AccessFlag;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds calls of Recorder to a class of the project: one where a method begins,
 * one where it returns, and one before each line with the variables that are
 * in scope there. They come from the local variable table, so the class has to
 * be compiled with -g.
 *
 * Each call of a method keeps its depth on the stack of calls in a variable of
 * its own. From that the recorder also knows what an exception has ended.
 */
final class Instrumenter {
    private static final ClassDesc RECORDER = ClassDesc.of(Recorder.class.getName());
    private static final MethodTypeDesc ENTER = MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_int);
    private static final MethodTypeDesc LEAVE = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int);
    private static final MethodTypeDesc LINE = MethodTypeDesc.of(ConstantDescs.CD_void, ConstantDescs.CD_int,
        ConstantDescs.CD_int, ConstantDescs.CD_Object.arrayType());

    private Instrumenter() {}

    static byte[] instrument(byte[] bytes, Recorder recorder, ClassLoader loader) {
        ClassFile files = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(
            ClassHierarchyResolver.ofResourceParsing(loader).orElse(ClassHierarchyResolver.defaultResolver())));
        ClassModel model = files.parse(bytes);
        String name = model.thisClass().asInternalName();
        String file = model.findAttribute(Attributes.sourceFile()).map(SourceFileAttribute::sourceFile)
            .map((f) -> name.substring(0, name.lastIndexOf('/') + 1) + f.stringValue()).orElse(null);
        return files.transformClass(model, (builder, element) -> {
            if (element instanceof MethodModel method && method.code().isPresent() && !method.flags().has(AccessFlag.BRIDGE)) {
                int id = recorder.addMethod(name.replace('/', '.'), method.methodName().stringValue(), file);
                builder.transformMethod(method, (methodBuilder, part) -> {
                    if (part instanceof CodeModel code) {
                        methodBuilder.transformCode(code, new Body(recorder, id, (CodeAttribute) code,
                            method.methodName().equalsString("<init>")));
                    } else methodBuilder.with(part);
                });
            } else builder.with(element);
        });
    }

    private static final class Body implements CodeTransform {
        private final Recorder recorder;
        private final int method;
        private final CodeAttribute code;
        private final List<LocalVariableInfo> variables = new ArrayList<>();
        private int depth; // the variable
        private int bci;
        private int created; // objects whose constructor is still to be called
        private boolean usable; // this: not before the call of super() or this()

        Body(Recorder recorder, int method, CodeAttribute code, boolean constructor) {
            this.recorder = recorder;
            this.method = method;
            this.code = code;
            usable = !constructor;
            code.findAttribute(Attributes.localVariableTable()).ifPresent((t) -> variables.addAll(t.localVariables()));
        }

        @Override
        public void atStart(CodeBuilder builder) {
            depth = builder.allocateLocal(TypeKind.INT);
            builder.loadConstant(method).invokestatic(RECORDER, "enter", ENTER).istore(depth);
        }

        @Override
        public void accept(CodeBuilder builder, CodeElement element) {
            if (element instanceof ReturnInstruction) builder.iload(depth).invokestatic(RECORDER, "leave", LEAVE);
            builder.with(element);
            switch (element) {
                case LineNumber line -> line(builder, line.line());
                case NewObjectInstruction _ -> created++;
                case InvokeInstruction call when call.opcode() == Opcode.INVOKESPECIAL && call.name().equalsString("<init>") -> {
                    if (created > 0) created--;
                    else usable = true;
                }
                default -> {}
            }
            if (element instanceof Instruction instruction) bci += instruction.sizeInBytes();
        }

        private void line(CodeBuilder builder, int line) {
            List<LocalVariableInfo> visible = new ArrayList<>();
            for (LocalVariableInfo v : variables) {
                if (v.startPc() <= bci && bci < v.startPc() + v.length() && (usable || v.slot() != 0)) visible.add(v);
            }
            visible.sort((a, b) -> a.slot() - b.slot());
            int site = recorder.addSite(method, line, visible.stream().map((v) -> v.name().stringValue()).toArray(String[]::new),
                visible.stream().map((v) -> v.typeSymbol().displayName()).toArray(String[]::new));
            builder.getstatic(RECORDER, "on", ConstantDescs.CD_boolean).ifThen((b) -> {
                b.loadConstant(site).iload(depth).loadConstant(visible.size()).anewarray(ConstantDescs.CD_Object);
                for (int i = 0; i < visible.size(); i++) {
                    LocalVariableInfo v = visible.get(i);
                    TypeKind kind = TypeKind.from(v.typeSymbol());
                    b.dup().loadConstant(i).loadLocal(kind, v.slot());
                    if (kind != TypeKind.REFERENCE) box(b, v.typeSymbol());
                    b.aastore();
                }
                b.invokestatic(RECORDER, "line", LINE);
            });
        }

        private static void box(CodeBuilder builder, ClassDesc type) {
            ClassDesc box = switch (type.descriptorString()) {
                case "Z" -> ConstantDescs.CD_Boolean;
                case "B" -> ConstantDescs.CD_Byte;
                case "C" -> ConstantDescs.CD_Character;
                case "S" -> ConstantDescs.CD_Short;
                case "I" -> ConstantDescs.CD_Integer;
                case "J" -> ConstantDescs.CD_Long;
                case "F" -> ConstantDescs.CD_Float;
                default -> ConstantDescs.CD_Double;
            };
            builder.invokestatic(box, "valueOf", MethodTypeDesc.of(box, type));
        }
    }
}
