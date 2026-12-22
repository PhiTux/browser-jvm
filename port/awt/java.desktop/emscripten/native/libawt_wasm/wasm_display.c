/*
 * browser-jvm: AWT for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */

// The native half of sun.awt.wasm.WasmDisplay: carries windows' pixels and
// commands to the host, and the user's input back.
//
// The host is the object Module.awt on the main runtime thread, which
// web/session-worker.js supplies where there is a page:
//   screen()                                    width << 16 | height
//   send(op, window, a, b, c, d, text)          a command; text is a string or null
//   present(window, address, stride, width, height, x, y, w, h)
//                                               pixels, RGBA, of which the
//                                               rectangle x, y, w, h changed
// It calls awt_text and awt_event for input, and awt_presented once it can
// take a window's next pixels. Without Module.awt, AWT is headless.
#include <errno.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <emscripten/em_asm.h>
#include <emscripten/emscripten.h>

#include "jni.h"
#include "jni_util.h"
#include "sun_awt_wasm_WasmDisplay.h"

#define EVENT_LENGTH sun_awt_wasm_WasmDisplay_EVENT_LENGTH

JNIEXPORT jint JNICALL JNI_OnLoad_awt_wasm(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_8;
}

// ---- input ----

typedef struct Event {
    struct Event* next;
    int data[EVENT_LENGTH];
    uint16_t* text;
    int length;
} Event;

static pthread_mutex_t queueLock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t arrived = PTHREAD_COND_INITIALIZER;
static Event *first, *last;
static uint16_t* newText; // for the next event; the host's thread only
static int newTextLength;

// The text of the event nextEvent returned last. The toolkit thread only.
static uint16_t* text;
static int textLength;

// Room for so many UTF-16 units, the text of the next event.
EMSCRIPTEN_KEEPALIVE uint16_t* awt_text(int length) {
    free(newText);
    newTextLength = length;
    return newText = malloc(length * sizeof(uint16_t) + 1);
}

EMSCRIPTEN_KEEPALIVE void awt_event(int type, int window, int a, int b, int c, int d, int e, int f, int g) {
    int data[EVENT_LENGTH] = {type, window, a, b, c, d, e, f, g};
    pthread_mutex_lock(&queueLock);
    if (type == sun_awt_wasm_WasmDisplay_MOUSE && last && last->data[0] == type && last->data[1] == window
        && (a == 503 || a == 506) && last->data[2] == a && last->data[6] == e) {
        // A move that nobody has seen yet: only the latest matters.
        memcpy(last->data, data, sizeof data);
    } else {
        Event* event = calloc(1, sizeof(Event));
        memcpy(event->data, data, sizeof data);
        event->text = newText;
        event->length = newTextLength;
        newText = NULL;
        newTextLength = 0;
        if (last) last->next = event;
        else first = event;
        last = event;
    }
    pthread_cond_signal(&arrived);
    pthread_mutex_unlock(&queueLock);
}

JNIEXPORT jboolean JNICALL
Java_sun_awt_wasm_WasmDisplay_nextEvent(JNIEnv* env, jclass cls, jintArray into, jint millis) {
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_nsec += (millis % 1000) * 1000000L;
    until.tv_sec += millis / 1000 + until.tv_nsec / 1000000000L;
    until.tv_nsec %= 1000000000L;

    pthread_mutex_lock(&queueLock);
    while (!first && pthread_cond_timedwait(&arrived, &queueLock, &until) != ETIMEDOUT) { }
    Event* event = first;
    if (event && !(first = event->next)) last = NULL;
    pthread_mutex_unlock(&queueLock);

    if (!event) return JNI_FALSE;
    free(text);
    text = event->text;
    textLength = event->length;
    (*env)->SetIntArrayRegion(env, into, 0, EVENT_LENGTH, event->data);
    free(event);
    return JNI_TRUE;
}

JNIEXPORT jstring JNICALL Java_sun_awt_wasm_WasmDisplay_eventText(JNIEnv* env, jclass cls) {
    static const jchar empty;
    return (*env)->NewString(env, text ? text : &empty, textLength);
}

// ---- commands ----

JNIEXPORT jboolean JNICALL Java_sun_awt_wasm_WasmDisplay_isAvailable(JNIEnv* env, jclass cls) {
    return MAIN_THREAD_EM_ASM_INT({ return Module["awt"] ? 1 : 0; }) != 0;
}

JNIEXPORT jint JNICALL Java_sun_awt_wasm_WasmDisplay_screenSize(JNIEnv* env, jclass cls) {
    return MAIN_THREAD_EM_ASM_INT({ return Module["awt"].screen(); });
}

typedef struct Window {
    struct Window* next;
    int id, width, height;
    uint32_t* pixels;   // as the page has them, RGBA
    atomic_int waiting; // the page has not taken the last ones yet
} Window;

static pthread_mutex_t windowsLock = PTHREAD_MUTEX_INITIALIZER;
static Window* windows;

static void forget(int id) {
    pthread_mutex_lock(&windowsLock);
    for (Window** at = &windows; *at; at = &(*at)->next) {
        if ((*at)->id != id) continue;
        Window* gone = *at;
        *at = gone->next;
        free(gone->pixels);
        free(gone);
        break;
    }
    pthread_mutex_unlock(&windowsLock);
}

JNIEXPORT void JNICALL
Java_sun_awt_wasm_WasmDisplay_send(JNIEnv* env, jclass cls, jint op, jint window, jint a, jint b, jint c, jint d,
                                   jstring string) {
    if (op == sun_awt_wasm_WasmDisplay_DISPOSE) forget(window);
    const jchar* chars = string ? (*env)->GetStringChars(env, string, NULL) : NULL;
    int length = chars ? (*env)->GetStringLength(env, string) : -1;
    MAIN_THREAD_EM_ASM({
        let text = null;
        if ($7 >= 0) {
            text = "";
            const units = new Uint16Array(wasmMemory.buffer, $6, $7);
            for (let i = 0; i < units.length; i++) text += String.fromCharCode(units[i]);
        }
        Module["awt"].send($0, $1, $2, $3, $4, $5, text);
    }, op, window, a, b, c, d, chars, length);
    if (chars) (*env)->ReleaseStringChars(env, string, chars);
}

// ---- pixels ----

EMSCRIPTEN_KEEPALIVE void awt_presented(int id) {
    pthread_mutex_lock(&windowsLock);
    for (Window* w = windows; w; w = w->next) {
        if (w->id == id) atomic_store(&w->waiting, 0);
    }
    pthread_mutex_unlock(&windowsLock);
}

// Calls for one window come one at a time (WasmWindow.surfaceLock), and not
// after its disposal.
JNIEXPORT jboolean JNICALL
Java_sun_awt_wasm_WasmDisplay_present(JNIEnv* env, jclass cls, jint id, jintArray array, jint width, jint height,
                                      jboolean opaque) {
    pthread_mutex_lock(&windowsLock);
    Window* w = windows;
    while (w && w->id != id) w = w->next;
    if (!w) {
        w = calloc(1, sizeof(Window));
        w->id = id;
        w->next = windows;
        windows = w;
    }
    pthread_mutex_unlock(&windowsLock);
    if (atomic_load(&w->waiting)) return JNI_FALSE;

    int all = w->width != width || w->height != height;
    if (all) {
        free(w->pixels);
        w->pixels = malloc((size_t)width * height * 4);
        w->width = width;
        w->height = height;
        if (!w->pixels) {
            w->width = 0;
            return JNI_TRUE; // no memory: nothing to show, now or later
        }
    }
    uint32_t alpha = opaque ? 0xff000000u : 0;
    int left = width, top = height, right = 0, bottom = 0;
    const uint32_t* source = (*env)->GetPrimitiveArrayCritical(env, array, NULL);
    if (!source) return JNI_FALSE;
    for (int y = 0; y < height; y++) {
        const uint32_t* from = source + (size_t)y * width;
        uint32_t* to = w->pixels + (size_t)y * width;
        int x0 = width, x1 = 0;
        for (int x = 0; x < width; x++) {
            uint32_t argb = from[x] | alpha;
            uint32_t rgba = (argb & 0xff00ff00u) | ((argb >> 16) & 0xff) | ((argb & 0xff) << 16);
            if (all || to[x] != rgba) {
                to[x] = rgba;
                if (x < x0) x0 = x;
                x1 = x + 1;
            }
        }
        if (x1) {
            if (x0 < left) left = x0;
            if (x1 > right) right = x1;
            if (y < top) top = y;
            bottom = y + 1;
        }
    }
    (*env)->ReleasePrimitiveArrayCritical(env, array, (void*)source, JNI_ABORT);
    if (!bottom) return JNI_TRUE; // drawn, but the same as before

    atomic_store(&w->waiting, 1);
    MAIN_THREAD_EM_ASM({
        Module["awt"].present($0, $1, $2, $3, $4, $5, $6, $7, $8);
    }, id, w->pixels, width * 4, width, height, left, top, right - left, bottom - top);
    return JNI_TRUE;
}

// ---- natives of shared classes that each platform supplies ----

JNIEXPORT void JNICALL Java_sun_awt_SunToolkit_closeSplashScreen(JNIEnv* env, jclass cls) {
}

// No CUPS: there are no printers, rather than an UnsatisfiedLinkError.
JNIEXPORT jboolean JNICALL Java_sun_print_CUPSPrinter_initIDs(JNIEnv* env, jclass cls) {
    return JNI_FALSE;
}
