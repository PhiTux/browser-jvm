# The patched OpenJDK source tree. configure marks its root.
filegroup(
    name = "srcs",
    srcs = glob(["**"], exclude = ["BUILD.bazel", "WORKSPACE"]),
    visibility = ["//visibility:public"],
)

exports_files(["configure"])

# For JavaFX's native code: JNI, and the JDK's own freetype and libjpeg.
filegroup(
    name = "javafx_headers",
    srcs = glob([
        "src/java.base/share/native/include/*.h",
        "src/java.base/unix/native/include/*.h",
        "src/java.desktop/share/native/libfreetype/include/**",
        "src/java.desktop/share/native/libjavajpeg/*.h",
    ]),
    visibility = ["//visibility:public"],
)
