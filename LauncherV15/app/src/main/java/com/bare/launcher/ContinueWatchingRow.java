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
import java.util.Set;
import java.util.TreeSet;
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

    ContinueWatchingRow(Activity activity, Exits exits) {
        super(activity);
        this.activity = activity;
        this.exits = exits;
        setHorizontalScrollBarEnabled(false);
        setClipToPadding(false);
        setPadding(dp(24), dp(6), dp(24), dp(6));
        strip = new LinearLayout(activity);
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
            show(Collections.<Item>emptyList(), "TV listings access is not allowed. Allow it in Settings > Apps > "
                    + "NextUp Launcher > Permissions.");
            return;
        }
        final ContentResolver resolver = activity.getContentResolver();
        query.execute(() -> {
            final List<Item> items = read(resolver);
            final String status = items.isEmpty() ? diagnose(resolver) : "";
            ui.post(() -> show(items, status));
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

    /** Says what the TV provider lets us see, so an empty row can be explained. */
    private static String diagnose(ContentResolver resolver) {
        return "No Nuvio titles found.\nWatch Next: " + count(resolver, WATCH_NEXT)
                + "\nChannels: " + count(resolver, PREVIEW);
    }

    private static String count(ContentResolver resolver, Uri uri) {
        try (Cursor c = resolver.query(uri, null, null, null, null)) {
            if (c == null) return "not available on this TV";
            int total = 0;
            Set<String> apps = new TreeSet<>();
            while (c.moveToNext()) {
                total++;
                String pkg = text(c, "package_name");
                if (pkg != null) apps.add(pkg);
            }
            return total + " entries " + apps;
        } catch (RuntimeException e) {
            return "error " + e.getClass().getSimpleName();
        }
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

    private void show(List<Item> items, String status) {
        StringBuilder sig = new StringBuilder(status);
        for (Item it : items) {
            sig.append(it.intent).append('|').append(it.position).append('|').append(it.art).append('\n');
        }
        if (sig.toString().equals(shownSignature) && hasItems()) return;
        shownSignature = sig.toString();
        View focused = strip.getFocusedChild();
        int focusIndex = focused == null ? -1 : strip.indexOfChild(focused);
        strip.removeAllViews();
        for (Item it : items) strip.addView(card(it));
        if (items.isEmpty()) strip.addView(statusCard(status));
        applyVisibility();
        if (focusIndex >= 0) {
            strip.getChildAt(Math.min(focusIndex, strip.getChildCount() - 1)).requestFocus();
        }
    }

    private View statusCard(String status) {
        TextView t = new TextView(activity);
        t.setText(status);
        t.setTextColor(Color.WHITE);
        t.setTextSize(12);
        t.setPadding(dp(12), dp(8), dp(12), dp(8));
        t.setBackgroundColor(0xE01C1F26);
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(480), -2));
        t.setFocusable(true);
        t.setOnKeyListener((v, code, ev) -> {
            boolean down = ev.getAction() == KeyEvent.ACTION_DOWN;
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (down) exits.up();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_BACK) {
                if (down) exits.down();
                return true;
            }
            return false;
        });
        return t;
    }

    private View card(Item item) {
        final FrameLayout card = new FrameLayout(activity);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(176), dp(99));
        lp.setMarginEnd(dp(12));
        card.setLayoutParams(lp);
        card.setFocusable(true);
        card.setClickable(true);
        card.setContentDescription(item.title + " " + item.subtitle);
        card.setBackgroundColor(0xFF1C1F26);

        ImageView art = new ImageView(activity);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(art, new FrameLayout.LayoutParams(-1, -1));
        loadArt(item.art, art);

        TextView label = new TextView(activity);
        label.setText(item.subtitle.isEmpty() ? item.title : item.title + "  " + item.subtitle);
        label.setTextColor(Color.WHITE);
        label.setTextSize(12);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(8), dp(4), dp(8), dp(8));
        label.setBackgroundColor(0xB0000000);
        card.addView(label, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        if (item.duration > 0 && item.position > 0) {
            View bar = new View(activity);
            bar.setBackgroundColor(0xFF22C55E);
            int width = (int) (dp(176) * Math.min(1f, item.position / (float) item.duration));
            card.addView(bar, new FrameLayout.LayoutParams(width, dp(3), Gravity.BOTTOM | Gravity.START));
        }

        final GradientDrawable ring = new GradientDrawable();
        ring.setColor(Color.TRANSPARENT);
        ring.setStroke(dp(3), Color.WHITE);
        card.setOnFocusChangeListener((v, has) -> {
            v.setForeground(has ? ring : null);
            v.animate().scaleX(has ? 1.06f : 1f).scaleY(has ? 1.06f : 1f).setDuration(120).start();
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
            while (o.outWidth / (o.inSampleSize * 2) >= dp(176)) o.inSampleSize *= 2;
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
