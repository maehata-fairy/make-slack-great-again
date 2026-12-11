package msga.android;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.LocaleList;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;

import java.io.File;
import java.io.IOException;

public final class MsgaActivity extends Activity implements SurfaceHolder.Callback {
    static {
        System.loadLibrary("msga");
    }

    private static volatile MsgaActivity current;

    private MsgaView view;
    private ClipboardManager clipboard;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);

        FrameLayout root = new FrameLayout(this);
        view = new MsgaView(this);
        root.addView(view, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            nativeKeyboardVisible(insets.isVisible(WindowInsets.Type.ime()));
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        view.getHolder().addCallback(this);
        view.requestFocus();

        pushConfig(getResources().getConfiguration());
        File downloads = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        LocaleList locales = LocaleList.getDefault();
        String[] languages = new String[locales.size()];
        for (int i = 0; i < languages.length; ++i)
            languages[i] = locales.get(i).toLanguageTag();
        nativeInit(getFilesDir().getAbsolutePath(), getCacheDir().getAbsolutePath(),
                downloads != null ? downloads.getAbsolutePath() : "", languages);
    }

    @Override
    protected void onDestroy() {
        if (current == this)
            current = null;
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        nativeResumed(true);
    }

    @Override
    protected void onPause() {
        nativeResumed(false);
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        pushConfig(config);
    }

    private void pushConfig(Configuration config) {
        boolean dark = (config.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        nativeConfig(getResources().getDisplayMetrics().density, config.fontScale, dark);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {}

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        nativeSurface(holder.getSurface(), width, height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        nativeSurface(null, 0, 0);
    }


    static void showKeyboard(boolean show) {
        MsgaActivity a = current;
        if (a == null)
            return;
        a.runOnUiThread(() -> {
            InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (show) {
                a.view.requestFocus();
                imm.restartInput(a.view);
                imm.showSoftInput(a.view, 0);
            } else {
                imm.hideSoftInputFromWindow(a.view.getWindowToken(), 0);
            }
        });
    }

    static void setClipboardText(String text) {
        MsgaActivity a = current;
        if (a == null)
            return;
        a.runOnUiThread(() -> a.clipboard.setPrimaryClip(ClipData.newPlainText("msga", text)));
    }

    static String clipboardText() {
        MsgaActivity a = current;
        if (a == null)
            return null;
        ClipData clip = a.clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0)
            return null;
        CharSequence text = clip.getItemAt(0).coerceToText(a);
        return text != null ? text.toString() : null;
    }

    static boolean openUrl(String url) {
        MsgaActivity a = current;
        if (a == null)
            return false;
        Uri uri = Uri.parse(url);
        if ("file".equals(uri.getScheme())) {
            File file = a.ownFile(uri.getPath());
            if (file == null)
                return false;
            a.runOnUiThread(() -> FileViewer.show(a, file));
            return true;
        }
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }

    private File ownFile(String path) {
        if (path == null)
            return null;
        try {
            File file = new File(path).getCanonicalFile();
            for (File dir : new File[] {getCacheDir(), getFilesDir()}) {
                String root = dir.getCanonicalPath() + File.separator;
                if (file.getPath().startsWith(root) && file.isFile())
                    return file;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    static void finishApp() {
        MsgaActivity a = current;
        if (a != null)
            a.runOnUiThread(a::finishAndRemoveTask);
    }


    static native void nativeInit(String filesDir, String cacheDir, String downloadsDir, String[] languages);
    static native void nativeConfig(float density, float fontScale, boolean dark);
    static native void nativeSurface(Object surface, int width, int height);
    static native void nativeResumed(boolean resumed);
    static native void nativeKeyboardVisible(boolean visible);
    static native void nativeMotion(int action, int tool, float x, float y, int pointers, int buttons,
            int button, float wheelX, float wheelY, long timeMs, int meta);
    static native void nativeKey(boolean down, int keyCode, int scanCode, int meta, int repeat, int unicode);
    static native void nativeCommitText(String text);
    static native void nativeComposingText(String text, int cursor);
    static native void nativeDeleteSurrounding(int before, int after);

    static final class MsgaView extends SurfaceView {
        MsgaView(Context context) {
            super(context);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        private static int toolOf(MotionEvent e) {
            switch (e.getToolType(0)) {
            case MotionEvent.TOOL_TYPE_MOUSE:
                return 1;
            case MotionEvent.TOOL_TYPE_STYLUS:
            case MotionEvent.TOOL_TYPE_ERASER:
                return 2;
            default:
                return 0;
            }
        }

        private static void send(MotionEvent e) {
            nativeMotion(e.getActionMasked(), toolOf(e), e.getX(0), e.getY(0), e.getPointerCount(),
                    e.getButtonState(), e.getActionButton(),
                    e.getAxisValue(MotionEvent.AXIS_HSCROLL), e.getAxisValue(MotionEvent.AXIS_VSCROLL),
                    e.getEventTime(), e.getMetaState());
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            send(e);
            return true;
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent e) {
            send(e);
            return true;
        }

        private static boolean isSystemKey(int keyCode) {
            switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_POWER:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_APP_SWITCH:
            case KeyEvent.KEYCODE_CAMERA:
                return true;
            default:
                return false;
            }
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent e) {
            if (isSystemKey(e.getKeyCode()))
                return super.dispatchKeyEvent(e);
            if (e.getAction() == KeyEvent.ACTION_MULTIPLE) {
                String chars = e.getCharacters();
                if (chars != null)
                    nativeCommitText(chars);
                return true;
            }
            nativeKey(e.getAction() == KeyEvent.ACTION_DOWN, e.getKeyCode(), e.getScanCode(),
                    e.getMetaState(), e.getRepeatCount(), e.getUnicodeChar());
            return true;
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo out) {
            out.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            out.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_ACTION_NONE;
            return new MsgaInputConnection(this);
        }
    }

    static final class MsgaInputConnection extends BaseInputConnection {
        private String composing = "";

        MsgaInputConnection(View view) {
            super(view, true);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            composing = "";
            nativeCommitText(text.toString());
            getEditable().clear();
            return true;
        }

        @Override
        public boolean setComposingText(CharSequence text, int newCursorPosition) {
            composing = text.toString();
            nativeComposingText(composing, composing.length());
            return true;
        }

        @Override
        public boolean finishComposingText() {
            if (!composing.isEmpty()) {
                String text = composing;
                composing = "";
                nativeCommitText(text);
            }
            getEditable().clear();
            return true;
        }

        @Override
        public boolean deleteSurroundingText(int before, int after) {
            if (composing.isEmpty())
                nativeDeleteSurrounding(before, after);
            return true;
        }
    }
}
