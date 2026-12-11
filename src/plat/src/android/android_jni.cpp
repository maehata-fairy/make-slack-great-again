#include "android/android_internal.h"

#include <android/log.h>
#include <android/native_window_jni.h>
#include <cstdlib>
#include <jni.h>
#include <pthread.h>
#include <sys/stat.h>
#include <unistd.h>

extern "C" int msga_main(int argc, char **argv);

namespace plat::android {

namespace {

JavaVM       *gVm       = nullptr;
jclass        gActivity = nullptr;
jmethodID     gShowKeyboard, gSetClipboard, gClipboard, gOpenUrl, gFinish;
pthread_key_t gDetachKey;
bool          gStarted = false;

void detachThread(void *) {
    if (gVm)
        gVm->DetachCurrentThread();
}

JNIEnv *env() {
    JNIEnv *e = nullptr;
    if (!gVm)
        return nullptr;
    if (gVm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6) == JNI_OK)
        return e;
    if (gVm->AttachCurrentThread(&e, nullptr) != JNI_OK)
        return nullptr;
    pthread_setspecific(gDetachKey, e);
    return e;
}

void appendUtf8(std::string &out, uint32_t c) {
    if (c < 0x80)
        out.push_back(char(c));
    else if (c < 0x800) {
        out.push_back(char(0xc0 | (c >> 6)));
        out.push_back(char(0x80 | (c & 0x3f)));
    } else if (c < 0x10000) {
        out.push_back(char(0xe0 | (c >> 12)));
        out.push_back(char(0x80 | ((c >> 6) & 0x3f)));
        out.push_back(char(0x80 | (c & 0x3f)));
    } else {
        out.push_back(char(0xf0 | (c >> 18)));
        out.push_back(char(0x80 | ((c >> 12) & 0x3f)));
        out.push_back(char(0x80 | ((c >> 6) & 0x3f)));
        out.push_back(char(0x80 | (c & 0x3f)));
    }
}

std::string fromJava(JNIEnv *e, jstring s) {
    std::string out;
    if (!s)
        return out;
    const jsize   n = e->GetStringLength(s);
    const jchar  *u = e->GetStringChars(s, nullptr);
    for (jsize i = 0; i < n; ++i) {
        uint32_t c = u[i];
        if (c >= 0xd800 && c < 0xdc00 && i + 1 < n && u[i + 1] >= 0xdc00 && u[i + 1] < 0xe000)
            c = 0x10000 + ((c - 0xd800) << 10) + (u[++i] - 0xdc00);
        appendUtf8(out, c);
    }
    e->ReleaseStringChars(s, u);
    return out;
}

jstring toJava(JNIEnv *e, std::string_view s) {
    std::u16string u;
    for (size_t i = 0; i < s.size();) {
        const auto b = uint8_t(s[i]);
        uint32_t   c;
        int        n;
        if (b < 0x80) {
            c = b, n = 1;
        } else if ((b >> 5) == 6) {
            c = b & 0x1f, n = 2;
        } else if ((b >> 4) == 14) {
            c = b & 0x0f, n = 3;
        } else if ((b >> 3) == 30) {
            c = b & 0x07, n = 4;
        } else {
            ++i;
            u.push_back(0xfffd);
            continue;
        }
        if (i + size_t(n) > s.size())
            break;
        for (int k = 1; k < n; ++k)
            c = (c << 6) | (uint8_t(s[i + size_t(k)]) & 0x3f);
        i += size_t(n);
        if (c >= 0x10000) {
            c -= 0x10000;
            u.push_back(char16_t(0xd800 + (c >> 10)));
            u.push_back(char16_t(0xdc00 + (c & 0x3ff)));
        } else {
            u.push_back(char16_t(c));
        }
    }
    return e->NewString(reinterpret_cast<const jchar *>(u.data()), jsize(u.size()));
}

void *logPump(void *arg) {
    const int fd = int(intptr_t(arg));
    char      buf[1024];
    std::string line;
    for (ssize_t n; (n = read(fd, buf, sizeof buf)) > 0;) {
        line.append(buf, size_t(n));
        for (size_t nl; (nl = line.find('\n')) != std::string::npos; line.erase(0, nl + 1))
            __android_log_write(ANDROID_LOG_INFO, "msga", line.substr(0, nl).c_str());
    }
    return nullptr;
}

void redirectOutput() {
    int fds[2];
    if (pipe(fds) != 0)
        return;
    setvbuf(stdout, nullptr, _IOLBF, 0);
    setvbuf(stderr, nullptr, _IONBF, 0);
    dup2(fds[1], 1);
    dup2(fds[1], 2);
    close(fds[1]);
    pthread_t t;
    if (pthread_create(&t, nullptr, logPump, reinterpret_cast<void *>(intptr_t(fds[0]))) == 0)
        pthread_detach(t);
}

void *runMsga(void *) {
    char  name[] = "msga";
    char *argv[] = {name, nullptr};
    const int rc = msga_main(1, argv);
    __android_log_print(ANDROID_LOG_INFO, "msga", "msga_main returned %d", rc);
    java::finish();
    _exit(rc);
}

void startMsga() {
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024);
    pthread_t t;
    if (pthread_create(&t, &attr, runMsga, nullptr) == 0)
        pthread_detach(t);
    pthread_attr_destroy(&attr);
}

} // namespace

namespace java {

void showKeyboard(bool show) {
    if (JNIEnv *e = env())
        e->CallStaticVoidMethod(gActivity, gShowKeyboard, jboolean(show));
}

void setClipboardText(const std::string &utf8) {
    JNIEnv *e = env();
    if (!e)
        return;
    jstring s = toJava(e, utf8);
    e->CallStaticVoidMethod(gActivity, gSetClipboard, s);
    e->DeleteLocalRef(s);
}

std::optional<std::string> clipboardText() {
    JNIEnv *e = env();
    if (!e)
        return std::nullopt;
    auto s = static_cast<jstring>(e->CallStaticObjectMethod(gActivity, gClipboard));
    if (!s)
        return std::nullopt;
    std::string out = fromJava(e, s);
    e->DeleteLocalRef(s);
    return out;
}

bool openUrl(std::string_view url) {
    JNIEnv *e = env();
    if (!e)
        return false;
    jstring s  = toJava(e, url);
    const bool ok = e->CallStaticBooleanMethod(gActivity, gOpenUrl, s);
    e->DeleteLocalRef(s);
    return ok;
}

void finish() {
    if (JNIEnv *e = env())
        e->CallStaticVoidMethod(gActivity, gFinish);
}

} // namespace java

} // namespace plat::android

using namespace plat::android;

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    gVm = vm;
    JNIEnv *e;
    if (vm->GetEnv(reinterpret_cast<void **>(&e), JNI_VERSION_1_6) != JNI_OK)
        return JNI_ERR;
    jclass c = e->FindClass("msga/android/MsgaActivity");
    if (!c)
        return JNI_ERR;
    gActivity     = static_cast<jclass>(e->NewGlobalRef(c));
    gShowKeyboard = e->GetStaticMethodID(c, "showKeyboard", "(Z)V");
    gSetClipboard = e->GetStaticMethodID(c, "setClipboardText", "(Ljava/lang/String;)V");
    gClipboard    = e->GetStaticMethodID(c, "clipboardText", "()Ljava/lang/String;");
    gOpenUrl      = e->GetStaticMethodID(c, "openUrl", "(Ljava/lang/String;)Z");
    gFinish       = e->GetStaticMethodID(c, "finishApp", "()V");
    pthread_key_create(&gDetachKey, detachThread);
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeInit(
    JNIEnv *e, jclass, jstring files, jstring cache, jstring downloads, jobjectArray languages
) {
    {
        std::lock_guard lock(host().mutex);
        host().filesDir     = fromJava(e, files);
        host().cacheDir     = fromJava(e, cache);
        host().downloadsDir = fromJava(e, downloads);
        host().languages.clear();
        for (jsize i = 0, n = e->GetArrayLength(languages); i < n; ++i) {
            auto s = static_cast<jstring>(e->GetObjectArrayElement(languages, i));
            host().languages.push_back(fromJava(e, s));
            e->DeleteLocalRef(s);
        }
    }
    if (gStarted)
        return;
    gStarted = true;
    redirectOutput();
    const std::string filesDir = host().filesDir, tmp = host().cacheDir + "/tmp";
    mkdir(tmp.c_str(), 0700);
    setenv("HOME", filesDir.c_str(), 1);
    setenv("TMPDIR", tmp.c_str(), 1);
    startMsga();
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeConfig(
    JNIEnv *, jclass, jfloat density, jfloat fontScale, jboolean dark
) {
    {
        std::lock_guard lock(host().mutex);
        host().density   = density;
        host().fontScale = fontScale;
        host().dark      = dark;
    }
    postToApp([](AndroidApp &app) { app.onConfigChanged(); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeSurface(
    JNIEnv *e, jclass, jobject surface, jint w, jint h
) {
    ANativeWindow *next = surface ? ANativeWindow_fromSurface(e, surface) : nullptr;
    {
        std::lock_guard lock(host().mutex);
        if (host().surface)
            ANativeWindow_release(host().surface);
        host().surface  = next;
        ++host().surfaceSerial;
        host().surfaceW = next ? w : 0;
        host().surfaceH = next ? h : 0;
    }
    if (next)
        postToApp([](AndroidApp &app) { app.onSurfaceChanged(); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeResumed(JNIEnv *, jclass, jboolean on) {
    {
        std::lock_guard lock(host().mutex);
        host().resumed = on;
    }
    postToApp([on = bool(on)](AndroidApp &app) { app.onResumed(on); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeKeyboardVisible(JNIEnv *, jclass, jboolean on) {
    postToApp([on = bool(on)](AndroidApp &app) { app.onKeyboardVisible(on); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeMotion(
    JNIEnv *,
    jclass,
    jint   action,
    jint   tool,
    jfloat x,
    jfloat y,
    jint   pointers,
    jint   buttons,
    jint   button,
    jfloat wheelX,
    jfloat wheelY,
    jlong  timeMs,
    jint   meta
) {
    Motion m{
        .action    = action,
        .tool      = PointerTool(tool),
        .x         = x,
        .y         = y,
        .pointers  = pointers,
        .buttons   = buttons,
        .button    = button,
        .wheelX    = wheelX,
        .wheelY    = wheelY,
        .timeMs    = timeMs,
        .metaState = meta,
    };
    postToApp([m](AndroidApp &app) { app.onMotion(m); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeKey(
    JNIEnv *, jclass, jboolean down, jint keyCode, jint scanCode, jint meta, jint repeat, jint unicode
) {
    KeyInput k{
        .down      = bool(down),
        .keyCode   = keyCode,
        .scanCode  = scanCode,
        .metaState = meta,
        .repeat    = repeat,
        .unicode   = uint32_t(unicode),
    };
    postToApp([k](AndroidApp &app) { app.onKey(k); });
}

JNIEXPORT void JNICALL Java_msga_android_MsgaActivity_nativeCommitText(JNIEnv *e, jclass, jstring text) {
    postToApp([t = fromJava(e, text)](AndroidApp &app) mutable { app.onCommitText(std::move(t)); });
}

JNIEXPORT void JNICALL
Java_msga_android_MsgaActivity_nativeComposingText(JNIEnv *e, jclass, jstring text, jint cursor) {
    std::string t = fromJava(e, text);
    int         bytes = 0;
    {
        const jsize  n = text ? e->GetStringLength(text) : 0;
        const jchar *u = text ? e->GetStringChars(text, nullptr) : nullptr;
        std::string  head;
        for (jsize i = 0; i < n && i < cursor; ++i) {
            uint32_t c = u[i];
            if (c >= 0xd800 && c < 0xdc00 && i + 1 < n)
                c = 0x10000 + ((c - 0xd800) << 10) + (u[++i] - 0xdc00);
            appendUtf8(head, c);
        }
        if (u)
            e->ReleaseStringChars(text, u);
        bytes = int(head.size());
    }
    postToApp([t = std::move(t), bytes](AndroidApp &app) mutable {
        app.onComposingText(std::move(t), bytes);
    });
}

JNIEXPORT void JNICALL
Java_msga_android_MsgaActivity_nativeDeleteSurrounding(JNIEnv *, jclass, jint before, jint after) {
    postToApp([before, after](AndroidApp &app) { app.onDeleteSurrounding(before, after); });
}

} // extern "C"
