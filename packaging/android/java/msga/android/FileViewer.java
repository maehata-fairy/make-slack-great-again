package msga.android;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class FileViewer {
    private static final int MAX_TEXT_BYTES = 4 * 1024 * 1024;
    private static final Set<String> TEXT_EXTENSIONS = new HashSet<>(Arrays.asList(
            "txt", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
            "properties", "gradle", "kts", "kt", "java", "c", "cc", "cpp", "h", "hpp", "m", "mm", "go",
            "rs", "py", "rb", "js", "mjs", "ts", "tsx", "jsx", "css", "scss", "sh", "bash", "zsh",
            "sql", "diff", "patch", "swift", "dart", "lua", "pl", "php", "r", "cmake", "mk", "proto"));
    private static final Set<String> MARKDOWN_EXTENSIONS =
            new HashSet<>(Arrays.asList("md", "markdown", "mdown", "mkd"));

    private enum Kind { MARKDOWN, TEXT, HTML, IMAGE, MEDIA, PDF, OTHER }

    private final Activity activity;
    private final File file;
    private final Dialog dialog;
    private final boolean dark;
    private Runnable release = () -> {};

    private FileViewer(Activity activity, File file) {
        this.activity = activity;
        this.file = file;
        this.dark = (activity.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        this.dialog = new Dialog(activity, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
    }

    static void show(Activity activity, File file) {
        new FileViewer(activity, file).open();
    }

    private void open() {
        GradientDrawable card = new GradientDrawable();
        card.setColor(dark ? 0xff1a1d21 : Color.WHITE);
        card.setCornerRadius(dp(12));
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(card);
        root.setClipToOutline(true);
        root.addView(header(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(body(), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        dialog.setContentView(root);
        dialog.setOnDismissListener(d -> release.run());
        Window window = dialog.getWindow();
        if (window != null) {
            DisplayMetrics m = activity.getResources().getDisplayMetrics();
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(Math.round(m.widthPixels * 0.9f), Math.round(m.heightPixels * 0.88f));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(0.6f);
        }
        dialog.show();
    }

    private View header() {
        LinearLayout bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(8);
        bar.setPadding(dp(16), pad, pad, pad);
        bar.setBackgroundColor(dark ? 0xff222529 : 0xfff4f4f4);

        TextView title = new TextView(activity);
        title.setText(file.getName());
        title.setTextSize(16);
        title.setTextColor(dark ? 0xffd1d2d3 : 0xff1d1c1d);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        ImageButton close = new ImageButton(activity);
        close.setImageResource(android.R.drawable.ic_menu_close_clear_cancel);
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setContentDescription(activity.getString(R.string.viewer_close));
        close.setOnClickListener(v -> dialog.dismiss());
        bar.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        return bar;
    }

    private View body() {
        try {
            switch (kindOf(file)) {
            case MARKDOWN:
                return markdownView();
            case TEXT:
                return textView();
            case HTML:
                return htmlView();
            case IMAGE:
                return imageView();
            case MEDIA:
                return mediaView();
            case PDF:
                return pdfView();
            default:
                return message(activity.getString(R.string.viewer_unsupported));
            }
        } catch (IOException | RuntimeException e) {
            Log.w("msga", "viewer: " + describe() + ": " + e);
            return message(activity.getString(R.string.viewer_failed));
        }
    }

    private String describe() {
        StringBuilder head = new StringBuilder();
        try (InputStream in = new FileInputStream(file)) {
            byte[] b = new byte[16];
            int n = in.read(b);
            for (int i = 0; i < n; ++i)
                head.append(String.format(Locale.ROOT, "%02x", b[i]));
        } catch (IOException e) {
            head.append("unreadable");
        }
        return file.getName() + " (" + file.length() + " bytes, starts " + head + ")";
    }

    private static String extensionOf(File f) {
        String name = f.getName();
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static Kind kindOf(File f) {
        String ext = extensionOf(f);
        if (MARKDOWN_EXTENSIONS.contains(ext))
            return Kind.MARKDOWN;
        if (ext.equals("html") || ext.equals("htm"))
            return Kind.HTML;
        if (ext.equals("pdf"))
            return Kind.PDF;
        if (TEXT_EXTENSIONS.contains(ext))
            return Kind.TEXT;
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime == null)
            return Kind.OTHER;
        if (mime.startsWith("image/"))
            return Kind.IMAGE;
        if (mime.startsWith("video/") || mime.startsWith("audio/"))
            return Kind.MEDIA;
        if (mime.startsWith("text/"))
            return Kind.TEXT;
        return Kind.OTHER;
    }

    private String readText() throws IOException {
        long size = file.length();
        if (size > MAX_TEXT_BYTES)
            throw new IOException("too large");
        byte[] bytes = new byte[(int) size];
        try (InputStream in = new FileInputStream(file)) {
            int at = 0;
            for (int n; at < bytes.length && (n = in.read(bytes, at, bytes.length - at)) > 0;)
                at += n;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); ++i) {
            char c = s.charAt(i);
            switch (c) {
            case '&': out.append("&amp;"); break;
            case '<': out.append("&lt;"); break;
            case '>': out.append("&gt;"); break;
            case '"': out.append("&quot;"); break;
            default: out.append(c);
            }
        }
        return out.toString();
    }

    private String page(String head, String body) {
        String fg = dark ? "#d1d2d3" : "#1d1c1d";
        String bg = dark ? "#1a1d21" : "#ffffff";
        String code = dark ? "#2c2d30" : "#f6f6f6";
        String link = dark ? "#1d9bd1" : "#1264a3";
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" + head
                + "<style>body{margin:16px 24px;color:" + fg + ";background:" + bg + ";"
                + "font-family:sans-serif;line-height:1.55;word-wrap:break-word}"
                + "a{color:" + link + "}pre,code{background:" + code + ";border-radius:4px;"
                + "font-family:monospace}pre{padding:12px;overflow-x:auto}code{padding:1px 4px}"
                + "pre code{padding:0}table{border-collapse:collapse}td,th{border:1px solid " + code
                + ";padding:4px 8px}img{max-width:100%}blockquote{margin-left:0;padding-left:12px;"
                + "border-left:4px solid " + code + "}pre.plain{white-space:pre-wrap;background:none;"
                + "padding:0}</style></head><body>" + body + "</body></html>";
    }

    private WebView webView(boolean javaScript) {
        WebView web = new WebView(activity);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(javaScript);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        web.setBackgroundColor(dark ? 0xff1a1d21 : Color.WHITE);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("http".equals(scheme) || "https".equals(scheme) || "mailto".equals(scheme)) {
                    try {
                        activity.startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (ActivityNotFoundException ignored) {
                    }
                }
                return true;
            }
        });
        release = () -> {
            web.stopLoading();
            web.destroy();
        };
        return web;
    }

    private View markdownView() throws IOException {
        String csp = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; "
                + "script-src file:; style-src 'unsafe-inline'; img-src https: data:\">";
        String body = "<textarea id=\"src\" hidden>" + escape(readText()) + "</textarea>"
                + "<div id=\"out\"></div><script src=\"marked.umd.js\"></script>"
                + "<script src=\"markdown.js\"></script>";
        WebView web = webView(true);
        web.loadDataWithBaseURL("file:///android_asset/viewer/", page(csp, body), "text/html", "utf-8", null);
        return web;
    }

    private View textView() throws IOException {
        WebView web = webView(false);
        web.loadDataWithBaseURL(null, page("", "<pre class=\"plain\">" + escape(readText()) + "</pre>"),
                "text/html", "utf-8", null);
        return web;
    }

    private View htmlView() throws IOException {
        WebView web = webView(false);
        web.setBackgroundColor(Color.WHITE);
        web.getSettings().setBlockNetworkLoads(true);
        web.loadDataWithBaseURL(null, readText(), "text/html", "utf-8", null);
        return web;
    }

    private View imageView() {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), o);
        int max = Math.max(activity.getResources().getDisplayMetrics().widthPixels,
                activity.getResources().getDisplayMetrics().heightPixels);
        o.inSampleSize = 1;
        while (Math.max(o.outWidth, o.outHeight) / o.inSampleSize > max * 2)
            o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        Bitmap bitmap = BitmapFactory.decodeFile(file.getPath(), o);
        if (bitmap == null)
            return message(activity.getString(R.string.viewer_failed));
        ImageView image = new ImageView(activity);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImageBitmap(bitmap);
        return image;
    }

    private View mediaView() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(Color.BLACK);
        FrameLayout stage = new FrameLayout(activity);
        SurfaceView screen = new SurfaceView(activity);
        stage.addView(screen, new FrameLayout.LayoutParams(1, 1, Gravity.CENTER));
        column.addView(stage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout controls = new LinearLayout(activity);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        controls.setPadding(dp(8), dp(4), dp(16), dp(4));
        ImageButton play = new ImageButton(activity);
        play.setBackgroundColor(Color.TRANSPARENT);
        play.setImageResource(android.R.drawable.ic_media_play);
        play.setEnabled(false);
        controls.addView(play, new LinearLayout.LayoutParams(dp(48), dp(48)));
        SeekBar seek = new SeekBar(activity);
        seek.setEnabled(false);
        controls.addView(seek, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView time = new TextView(activity);
        time.setTextColor(0xffd1d2d3);
        time.setTextSize(13);
        controls.addView(time, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(controls, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        CodecPlayer[] player = {null};
        Runnable tick = new Runnable() {
            @Override
            public void run() {
                CodecPlayer p = player[0];
                if (p == null)
                    return;
                int at = (int) p.positionMs(), total = (int) p.durationMs();
                seek.setMax(Math.max(total, 1));
                seek.setProgress(at);
                time.setText(clock(at) + " / " + clock(total));
                play.setImageResource(p.isPlaying() ? android.R.drawable.ic_media_pause
                                                    : android.R.drawable.ic_media_play);
                column.postDelayed(this, 250);
            }
        };
        Runnable fit = () -> {
            CodecPlayer p = player[0];
            int w = stage.getWidth(), h = stage.getHeight();
            if (p == null || w <= 0 || h <= 0)
                return;
            int vw = Math.max(p.videoWidth(), 1), vh = Math.max(p.videoHeight(), 1);
            int fw = w, fh = (int) ((long) w * vh / vw);
            if (fh > h) {
                fh = h;
                fw = (int) ((long) h * vw / vh);
            }
            ViewGroup.LayoutParams lp = screen.getLayoutParams();
            if (lp.width != fw || lp.height != fh) {
                lp.width = fw;
                lp.height = fh;
                screen.setLayoutParams(lp);
            }
        };
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> v.post(fit));
        play.setOnClickListener(v -> {
            CodecPlayer p = player[0];
            if (p == null)
                return;
            if (p.isPlaying())
                p.pause();
            else
                p.play();
        });
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && player[0] != null)
                    player[0].seekTo(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {}

            @Override
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        CodecPlayer.Listener failed = why -> column.post(() -> {
            Log.w("msga", "viewer: " + why + " for " + describe());
            column.removeCallbacks(tick);
            column.removeAllViews();
            column.addView(message(activity.getString(R.string.viewer_failed)));
        });
        screen.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                if (player[0] != null)
                    return;
                try {
                    CodecPlayer p = new CodecPlayer(file, holder.getSurface(), failed);
                    player[0] = p;
                    if (!p.hasVideo())
                        screen.setVisibility(View.INVISIBLE);
                    fit.run();
                    play.setEnabled(true);
                    seek.setEnabled(true);
                    p.start();
                    column.post(tick);
                } catch (IOException | RuntimeException e) {
                    failed.onFailed(e.toString());
                }
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                CodecPlayer p = player[0];
                player[0] = null;
                column.removeCallbacks(tick);
                if (p != null)
                    p.release();
            }
        });
        release = () -> {
            column.removeCallbacks(tick);
            CodecPlayer p = player[0];
            player[0] = null;
            if (p != null)
                p.release();
        };
        return column;
    }

    private static String clock(int ms) {
        int s = Math.max(ms, 0) / 1000;
        return s >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                         : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private View pdfView() throws IOException {
        ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        PdfRenderer renderer;
        try {
            renderer = new PdfRenderer(fd);
        } catch (IOException | RuntimeException e) {
            fd.close();
            throw e;
        }
        ListView list = new ListView(activity);
        list.setBackgroundColor(dark ? 0xff111214 : 0xffe8e8e8);
        list.setDividerHeight(dp(12));
        LruCache<Integer, Bitmap> pages = new LruCache<Integer, Bitmap>(64 * 1024 * 1024) {
            @Override
            protected int sizeOf(Integer key, Bitmap value) {
                return value.getByteCount();
            }
        };
        list.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return renderer.getPageCount();
            }

            @Override
            public Object getItem(int position) {
                return position;
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                ImageView image = convert instanceof ImageView ? (ImageView) convert : new ImageView(activity);
                image.setAdjustViewBounds(true);
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int width = Math.max(parent.getWidth(), dp(320));
                Bitmap bitmap = pages.get(position);
                if (bitmap == null || bitmap.getWidth() != width) {
                    try (PdfRenderer.Page page = renderer.openPage(position)) {
                        int height = Math.max(1, width * page.getHeight() / Math.max(1, page.getWidth()));
                        bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                        bitmap.eraseColor(Color.WHITE);
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    }
                    pages.put(position, bitmap);
                }
                image.setImageBitmap(bitmap);
                return image;
            }
        });
        release = () -> {
            pages.evictAll();
            renderer.close();
            try {
                fd.close();
            } catch (IOException ignored) {
            }
        };
        return list;
    }

    private View message(String text) {
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextSize(16);
        view.setTextColor(dark ? 0xffd1d2d3 : 0xff1d1c1d);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(24), dp(24), dp(24), dp(24));
        return view;
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }
}
