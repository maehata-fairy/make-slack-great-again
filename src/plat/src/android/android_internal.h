// Shared between the Android backend's files.
#pragma once

#include "core/backends.h"
#include "core/input.h"
#include "posix/posix_loop.h"

#include <android/native_window.h>
#include <mutex>
#include <optional>
#include <string>
#include <vector>

namespace plat::android {

// What the activity tells the loop, written on Java's UI thread.
struct Host {
    std::mutex     mutex;
    ANativeWindow *surface = nullptr; // held while painting into it
    int            surfaceW = 0, surfaceH = 0;
    uint64_t       surfaceSerial = 0;
    double         density   = 1.0;
    double         fontScale = 1.0;
    bool           dark      = false;
    bool           resumed   = false;
    std::string    filesDir, cacheDir, downloadsDir;
    std::vector<std::string> languages;
};
Host &host();

class AndroidApp;
// Runs fn on the App's loop; false while no App exists.
bool postToApp(prim::Fn<void(AndroidApp &)> fn);

enum class PointerTool : uint8_t { Finger, Mouse, Stylus };

// One MotionEvent: the first pointer, in physical pixels.
struct Motion {
    int         action = 0; // AMOTION_EVENT_ACTION_* (masked)
    PointerTool tool   = PointerTool::Finger;
    float       x = 0, y = 0;
    int         pointers    = 1;
    int         buttons     = 0; // AMOTION_EVENT_BUTTON_* held
    int         button      = 0; // the one ACTION_BUTTON_PRESS/RELEASE changed
    float       wheelX      = 0, wheelY = 0;
    int64_t     timeMs      = 0;
    int         metaState   = 0;
};

struct KeyInput {
    bool     down      = true;
    int      keyCode   = 0;
    int      scanCode  = 0;
    int      metaState = 0;
    int      repeat    = 0;
    uint32_t unicode   = 0;
};

Key      keyFromAndroid(int keyCode);
uint32_t modsFromMeta(int metaState);

// Calls into the activity; any thread.
namespace java {
void                       showKeyboard(bool show);
void                       setClipboardText(const std::string &utf8);
std::optional<std::string> clipboardText();
bool                       openUrl(std::string_view url);
void                       finish();
} // namespace java

class AndroidWindow;

// Finger input: a tap clicks, a quick drag scrolls, a hold presses the left button.
class TouchTracker {
public:
    struct Sink {
        prim::Fn<void(const Event &)>                   emit;
        prim::Fn<TimerId(int ms, prim::Fn<void()> fn)> after;
        prim::Fn<void(TimerId)>                         cancel;
        prim::Fn<int(Point)>                            clicks;
    };
    explicit TouchTracker(Sink sink) : _sink(std::move(sink)) {}

    void feed(int action, Point pos, int pointers, int64_t timeMs, uint32_t mods);
    void cancel();

    static constexpr double kSlop        = 8;
    static constexpr int    kHoldMs = 300;

private:
    enum class State : uint8_t { Idle, Pending, Scrolling, Pressed };
    void endScroll();

    Sink     _sink;
    State    _state = State::Idle;
    Point    _start, _last;
    uint32_t _mods      = 0;
    TimerId  _hold = 0;
};

class AndroidApp final : public BackendApp {
public:
    AndroidApp();
    ~AndroidApp() override;

    const char *backendName() const override { return "android"; }
    bool        hasWindows() const override { return false; }

    std::unique_ptr<Window> createWindow(const WindowDesc &d) override;

    void run() override { _loop.run(); }
    void quit() override;
    void pump(int timeoutMs) override { _loop.iterate(timeoutMs); }
    void post(prim::Fn<void()> fn) override { _loop.core.post(std::move(fn)); }
    TimerId addTimer(int ms, bool repeat, prim::Fn<void()> fn) override {
        return _loop.core.addTimer(ms, repeat, std::move(fn));
    }
    void     cancelTimer(TimerId id) override { _loop.core.cancelTimer(id); }
    uint64_t watchFd(int fd, uint32_t events, prim::Fn<void(uint32_t)> fn) override {
        return _loop.watch(fd, events, std::move(fn));
    }
    void unwatchFd(uint64_t id) override { _loop.unwatch(id); }

    void setClipboard(std::vector<DataItem> items, Selection sel) override;
    void requestClipboard(
        std::string_view mime, prim::Fn<void(std::optional<std::string>)> cb, Selection sel
    ) override;
    void requestClipboardMimes(prim::Fn<void(std::vector<std::string>)> cb, Selection sel) override;

    std::vector<Monitor>     monitors() const override;
    std::optional<bool>      networkOnline() const override { return std::nullopt; }
    std::string              standardDir(StandardDir d) const override;
    SystemSettings           systemSettings() const override;
    std::vector<std::string> preferredLanguages() const override;
    bool                     darkMode() const override;
    int                      doubleClickMs() const override { return 300; }
    bool                     openUrl(std::string_view url) override { return java::openUrl(url); }

    // From the JNI side, through post().
    void onSurfaceChanged();
    void onConfigChanged();
    void onResumed(bool resumed);
    void onKeyboardVisible(bool visible) { _keyboardShown = visible; }
    void onMotion(const Motion &m);
    void onKey(const KeyInput &k);
    void onCommitText(std::string text);
    void onComposingText(std::string text, int cursor);
    void onDeleteSurrounding(int before, int after);

    // AndroidWindow's.
    void   attach(AndroidWindow *w);
    void   detach(AndroidWindow *w);
    void   forget(AndroidWindow *w);
    Size   logicalSize() const;
    double scale() const { return _scale; }
    bool   isAttached(const AndroidWindow *w) const { return _top == w; }
    bool   isActive() const { return _resumed; }
    void   requestFrame(AndroidWindow *w);
    Canvas beginPaint();
    void   endPaint(const std::vector<Rect> &damage);
    void   setTextInput(AndroidWindow *w, const TextInputState &s);

private:
    void emitTo(Event e);
    void resizeBuffer();
    bool tappedNearCaret() const;
    void frameDue();
    Point toLogical(float x, float y) const;

    posix::PosixLoop             _loop;
    std::vector<AndroidWindow *> _shown; // the top one is on the surface
    AndroidWindow               *_top = nullptr;
    std::vector<uint32_t>        _buffer;
    int                          _bufW = 0, _bufH = 0;
    uint64_t                     _geomSerial = 0;
    int                          _geomW = 0, _geomH = 0;
    double                       _scale   = 1.0;
    bool                         _resumed = false;
    bool                         _framePending = false;
    TimerId                      _frameTimer   = 0;
    core::Clock::time_point      _lastFrame;
    bool                         _textInput = false, _keyboardShown = false;
    Rect                         _caret;
    Point                        _tapPos;
    core::Clock::time_point      _tapAt;
    bool                         _composing = false;
    uint32_t                     _mods      = 0;
    core::ClickCounter           _clicks;
    TouchTracker                 _touch;
    std::string                  _clipboard; // what we last set: other MIME types round-trip
    std::vector<DataItem>        _clipboardItems;
};

class AndroidWindow final : public Window {
public:
    AndroidWindow(AndroidApp *app, const WindowDesc &d);
    ~AndroidWindow() override { _app->forget(this); }

    void   setTitle(std::string_view t) override { _title = std::string(t); }
    Size   size() const override { return _app->logicalSize(); }
    double scale() const override { return _app->scale(); }
    void   setSize(Size) override {}
    void   setMinSize(Size) override {}
    void   show() override { _app->attach(this); }
    void   hide() override { _app->detach(this); }
    void   minimize() override {}
    void   setMaximized(bool) override {}
    void   setFullscreen(bool) override {}
    bool   isMaximized() const override { return true; }
    bool   isFullscreen() const override { return false; }
    bool   isActive() const override { return _app->isAttached(this) && _app->isActive(); }
    void   activate() override { _app->attach(this); }
    void   setCursor(Cursor) override {}
    void   setHitTest(prim::Fn<HitArea(Point)> fn) override { _hitTest = std::move(fn); }
    bool   hasSystemDecorations() const override { return true; }
    void   setTextInput(const TextInputState &s) override { _app->setTextInput(this, s); }
    void   requestFrame() override { _app->requestFrame(this); }
    Canvas beginPaint() override { return _app->beginPaint(); }
    void   endPaint(const std::vector<Rect> &damage) override { _app->endPaint(damage); }
    void  *nativeHandle() const override { return (void *)this; }

    TextInputState textInput;

private:
    AndroidApp              *_app;
    std::string              _title;
    prim::Fn<HitArea(Point)> _hitTest;
};

} // namespace plat::android
