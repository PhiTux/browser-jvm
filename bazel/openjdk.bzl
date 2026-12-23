"""Rules that build OpenJDK with its own configure and make, and link images.

    openjdk_host_jdk  a native JDK of the source, for the host
    openjfx           JavaFX for the wasm JDK: jmods, and a library to link in
    openjdk_wasm_jdk  the JDK for wasm32-emscripten: launcher, java.wasm, jmods
    jlink_image       a runtime image of chosen modules, linked from jmods
    java_module_jar   a jar of a Java module, compiled by the boot JDK
    emscripten_notices  the license notices of what emscripten links in

Each OpenJDK build is one action. It runs port/build.sh, the same script
used for incremental builds by hand, with every tool taken from a toolchain:
the boot JDK (//bazel/toolchains:boot_jdk), GNU make and m4
(rules_foreign_cc), autoconf and libffi (configure_make), and for the wasm
build emscripten, from emsdk's C/C++ toolchain for @emsdk//:platform_wasm.
"""

load("@bazel_tools//tools/cpp:toolchain_utils.bzl", "find_cpp_toolchain", "use_cpp_toolchain")
load("@rules_cc//cc:action_names.bzl", "ACTION_NAMES")
load("@rules_cc//cc/common:cc_common.bzl", "cc_common")

OpenJdkInfo = provider(
    doc = "A JDK image for the host: a java home that runs jlink and the build's tools.",
    fields = {"java_home": "Directory: the JDK image."},
)

WasmJdkInfo = provider(
    doc = "The JDK built for wasm32-emscripten.",
    fields = {
        "launcher": "File: java.js, the emscripten module factory (createJava).",
        "wasm": "File: java.wasm, the launcher, the VM and the native libraries.",
        "jmods": "Directory: a jmod for each module.",
    },
)

OpenJfxInfo = provider(
    doc = "JavaFX built for the wasm JDK.",
    fields = {
        "jmods": "Directory: a jmod for each module.",
        "library": "File: a static library of the native methods.",
    },
)

_BOOT_JDK = "//bazel/toolchains:boot_jdk"
_MAKE = "@rules_foreign_cc//toolchains:make_toolchain"
_M4 = "@rules_foreign_cc//toolchains:m4_toolchain"

def _wasm_transition_impl(_settings, _attr):
    return {"//command_line_option:platforms": str(Label("@emsdk//:platform_wasm"))}

# Builds a rule's own target, and its target-configured dependencies
# (libffi), for wasm.
wasm_transition = transition(
    implementation = _wasm_transition_impl,
    inputs = [],
    outputs = ["//command_line_option:platforms"],
)

def _tool(ctx, toolchain_type):
    """The path and files of a rules_foreign_cc native tool."""
    data = ctx.toolchains[toolchain_type].data
    files = data.target[DefaultInfo].files_to_run
    return struct(path = data.path, inputs = depset(transitive = [
        data.target[DefaultInfo].files,
        data.target[DefaultInfo].default_runfiles.files,
    ]), files_to_run = files)

def _gen_dir(target):
    """The install directory of a rules_foreign_cc build."""
    dirs = target[OutputGroupInfo].gen_dir.to_list()
    if len(dirs) != 1:
        fail("%s: expected one install directory, got %s" % (target.label, dirs))
    return dirs[0]

def _openjdk_action(ctx, *, mode, outputs, out_env, extra_inputs = [], extra_tool_files = [], extra_env = {}, mnemonic, message):
    boot = ctx.toolchains[_BOOT_JDK].java_runtime
    make = _tool(ctx, _MAKE)
    m4 = _tool(ctx, _M4)
    autoconf = _gen_dir(ctx.attr._autoconf)
    configure = ctx.file._configure

    env = {
        "MODE": mode,
        "JDKSRC": configure.dirname,
        "PORT_BUILD": ctx.file._build_script.path,
        "BOOTJDK": boot.java_home,
        "MAKE_BIN": make.path,
        "M4_BIN": m4.path,
        "AUTOCONF_DIR": autoconf.path,
        "BUILD_CC": ctx.attr.build_cc,
        "BUILD_CXX": ctx.attr.build_cxx,
    } | out_env | extra_env

    ctx.actions.run(
        executable = ctx.executable._openjdk_sh,
        env = env,
        inputs = depset(
            [configure, ctx.file._build_script, ctx.file._emscripten_sh, autoconf] + extra_inputs,
            transitive = [
                ctx.attr._openjdk_src[DefaultInfo].files,
                ctx.attr._port[DefaultInfo].files,
                boot.files,
                make.inputs,
                m4.inputs,
            ] + extra_tool_files,
        ),
        outputs = outputs,
        mnemonic = mnemonic,
        progress_message = message,
        # Sandboxed: the build sees only its declared inputs, and nothing it
        # writes outside its outputs survives the action.
        tools = [make.files_to_run, m4.files_to_run],
    )

_COMMON_ATTRS = {
    "build_cc": attr.string(
        default = "clang",
        doc = "The host C compiler for the build's native tools. OpenJDK's clang toolchain type needs clang here too.",
    ),
    "build_cxx": attr.string(
        default = "clang++",
        doc = "The host C++ compiler.",
    ),
    "_autoconf": attr.label(default = "//third_party/autoconf", cfg = "exec"),
    "_build_script": attr.label(default = "//port:build.sh", allow_single_file = True),
    "_configure": attr.label(default = "@openjdk_src//:configure", allow_single_file = True),
    "_emscripten_sh": attr.label(default = "//bazel:emscripten.sh", allow_single_file = True),
    "_openjdk_sh": attr.label(default = "//bazel:openjdk.sh", executable = True, cfg = "exec", allow_single_file = True),
    "_openjdk_src": attr.label(default = "@openjdk_src//:srcs"),
    "_port": attr.label(default = "//port:srcs"),
}

_TOOLCHAINS = [_BOOT_JDK, _MAKE, _M4]

def _openjdk_host_jdk_impl(ctx):
    java_home = ctx.actions.declare_directory(ctx.label.name)
    _openjdk_action(
        ctx,
        mode = "host",
        outputs = [java_home],
        out_env = {"OUT_JAVA_HOME": java_home.path},
        mnemonic = "OpenJdkHost",
        message = "Building OpenJDK for the host (configure and make jdk-image)",
    )
    return [
        DefaultInfo(files = depset([java_home])),
        OpenJdkInfo(java_home = java_home),
    ]

openjdk_host_jdk = rule(
    implementation = _openjdk_host_jdk_impl,
    doc = """A native JDK built from the same source as the wasm JDK.

The wasm build runs its tools, and jlink links only a java.base of its
own release, so the release a host JDK reports has to be this one.""",
    attrs = _COMMON_ATTRS,
    toolchains = _TOOLCHAINS,
    provides = [OpenJdkInfo],
)

def _emscripten_toolchain(ctx):
    """The files and the environment of emcc, for bazel/emscripten.sh."""
    cc_toolchain = find_cpp_toolchain(ctx)
    features = cc_common.configure_features(ctx = ctx, cc_toolchain = cc_toolchain)

    # emsdk's toolchain names its emscripten, config, node and python
    # through the environment of its compile actions.
    env = cc_common.get_environment_variables(
        feature_configuration = features,
        action_name = ACTION_NAMES.c_compile,
        variables = cc_common.empty_variables(),
    )
    return struct(
        # Python and Node.js, which emcc runs.
        tools = cc_toolchain.all_files,
        env = {k: env[k] for k in ["EM_BIN_PATH", "NODE_JS_PATH", "BAZEL_PYTHON_RELPATH"]},
    )

def _openjfx_impl(ctx):
    boot = ctx.toolchains[_BOOT_JDK].java_runtime
    emscripten = _emscripten_toolchain(ctx)
    jmods = ctx.actions.declare_directory(ctx.label.name + "/jmods")
    library = ctx.actions.declare_file(ctx.label.name + "/libjavafx.a")
    ctx.actions.run(
        executable = ctx.executable._openjfx_sh,
        env = emscripten.env | {
            "PORT_BUILD": ctx.file._build_script.path,
            "JFXSRC": ctx.file._properties.dirname,
            "JDKSRC": ctx.file._configure.dirname,
            "BOOTJDK": boot.java_home,
            "ANTLR": ctx.file._antlr.path,
            "OUT_JMODS": jmods.path,
            "OUT_LIB": library.path,
        },
        inputs = depset(
            [ctx.file._build_script, ctx.file._emscripten_sh, ctx.file._properties, ctx.file._configure, ctx.file._antlr] +
            ctx.files._emscripten,
            transitive = [
                ctx.attr._headers[DefaultInfo].files,
                ctx.attr._openjfx_src[DefaultInfo].files,
                ctx.attr._port[DefaultInfo].files,
                boot.files,
                emscripten.tools,
            ],
        ),
        outputs = [jmods, library],
        mnemonic = "OpenJfx",
        progress_message = "Building JavaFX for wasm32-emscripten",
    )
    return [
        DefaultInfo(files = depset([jmods, library])),
        OpenJfxInfo(jmods = jmods, library = library),
    ]

openjfx = rule(
    implementation = _openjfx_impl,
    doc = "JavaFX with windows on the page: built with port/javafx/build.sh.",
    cfg = wasm_transition,
    attrs = {
        "_allowlist_function_transition": attr.label(
            default = "@bazel_tools//tools/allowlists/function_transition_allowlist",
        ),
        "_antlr": attr.label(default = "@antlr4//file", allow_single_file = True),
        "_build_script": attr.label(default = "//port:javafx/build.sh", allow_single_file = True),
        "_configure": attr.label(default = "@openjdk_src//:configure", allow_single_file = True),
        "_emscripten": attr.label(default = "//bazel/toolchains:emscripten", cfg = "exec"),
        "_emscripten_sh": attr.label(default = "//bazel:emscripten.sh", allow_single_file = True),
        "_headers": attr.label(default = "@openjdk_src//:javafx_headers"),
        "_openjfx_sh": attr.label(default = "//bazel:openjfx.sh", executable = True, cfg = "exec", allow_single_file = True),
        "_openjfx_src": attr.label(default = "@openjfx_src//:srcs"),
        "_port": attr.label(default = "//port:javafx_srcs"),
        "_properties": attr.label(default = "@openjfx_src//:build.properties", allow_single_file = True),
    },
    toolchains = [_BOOT_JDK] + use_cpp_toolchain(),
    fragments = ["cpp"],
    provides = [OpenJfxInfo],
)

def _openjdk_wasm_jdk_impl(ctx):
    emscripten = _emscripten_toolchain(ctx)
    host_jdk = ctx.attr.host_jdk[OpenJdkInfo].java_home
    libffi = _gen_dir(ctx.attr.libffi)
    javafx = ctx.attr.javafx[OpenJfxInfo].library

    launcher = ctx.actions.declare_file(ctx.label.name + "/java.js")
    wasm = ctx.actions.declare_file(ctx.label.name + "/java.wasm")
    jmods = ctx.actions.declare_directory(ctx.label.name + "/jmods")
    _openjdk_action(
        ctx,
        mode = "wasm",
        outputs = [launcher, wasm, jmods],
        out_env = {
            "OUT_LAUNCHER": launcher.path,
            "OUT_WASM": wasm.path,
            "OUT_JMODS": jmods.path,
        },
        extra_inputs = [host_jdk, libffi, javafx] + ctx.files._emscripten + ctx.files._fonts,
        extra_tool_files = [emscripten.tools],
        extra_env = emscripten.env | {
            "HOSTJDK": host_jdk.path,
            "LIBFFI": libffi.path,
            "FONTS": ctx.files._fonts[0].dirname,
            "JVM_PORT_LIBS": javafx.path,
        },
        mnemonic = "OpenJdkWasm",
        message = "Building OpenJDK for wasm32-emscripten (configure and make static-jdk-image jmods)",
    )
    return [
        DefaultInfo(files = depset([launcher, wasm, jmods])),
        OutputGroupInfo(launcher = depset([launcher]), wasm = depset([wasm]), jmods = depset([jmods])),
        WasmJdkInfo(launcher = launcher, wasm = wasm, jmods = jmods),
    ]

openjdk_wasm_jdk = rule(
    implementation = _openjdk_wasm_jdk_impl,
    doc = "OpenJDK for wasm32-emscripten: the Zero VM and the class library, linked into one java.wasm.",
    cfg = wasm_transition,
    attrs = _COMMON_ATTRS | {
        "host_jdk": attr.label(
            mandatory = True,
            cfg = "exec",
            providers = [OpenJdkInfo],
            doc = "The build JDK: a host JDK of the same release.",
        ),
        "javafx": attr.label(
            mandatory = True,
            providers = [OpenJfxInfo],
            doc = "JavaFX, whose native methods are linked in.",
        ),
        "libffi": attr.label(
            mandatory = True,
            doc = "libffi for wasm, a rules_foreign_cc build.",
        ),
        "_allowlist_function_transition": attr.label(
            default = "@bazel_tools//tools/allowlists/function_transition_allowlist",
        ),
        "_emscripten": attr.label(default = "//bazel/toolchains:emscripten", cfg = "exec"),
        "_fonts": attr.label(default = "@dejavu_fonts//:ttf"),
    },
    toolchains = _TOOLCHAINS + use_cpp_toolchain(),
    fragments = ["cpp"],
    provides = [WasmJdkInfo],
)

def _jlink_image_impl(ctx):
    jdk = ctx.attr.jdk[WasmJdkInfo]
    java_home = ctx.attr.jlink[OpenJdkInfo].java_home
    out = ctx.actions.declare_directory(ctx.label.name)
    args = ctx.actions.args()
    jmods = [jdk.jmods] + [m[OpenJfxInfo].jmods for m in ctx.attr.more_modules]
    args.add("--module-path", ":".join([d.path for d in jmods]))
    args.add_joined("--add-modules", ctx.attr.modules, join_with = ",")
    args.add_all(ctx.attr.options)
    ctx.actions.run_shell(
        # jlink writes only a directory that does not exist yet.
        command = 'rmdir "$2" && "$1"/bin/jlink "${@:3}" --output "$2"',
        arguments = [java_home.path, out.path, args],
        inputs = [java_home] + jmods,
        outputs = [out],
        mnemonic = "Jlink",
        progress_message = "Linking the runtime image %{label}",
    )
    return [DefaultInfo(files = depset([out]))]

jlink_image = rule(
    implementation = _jlink_image_impl,
    doc = "A runtime image of the wasm JDK's modules, linked by a host jlink of the same release.",
    attrs = {
        "jdk": attr.label(mandatory = True, providers = [WasmJdkInfo]),
        "jlink": attr.label(mandatory = True, cfg = "exec", providers = [OpenJdkInfo]),
        "modules": attr.string_list(mandatory = True, doc = "Root modules; jlink adds what they require."),
        "more_modules": attr.label_list(providers = [OpenJfxInfo], doc = "Where else modules are found."),
        "options": attr.string_list(doc = "More jlink options."),
    },
)

def _java_module_jar_impl(ctx):
    boot = ctx.toolchains[_BOOT_JDK].java_runtime
    out = ctx.outputs.out
    args = ctx.actions.args()
    args.add_all(ctx.files.srcs)
    ctx.actions.run_shell(
        # A fixed date keeps the jar reproducible.
        command = """set -e
classes="$2.classes"
"$1"/bin/javac -Xlint:all -Werror -d "$classes" "${@:3}"
"$1"/bin/jar --create --date=2000-01-01T00:00:00Z --file "$2" -C "$classes" .
rm -r "$classes"
""",
        arguments = [boot.java_home, out.path, args],
        inputs = depset(ctx.files.srcs, transitive = [boot.files]),
        outputs = [out],
        mnemonic = "JavaModuleJar",
        progress_message = "Compiling the Java module %{label}",
    )
    return [DefaultInfo(files = depset([out]))]

java_module_jar = rule(
    implementation = _java_module_jar_impl,
    doc = "A jar of one Java module. The boot JDK, which has the wasm JDK's release, compiles it.",
    attrs = {
        "srcs": attr.label_list(mandatory = True, allow_files = [".java"]),
        "out": attr.output(mandatory = True),
    },
    toolchains = [_BOOT_JDK],
)

def _emscripten_notices_impl(ctx):
    outs = []
    for out_path, suffix in ctx.attr.notices.items():
        found = [f for f in ctx.files._emscripten if f.path.endswith(suffix)]
        if len(found) != 1:
            fail("%s: expected one file ending in %s, found %d" % (ctx.label, suffix, len(found)))
        out = ctx.actions.declare_file(ctx.label.name + "/" + out_path)
        ctx.actions.symlink(output = out, target_file = found[0])
        outs.append(out)
    return [DefaultInfo(files = depset(outs))]

emscripten_notices = rule(
    implementation = _emscripten_notices_impl,
    doc = "License notices from emscripten, by output path and source path suffix.",
    attrs = {
        "notices": attr.string_dict(mandatory = True),
        "_emscripten": attr.label(default = "//bazel/toolchains:emscripten", cfg = "exec"),
    },
)
