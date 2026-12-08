package io.github.keyphoto;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.provider.MediaStore;
import android.util.LruCache;

import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.HashSet;

/**
 * Миниатюры: системный кеш MediaStore (MICRO 96×96) → квадрат нужного размера в RGB_565.
 * Один фоновый поток, очередь LIFO (последние запрошенные — видимые сейчас).
 */
final class Thumbs {

    static final class Thumb {
        final Bitmap bmp;
        final BitmapShader shader;

        Thumb(Bitmap b) {
            bmp = b;
            shader = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        }
    }

    private static final class Req {
        final Media.Item it;
        final int size;
        final String key;

        Req(Media.Item it, int size, String key) {
            this.it = it;
            this.size = size;
            this.key = key;
        }
    }

    private final ContentResolver cr;
    private final Runnable onLoaded;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread;
    private final Handler bg;
    private final ArrayDeque<Req> queue = new ArrayDeque<>();
    private final HashSet<String> pending = new HashSet<>();
    private final HashSet<String> failed = new HashSet<>();
    private boolean running;

    private final LruCache<String, Thumb> cache = new LruCache<String, Thumb>(1024 * 1024) {
        @Override
        protected int sizeOf(String k, Thumb v) {
            return v.bmp.getByteCount();
        }
    };

    private final Runnable work = new Runnable() {
        @Override
        public void run() {
            while (true) {
                Req r;
                synchronized (queue) {
                    r = queue.pollFirst();
                    if (r == null) { running = false; return; }
                }
                Bitmap b = null;
                try {
                    b = make(r.it, r.size);
                } catch (Throwable ignored) {
                    // битый файл / OOM — просто без миниатюры
                }
                final Bitmap fb = b;
                final Req fr = r;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (queue) { pending.remove(fr.key); }
                        if (fb != null) cache.put(fr.key, new Thumb(fb));
                        else failed.add(fr.key);
                        onLoaded.run();
                    }
                });
            }
        }
    };

    Thumbs(ContentResolver cr, Runnable onLoaded) {
        this.cr = cr;
        this.onLoaded = onLoaded;
        thread = new HandlerThread("thumbs", Process.THREAD_PRIORITY_BACKGROUND);
        thread.start();
        bg = new Handler(thread.getLooper());
    }

    /** Миниатюра из кеша; если её нет — ставит в очередь и возвращает null. */
    Thumb get(Media.Item it, int size) {
        String key = it.key() + "@" + size + "r" + it.orientation;
        Thumb t = cache.get(key);
        if (t != null || failed.contains(key)) return t;
        synchronized (queue) {
            if (pending.add(key)) {
                queue.addFirst(new Req(it, size, key));
            } else {
                for (Req r : queue) {
                    if (r.key.equals(key)) { queue.remove(r); queue.addFirst(r); break; }
                }
            }
            if (!running) { running = true; bg.post(work); }
        }
        return null;
    }

    boolean failed(Media.Item it, int size) {
        return failed.contains(it.key() + "@" + size + "r" + it.orientation);
    }

    void cancelPending() {
        synchronized (queue) {
            queue.clear();
            pending.clear();
        }
    }

    void forget(Media.Item it) {
        String prefix = it.key() + "@";
        for (String k : cache.snapshot().keySet()) if (k.startsWith(prefix)) cache.remove(k);
        failed.clear();
    }

    void trim() {
        cache.evictAll();
        failed.clear();
    }

    void quit() {
        cancelPending();
        thread.quit();
    }

    // ---------------- фоновый поток ----------------

    private Bitmap make(Media.Item it, int size) {
        Bitmap src = null;
        if (it.id >= 0) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            src = MediaStore.Images.Thumbnails.getThumbnail(cr, it.id,
                    MediaStore.Images.Thumbnails.MICRO_KIND, o);
        }
        if (src == null) src = decodeSampled(it, size);
        if (src == null) return null;
        Bitmap out = cropSquare(src, size, it.orientation);
        if (out != src) src.recycle();
        return out;
    }

    private Bitmap decodeSampled(Media.Item it, int size) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            decode(it, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int s = 1;
            while (Math.min(o.outWidth, o.outHeight) / (s * 2) >= size) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            return decode(it, o);
        } catch (Throwable e) {
            return null;
        }
    }

    private Bitmap decode(Media.Item it, BitmapFactory.Options o) throws Exception {
        if (it.path != null && new java.io.File(it.path).canRead()) return BitmapFactory.decodeFile(it.path, o);
        InputStream in = cr.openInputStream(it.uri);
        try {
            return BitmapFactory.decodeStream(in, null, o);
        } finally {
            if (in != null) in.close();
        }
    }

    private static final Paint FILTER = new Paint(Paint.FILTER_BITMAP_FLAG);

    /** Центральный квадрат size×size, повёрнутый на deg. */
    static Bitmap cropSquare(Bitmap src, int size, int deg) {
        int w = src.getWidth(), h = src.getHeight();
        float scale = (float) size / Math.min(w, h);
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(out);
        Matrix m = new Matrix();
        m.postTranslate(-w / 2f, -h / 2f);
        m.postRotate(deg);
        m.postScale(scale, scale);
        m.postTranslate(size / 2f, size / 2f);
        c.drawBitmap(src, m, FILTER);
        return out;
    }
}
