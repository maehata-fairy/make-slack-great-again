#include "android/android_internal.h"

#include <android/input.h>
#include <cmath>

namespace plat::android {

void TouchTracker::feed(int action, Point pos, int pointers, int64_t timeMs, uint32_t mods) {
    (void)timeMs;
    _mods = mods;
    switch (action) {
    case AMOTION_EVENT_ACTION_DOWN:
        cancel();
        _state = State::Pending;
        _start = _last = pos;
        _sink.emit({.type = EventType::PointerMove, .pos = pos, .mods = mods});
        _hold = _sink.after(kHoldMs, [this] {
            _hold = 0;
            if (_state != State::Pending)
                return;
            _state = State::Pressed;
            _sink.emit(
                {.type   = EventType::PointerDown,
                 .pos    = _last,
                 .button = Button::Left,
                 .clicks = _sink.clicks(_last),
                 .mods   = _mods}
            );
        });
        break;
    case AMOTION_EVENT_ACTION_POINTER_DOWN:
        if (_state == State::Pending) {
            _sink.cancel(_hold);
            _hold = 0;
            _state     = State::Scrolling;
            _sink.emit({.type = EventType::Scroll, .pos = _last, .precise = true, .mods = mods, .phase = ScrollPhase::Begin});
        }
        break;
    case AMOTION_EVENT_ACTION_MOVE: {
        if (_state == State::Pending) {
            if (std::hypot(pos.x - _start.x, pos.y - _start.y) < kSlop)
                break;
            _sink.cancel(_hold);
            _hold = 0;
            _state     = State::Scrolling;
            _sink.emit(
                {.type    = EventType::Scroll,
                 .pos     = pos,
                 .dx      = _last.x - pos.x,
                 .dy      = _last.y - pos.y,
                 .precise = true,
                 .mods    = mods,
                 .phase   = ScrollPhase::Begin}
            );
            _last = pos;
        } else if (_state == State::Pressed) {
            _last = pos;
            _sink.emit({.type = EventType::PointerMove, .pos = pos, .mods = mods});
        } else if (_state == State::Scrolling) {
            if (pos.x == _last.x && pos.y == _last.y)
                break;
            _sink.emit(
                {.type    = EventType::Scroll,
                 .pos     = pos,
                 .dx      = _last.x - pos.x,
                 .dy      = _last.y - pos.y,
                 .precise = true,
                 .mods    = mods,
                 .phase   = ScrollPhase::Update}
            );
            _last = pos;
        }
        break;
    }
    case AMOTION_EVENT_ACTION_UP:
        _sink.cancel(_hold);
        _hold = 0;
        if (_state == State::Pending) {
            const int clicks = _sink.clicks(_start);
            _sink.emit({.type = EventType::PointerDown, .pos = _start, .button = Button::Left, .clicks = clicks, .mods = mods});
            _sink.emit({.type = EventType::PointerUp, .pos = _start, .button = Button::Left, .mods = mods});
        } else if (_state == State::Scrolling) {
            endScroll();
        } else if (_state == State::Pressed) {
            _sink.emit({.type = EventType::PointerUp, .pos = pos, .button = Button::Left, .mods = mods});
        }
        _state = State::Idle;
        break;
    case AMOTION_EVENT_ACTION_CANCEL:
        cancel();
        break;
    default:
        break;
    }
    (void)pointers;
}

void TouchTracker::endScroll() {
    _sink.emit({.type = EventType::Scroll, .pos = _last, .precise = true, .mods = _mods, .phase = ScrollPhase::End});
}

void TouchTracker::cancel() {
    if (_hold) {
        _sink.cancel(_hold);
        _hold = 0;
    }
    if (_state == State::Scrolling)
        endScroll();
    else if (_state == State::Pressed)
        _sink.emit({.type = EventType::PointerUp, .pos = _last, .button = Button::Left, .mods = _mods});
    _state = State::Idle;
}

} // namespace plat::android
