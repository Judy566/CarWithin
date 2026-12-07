package com.example.carwithin;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.SystemClock;

import java.util.LinkedList;
import java.util.List;

public final class NotificationBanner {
    private NotificationBanner() {}

    private static final long IN_MS = 180, HOLD_MS = 2600, OUT_MS = 220, TOTAL = IN_MS + HOLD_MS + OUT_MS;
    private static final int MAX_QUEUE = 3;
    /** 同一 App 在这个时间内的连续通知合并成一条并累加条数。 */
    private static final long MERGE_MS = 1200;
    /** 合并最多把一条横幅的寿命拉长到这么久，避免聊天刷屏让卡片一直挂着。 */
    private static final long MERGE_MAX_AGE = 4500;

    private static final Object LOCK = new Object();
    private static boolean active;
    private static int sessions;
    private static Entry current;
    private static final LinkedList<Entry> queue = new LinkedList<>();
    private static int merged;

    private static Bitmap card;
    private static int cardW, cardH;
    private static Entry cardEntry;
    private static long cardStamp;

    private static final Paint ALPHA = new Paint(Paint.FILTER_BITMAP_FLAG);
    private static final java.util.List<Runnable> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** 预览叠加层订阅：有卡片出现时唤醒它开始重绘，不用常驻空转。 */
    public static void addListener(Runnable r) { if (r != null && !listeners.contains(r)) listeners.add(r); }

    public static void removeListener(Runnable r) { listeners.remove(r); }

    public static boolean isShowing() {
        synchronized (LOCK) { return current != null; }
    }

    private static void wake() {
        for (Runnable r : listeners) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    private static final class Entry {
        final String app;
        String title;
        String text;
        final Bitmap icon;
        int count = 1;
        long startedAt;
        long firstAt;

        Entry(String app, String title, String text, Bitmap icon) {
            this.app = app;
            this.title = title;
            this.text = text;
            this.icon = icon;
            this.firstAt = startedAt = SystemClock.elapsedRealtime();
        }
    }

    /** 一次投屏会话：只有会话中才收集通知，停投后立即清空，不落盘。 */
    public static void beginSession() {
        synchronized (LOCK) { sessions++; active = true; }
    }

    public static void endSession() {
        synchronized (LOCK) {
            if (sessions > 0) sessions--;
            if (sessions == 0) {
                active = false;
                current = null;
                queue.clear();
                merged = 0;
                card = null;
                cardEntry = null;
            }
        }
    }

    public static void post(String app, String title, String text, Bitmap icon) {
        boolean changed = false;
        synchronized (LOCK) {
            if (!active) return;
            long now = SystemClock.elapsedRealtime();
            Entry last = queue.isEmpty() ? current : queue.get(queue.size() - 1);
            // 同一 App 的连发（例如群聊）只更新文字，不排队，避免一条消息占 3 秒。
            if (last != null && last.app.equals(app) && now - last.startedAt < MERGE_MS
                && now - last.firstAt < MERGE_MAX_AGE) {
                last.title = title;
                last.text = text;
                last.count++;
                last.startedAt = now;
                cardEntry = null;
                changed = true;
            } else {
                Entry e = new Entry(app, title, text, icon);
                if (queue.size() >= MAX_QUEUE) {
                    queue.removeFirst();
                    merged++;
                }
                if (merged > 0 && queue.isEmpty() && current == null) {
                    // 上一轮被挤掉的条数并入新的一条显示
                    e.count += merged;
                    merged = 0;
                }
                queue.addLast(e);
                if (current == null) startNext(now);
                changed = true;
            }
        }
        if (changed) wake();
    }

    private static void startNext(long now) {
        current = queue.isEmpty() ? null : queue.removeFirst();
        if (current != null) current.startedAt = now;
    }

    /** 画出当前该显示的那一帧；没有就什么都不做（下一帧自然恢复干净画面）。 */
    public static void draw(Canvas canvas, int w, int h) {
        if (!active) return;
        Entry e;
        int alpha;
        Bitmap bmp;
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (current != null && now - current.startedAt >= TOTAL) startNext(now);
            if (current == null) return;
            e = current;
            long elapsed = now - e.startedAt;
            alpha = elapsed < IN_MS ? (int) (255L * Math.max(0, elapsed) / IN_MS)
                : elapsed <= IN_MS + HOLD_MS ? 255
                : (int) (255L * Math.max(0, TOTAL - elapsed) / OUT_MS);
            if (alpha <= 0) return;
            bmp = card(e, w, h);
            if (bmp == null) return;
            ALPHA.setAlpha(Math.min(255, alpha));
            float margin = Math.max(6, Math.round(w * 0.022f));
            canvas.drawBitmap(bmp, w - bmp.getWidth() - margin, margin, ALPHA);
        }
    }

    /** 按当前画面宽高预渲染卡片，每帧只做一次带 alpha 的贴图。 */
    private static Bitmap card(Entry e, int w, int h) {
        long stamp = e.count * 31L + e.text.length() + e.title.length();
        if (card != null && cardW == w && cardH == h && cardEntry == e && cardStamp == stamp) return card;
        int width = Math.min(Math.round(w * 0.46f), 640);
        width = Math.max(220, Math.min(width, w - 8));
        float pad = Math.max(9f, width * 0.040f);
        float icon = Math.round(width * 0.105f);
        float titleSize = width * 0.070f;
        float bodySize = width * 0.058f;
        float gap = pad * 0.55f;
        float textLeft = pad + icon + gap;
        float textWidth = Math.max(24f, width - textLeft - pad);

        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        tp.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        tp.setTextSize(titleSize);
        tp.setColor(0xFFF5F6F8);
        tp.setShadowLayer(titleSize * 0.10f, 0f, 1f, 0x99000000);
        Paint bp = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        bp.setTextSize(bodySize);
        bp.setColor(0xFFDCE0E8);
        bp.setShadowLayer(bodySize * 0.10f, 0f, 1f, 0x99000000);

        String title = ellipsize(e.title == null ? "" : e.title, tp, textWidth);
        String body = e.text == null ? "" : e.text;
        if (e.count > 1) body = "共 " + e.count + " 条 · " + body;
        int maxLines = body.isEmpty() ? 0 : 2;
        List<String> lines = wrap(body, bp, textWidth, maxLines);

        float titleH = title.isEmpty() ? 0 : titleSize * 1.28f;
        float bodyH = bodySize * 1.30f;
        float contentH = titleH + (maxLines > 0 ? gap * 0.35f + bodyH * lines.size() : 0);
        float height = pad * 2 + Math.max(contentH, icon);
        height = Math.min(height, h * 0.32f);

        Bitmap bmp = Bitmap.createBitmap(Math.round(width), Math.round(height), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float radius = Math.round(width * 0.045f);
        RectF r = new RectF(0.5f, 0.5f, bmp.getWidth() - 0.5f, bmp.getHeight() - 0.5f);
        // 半透明：底下一层 74% 深色 + 一层 7% 白，看起来像压了一层薄玻璃，又不需要背景模糊。
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(0xBE101318);
        c.drawRoundRect(r, radius, radius, bg);
        Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
        glass.setColor(0x12FFFFFF);
        c.drawRoundRect(r, radius, radius, glass);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1f);
        stroke.setColor(0x40FFFFFF);
        c.drawRoundRect(r, radius, radius, stroke);

        float iconTop = pad;
        if (e.icon != null) {
            RectF dst = new RectF(pad, iconTop, pad + icon, iconTop + icon);
            Paint ip = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(e.icon, null, dst, ip);
        } else {
            Paint ph = new Paint(Paint.ANTI_ALIAS_FLAG);
            ph.setColor(0xFF3B4048);
            c.drawRoundRect(new RectF(pad, iconTop, pad + icon, iconTop + icon), radius * 0.6f, radius * 0.6f, ph);
        }

        float baseline = pad;
        if (titleH > 0) {
            baseline += titleSize * 0.92f;
            c.drawText(title, textLeft, baseline, tp);
            baseline += titleSize * 0.36f + gap * 0.35f + bodySize * 0.95f;
        } else {
            baseline += bodySize * 0.95f;
        }
        for (String line : lines) {
            c.drawText(line, textLeft, baseline, bp);
            baseline += bodySize * 1.28f;
        }

        card = bmp;
        cardW = w;
        cardH = h;
        cardEntry = e;
        cardStamp = stamp;
        return bmp;
    }

    private static String ellipsize(String text, Paint paint, float maxWidth) {
        if (text == null || text.isEmpty()) return "";
        if (paint.measureText(text) <= maxWidth) return text;
        int n = paint.breakText(text, true, maxWidth - paint.measureText("…"), null);
        return n <= 0 ? "…" : text.substring(0, n) + "…";
    }

    /** 按字宽贪心折行（中英混排都能断），最后一行补省略号。 */
    private static List<String> wrap(String text, Paint paint, float maxWidth, int maxLines) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (text == null || text.isEmpty() || maxLines <= 0) return out;
        int start = 0, len = text.length();
        while (start < len && out.size() < maxLines) {
            int n = paint.breakText(text, start, len, true, maxWidth, null);
            if (n <= 0) break;
            int end = start + n;
            if (end >= len) { out.add(text.substring(start).trim()); break; }
            // 尽量在空格/标点处断开，看起来更自然
            int cut = end;
            for (int i = end - 1; i > start + 1; i--) {
                char ch = text.charAt(i);
                if (ch == ' ' || ch == '，' || ch == '。' || ch == '、' || ch == ',' || ch == '.') { cut = i + 1; break; }
            }
            if (out.size() == maxLines - 1) {
                out.add(ellipsize(text.substring(start).trim(), paint, maxWidth));
                return out;
            }
            out.add(text.substring(start, cut).trim());
            start = cut;
        }
        return out;
    }
}
