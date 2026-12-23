# The patched OpenJFX source tree, of which port/javafx/build.sh uses this.
filegroup(
    name = "srcs",
    srcs = glob([
        "modules/javafx.%s/src/%s/**" % (module, part)
        for module in ["base", "controls", "fxml", "graphics", "swing"]
        for part in ["main", "jslc"]
    ], allow_empty = True) + [
        "ADDITIONAL_LICENSE_INFO",
        "ASSEMBLY_EXCEPTION",
        "LICENSE",
    ],
    visibility = ["//visibility:public"],
)

# Marks the root.
exports_files(["build.properties"])
