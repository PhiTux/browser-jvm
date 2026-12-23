/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */

#include <jni.h>

// System.loadLibrary finds a statically linked library by this function.
// These have none of their own.

JNIEXPORT jint JNICALL JNI_OnLoad_decora_sse(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_8;
}

JNIEXPORT jint JNICALL JNI_OnLoad_javafx_font(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_8;
}

JNIEXPORT jint JNICALL JNI_OnLoad_prism_common(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_8;
}
