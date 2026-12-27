package com.bare.launcher;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** "Continue watching" carousel fed by the Watch Next rows that Nuvio publishes to Android TV. */
final class ContinueWatchingRow extends HorizontalScrollView {

    /** Where the D-pad goes when it leaves the row. */
    interface Exits {
        void up();
        void down();
    }

    static final String PERMISSION = "android.permission.READ_TV_LISTINGS";
    private static final Uri WATCH_NEXT = Uri.parse("content://android.media.tv/watch_next_program");
    private static final Uri PREVIEW = Uri.parse("content://android.media.tv/preview_program");
    private static final String ARC_PACKAGE = "com.nuvio.tv.test";
    private static final String SOURCE_PREFIX = "com.nuvio";
    private static final int MAX_ITEMS = 20;
    private static final int MAX_IMAGE_BYTES = 6 * 1024 * 1024;

    private static final class Item {
        String pkg, title, subtitle, art, intent;
        long position, duration, order;
    }

    private final Activity activity;
    private final Exits exits;
    private final LinearLayout strip;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService query = Executors.newSingleThreadExecutor();
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(8 * 1024) {
        @Override protected int sizeOf(String key, Bitmap b) { return b.getByteCount() / 1024; }
    };
    private String shownSignature = "";
    private boolean observing;
    private boolean suppressed;
    private final Runnable reload = this::reload;
    private final ContentObserver observer = new ContentObserver(ui) {
        @Override public void onChange(boolean selfChange) {
            ui.removeCallbacks(reload);
            ui.postDelayed(reload, 500);
        }
    };

    private final int tileW, tileH, corner, stroke;

    /** Sizes come from the app bar so both rows share one style. */
    ContinueWatchingRow(Activity activity, Exits exits, int tileW, int tileH, int corner, int stroke) {
        super(activity);
        this.activity = activity;
        this.exits = exits;
        this.tileW = tileW;
        this.tileH = tileH;
        this.corner = corner;
        this.stroke = stroke;
        setHorizontalScrollBarEnabled(false);
        setClipToPadding(false);
        setClipChildren(false);
        setPadding(dp(24), dp(10), dp(24), dp(4));
        strip = new LinearLayout(activity);
        strip.setClipChildren(false);
        strip.setClipToPadding(false);
        strip.setAlpha(0f); // invisible until the remote is on it
        addView(strip);
        setVisibility(GONE);
    }

    /** Keeps the row hidden while the app drawer covers the home screen. */
    void setSuppressed(boolean value) {
        suppressed = value;
        applyVisibility();
    }

    private void applyVisibility() {
        setVisibility(!hasItems() ? GONE : suppressed ? INVISIBLE : VISIBLE);
    }

    boolean hasItems() { return strip.getChildCount() > 0; }

    void focusRow() {
        if (hasItems()) strip.getChildAt(0).requestFocus();
    }

    void start() {
        if (!observing) {
            try {
                activity.getContentResolver().registerContentObserver(WATCH_NEXT, true, observer);
                observing = true;
            } catch (RuntimeException ignored) {
                // No TV provider on this device (for example Fire TV).
            }
        }
        reload();
    }

    void stop() {
        ui.removeCallbacks(reload);
        if (observing) {
            activity.getContentResolver().unregisterContentObserver(observer);
            observing = false;
        }
    }

    void destroy() {
        stop();
        query.shutdownNow();
        images.shutdownNow();
    }

    void reload() {
        if (query.isShutdown()) return;
        if (activity.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            show(Collections.<Item>emptyList());
            return;
        }
        final ContentResolver resolver = activity.getContentResolver();
        query.execute(() -> {
            final List<Item> items = read(resolver);
            ui.post(() -> show(items));
        });
    }

    /**
     * Arc's own Continue Watching channel comes first, because some TVs fail on the Watch Next table.
     * Watch Next is the fallback.
     */
    private static List<Item> read(ContentResolver resolver) {
        // Only Arc's package here: other Nuvio apps may publish channels that are not watch history.
        List<Item> items = read(resolver, PREVIEW, ARC_PACKAGE, "weight");
        return items.isEmpty()
                ? read(resolver, WATCH_NEXT, SOURCE_PREFIX, "last_engagement_time_utc_millis")
                : items;
    }

    private static List<Item> read(ContentResolver resolver, Uri uri, String prefix, String orderColumn) {
        List<Item> out = new ArrayList<>();
        // No selection or sort: some TV providers reject them, so filter here.
        try (Cursor c = resolver.query(uri, null, null, null, null)) {
            while (c != null && c.moveToNext()) {
                Item it = new Item();
                it.pkg = text(c, "package_name");
                if (it.pkg == null || !it.pkg.startsWith(prefix)) continue;
                if ("0".equals(text(c, "browsable"))) continue;
                it.title = text(c, "title");
                it.intent = text(c, "intent_uri");
                if (it.title == null || it.intent == null) continue;
                it.art = text(c, "poster_art_uri");
                if (it.art == null) it.art = text(c, "thumbnail_uri");
                it.position = number(c, "last_playback_position_millis");
                it.duration = number(c, "duration_millis");
                it.order = number(c, orderColumn);
                String s = text(c, "season_display_number");
                String e = text(c, "episode_display_number");
                it.subtitle = s != null && e != null ? "S" + s + " E" + e : "";
                out.add(it);
            }
        } catch (RuntimeException ignored) {
            return Collections.emptyList();
        }
        Collections.sort(out, (a, b) -> Long.compare(b.order, a.order));
        return out.size() > MAX_ITEMS ? new ArrayList<>(out.subList(0, MAX_ITEMS)) : out;
    }

    private static String text(Cursor c, String column) {
        int i = c.getColumnIndex(column);
        if (i < 0 || c.isNull(i)) return null;
        String v = c.getString(i);
        return TextUtils.isEmpty(v) ? null : v;
    }

    private static long number(Cursor c, String column) {
        int i = c.getColumnIndex(column);
        return i < 0 || c.isNull(i) ? 0 : c.getLong(i);
    }

    private void show(List<Item> items) {
        StringBuilder sig = new StringBuilder();
        for (Item it : items) {
            sig.append(it.intent).append('|').append(it.position).append('|').append(it.art).append('\n');
        }
        if (sig.toString().equals(shownSignature)) return;
        shownSignature = sig.toString();
        View focused = strip.getFocusedChild();
        int focusIndex = focused == null ? -1 : strip.indexOfChild(focused);
        strip.removeAllViews();
        for (Item it : items) strip.addView(card(it));
        applyVisibility();
        if (focusIndex >= 0) {
            if (items.isEmpty()) exits.down();
            else strip.getChildAt(Math.min(focusIndex, items.size() - 1)).requestFocus();
        }
    }

    /** Fades the row in while one of its boxes has focus, and out otherwise. */
    private void updateFade() {
        boolean on = strip.getFocusedChild() != null;
        strip.animate().alpha(on ? 1f : 0f).setDuration(200).start();
    }

    private View card(Item item) {
        final LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(tileW + 2 * stroke, -2);
        lp.setMarginEnd(dp(24) - 2 * stroke);
        card.setLayoutParams(lp);
        card.setFocusable(true);
        card.setClickable(true);
        card.setContentDescription(item.title + " " + item.subtitle);

        // The ring sits around the rounded tile, like the one on the app bar.
        final FrameLayout frame = new FrameLayout(activity);
        frame.setPadding(stroke, stroke, stroke, stroke);
        card.addView(frame, new LinearLayout.LayoutParams(tileW + 2 * stroke, tileH + 2 * stroke));

        FrameLayout tile = new FrameLayout(activity);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(0xFF1C1F26);
        shape.setCornerRadius(corner);
        tile.setBackground(shape);
        tile.setClipToOutline(true);
        frame.addView(tile, new FrameLayout.LayoutParams(-1, -1));

        ImageView art = new ImageView(activity);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        tile.addView(art, new FrameLayout.LayoutParams(-1, -1));
        loadArt(item.art, art);

        if (item.duration > 0 && item.position > 0) {
            int track = tileW - 2 * corner;
            int width = (int) (track * Math.min(1f, item.position / (float) item.duration));
            FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(width, dp(3), Gravity.BOTTOM | Gravity.START);
            barLp.leftMargin = corner;
            barLp.bottomMargin = dp(6);
            View bar = new View(activity);
            bar.setBackgroundColor(Color.WHITE);
            tile.addView(bar, barLp);
        }

        // Title under the box, shown only on the selected one.
        final TextView label = new TextView(activity);
        label.setText(item.subtitle.isEmpty() ? item.title : item.title + "  " + item.subtitle);
        label.setTextColor(Color.WHITE);
        label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 11);
        label.getPaint().setFakeBoldText(true);
        label.setShadowLayer(dp(4), 0, dp(1), 0xCC000000);
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(0, dp(6), 0, 0);
        label.setVisibility(INVISIBLE);
        card.addView(label, new LinearLayout.LayoutParams(-1, -2));

        final GradientDrawable ring = new GradientDrawable();
        ring.setColor(Color.TRANSPARENT);
        ring.setStroke(stroke, Color.WHITE);
        ring.setCornerRadius(corner + stroke / 2f);
        card.setOnFocusChangeListener((v, has) -> {
            frame.setForeground(has ? ring : null);
            frame.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(120).start();
            label.setVisibility(has ? VISIBLE : INVISIBLE);
            ui.post(this::updateFade); // after focus has settled
        });
        card.setOnClickListener(v -> play(item));
        card.setOnKeyListener((v, code, ev) -> {
            boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;
            int i = strip.indexOfChild(v);
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (down) exits.up();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_BACK:
                    if (down) exits.down();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (down && i > 0) strip.getChildAt(i - 1).requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (down && i < strip.getChildCount() - 1) strip.getChildAt(i + 1).requestFocus();
                    return true;
                case KeyEvent.KEYCODE_BUTTON_A:
                    if (!down) v.performClick();
                    return true;
                default:
                    return false;
            }
        });
        return card;
    }

    /** Opens the title in the app that published it, and nowhere else. */
    private void play(Item item) {
        try {
            Intent intent = Intent.parseUri(item.intent, Intent.URI_INTENT_SCHEME);
            intent.setSelector(null);
            intent.setPackage(item.pkg);
            if (intent.getComponent() != null && !item.pkg.equals(intent.getComponent().getPackageName())) return;
            intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(activity, R.string.toast_app_unavailable, Toast.LENGTH_SHORT).show();
        }
    }

    private void loadArt(String art, ImageView into) {
        if (art == null || images.isShutdown()) return;
        Bitmap cached = cache.get(art);
        if (cached != null) {
            into.setImageBitmap(cached);
            return;
        }
        images.execute(() -> {
            Bitmap b = decode(art);
            if (b == null) return;
            cache.put(art, b);
            ui.post(() -> into.setImageBitmap(b));
        });
    }

    private Bitmap decode(String art) {
        try {
            Uri uri = Uri.parse(art);
            InputStream in;
            if ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) {
                URLConnection conn = new URL(art).openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(5000);
                in = conn.getInputStream();
            } else if ("content".equals(uri.getScheme()) || "android.resource".equals(uri.getScheme())) {
                in = activity.getContentResolver().openInputStream(uri);
            } else {
                return null;
            }
            if (in == null) return null;
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream stream = in) {
                byte[] buf = new byte[16 * 1024];
                for (int n; (n = stream.read(buf)) != -1; ) {
                    bytes.write(buf, 0, n);
                    if (bytes.size() > MAX_IMAGE_BYTES) return null;
                }
            }
            byte[] data = bytes.toByteArray();
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= tileW) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Exception e) {
            return null;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
