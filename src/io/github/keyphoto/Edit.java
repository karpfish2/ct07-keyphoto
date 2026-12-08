package io.github.keyphoto;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;

import java.io.File;
import java.io.InputStream;

/**
 * Состояние одной правки: файл, превью, геометрия (поворот/отражение/кадр), цветовые параметры,
 * матрица эффектов и экспорт в полном размере. Всё состояние живёт в UI-потоке;
 * декодирование и экспорт — в переданном фоновом Handler'е (результаты приходят через post).
 */
final class Edit {
    static final int TOOL_BRIGHT = 0, TOOL_CONTRAST = 1, TOOL_SAT = 2, TOOL_WARM = 3, TOOL_FILTER = 4;
    static final String[] TOOL_NAMES = {"Яркость", "Контраст", "Насыщенность", "Теплота", "Фильтр"};
    static final String[] FILTER_NAMES = {
            "Оригинал", "Ч/Б", "Сепия", "Тёплый", "Холодный", "Негатив", "Контраст", "Винтаж", "Сон",
    };
    static final float[] CROP_ASPECTS = {0f, 1f, 4f / 3f, 3f / 4f, 16f / 9f, 3f / 2f};
    static final String[] CROP_NAMES = {"Как есть", "1:1", "4:3", "3:4", "16:9", "3:2"};

    private static final int PREVIEW_MAX = 640, DECODE_MAX = 2200, OUT_MAX = 1600;

    Media.Item item;
    Bitmap raw;
    int rotate;                 // текущий поворот (уже вместе с EXIF)
    boolean flipH, flipV;
    float cx0, cy0, cx1 = 1, cy1 = 1;   // кадр в нормализованных координатах повёрнутого фото
    int brightness, contrast, saturation, warmth, filter;
    boolean loading, failed;

    private int initialRotate;
    private int gen;
    private final ContentResolver cr;
    private final Handler io, main;
    private final Runnable onChange;
    private int effectsN = 1, effectsDone = -1;
    private ColorMatrixColorFilter cf;

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Matrix drawM = new Matrix();

    Edit(ContentResolver cr, Handler io, Handler main, Runnable onChange) {
        this.cr = cr;
        this.io = io;
        this.main = main;
        this.onChange = onChange;
    }

    // ---------------- загрузка ----------------

    void open(final Media.Item it) {
        release();
        item = it;
        initialRotate = Media.norm(it.orientation);
        rotate = initialRotate;
        flipH = flipV = false;
        cx0 = cy0 = 0;
        cx1 = cy1 = 1;
        brightness = contrast = saturation = warmth = filter = 0;
        loading = true;
        failed = false;
        effectsN++;
        final int g = ++gen;
        io.post(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                try {
                    b = decodePreview(it);
                } catch (Throwable ignored) {
                }
                final Bitmap fb = b;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g != gen) { if (fb != null) fb.recycle(); return; }
                        loading = false;
                        raw = fb;
                        failed = fb == null;
                        onChange.run();
                    }
                });
            }
        });
    }

    void release() {
        gen++;
        if (raw != null) { raw.recycle(); raw = null; }
        item = null;
        loading = failed = false;
    }

    private Bitmap decodePreview(Media.Item it) throws Exception {
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        decode(it, b);
        if (b.outWidth <= 0 || b.outHeight <= 0) return null;
        int s = 1;
        while (Math.max(b.outWidth, b.outHeight) / s > PREVIEW_MAX) s *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = s;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return decode(it, o);
    }

    private Bitmap decode(Media.Item it, BitmapFactory.Options o) throws Exception {
        if (it.path != null && new File(it.path).canRead()) return BitmapFactory.decodeFile(it.path, o);
        InputStream in = cr.openInputStream(it.uri);
        try {
            return BitmapFactory.decodeStream(in, null, o);
        } finally {
            if (in != null) in.close();
        }
    }

    // ---------------- геометрия ----------------

    int rw() { return raw != null ? raw.getWidth() : 0; }

    int rh() { return raw != null ? raw.getHeight() : 0; }

    float ow() { return rotate % 180 == 0 ? rw() : rh(); }

    float oh() { return rotate % 180 == 0 ? rh() : rw(); }

    /** Матрица «файл → видимые координаты» (поворот и отражения), размеры raw. */
    private static void orientMatrix(Matrix m, int rot, boolean fh, boolean fv, float rw, float rh) {
        m.setRotate(rot);
        switch (rot) {
            case 90: m.postTranslate(rh, 0); break;
            case 180: m.postTranslate(rw, rh); break;
            case 270: m.postTranslate(0, rw); break;
        }
        float ow = rot % 180 == 0 ? rw : rh;
        float oh = rot % 180 == 0 ? rh : rw;
        if (fh) { m.postScale(-1, 1); m.postTranslate(ow, 0); }
        if (fv) { m.postScale(1, -1); m.postTranslate(0, oh); }
    }

    private void baseMatrix(Matrix m) {
        orientMatrix(m, rotate, flipH, flipV, rw(), rh());
    }

    /** Вписать текущий кадр в область: используется в обычном режиме правки. */
    void fitMatrix(Matrix m, RectF area) {
        baseMatrix(m);
        if (raw == null) return;
        float w = ow(), h = oh();
        float cw = (cx1 - cx0) * w, ch = (cy1 - cy0) * h;
        if (cw < 1 || ch < 1) return;
        float s = Math.min(area.width() / cw, area.height() / ch);
        m.postTranslate(-cx0 * w, -cy0 * h);
        m.postScale(s, s);
        m.postTranslate(area.left + (area.width() - cw * s) / 2f,
                area.top + (area.height() - ch * s) / 2f);
    }

    /** Матрица «файл → экран» для режима обрезки: кадр frame, картинка масштабируется с запасом. */
    void cropMatrix(Matrix m, RectF frame, float zoom, float px, float py) {
        baseMatrix(m);
        float w = ow(), h = oh();
        if (w < 1 || h < 1) return;
        float s = Math.max(frame.width() / w, frame.height() / h) * zoom;
        m.postTranslate(-w / 2f, -h / 2f);
        m.postScale(s, s);
        m.postTranslate(frame.centerX() + px, frame.centerY() + py);
    }

    static float cropScale(Edit e, RectF frame, float zoom) {
        if (e.ow() < 1 || e.oh() < 1) return 1;
        return Math.max(frame.width() / e.ow(), frame.height() / e.oh()) * zoom;
    }

    /** Записать кадр из матрицы обрезки. false — кадр пустой/не удалось. */
    boolean setCrop(Matrix draw, RectF frame) {
        if (raw == null) return false;
        Matrix inv = new Matrix();
        if (!draw.invert(inv)) return false;
        RectF r = new RectF(frame);
        inv.mapRect(r);            // экран → координаты файла
        Matrix b = new Matrix();
        baseMatrix(b);             // файл → видимые координаты
        b.mapRect(r);              // теперь кадр в видимых координатах
        float w = ow(), h = oh();
        float x0 = clamp01(r.left / w), y0 = clamp01(r.top / h);
        float x1 = clamp01(r.right / w), y1 = clamp01(r.bottom / h);
        if (x1 - x0 < 0.004f || y1 - y0 < 0.004f) return false;
        cx0 = x0; cy0 = y0; cx1 = x1; cy1 = y1;
        bump();
        return true;
    }

    private static float clamp01(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    /** Повернуть изображение на ±90° вместе с кадром; отражения меняются местами. */
    void rotateBy(int deg) {
        int d = Media.norm(deg);
        if (d == 90) {
            float nx0 = 1 - cy1, ny0 = cx0, nx1 = 1 - cy0, ny1 = cx1;
            cx0 = nx0; cy0 = ny0; cx1 = nx1; cy1 = ny1;
            boolean t = flipH;
            flipH = flipV;
            flipV = t;
        } else if (d == 270) {
            float nx0 = cy0, ny0 = 1 - cx1, nx1 = cy1, ny1 = 1 - cx0;
            cx0 = nx0; cy0 = ny0; cx1 = nx1; cy1 = ny1;
            boolean t = flipH;
            flipH = flipV;
            flipV = t;
        } else {
            return;
        }
        rotate = (rotate + d) % 360;
        bump();
    }

    void flipHorizontal() {
        flipH = !flipH;
        float t = cx0;
        cx0 = 1 - cx1;
        cx1 = 1 - t;
        bump();
    }

    void reset() {
        rotate = initialRotate;
        flipH = flipV = false;
        cx0 = cy0 = 0;
        cx1 = cy1 = 1;
        brightness = contrast = saturation = warmth = filter = 0;
        bump();
    }

    /** Параметры поменялись — пересчитать эффекты и перерисовать. */
    void bump() {
        effectsN++;
        onChange.run();
    }

    // ---------------- отрисовка ----------------

    void draw(Canvas c, RectF area, boolean noEffects) {
        if (raw == null) return;
        fitMatrix(drawM, area);
        c.drawBitmap(raw, drawM, paint(noEffects));
    }

    void drawMatrix(Canvas c, Matrix m, boolean noEffects) {
        if (raw == null) return;
        c.drawBitmap(raw, m, paint(noEffects));
    }

    private Paint paint(boolean noEffects) {
        paint.setColorFilter(noEffects ? null : effectsFilter());
        return paint;
    }

    private ColorMatrixColorFilter effectsFilter() {
        if (effectsDone != effectsN) {
            float[] arr = effectsMatrix();
            android.graphics.ColorMatrix cm = new android.graphics.ColorMatrix();
            cm.set(arr);
            cf = new ColorMatrixColorFilter(cm);
            effectsDone = effectsN;
        }
        return cf;
    }

    // ---------------- экспорт ----------------

    /** Полноразмерный результат правки; null — не удалось декодировать. */
    Bitmap renderFull() throws Exception {
        final Media.Item it = item;
        if (it == null || raw == null) return null;
        BitmapFactory.Options b = new BitmapFactory.Options();
        b.inJustDecodeBounds = true;
        decode(it, b);
        int fw = b.outWidth, fh = b.outHeight;
        if (fw <= 0 || fh <= 0) return null;

        float OW = rotate % 180 == 0 ? fw : fh;
        float OH = rotate % 180 == 0 ? fh : fw;
        float cw = Math.max(1f, (cx1 - cx0) * OW);
        float ch = Math.max(1f, (cy1 - cy0) * OH);
        float outScale = Math.min(1f, OUT_MAX / Math.max(cw, ch));
        int outW = Math.max(1, Math.round(cw * outScale));
        int outH = Math.max(1, Math.round(ch * outScale));

        int s = 1;
        while (Math.max(fw, fh) / s > DECODE_MAX) s *= 2;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = s;
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap src = decode(it, o);
        if (src == null) return null;

        float kx = src.getWidth() / (float) fw;
        float ky = src.getHeight() / (float) fh;
        Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Matrix m = new Matrix();
        orientMatrix(m, rotate, flipH, flipV, fw, fh);
        m.preScale(1f / kx, 1f / ky);
        m.postTranslate(-cx0 * OW, -cy0 * OH);
        m.postScale(outScale, outScale);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        p.setColorFilter(new ColorMatrixColorFilter(effectsMatrix()));
        c.drawBitmap(src, m, p);
        src.recycle();
        return out;
    }

    // ---------------- цветовые матрицы ----------------

    private float[] effectsMatrix() {
        float[] m = filterMatrix(filter);
        m = mul(contrastMatrix(contrast), m);
        m = mul(brightnessMatrix(brightness), m);
        m = mul(saturationMatrix(saturation), m);
        m = mul(warmthMatrix(warmth), m);
        return m;
    }

    private static float[] identity() {
        return new float[]{
                1, 0, 0, 0, 0,
                0, 1, 0, 0, 0,
                0, 0, 1, 0, 0,
                0, 0, 0, 1, 0,
        };
    }

    /** a × b: сначала b, затем a. */
    private static float[] mul(float[] a, float[] b) {
        float[] r = new float[20];
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 5; j++) {
                float v = 0;
                for (int k = 0; k < 4; k++) v += a[i * 5 + k] * b[k * 5 + j];
                if (j == 4) v += a[i * 5 + 4];
                r[i * 5 + j] = v;
            }
        }
        return r;
    }

    private static float[] diag(float r, float g, float b, float dr, float dg, float db) {
        return new float[]{
                r, 0, 0, 0, dr,
                0, g, 0, 0, dg,
                0, 0, b, 0, db,
                0, 0, 0, 1, 0,
        };
    }

    private static float[] contrastMatrix(int v) {
        float c = 1 + (v / 100f) * 0.8f;
        float t = 128 * (1 - c);
        return diag(c, c, c, t, t, t);
    }

    private static float[] brightnessMatrix(int v) {
        float t = v * 1.2f;
        return diag(1, 1, 1, t, t, t);
    }

    private static float[] saturationMatrix(int v) {
        float s = 1 + v / 100f;
        if (s < 0) s = 0;
        float ir = (1 - s) * 0.2126f, ig = (1 - s) * 0.7152f, ib = (1 - s) * 0.0722f;
        return new float[]{
                ir + s, ig, ib, 0, 0,
                ir, ig + s, ib, 0, 0,
                ir, ig, ib + s, 0, 0,
                0, 0, 0, 1, 0,
        };
    }

    private static float[] warmthMatrix(int v) {
        float w = v / 100f;
        return diag(1, 1, 1, w * 30, w * 6, -w * 30);
    }

    private static float[] sepia() {
        return new float[]{
                0.393f, 0.769f, 0.189f, 0, 0,
                0.349f, 0.686f, 0.168f, 0, 0,
                0.272f, 0.534f, 0.131f, 0, 0,
                0, 0, 0, 1, 0,
        };
    }

    private static float[] filterMatrix(int f) {
        switch (f) {
            case 1: // Ч/Б
                return mul(contrastMatrix(8), saturationMatrix(-100));
            case 2: // Сепия
                return sepia();
            case 3: // Тёплый
                return diag(1.10f, 1.02f, 0.90f, 8, 2, -8);
            case 4: // Холодный
                return diag(0.92f, 1.0f, 1.12f, -6, 0, 10);
            case 5: // Негатив
                return diag(-1, -1, -1, 255, 255, 255);
            case 6: // Контраст
                return mul(contrastMatrix(30), saturationMatrix(20));
            case 7: { // Винтаж
                float[] m = mul(saturationMatrix(-30), sepia());
                m = mul(contrastMatrix(8), m);
                return mul(brightnessMatrix(8), m);
            }
            case 8: { // Сон
                float[] m = mul(contrastMatrix(-12), saturationMatrix(-35));
                m = mul(brightnessMatrix(6), m);
                return mul(warmthMatrix(12), m);
            }
            default:
                return identity();
        }
    }
}
