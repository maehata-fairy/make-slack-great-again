#include "android/android_internal.h"
#include "core/pacing.h"

#include <algorithm>
#include <android/input.h>
#include <android/keycodes.h>
#include <atomic>
#include <cmath>
#include <cstring>

namespace plat::android {

namespace {

std::mutex  gAppMutex;
AndroidApp *gApp = nullptr;

constexpr int kFrameMs = 16;

uint32_t toRgba(uint32_t argb) {
    return (argb & 0xff00ff00u) | ((argb >> 16) & 0xffu) | ((argb & 0xffu) << 16);
}

Button buttonOf(int androidButton) {
    switch (androidButton) {
    case AMOTION_EVENT_BUTTON_SECONDARY:
        return Button::Right;
    case AMOTION_EVENT_BUTTON_TERTIARY:
        return Button::Middle;
    case AMOTION_EVENT_BUTTON_BACK:
        return Button::Back;
    case AMOTION_EVENT_BUTTON_FORWARD:
        return Button::Forward;
    default:
        return Button::Left;
    }
}

} // namespace

Host &host() {
    static Host h;
    return h;
}

bool postToApp(prim::Fn<void(AndroidApp &)> fn) {
    std::lock_guard lock(gAppMutex);
    if (!gApp)
        return false;
    AndroidApp *app = gApp;
    app->post([app, fn = std::move(fn)]() mutable { fn(*app); });
    return true;
}

AndroidWindow::AndroidWindow(AndroidApp *app, const WindowDesc &d) : _app(app), _title(d.title) {
    if (d.visible)
        _app->attach(this);
}

AndroidApp::AndroidApp()
    : _touch(TouchTracker::Sink{
          .emit   = [this](const Event &e) { emitTo(e); },
          .after  = [this](int ms, prim::Fn<void()> fn) { return addTimer(ms, false, std::move(fn)); },
          .cancel = [this](TimerId id) { cancelTimer(id); },
          .clicks =
              [this](Point p) {
                  _tapPos           = p;
                  _tapAt            = core::Clock::now();
                  const double slop = TouchTracker::kSlop * 2;
                  return _clicks.press(
                      int(Button::Left), p.x, p.y, core::monotonicMs(), uint32_t(doubleClickMs()), slop,
                      slop
                  );
              },
      }) {
    {
        std::lock_guard lock(host().mutex);
        _scale   = host().density > 0 ? host().density : 1.0;
        _resumed = host().resumed;
    }
    std::lock_guard lock(gAppMutex);
    gApp = this;
}

AndroidApp::~AndroidApp() {
    {
        std::lock_guard lock(gAppMutex);
        gApp = nullptr;
    }
    _loop.core.shutdown();
}

void AndroidApp::quit() {
    _loop.quit();
}

std::unique_ptr<Window> AndroidApp::createWindow(const WindowDesc &d) {
    return std::make_unique<AndroidWindow>(this, d);
}


void AndroidApp::attach(AndroidWindow *w) {
    _shown.erase(std::remove(_shown.begin(), _shown.end(), w), _shown.end());
    _shown.push_back(w);
    if (_top == w)
        return;
    AndroidWindow *was = _top;
    _top               = w;
    if (was)
        emit({.type = EventType::FocusOut, .window = was});
    resizeBuffer();
    emitTo({.type = EventType::Resized});
    if (_resumed)
        emitTo({.type = EventType::FocusIn});
    requestFrame(w);
    setTextInput(w, w->textInput);
}

void AndroidApp::detach(AndroidWindow *w) {
    _shown.erase(std::remove(_shown.begin(), _shown.end(), w), _shown.end());
    if (_top != w)
        return;
    _top = nullptr;
    if (!_shown.empty())
        attach(_shown.back());
    else
        setTextInput(nullptr, {});
}

void AndroidApp::forget(AndroidWindow *w) {
    detach(w);
}

Size AndroidApp::logicalSize() const {
    return {int(std::lround(_bufW / _scale)), int(std::lround(_bufH / _scale))};
}

Point AndroidApp::toLogical(float x, float y) const {
    return {x / _scale, y / _scale};
}

void AndroidApp::emitTo(Event e) {
    if (!_top)
        return;
    e.window = _top;
    emit(e);
}


void AndroidApp::resizeBuffer() {
    int w, h;
    {
        std::lock_guard lock(host().mutex);
        w = host().surfaceW;
        h = host().surfaceH;
    }
    if (w <= 0 || h <= 0) {
        w = std::max(_bufW, 1);
        h = std::max(_bufH, 1);
    }
    if (w == _bufW && h == _bufH && !_buffer.empty())
        return;
    _bufW = w;
    _bufH = h;
    _buffer.assign(size_t(w) * size_t(h), 0xff000000u);
}

void AndroidApp::requestFrame(AndroidWindow *w) {
    if (w != _top || _framePending)
        return;
    _framePending   = true;
    const auto now  = core::Clock::now();
    const auto next = _lastFrame + std::chrono::milliseconds(kFrameMs);
    const int  wait = next > now ? int(std::chrono::ceil<std::chrono::milliseconds>(next - now).count())
                                 : 0;
    _frameTimer     = addTimer(wait, false, [this] { frameDue(); });
}

void AndroidApp::frameDue() {
    _frameTimer   = 0;
    _framePending = false;
    _lastFrame    = core::Clock::now();
    emitTo({.type = EventType::Frame});
}

Canvas AndroidApp::beginPaint() {
    if (_buffer.empty())
        resizeBuffer();
    return {_buffer.data(), _bufW, _bufH, _bufW, _scale};
}

void AndroidApp::endPaint(const std::vector<Rect> &damage) {
    std::lock_guard lock(host().mutex);
    ANativeWindow  *surface = host().surface;
    if (!surface || host().surfaceW != _bufW || host().surfaceH != _bufH)
        return;
    if (host().surfaceSerial != _geomSerial || _geomW != _bufW || _geomH != _bufH) {
        ANativeWindow_setBuffersGeometry(surface, _bufW, _bufH, WINDOW_FORMAT_RGBX_8888);
        _geomSerial  = host().surfaceSerial;
        _geomW       = _bufW;
        _geomH       = _bufH;
    }

    ARect dirty{0, 0, _bufW, _bufH};
    if (!damage.empty()) {
        int l = _bufW, t = _bufH, r = 0, b = 0;
        for (const Rect &d : damage) {
            l = std::min(l, d.x);
            t = std::min(t, d.y);
            r = std::max(r, d.x + d.w);
            b = std::max(b, d.y + d.h);
        }
        dirty = {std::max(l, 0), std::max(t, 0), std::min(r, _bufW), std::min(b, _bufH)};
        if (dirty.left >= dirty.right || dirty.top >= dirty.bottom)
            return;
    }
    ANativeWindow_Buffer out;
    if (ANativeWindow_lock(surface, &out, &dirty) != 0)
        return;
    const int x0 = std::max(0, dirty.left), y0 = std::max(0, dirty.top);
    const int x1 = std::min({dirty.right, _bufW, out.width});
    const int y1 = std::min({dirty.bottom, _bufH, out.height});
    auto     *dst = static_cast<uint32_t *>(out.bits);
    for (int y = y0; y < y1; ++y) {
        const uint32_t *s = _buffer.data() + size_t(y) * size_t(_bufW);
        uint32_t       *d = dst + size_t(y) * size_t(out.stride);
        for (int x = x0; x < x1; ++x)
            d[x] = toRgba(s[x]);
    }
    ANativeWindow_unlockAndPost(surface);
}


void AndroidApp::onSurfaceChanged() {
    const int oldW = _bufW, oldH = _bufH;
    resizeBuffer();
    if (_bufW != oldW || _bufH != oldH)
        emitTo({.type = EventType::Resized});
    else if (!_buffer.empty()) {
        std::vector<Rect> all;
        endPaint(all);
    }
    if (_top)
        requestFrame(_top);
}

void AndroidApp::onConfigChanged() {
    double density;
    {
        std::lock_guard lock(host().mutex);
        density = host().density > 0 ? host().density : 1.0;
    }
    if (density != _scale) {
        _scale = density;
        emitTo({.type = EventType::Resized});
    }
    for (AndroidWindow *w : _shown)
        emit({.type = EventType::ThemeChanged, .window = w});
    if (_top)
        requestFrame(_top);
}

void AndroidApp::onResumed(bool resumed) {
    if (resumed == _resumed)
        return;
    _resumed = resumed;
    emitTo({.type = resumed ? EventType::FocusIn : EventType::FocusOut});
    emitTo({.type = EventType::StateChanged});
    if (resumed) {
        if (_top)
            requestFrame(_top);
        if (_keyboardShown)
            java::showKeyboard(true);
    }
}

void AndroidApp::onMotion(const Motion &m) {
    const Point    pos  = toLogical(m.x, m.y);
    const uint32_t mods = modsFromMeta(m.metaState);
    if (m.tool != PointerTool::Mouse) {
        _touch.feed(m.action, pos, m.pointers, m.timeMs, mods);
        if (m.action == AMOTION_EVENT_ACTION_UP && _textInput && !_keyboardShown && tappedNearCaret()) {
            _keyboardShown = true;
            java::showKeyboard(true);
        }
        return;
    }
    switch (m.action) {
    case AMOTION_EVENT_ACTION_HOVER_ENTER:
        emitTo({.type = EventType::PointerEnter, .pos = pos, .mods = mods});
        break;
    case AMOTION_EVENT_ACTION_HOVER_EXIT:
        if (!m.buttons)
            emitTo({.type = EventType::PointerLeave, .pos = pos, .mods = mods});
        break;
    case AMOTION_EVENT_ACTION_HOVER_MOVE:
    case AMOTION_EVENT_ACTION_MOVE:
        emitTo({.type = EventType::PointerMove, .pos = pos, .mods = mods});
        break;
    case AMOTION_EVENT_ACTION_BUTTON_PRESS: {
        const Button b      = buttonOf(m.button);
        const int    clicks = _clicks.press(
            int(b), pos.x, pos.y, uint32_t(m.timeMs), uint32_t(doubleClickMs()), 4, 4
        );
        emitTo({.type = EventType::PointerDown, .pos = pos, .button = b, .clicks = clicks, .mods = mods});
        break;
    }
    case AMOTION_EVENT_ACTION_BUTTON_RELEASE:
        emitTo({.type = EventType::PointerUp, .pos = pos, .button = buttonOf(m.button), .mods = mods});
        break;
    case AMOTION_EVENT_ACTION_SCROLL:
        emitTo(
            {.type = EventType::Scroll, .pos = pos, .dx = m.wheelX, .dy = -m.wheelY, .mods = mods}
        );
        break;
    default:
        break;
    }
}

void AndroidApp::onKey(const KeyInput &k) {
    const Key key = keyFromAndroid(k.keyCode);
    _mods         = modsFromMeta(k.metaState);
    emitTo(
        {.type     = k.down ? EventType::KeyDown : EventType::KeyUp,
         .key      = key,
         .scancode = uint32_t(k.scanCode),
         .mods     = _mods,
         .repeat   = k.down && k.repeat > 0}
    );
    if (!k.down || !_textInput || !k.unicode || (_mods & (ModCtrl | ModAlt | ModSuper)))
        return;
    if (k.unicode < 0x20 || k.unicode == 0x7f)
        return;
    std::string    t;
    const uint32_t c = k.unicode;
    if (c < 0x80)
        t.push_back(char(c));
    else if (c < 0x800) {
        t.push_back(char(0xc0 | (c >> 6)));
        t.push_back(char(0x80 | (c & 0x3f)));
    } else if (c < 0x10000) {
        t.push_back(char(0xe0 | (c >> 12)));
        t.push_back(char(0x80 | ((c >> 6) & 0x3f)));
        t.push_back(char(0x80 | (c & 0x3f)));
    } else {
        t.push_back(char(0xf0 | (c >> 18)));
        t.push_back(char(0x80 | ((c >> 12) & 0x3f)));
        t.push_back(char(0x80 | ((c >> 6) & 0x3f)));
        t.push_back(char(0x80 | (c & 0x3f)));
    }
    emitTo({.type = EventType::TextInput, .text = std::move(t)});
}

void AndroidApp::onCommitText(std::string text) {
    if (_composing) {
        _composing = false;
        emitTo({.type = EventType::TextPreedit});
    }
    if (!text.empty())
        emitTo({.type = EventType::TextInput, .text = std::move(text)});
}

void AndroidApp::onComposingText(std::string text, int cursor) {
    _composing = !text.empty();
    Event e{.type = EventType::TextPreedit, .text = std::move(text)};
    if (_composing) {
        const int at         = cursor < 0 ? 0 : std::min(cursor, int(e.text.size()));
        e.preeditCursorBegin = at;
        e.preeditCursorEnd   = at;
    }
    emitTo(std::move(e));
}

void AndroidApp::onDeleteSurrounding(int before, int after) {
    for (int i = 0; i < before; ++i) {
        emitTo({.type = EventType::KeyDown, .key = Key::Backspace});
        emitTo({.type = EventType::KeyUp, .key = Key::Backspace});
    }
    for (int i = 0; i < after; ++i) {
        emitTo({.type = EventType::KeyDown, .key = Key::Delete});
        emitTo({.type = EventType::KeyUp, .key = Key::Delete});
    }
}

bool AndroidApp::tappedNearCaret() const {
    if (core::Clock::now() - _tapAt > std::chrono::milliseconds(500))
        return false;
    const double margin = std::max(_caret.h, 32);
    return _tapPos.x >= _caret.x - 64 && _tapPos.y >= _caret.y - margin &&
           _tapPos.y <= _caret.y + _caret.h + margin;
}

void AndroidApp::setTextInput(AndroidWindow *w, const TextInputState &s) {
    if (w)
        w->textInput = s;
    if (w && w != _top)
        return;
    const bool on = w && s.enabled;
    if (!on) {
        if (_composing) {
            _composing = false;
            emitTo({.type = EventType::TextPreedit});
        }
        _textInput = false;
        if (_keyboardShown) {
            _keyboardShown = false;
            java::showKeyboard(false);
        }
        return;
    }
    const bool changed = !_textInput || !(s.caret == _caret);
    _textInput         = true;
    _caret             = s.caret;
    if (changed && tappedNearCaret()) {
        _keyboardShown = true;
        java::showKeyboard(true);
    }
}


void AndroidApp::setClipboard(std::vector<DataItem> items, Selection sel) {
    if (sel != Selection::Clipboard)
        return;
    for (const DataItem &i : items)
        if (i.mime.rfind("text/plain", 0) == 0) {
            java::setClipboardText(i.data);
            _clipboard = i.data;
            break;
        }
    _clipboardItems = std::move(items);
}

void AndroidApp::requestClipboard(
    std::string_view mime, prim::Fn<void(std::optional<std::string>)> cb, Selection sel
) {
    std::optional<std::string> out;
    if (sel == Selection::Clipboard) {
        const std::optional<std::string> text = java::clipboardText();
        if (mime.rfind("text/plain", 0) == 0)
            out = text;
        else if (text && *text == _clipboard)
            for (const DataItem &i : _clipboardItems)
                if (i.mime == mime)
                    out = i.data;
    }
    post([cb = std::move(cb), out = std::move(out)]() mutable { cb(std::move(out)); });
}

void AndroidApp::requestClipboardMimes(prim::Fn<void(std::vector<std::string>)> cb, Selection sel) {
    std::vector<std::string> mimes;
    if (sel == Selection::Clipboard) {
        const std::optional<std::string> text = java::clipboardText();
        if (text && *text == _clipboard)
            for (const DataItem &i : _clipboardItems)
                mimes.push_back(i.mime);
        else if (text)
            mimes.emplace_back("text/plain;charset=utf-8");
    }
    post([cb = std::move(cb), mimes = std::move(mimes)]() mutable { cb(std::move(mimes)); });
}

std::vector<Monitor> AndroidApp::monitors() const {
    const Size s = logicalSize();
    Monitor    m{.id = 1, .name = "display", .scale = _scale, .primary = true};
    m.bounds   = {0, 0, s.w, s.h};
    m.workArea = m.bounds;
    return {m};
}

std::string AndroidApp::standardDir(StandardDir d) const {
    std::lock_guard lock(host().mutex);
    switch (d) {
    case StandardDir::Cache:
        return host().cacheDir;
    case StandardDir::Temp:
        return host().cacheDir + "/tmp";
    case StandardDir::Downloads:
    case StandardDir::Desktop:
    case StandardDir::Documents:
    case StandardDir::Pictures:
        return host().downloadsDir.empty() ? host().filesDir : host().downloadsDir;
    default:
        return host().filesDir;
    }
}

SystemSettings AndroidApp::systemSettings() const {
    SystemSettings s;
    std::lock_guard lock(host().mutex);
    s.textScale = host().fontScale > 0 ? host().fontScale : 1.0;
    return s;
}

std::vector<std::string> AndroidApp::preferredLanguages() const {
    std::lock_guard lock(host().mutex);
    return host().languages;
}

bool AndroidApp::darkMode() const {
    std::lock_guard lock(host().mutex);
    return host().dark;
}

} // namespace plat::android

namespace plat {
std::unique_ptr<App> createAndroidApp(std::string *) {
    return std::make_unique<android::AndroidApp>();
}
} // namespace plat
