package io.github.keyphoto;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.util.DisplayMetrics;
import android.view.View;

import java.util.List;

/**
 * Весь экран — один View: список фото, редактор, панели-списки, подсказки.
 * Состояние правки хранит Edit, состояние экрана — Activity; здесь раскладка и отрисовка.
 */
final class EditorView extends View {
    static final int S_PERM = 0, S_GRID = 1, S_EDIT = 2, S_EMPTY = 3;
    static final int GRID_COLS = 3;

    /** Выдвижная панель-список. */
    static final class Sheet {
        String title;
        String[] main = new String[0], value;
        int[] ids;
        boolean[] adjust;
        int sel, top, kind;
        boolean plain;   // информационные строки: без выделения
        boolean danger;  // первый пункт — опасное действие

        int size() {
            return main.length;
        }
    }

    ThemeColors t;
    Edit edit;
    Thumbs thumbs;

    int screen = S_GRID;
    boolean loading;
    List<Media.Item> photos;
    int gridSel, gridTop;

    int tool;
    boolean cropMode;
    int cropAspect;
    float cropZoom = 1, cropPanX, cropPanY;
    final RectF cropFrame = new RectF();
    boolean compare, saving, dirty;

    Sheet sheet;
    String snack, pill;

    private final float d, baseSp;
    private float sp, fontScale = 1f;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final RectF r = new RectF();
    private final RectF pa = new RectF();
    private final Matrix sm = new Matrix();

    private final Runnable hideSnack = new Runnable() {
        @Override
        public void run() {
            snack = null;
            invalidate();
        }
    };
    private final Runnable hidePill = new Runnable() {
        @Override
        public void run() {
            pill = null;
            invalidate();
        }
    };

    EditorView(Context c) {
        super(c);
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        d = dm.density;
        baseSp = dm.scaledDensity;
        sp = baseSp;
    }

    void setFontScale(float s) {
        fontScale = s;
        sp = baseSp * s;
        invalidate();
    }

    void showSnack(String s) {
        snack = s;
        removeCallbacks(hideSnack);
        postDelayed(hideSnack, 2400);
        invalidate();
    }

    void showPill(String s) {
        pill = s;
        removeCallbacks(hidePill);
        postDelayed(hidePill, 1200);
        invalidate();
    }

    // ---------------- раскладка ----------------

    float softH() {
        return Math.max(28 * d, 15 * sp * 1.9f);
    }

    float topH() {
        return Math.max(32 * d, 17 * sp * 2.1f);
    }

    float toolH() {
        return Math.max(38 * d, 15 * sp * 2.35f);
    }

    RectF previewRect(RectF out) {
        out.set(0, topH(), getWidth(), getHeight() - softH() - toolH());
        if (out.height() < 1) out.bottom = out.top + 1;
        return out;
    }

    private float gap() {
        return Math.max(1, Math.round(2 * d));
    }

    float cell() {
        return (getWidth() - (GRID_COLS - 1) * gap()) / GRID_COLS;
    }

    int gridRows() {
        float area = getHeight() - topH() - softH();
        return Math.max(1, (int) ((area + gap()) / (cell() + gap())));
    }

    int gridThumbSize() {
        return Math.min(96, (int) Math.ceil(cell()));
    }

    /** Пересчитать рамку обрезки (зовётся при входе в режим, смене формата и размера View). */
    void updateCropFrame() {
        RectF a = previewRect(pa);
        float margin = 6 * d;
        float maxW = Math.max(8 * d, a.width() - 2 * margin);
        float maxH = Math.max(8 * d, a.height() - 2 * margin);
        float ar = cropAspect == 0
                ? (edit != null && edit.oh() > 0 ? edit.ow() / edit.oh() : 1f)
                : Edit.CROP_ASPECTS[cropAspect];
        if (!(ar > 0) || Float.isNaN(ar)) ar = 1;
        float fw, fh;
        if (maxW / maxH > ar) {
            fh = maxH;
            fw = fh * ar;
        } else {
            fw = maxW;
            fh = fw / ar;
        }
        cropFrame.set(a.centerX() - fw / 2, a.centerY() - fh / 2,
                a.centerX() + fw / 2, a.centerY() + fh / 2);
        clampCropPan();
    }

    void clampCropPan() {
        if (edit == null || edit.raw == null || cropFrame.width() < 1) {
            cropPanX = cropPanY = 0;
            return;
        }
        float s = Edit.cropScale(edit, cropFrame, cropZoom);
        float mx = Math.max(0, (edit.ow() * s - cropFrame.width()) / 2);
        float my = Math.max(0, (edit.oh() * s - cropFrame.height()) / 2);
        cropPanX = Math.max(-mx, Math.min(mx, cropPanX));
        cropPanY = Math.max(-my, Math.min(my, cropPanY));
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (cropMode) updateCropFrame();
    }

    // ---------------- текст ----------------

    private float mid(float cy) {
        return cy - (text.ascent() + text.descent()) / 2;
    }

    private void set(Typeface tf, float size, int color) {
        text.setTypeface(tf);
        text.setTextSize(size);
        text.setColor(color);
    }

    private String ellipsize(String s, float max) {
        if (s == null) return "";
        if (text.measureText(s) <= max) return s;
        while (s.length() > 1 && text.measureText(s + "…") > max) s = s.substring(0, s.length() - 1);
        return s + "…";
    }

    static String files(int n) {
        return n + " фото";
    }

    private static String fmtZoom(float z) {
        return (z == (int) z ? String.valueOf((int) z) : String.valueOf(z)).replace('.', ',') + "×";
    }

    String cropZoomText() {
        return fmtZoom(cropZoom);
    }

    // ---------------- отрисовка ----------------

    @Override
    protected void onDraw(Canvas c) {
        if (t == null) return;
        int w = getWidth(), h = getHeight();
        if (screen == S_EDIT) {
            c.drawColor(0xFF000000);
            if (cropMode) drawCrop(c, w, h);
            else drawEditor(c, w, h);
            drawEditTop(c, w);
            drawToolBar(c, w, h);
        } else {
            c.drawColor(t.surface);
            switch (screen) {
                case S_PERM:
                    drawMessage(c, w, h, Icons.LOCK, "Нужен доступ к фото",
                            "Нажмите OK, чтобы разрешить");
                    break;
                case S_EMPTY:
                    drawMessage(c, w, h, Icons.PHOTO, loading ? "Загрузка…" : "Нет фотографий",
                            loading ? null : "Снимите фото камерой");
                    break;
                default:
                    drawGrid(c, w, h);
                    break;
            }
        }
        if (sheet != null) {
            fill.setColor(t.scrim);
            c.drawRect(0, 0, w, h, fill);
            drawSheet(c, w, h);
        }
        drawSoftBar(c, w, h);
        if (snack != null) drawSnack(c, w, h);
        if (pill != null && sheet == null) drawPill(c, w, h);
    }

    // ---- общие ----

    private void drawTop(Canvas c, int w, String title, String right) {
        float th = topH();
        set(regular, 13 * sp, t.onSurfaceVariant);
        float rw = right != null ? text.measureText(right) : 0;
        if (right != null) c.drawText(right, w - 10 * d - rw, mid(th / 2), text);
        set(medium, 17 * sp, t.onSurface);
        c.drawText(ellipsize(title, w - 22 * d - rw), 10 * d, mid(th / 2), text);
    }

    private void drawMessage(Canvas c, int w, int h, int icon, String title, String sub) {
        drawTop(c, w, "Фоторедактор", null);
        float cy = (topH() + h - softH()) / 2 - 12 * d;
        float rad = 28 * d;
        fill.setColor(t.secondaryContainer);
        c.drawCircle(w / 2f, cy, rad, fill);
        stroke.setColor(t.onSecondaryContainer);
        Icons.draw(c, icon, w / 2f, cy, 1.4f * d, stroke);
        set(medium, 16 * sp, t.onSurface);
        String s = ellipsize(title, w - 20 * d);
        c.drawText(s, (w - text.measureText(s)) / 2, cy + rad + 14 * sp, text);
        if (sub != null) {
            set(regular, 13 * sp, t.onSurfaceVariant);
            s = ellipsize(sub, w - 20 * d);
            c.drawText(s, (w - text.measureText(s)) / 2, cy + rad + 32 * sp, text);
        }
    }

    // ---- сетка ----

    private void drawGrid(Canvas c, int w, int h) {
        int n = photos != null ? photos.size() : 0;
        drawTop(c, w, "Мои фото", n > 0 ? files(n) : null);
        if (n == 0) {
            drawMessage(c, w, h, Icons.PHOTO, loading ? "Загрузка…" : "Нет фотографий",
                    loading ? null : "Снимите фото камерой");
            return;
        }
        int rows = gridRows();
        int selRow = gridSel / GRID_COLS;
        if (selRow < gridTop) gridTop = selRow;
        if (selRow >= gridTop + rows) gridTop = selRow - rows + 1;
        float g = gap(), cs = cell();
        float top = topH(), bottom = h - softH();
        c.save();
        c.clipRect(0, top, w, bottom);
        int first = gridTop * GRID_COLS;
        int last = Math.min(n, first + (int) Math.ceil((bottom - top) / (cs + g)) * GRID_COLS);
        // Подкачка следующего ряда заранее: видимые запросятся при отрисовке и окажутся первыми.
        for (int i = Math.min(n, last + GRID_COLS) - 1; i >= last; i--) thumbs.get(photos.get(i), gridThumbSize());
        int size = gridThumbSize();
        for (int i = first; i < last; i++) {
            int row = i / GRID_COLS - gridTop, col = i % GRID_COLS;
            float x = col * (cs + g), y = top + row * (cs + g);
            if (y > bottom) break;
            Media.Item it = photos.get(i);
            boolean sel = i == gridSel;
            r.set(x, y, x + cs, y + cs);
            if (sel) {
                fill.setColor(t.secondaryContainer);
                c.drawRect(r, fill);
                float in = 4 * d, rad = 12 * d;
                r.set(x + in, y + in, x + cs - in, y + cs - in);
                drawThumb(c, it, size, r, rad);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(2 * d);
                stroke.setColor(t.primary);
                c.drawRoundRect(r.left - d, r.top - d, r.right + d, r.bottom + d, rad + d, rad + d, stroke);
                stroke.setStyle(Paint.Style.FILL);
            } else {
                drawThumb(c, it, size, r, 0);
            }
        }
        int totalRows = (n + GRID_COLS - 1) / GRID_COLS;
        if (totalRows > rows) {
            float area = bottom - top;
            float bh = Math.max(14 * d, area * rows / totalRows);
            float by = top + (area - bh) * gridTop / Math.max(1, totalRows - rows);
            fill.setColor(ThemeColors.withAlpha(t.onSurface, 120));
            r.set(w - 3 * d, by + 2 * d, w - 1 * d, by + bh - 2 * d);
            c.drawRoundRect(r, d, d, fill);
        }
        c.restore();
    }

    private void drawThumb(Canvas c, Media.Item it, int size, RectF dst, float rad) {
        Thumbs.Thumb th = thumbs.get(it, size);
        if (th == null) {
            fill.setColor(t.surfaceContainerHighest);
            if (rad > 0) c.drawRoundRect(dst, rad, rad, fill);
            else c.drawRect(dst, fill);
            if (thumbs.failed(it, size)) {
                stroke.setColor(t.onSurfaceVariant);
                Icons.draw(c, Icons.BROKEN, dst.centerX(), dst.centerY(), 0.8f * d, stroke);
            }
            return;
        }
        float s = dst.width() / th.bmp.getWidth();
        if (rad > 0) {
            sm.setScale(s, dst.height() / th.bmp.getHeight());
            sm.postTranslate(dst.left, dst.top);
            th.shader.setLocalMatrix(sm);
            img.setShader(th.shader);
            c.drawRoundRect(dst, rad, rad, img);
            img.setShader(null);
        } else {
            c.drawBitmap(th.bmp, null, dst, img);
        }
    }

    // ---- редактор ----

    private void drawEditor(Canvas c, int w, int h) {
        RectF a = previewRect(pa);
        if (edit == null) return;
        edit.draw(c, a, compare);
        if (edit.loading || edit.failed || edit.raw == null) {
            set(regular, 14 * sp, 0xFFCCCCCC);
            String s = edit.failed ? "Не удалось открыть" : "Загрузка…";
            c.drawText(s, (w - text.measureText(s)) / 2, mid(a.centerY()), text);
        }
        if (saving) {
            fill.setColor(0x99000000);
            c.drawRect(a, fill);
            set(medium, 15 * sp, 0xFFFFFFFF);
            String s = "Сохранение…";
            c.drawText(s, (w - text.measureText(s)) / 2, mid(a.centerY()), text);
        }
        if (compare && edit.raw != null) {
            set(medium, 12 * sp, t.onPrimaryContainer);
            String s = "Без эффектов";
            float tw = text.measureText(s), ph = 12 * sp * 2f;
            r.set((w - tw) / 2 - 10 * d, a.top + 6 * d, (w + tw) / 2 + 10 * d, a.top + 6 * d + ph);
            fill.setColor(ThemeColors.withAlpha(t.primaryContainer, 235));
            c.drawRoundRect(r, ph / 2, ph / 2, fill);
            c.drawText(s, (w - tw) / 2, mid(r.centerY()), text);
        }
    }

    private void drawCrop(Canvas c, int w, int h) {
        RectF a = previewRect(pa);
        if (edit == null || edit.raw == null) {
            set(regular, 14 * sp, 0xFFCCCCCC);
            String s = "Загрузка…";
            c.drawText(s, (w - text.measureText(s)) / 2, mid(a.centerY()), text);
            return;
        }
        updateCropFrame();
        Matrix m = new Matrix();
        edit.cropMatrix(m, cropFrame, cropZoom, cropPanX, cropPanY);
        c.save();
        c.clipRect(cropFrame);
        edit.drawMatrix(c, m, false);
        c.restore();

        // затемняем всё вне кадра
        fill.setColor(0xA6000000);
        c.drawRect(a.left, a.top, a.right, cropFrame.top, fill);
        c.drawRect(a.left, cropFrame.bottom, a.right, a.bottom, fill);
        c.drawRect(a.left, cropFrame.top, cropFrame.left, cropFrame.bottom, fill);
        c.drawRect(cropFrame.right, cropFrame.top, a.right, cropFrame.bottom, fill);

        // сетка третей и рамка
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(1 * d);
        stroke.setColor(0x66FFFFFF);
        c.drawLine(cropFrame.left + cropFrame.width() / 3, cropFrame.top,
                cropFrame.left + cropFrame.width() / 3, cropFrame.bottom, stroke);
        c.drawLine(cropFrame.left + cropFrame.width() * 2 / 3, cropFrame.top,
                cropFrame.left + cropFrame.width() * 2 / 3, cropFrame.bottom, stroke);
        c.drawLine(cropFrame.left, cropFrame.top + cropFrame.height() / 3,
                cropFrame.right, cropFrame.top + cropFrame.height() / 3, stroke);
        c.drawLine(cropFrame.left, cropFrame.top + cropFrame.height() * 2 / 3,
                cropFrame.right, cropFrame.top + cropFrame.height() * 2 / 3, stroke);
        stroke.setStrokeWidth(2 * d);
        stroke.setColor(0xFFFFFFFF);
        c.drawRect(cropFrame, stroke);
        stroke.setStyle(Paint.Style.FILL);

        String label = Edit.CROP_NAMES[cropAspect] + (cropZoom > 1.01f ? " · " + fmtZoom(cropZoom) : "");
        set(medium, 12 * sp, 0xFFFFFFFF);
        float tw = text.measureText(label), ph = 12 * sp * 2.1f;
        r.set((w - tw) / 2 - 9 * d, a.top + 5 * d, (w + tw) / 2 + 9 * d, a.top + 5 * d + ph);
        fill.setColor(0x99000000);
        c.drawRoundRect(r, ph / 2, ph / 2, fill);
        c.drawText(label, (w - tw) / 2, mid(r.centerY()), text);
    }

    private void drawEditTop(Canvas c, int w) {
        float th = topH();
        fill.setColor(t.surface);
        c.drawRect(0, 0, w, th, fill);
        Media.Item it = edit != null ? edit.item : null;
        String name = it != null ? it.name : "Фото";
        String right = null;
        if (it != null && it.width > 0 && it.height > 0) right = it.width + "×" + it.height;
        set(regular, 11 * sp, t.onSurfaceVariant);
        float rw = right != null ? text.measureText(right) : 0;
        if (right != null) c.drawText(right, w - 10 * d - rw, mid(th / 2), text);
        float x = 10 * d;
        if (dirty) {
            fill.setColor(t.primary);
            c.drawCircle(x + 2.5f * d, th / 2, 2.5f * d, fill);
            x += 10 * d;
        }
        set(medium, 16 * sp, t.onSurface);
        c.drawText(ellipsize(name, w - x - 14 * d - rw), x, mid(th / 2), text);
    }

    private void drawToolBar(Canvas c, int w, int h) {
        float th = toolH(), top = h - softH() - th;
        fill.setColor(t.surface);
        c.drawRect(0, top, w, h - softH(), fill);
        float y1 = top + 13 * sp;
        if (cropMode) {
            set(medium, 15 * sp, t.onSurface);
            c.drawText("Обрезка", 10 * d, y1, text);
            String v = Edit.CROP_NAMES[cropAspect] + (cropZoom > 1.01f ? " · " + fmtZoom(cropZoom) : "");
            set(regular, 13 * sp, t.primary);
            c.drawText(v, w - 10 * d - text.measureText(v), y1, text);
            set(regular, 12 * sp, t.onSurfaceVariant);
            String hint = "1–6 формат · * / # масштаб";
            c.drawText(hint, (w - text.measureText(hint)) / 2, top + th - 4 * d, text);
            return;
        }
        if (edit == null) return;
        set(medium, 15 * sp, t.onSurface);
        c.drawText(Edit.TOOL_NAMES[tool], 10 * d, y1, text);
        String v = toolValue();
        set(regular, 14 * sp, t.primary);
        c.drawText(v, w - 10 * d - text.measureText(v), y1, text);

        float x0 = 11 * d, x1 = w - 11 * d, gy = top + th - 5 * d;
        if (tool == Edit.TOOL_FILTER) {
            int n = Edit.FILTER_NAMES.length;
            float step = (x1 - x0) / (n - 1);
            for (int i = 0; i < n; i++) {
                fill.setColor(i == edit.filter ? t.primary : t.outlineVariant);
                float rad = i == edit.filter ? 2.3f * d : 1.5f * d;
                c.drawCircle(x0 + step * i, gy, rad, fill);
            }
        } else {
            float val = toolValueInt();
            float vx = x0 + (x1 - x0) * (val + 100) / 200f;
            fill.setColor(t.outlineVariant);
            r.set(x0, gy - 1 * d, x1, gy + 1 * d);
            c.drawRoundRect(r, d, d, fill);
            fill.setColor(t.primary);
            r.set(x0, gy - 1 * d, vx, gy + 1 * d);
            c.drawRoundRect(r, d, d, fill);
            c.drawCircle(vx, gy, 2.4f * d, fill);
        }
    }

    private int toolValueInt() {
        switch (tool) {
            case Edit.TOOL_BRIGHT: return edit.brightness;
            case Edit.TOOL_CONTRAST: return edit.contrast;
            case Edit.TOOL_SAT: return edit.saturation;
            case Edit.TOOL_WARM: return edit.warmth;
            default: return 0;
        }
    }

    private String toolValue() {
        if (tool == Edit.TOOL_FILTER) return Edit.FILTER_NAMES[edit.filter];
        int v = toolValueInt();
        return v > 0 ? "+" + v : String.valueOf(v);
    }

    // ---- нижняя панель ----

    private void drawSoftBar(Canvas c, int w, int h) {
        float sh = softH(), top = h - sh;
        fill.setColor(t.surface);
        c.drawRect(0, top, w, h, fill);
        String left, center, right;
        if (sheet != null) {
            left = "";
            center = sheet.plain ? "Понятно" : sheet.size() > 0 ? "Выбрать" : "";
            right = "Назад";
        } else {
            switch (screen) {
                case S_PERM:
                    left = "";
                    center = "Разрешить";
                    right = "Выход";
                    break;
                case S_EMPTY:
                    left = "";
                    center = loading ? "" : "Обновить";
                    right = "Выход";
                    break;
                case S_GRID:
                    left = "Меню";
                    center = photos != null && !photos.isEmpty() ? "Открыть" : "";
                    right = "Выход";
                    break;
                default:
                    if (cropMode) {
                        left = "Формат";
                        center = "Готово";
                        right = "Отмена";
                    } else {
                        left = "Меню";
                        center = saving ? "" : "До/после";
                        right = "К списку";
                    }
                    break;
            }
        }
        set(regular, 14 * sp, t.onSurface);
        float base = mid(top + sh / 2);
        c.drawText(left, 8 * d, base, text);
        c.drawText(right, w - 8 * d - text.measureText(right), base, text);
        if (!center.isEmpty()) {
            set(medium, 14 * sp, t.onSecondaryContainer);
            float cw = text.measureText(center);
            float ph = sh - 8 * d;
            r.set((w - cw) / 2 - 11 * d, top + 4 * d, (w + cw) / 2 + 11 * d, top + 4 * d + ph);
            fill.setColor(t.secondaryContainer);
            c.drawRoundRect(r, ph / 2, ph / 2, fill);
            c.drawText(center, (w - cw) / 2, base, text);
        }
    }

    // ---- панель-список ----

    private void drawSheet(Canvas c, int w, int h) {
        Sheet s = sheet;
        float rowH = 30 * sp / baseSp * d;
        float titleH = 38 * d * fontScale;
        float bottom = h - softH();
        float maxList = h * 0.86f - softH() - titleH;
        int visible = Math.max(1, (int) (maxList / rowH));
        int rows = Math.min(visible, Math.max(1, s.size()));
        if (s.sel < s.top) s.top = s.sel;
        if (s.sel >= s.top + visible) s.top = s.sel - visible + 1;
        float top = bottom - titleH - rows * rowH - 8 * d;
        float rad = 22 * d;

        fill.setColor(t.surfaceContainerHigh);
        r.set(0, top, w, bottom + rad);
        c.drawRoundRect(r, rad, rad, fill);

        set(medium, 17 * sp, t.onSurface);
        float tb = mid(top + titleH / 2) + 2 * d;
        String pos = s.size() > visible ? (s.sel + 1) + "/" + s.size() : null;
        float posW = 0;
        if (pos != null) {
            set(regular, 12 * sp, t.onSurfaceVariant);
            posW = text.measureText(pos) + 8 * d;
            c.drawText(pos, w - 18 * d - text.measureText(pos), tb, text);
        }
        set(medium, 17 * sp, t.onSurface);
        c.drawText(ellipsize(s.title, w - 36 * d - posW), 18 * d, tb, text);
        float y = top + titleH;
        for (int k = s.top; k < Math.min(s.size(), s.top + visible); k++, y += rowH) {
            boolean sel = !s.plain && k == s.sel;
            boolean danger = s.danger && k == 0;
            if (sel) {
                fill.setColor(danger ? t.error : t.primaryContainer);
                r.set(8 * d, y + 2 * d, w - 8 * d, y + rowH - 2 * d);
                c.drawRoundRect(r, (rowH - 4 * d) / 2, (rowH - 4 * d) / 2, fill);
            }
            int onSel = danger ? (t.dark ? 0xFF601410 : 0xFFFFFFFF) : t.onPrimaryContainer;
            float left = 18 * d, right = w - 18 * d;
            String val = s.value != null ? s.value[k] : null;
            if (val != null) {
                if (sel && s.adjust != null && s.adjust[k]) val = "‹ " + val + " ›";
                set(regular, 13 * sp, sel ? onSel : t.onSurfaceVariant);
                val = ellipsize(val, (right - left) * 0.6f);
                float vw = text.measureText(val);
                c.drawText(val, right - vw, mid(y + rowH / 2), text);
                right -= vw + 7 * d;
            }
            if (s.plain) {
                set(regular, 13 * sp, t.onSurfaceVariant);
            } else {
                set(sel ? medium : regular, 15 * sp, sel ? onSel : danger ? t.error : t.onSurface);
            }
            c.drawText(ellipsize(s.main[k], right - left), left, mid(y + rowH / 2), text);
        }
    }

    // ---- подсказки ----

    private void drawSnack(Canvas c, int w, int h) {
        set(regular, 13 * sp, t.surface);
        String s = ellipsize(snack, w - 40 * d);
        float tw = text.measureText(s);
        float ch = 13 * sp * 2.2f;
        float bottom = h - softH() - 6 * d;
        if (screen == S_EDIT) bottom -= toolH();
        r.set((w - tw) / 2 - 14 * d, bottom - ch, (w + tw) / 2 + 14 * d, bottom);
        fill.setColor(t.onSurface);
        c.drawRoundRect(r, ch / 2, ch / 2, fill);
        c.drawText(s, (w - tw) / 2, mid(r.centerY()), text);
    }

    private void drawPill(Canvas c, int w, int h) {
        set(medium, 12 * sp, t.onPrimaryContainer);
        float tw = text.measureText(pill), ph = 12 * sp * 2.1f;
        float top = topH() + 6 * d;
        r.set((w - tw) / 2 - 10 * d, top, (w + tw) / 2 + 10 * d, top + ph);
        fill.setColor(ThemeColors.withAlpha(t.primaryContainer, 235));
        c.drawRoundRect(r, ph / 2, ph / 2, fill);
        c.drawText(pill, (w - tw) / 2, mid(r.centerY()), text);
    }
}