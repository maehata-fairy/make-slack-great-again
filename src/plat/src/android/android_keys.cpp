#include "android/android_internal.h"

#include <android/input.h>
#include <android/keycodes.h>

namespace plat::android {

Key keyFromAndroid(int c) {
    if (c >= AKEYCODE_A && c <= AKEYCODE_Z)
        return Key(int(Key::A) + (c - AKEYCODE_A));
    if (c >= AKEYCODE_0 && c <= AKEYCODE_9)
        return Key(int(Key::Num0) + (c - AKEYCODE_0));
    if (c >= AKEYCODE_F1 && c <= AKEYCODE_F12)
        return Key(int(Key::F1) + (c - AKEYCODE_F1));
    if (c >= AKEYCODE_NUMPAD_0 && c <= AKEYCODE_NUMPAD_9)
        return Key(int(Key::Kp0) + (c - AKEYCODE_NUMPAD_0));
    switch (c) {
    case AKEYCODE_ESCAPE:
    case AKEYCODE_BACK:
        return Key::Escape;
    case AKEYCODE_ENTER:
        return Key::Enter;
    case AKEYCODE_TAB:
        return Key::Tab;
    case AKEYCODE_DEL:
        return Key::Backspace;
    case AKEYCODE_FORWARD_DEL:
        return Key::Delete;
    case AKEYCODE_INSERT:
        return Key::Insert;
    case AKEYCODE_MOVE_HOME:
        return Key::Home;
    case AKEYCODE_MOVE_END:
        return Key::End;
    case AKEYCODE_PAGE_UP:
        return Key::PageUp;
    case AKEYCODE_PAGE_DOWN:
        return Key::PageDown;
    case AKEYCODE_DPAD_LEFT:
        return Key::Left;
    case AKEYCODE_DPAD_RIGHT:
        return Key::Right;
    case AKEYCODE_DPAD_UP:
        return Key::Up;
    case AKEYCODE_DPAD_DOWN:
        return Key::Down;
    case AKEYCODE_SPACE:
        return Key::Space;
    case AKEYCODE_MINUS:
        return Key::Minus;
    case AKEYCODE_EQUALS:
        return Key::Equal;
    case AKEYCODE_LEFT_BRACKET:
        return Key::BracketLeft;
    case AKEYCODE_RIGHT_BRACKET:
        return Key::BracketRight;
    case AKEYCODE_BACKSLASH:
        return Key::Backslash;
    case AKEYCODE_SEMICOLON:
        return Key::Semicolon;
    case AKEYCODE_APOSTROPHE:
        return Key::Apostrophe;
    case AKEYCODE_GRAVE:
        return Key::Grave;
    case AKEYCODE_COMMA:
        return Key::Comma;
    case AKEYCODE_PERIOD:
        return Key::Period;
    case AKEYCODE_SLASH:
        return Key::Slash;
    case AKEYCODE_CAPS_LOCK:
        return Key::CapsLock;
    case AKEYCODE_SHIFT_LEFT:
        return Key::ShiftLeft;
    case AKEYCODE_SHIFT_RIGHT:
        return Key::ShiftRight;
    case AKEYCODE_CTRL_LEFT:
        return Key::ControlLeft;
    case AKEYCODE_CTRL_RIGHT:
        return Key::ControlRight;
    case AKEYCODE_ALT_LEFT:
        return Key::AltLeft;
    case AKEYCODE_ALT_RIGHT:
        return Key::AltRight;
    case AKEYCODE_META_LEFT:
        return Key::SuperLeft;
    case AKEYCODE_META_RIGHT:
        return Key::SuperRight;
    case AKEYCODE_MENU:
        return Key::Menu;
    case AKEYCODE_SYSRQ:
        return Key::PrintScreen;
    case AKEYCODE_SCROLL_LOCK:
        return Key::ScrollLock;
    case AKEYCODE_BREAK:
        return Key::Pause;
    case AKEYCODE_NUM_LOCK:
        return Key::NumLock;
    case AKEYCODE_NUMPAD_DOT:
        return Key::KpDecimal;
    case AKEYCODE_NUMPAD_DIVIDE:
        return Key::KpDivide;
    case AKEYCODE_NUMPAD_MULTIPLY:
        return Key::KpMultiply;
    case AKEYCODE_NUMPAD_SUBTRACT:
        return Key::KpSubtract;
    case AKEYCODE_NUMPAD_ADD:
        return Key::KpAdd;
    case AKEYCODE_NUMPAD_ENTER:
        return Key::KpEnter;
    case AKEYCODE_NUMPAD_EQUALS:
        return Key::KpEqual;
    case AKEYCODE_FORWARD:
        return Key::Forward;
    default:
        return Key::Unknown;
    }
}

uint32_t modsFromMeta(int m) {
    uint32_t mods = 0;
    if (m & AMETA_SHIFT_ON)
        mods |= ModShift;
    if (m & AMETA_CTRL_ON)
        mods |= ModCtrl;
    if (m & AMETA_ALT_ON)
        mods |= ModAlt;
    if (m & AMETA_META_ON)
        mods |= ModSuper;
    if (m & AMETA_CAPS_LOCK_ON)
        mods |= ModCaps;
    if (m & AMETA_NUM_LOCK_ON)
        mods |= ModNum;
    return mods;
}

} // namespace plat::android
