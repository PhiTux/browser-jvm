/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */

// Natives of shared classes that each platform's AWT supplies. Most look up
// field ids for native code that this port does not have.
#include "jni.h"

#define INIT_IDS(name) \
    JNIEXPORT void JNICALL Java_java_awt_##name##_initIDs(JNIEnv* env, jclass cls) { }

INIT_IDS(AWTEvent)
INIT_IDS(Checkbox)
INIT_IDS(Component)
INIT_IDS(Container)
INIT_IDS(Cursor)
INIT_IDS(Dialog)
INIT_IDS(Event)
INIT_IDS(Frame)
INIT_IDS(Insets)
INIT_IDS(Menu)
INIT_IDS(MenuItem)
INIT_IDS(ScrollPane)
INIT_IDS(Scrollbar)
INIT_IDS(TextArea)
INIT_IDS(TrayIcon)
INIT_IDS(Window)
INIT_IDS(event_InputEvent)
INIT_IDS(event_KeyEvent)

JNIEXPORT void JNICALL Java_java_awt_AWTEvent_nativeSetSource(JNIEnv* env, jobject self, jobject peer) {
}

JNIEXPORT void JNICALL Java_java_awt_Cursor_finalizeImpl(JNIEnv* env, jclass cls, jlong data) {
}

JNIEXPORT void JNICALL Java_sun_awt_SunToolkit_closeSplashScreen(JNIEnv* env, jclass cls) {
}

// No CUPS: there are no printers, rather than an UnsatisfiedLinkError.
JNIEXPORT jboolean JNICALL Java_sun_print_CUPSPrinter_initIDs(JNIEnv* env, jclass cls) {
    return JNI_FALSE;
}
