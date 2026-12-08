package io.github.keyphoto;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Фоторедактор для кнопочного CT07.
 * Список фото → редактор: ↑↓ инструмент, ←→ значение, 1–9 фильтры, OK (удерживать) — сравнить,
 * Меню/долгое OK — действия, правая софт-клавиша — назад. Обрезка: стрелки, * / #, 1–6, OK.
 */
public final class EditorActivity extends Activity {
    private static final int SHEET_MENU = 1, SHEET_CONFIRM = 2, SHEET_INFO = 3;
    private static final int M_SAVE = 0, M_CROP = 1, M_ROT_R = 2, M_ROT_L = 3, M_FLIP = 4,
            M_RESET = 5, M_OTHER = 6, M_HELP = 7;
    private static final int G_REFRESH = 20, G_COLOR = 21, G_FONT = 22, G_ABOUT = 23;
    private static final int C_SAVE_EXIT = 30, C_EXIT = 31, C_STAY = 32;
    private static final int REQ_PERM = 1;

    private EditorView view;
    private Edit edit;
    private Thumbs thumbs;
    private Store st;
    private HandlerThread ioThread;
    private Handler io;
    private final Handler h = new Handler();

    private boolean external, gridDirty, saving, savingExit, pendingSave, hintShown;
    private boolean resumed, observing;
    private int loadGen;
    private int downCode = -1, swallowUp = -1;
    private boolean okDown;
    private float density;

    private final Runnable redraw = new Runnable() {
        @Override
        public void run() {
            view.invalidate();
        }
    };

    private final Runnable reloadLater = new Runnable() {
        @Override
        public void run() {
            reload();
        }
    };

    private final ContentObserver mouseObserver = new ContentObserver(h) {
        @Override
        public void onChange(boolean self) {
            MouseMode.removeSelf(EditorActivity.this);
        }
    };

    private final ContentObserver mediaObserver = new ContentObserver(h) {
        @Override
        public void onChange(boolean self) {
            gridDirty = true;
            if (resumed && (view.screen == EditorView.S_GRID || view.screen == EditorView.S_EMPTY)) {
                h.removeCallbacks(reloadLater);
                h.postDelayed(reloadLater, 800);
            }
        }
    };

    // ---------------- жизненный цикл ----------------

    @Override
    protected void onCreate(Bundle b) {
        MouseMode.removeSelf(this);
        super.onCreate(b);
        st = new Store(this);
        density = getResources().getDisplayMetrics().density;
        ioThread = new HandlerThread("io");
        ioThread.start();
        io = new Handler(ioThread.getLooper());

        view = new EditorView(this);
        view.setFocusable(false); // все клавиши приходят в onKeyDown активити
        setContentView(view);

        thumbs = new Thumbs(getContentResolver(), redraw);
        view.thumbs = thumbs;
        edit = new Edit(getContentResolver(), io, h, redraw);
        view.edit = edit;

        view.setFontScale(Store.FONT[st.font]);
        applyTheme();
        handleIntent(getIntent());
    }

    private void handleIntent(Intent i) {
        String a = i.getAction();
        Uri data = i.getData();
        if (Intent.ACTION_SEND.equals(a)) {
            Uri stream = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (stream != null) data = stream;
        }
        if (data != null) {
            external = true;
            setResult(RESULT_CANCELED);
            openExternal(data, i.getType());
            return;
        }
        if (hasMediaPermission()) startLoading();
        else view.screen = EditorView.S_PERM;
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        MouseMode.removeSelf(this);
        getContentResolver().registerContentObserver(MouseMode.URI, false, mouseObserver);
        if (view.screen == EditorView.S_PERM && hasMediaPermission()) startLoading();
        else if (gridDirty && view.screen != EditorView.S_EDIT) {
            gridDirty = false;
            reload();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        getContentResolver().unregisterContentObserver(mouseObserver);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (observing) getContentResolver().unregisterContentObserver(mediaObserver);
        h.removeCallbacksAndMessages(null);
        thumbs.quit();
        edit.release();
        ioThread.quitSafely();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN) thumbs.trim();
    }

    private void applyTheme() {
        ThemeColors t = ThemeColors.from(ThemeColors.SEEDS[st.seed], true);
        view.t = t;
        Window w = getWindow();
        w.setStatusBarColor(t.surface);
        w.setNavigationBarColor(t.surface);
        view.invalidate();
    }

    private void setFullscreen(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
    }

    // ---------------- доступ к памяти ----------------

    private static String[] neededPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_EXTERNAL_STORAGE};
        }
        return new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE};
    }

    private boolean hasMediaPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasWritePermission() {
        if (Build.VERSION.SDK_INT >= 29) return true;
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req != REQ_PERM) return;
        if (hasMediaPermission()) {
            if (view.screen == EditorView.S_PERM) startLoading();
            if (pendingSave) {
                pendingSave = false;
                save();
            }
        } else {
            view.showSnack("Доступ не выдан");
        }
        view.invalidate();
    }

    // ---------------- список фото ----------------

    private void startLoading() {
        if (!observing) {
            observing = true;
            getContentResolver().registerContentObserver(Media.IMAGES, true, mediaObserver);
        }
        if (view.photos == null) {
            view.screen = EditorView.S_GRID;
            view.loading = true;
        }
        reload();
    }

    private void reload() {
        final int g = ++loadGen;
        io.post(new Runnable() {
            @Override
            public void run() {
                final List<Media.Item> list = Media.images(EditorActivity.this);
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        if (g != loadGen || isFinishing()) return;
                        view.photos = list;
                        view.loading = false;
                        if (view.screen != EditorView.S_EDIT) {
                            view.screen = list.isEmpty() ? EditorView.S_EMPTY : EditorView.S_GRID;
                        }
                        if (view.gridSel >= list.size()) view.gridSel = Math.max(0, list.size() - 1);
                        view.invalidate();
                    }
                });
            }
        });
    }

    private void openExternal(final Uri uri, final String type) {
        view.screen = EditorView.S_EDIT;
        setFullscreen(true);
        io.post(new Runnable() {
            @Override
            public void run() {
                final Media.Item it = Media.resolve(EditorActivity.this, uri, type);
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) return;
                        openEditor(it);
                    }
                });
            }
        });
    }

    // ---------------- редактор ----------------

    private void openEditor(Media.Item it) {
        view.sheet = null;
        view.screen = EditorView.S_EDIT;
        view.dirty = false;
        view.compare = false;
        view.cropMode = false;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        setFullscreen(true);
        edit.open(it);
        if (!hintShown) {
            hintShown = true;
            view.showSnack("↑↓ инструмент · ←→ значение");
        }
        view.invalidate();
    }

    private void markDirty() {
        view.dirty = true;
        view.invalidate();
    }

    private void closeEditor() {
        view.sheet = null;
        view.compare = false;
        view.cropMode = false;
        setFullscreen(false);
        edit.release();
        view.dirty = false;
        if (external) {
            finish();
            return;
        }
        view.screen = view.photos == null || view.photos.isEmpty()
                ? EditorView.S_EMPTY : EditorView.S_GRID;
        if (gridDirty) {
            gridDirty = false;
            reload();
        }
        view.invalidate();
    }

    private void enterCrop() {
        if (edit.raw == null) {
            view.showSnack("Фото ещё загружается");
            return;
        }
        view.cropMode = true;
        view.cropAspect = 0;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        view.updateCropFrame();
        view.invalidate();
    }

    private void cancelCrop() {
        view.cropMode = false;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        view.invalidate();
    }

    private void applyCrop() {
        if (edit.raw == null) return;
        view.clampCropPan();
        Matrix m = new Matrix();
        edit.cropMatrix(m, view.cropFrame, view.cropZoom, view.cropPanX, view.cropPanY);
        boolean ok = edit.setCrop(m, view.cropFrame);
        view.cropMode = false;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        if (ok) markDirty();
        else view.showSnack("Кадр слишком мал");
        view.invalidate();
    }

    private void cycleCropAspect() {
        view.cropAspect = (view.cropAspect + 1) % Edit.CROP_ASPECTS.length;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        view.updateCropFrame();
        view.showPill(Edit.CROP_NAMES[view.cropAspect]);
    }

    private void setCropAspect(int i) {
        if (i < 0 || i >= Edit.CROP_ASPECTS.length) return;
        view.cropAspect = i;
        view.cropZoom = 1;
        view.cropPanX = view.cropPanY = 0;
        view.updateCropFrame();
        view.showPill(Edit.CROP_NAMES[i]);
    }

    private void panCrop(float fx, float fy) {
        view.cropPanX += fx * 7 * density;
        view.cropPanY += fy * 7 * density;
        view.clampCropPan();
        view.invalidate();
    }

    private void zoomCrop(int dir) {
        float z = view.cropZoom * (dir > 0 ? 1.25f : 0.8f);
        view.cropZoom = Math.max(1f, Math.min(4f, z));
        view.clampCropPan();
        view.showPill(view.cropZoomText());
    }

    private void adjustTool(int dir) {
        if (edit.raw == null) return;
        switch (view.tool) {
            case Edit.TOOL_BRIGHT: edit.brightness = clamp(edit.brightness + dir * 5); break;
            case Edit.TOOL_CONTRAST: edit.contrast = clamp(edit.contrast + dir * 5); break;
            case Edit.TOOL_SAT: edit.saturation = clamp(edit.saturation + dir * 5); break;
            case Edit.TOOL_WARM: edit.warmth = clamp(edit.warmth + dir * 5); break;
            default: return;
        }
        markDirty();
        edit.bump();
    }

    private void setFilter(int f) {
        if (edit.raw == null) return;
        int n = Edit.FILTER_NAMES.length;
        edit.filter = Math.max(0, Math.min(n - 1, f));
        markDirty();
        edit.bump();
        view.showPill(Edit.FILTER_NAMES[edit.filter]);
    }

    private static int clamp(int v) {
        return v < -100 ? -100 : v > 100 ? 100 : v;
    }

    // ---------------- сохранение ----------------

    private static final class Saved {
        final String name;
        final Uri uri;

        Saved(String name, Uri uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    private void save() {
        if (saving) return;
        if (edit.raw == null) {
            view.showSnack("Фото ещё загружается");
            return;
        }
        if (!hasWritePermission()) {
            pendingSave = true;
            requestPermissions(neededPermissions(), REQ_PERM);
            view.showSnack("Разрешите доступ к памяти");
            return;
        }
        saving = true;
        view.saving = true;
        view.invalidate();
        io.post(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                Saved res = null;
                String err = null;
                try {
                    b = edit.renderFull();
                    if (b == null) throw new IOException("decode");
                    res = write(b);
                } catch (OutOfMemoryError e) {
                    err = "Мало памяти";
                } catch (Throwable t) {
                    err = "Не удалось сохранить";
                } finally {
                    if (b != null) b.recycle();
                }
                final Saved fs = res;
                final String fe = err;
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        saving = false;
                        view.saving = false;
                        if (fs == null) {
                            savingExit = false;
                            view.showSnack(fe != null ? fe : "Не удалось сохранить");
                            view.invalidate();
                            return;
                        }
                        view.dirty = false;
                        gridDirty = true;
                        if (external) {
                            setResult(RESULT_OK, new Intent().setData(fs.uri));
                        }
                        if (savingExit) {
                            savingExit = false;
                            closeEditor();
                        } else {
                            view.showSnack("Сохранено: " + fs.name);
                            view.invalidate();
                        }
                    }
                });
            }
        });
    }

    private Saved write(Bitmap b) throws Exception {
        String name = "KeyPhoto-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".jpg";
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/KeyPhoto");
                v.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    OutputStream out = getContentResolver().openOutputStream(uri);
                    boolean ok = false;
                    try {
                        if (out != null) ok = b.compress(Bitmap.CompressFormat.JPEG, 92, out);
                    } finally {
                        if (out != null) out.close();
                    }
                    if (ok) {
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.Images.Media.IS_PENDING, 0);
                        getContentResolver().update(uri, done, null, null);
                        return new Saved(name, uri);
                    }
                    getContentResolver().delete(uri, null, null);
                }
            } catch (Exception ignored) {
                // ниже — запись обычным файлом (на этой прошивке она тоже доступна)
            }
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "KeyPhoto");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("mkdirs");
        File f = new File(dir, name);
        FileOutputStream out = new FileOutputStream(f);
        try {
            if (!b.compress(Bitmap.CompressFormat.JPEG, 92, out)) throw new IOException("compress");
        } finally {
            out.close();
        }
        MediaScannerConnection.scanFile(this, new String[]{f.getAbsolutePath()},
                new String[]{"image/jpeg"}, null);
        return new Saved(name, Uri.fromFile(f));
    }

    // ---------------- клавиши ----------------

    private static boolean isDigit(int code) {
        return code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9;
    }

    private static boolean isOk(int code) {
        return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER;
    }

    private static boolean isBack(int code) {
        return code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_SOFT_RIGHT || code == KeyEvent.KEYCODE_DEL;
    }

    private static boolean isMenu(int code) {
        return code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SOFT_LEFT;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        boolean first = e.getRepeatCount() == 0;
        if (first) { downCode = code; okDown = false; }
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return super.onKeyDown(code, e);
        }
        if (saving) return true;
        if (first && (isOk(code) || isBack(code))) e.startTracking();
        if (first && view.sheet == null && view.screen == EditorView.S_EDIT
                && !view.cropMode && isOk(code)) {
            view.compare = true;
            view.invalidate();
        }
        boolean handled;
        if (view.sheet != null) {
            handled = sheetKeyDown(code, first);
        } else {
            switch (view.screen) {
                case EditorView.S_EDIT: handled = editKeyDown(code, first); break;
                case EditorView.S_GRID: handled = gridKeyDown(code, first); break;
                default: handled = false;
            }
        }
        if (isOk(code) && first) okDown = true;
        if (handled || isOk(code) || isBack(code) || isMenu(code) || code == KeyEvent.KEYCODE_CALL) {
            view.invalidate();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyLongPress(int code, KeyEvent e) {
        if (isOk(code) && okDown && view.sheet == null) {
            okDown = false;
            view.compare = false;
            if (view.screen == EditorView.S_EDIT) {
                if (!view.cropMode) openEditorMenu();
                view.invalidate();
                return true;
            }
            if (view.screen == EditorView.S_GRID) {
                openGridMenu();
                view.invalidate();
                return true;
            }
        }
        if (isOk(code) || isBack(code)) return true;
        return super.onKeyLongPress(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        if (code == swallowUp) { swallowUp = -1; downCode = -1; return true; }
        boolean mine = code == downCode;
        if (mine) downCode = -1;
        boolean longPress = e.isCanceled() || (e.getFlags() & KeyEvent.FLAG_CANCELED_LONG_PRESS) != 0;
        if (isBack(code)) {
            if (mine && !longPress) back();
            view.invalidate();
            return true;
        }
        if (isMenu(code)) {
            if (mine) {
                if (view.sheet != null) {
                    view.sheet = null;
                } else if (view.screen == EditorView.S_EDIT && view.cropMode) {
                    cycleCropAspect();
                } else if (view.screen == EditorView.S_EDIT) {
                    openEditorMenu();
                } else if (view.screen == EditorView.S_GRID || view.screen == EditorView.S_EMPTY) {
                    openGridMenu();
                }
            }
            view.invalidate();
            return true;
        }
        if (isOk(code)) {
            if (view.compare) view.compare = false;
            if (mine && okDown && !longPress) ok();
            okDown = false;
            view.invalidate();
            return true;
        }
        if (code == KeyEvent.KEYCODE_CALL) return true; // иначе PhoneWindow откроет звонилку
        return super.onKeyUp(code, e);
    }

    private boolean gridKeyDown(int code, boolean first) {
        List<Media.Item> l = view.photos;
        if (l == null || l.isEmpty()) return false;
        int n = l.size(), s = view.gridSel, cols = EditorView.GRID_COLS;
        int rows = view.gridRows();
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: view.gridSel = Math.max(0, s - 1); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: view.gridSel = Math.min(n - 1, s + 1); return true;
            case KeyEvent.KEYCODE_DPAD_UP: if (s >= cols) view.gridSel = s - cols; return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (s + cols < n) view.gridSel = s + cols;
                else if (s / cols < (n - 1) / cols) view.gridSel = n - 1;
                return true;
            case KeyEvent.KEYCODE_STAR:
                view.gridSel = Math.max(s % cols, s - rows * cols);
                view.gridTop = Math.max(0, view.gridTop - rows);
                return true;
            case KeyEvent.KEYCODE_POUND: {
                int lastRow = (n - 1) / cols;
                view.gridSel = Math.min(n - 1, s + rows * cols);
                view.gridTop = Math.max(0, Math.min(lastRow - rows + 1, view.gridTop + rows));
                return true;
            }
            case KeyEvent.KEYCODE_0:
                view.gridSel = 0;
                view.gridTop = 0;
                return true;
        }
        if (isDigit(code)) {
            if (!first) return true;
            int k = code - KeyEvent.KEYCODE_1;
            int idx = (view.gridTop + k / cols) * cols + k % cols;
            if (idx < n) openEditor(l.get(idx));
            return true;
        }
        return code == KeyEvent.KEYCODE_CALL;
    }

    private boolean editKeyDown(int code, boolean first) {
        if (view.cropMode) return cropKeyDown(code, first);
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (first) view.tool = (view.tool + Edit.TOOL_NAMES.length - 1) % Edit.TOOL_NAMES.length;
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (first) view.tool = (view.tool + 1) % Edit.TOOL_NAMES.length;
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (view.tool == Edit.TOOL_FILTER) {
                    if (first) setFilter(edit.filter - 1);
                } else {
                    adjustTool(-1);
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (view.tool == Edit.TOOL_FILTER) {
                    if (first) setFilter(edit.filter + 1);
                } else {
                    adjustTool(1);
                }
                return true;
        }
        if (isDigit(code)) {
            if (first && code != KeyEvent.KEYCODE_0) setFilter(code - KeyEvent.KEYCODE_1);
            return true;
        }
        return code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_POUND
                || code == KeyEvent.KEYCODE_CALL;
    }

    private boolean cropKeyDown(int code, boolean first) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT: panCrop(1, 0); return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT: panCrop(-1, 0); return true;
            case KeyEvent.KEYCODE_DPAD_UP: panCrop(0, 1); return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: panCrop(0, -1); return true;
            case KeyEvent.KEYCODE_STAR:
                if (first) zoomCrop(-1);
                return true;
            case KeyEvent.KEYCODE_POUND:
                if (first) zoomCrop(1);
                return true;
            case KeyEvent.KEYCODE_0:
                if (first) {
                    view.cropZoom = 1;
                    view.cropPanX = view.cropPanY = 0;
                    view.clampCropPan();
                    view.showPill("1×");
                }
                return true;
        }
        if (isDigit(code) && first) {
            setCropAspect(code - KeyEvent.KEYCODE_1);
            return true;
        }
        return code == KeyEvent.KEYCODE_CALL;
    }

    private void ok() {
        if (view.sheet != null) {
            sheetOk();
            return;
        }
        switch (view.screen) {
            case EditorView.S_PERM:
                requestPermissions(neededPermissions(), REQ_PERM);
                break;
            case EditorView.S_GRID:
                if (view.photos != null && !view.photos.isEmpty()) openEditor(view.photos.get(view.gridSel));
                else reload();
                break;
            case EditorView.S_EMPTY:
                reload();
                break;
            case EditorView.S_EDIT:
                if (view.cropMode) applyCrop();
                break;
        }
    }

    private void back() {
        if (view.sheet != null) {
            view.sheet = null;
            return;
        }
        switch (view.screen) {
            case EditorView.S_EDIT:
                if (view.cropMode) {
                    cancelCrop();
                    return;
                }
                if (view.dirty) {
                    confirmExit();
                    return;
                }
                closeEditor();
                return;
            default:
                finish();
        }
    }

    private void confirmExit() {
        EditorView.Sheet s = new EditorView.Sheet();
        s.kind = SHEET_CONFIRM;
        s.title = "Не сохранено";
        s.main = new String[]{"Сохранить и выйти", "Выйти без сохранения", "Продолжить правку"};
        s.ids = new int[]{C_SAVE_EXIT, C_EXIT, C_STAY};
        s.sel = 2;
        view.sheet = s;
        view.invalidate();
    }

    // ---------------- меню ----------------

    private void openEditorMenu() {
        Media.Item it = edit.item;
        EditorView.Sheet s = new EditorView.Sheet();
        s.kind = SHEET_MENU;
        s.title = it != null ? it.name : "Правка";
        List<Integer> ids = new ArrayList<>();
        List<String> names = new ArrayList<>();
        List<String> values = new ArrayList<>();
        add(ids, names, values, M_SAVE, "Сохранить", null);
        add(ids, names, values, M_CROP, "Обрезка", null);
        add(ids, names, values, M_ROT_R, "Повернуть вправо", null);
        add(ids, names, values, M_ROT_L, "Повернуть влево", null);
        add(ids, names, values, M_FLIP, "Отразить", null);
        add(ids, names, values, M_RESET, "Сбросить правки", null);
        if (!external) add(ids, names, values, M_OTHER, "Другое фото", null);
        add(ids, names, values, M_HELP, "Подсказки", null);
        s.ids = toInts(ids);
        s.main = names.toArray(new String[0]);
        s.value = values.toArray(new String[0]);
        view.sheet = s;
        view.invalidate();
    }

    private void openGridMenu() {
        EditorView.Sheet s = new EditorView.Sheet();
        s.kind = SHEET_MENU;
        s.title = "Меню";
        s.main = new String[]{"Обновить", "Цвет", "Шрифт", "О программе"};
        s.ids = new int[]{G_REFRESH, G_COLOR, G_FONT, G_ABOUT};
        s.adjust = new boolean[]{false, true, true, false};
        s.value = gridSheetValues();
        view.sheet = s;
        view.invalidate();
    }

    private String[] gridSheetValues() {
        return new String[]{null, ThemeColors.SEED_NAMES[st.seed], Store.FONT_NAMES[st.font], null};
    }

    private static void add(List<Integer> ids, List<String> names, List<String> values,
                            int id, String n, String v) {
        ids.add(id);
        names.add(n);
        values.add(v);
    }

    private static int[] toInts(List<Integer> l) {
        int[] a = new int[l.size()];
        for (int i = 0; i < a.length; i++) a[i] = l.get(i);
        return a;
    }

    private void openInfo(String title, String[] lines) {
        EditorView.Sheet s = new EditorView.Sheet();
        s.kind = SHEET_INFO;
        s.title = title;
        s.main = lines;
        s.plain = true;
        view.sheet = s;
        view.invalidate();
    }

    private void help() {
        openInfo("Подсказки", new String[]{
                "↑↓ — выбрать инструмент",
                "←→ — изменить значение",
                "1–9 — готовые фильтры",
                "OK нажать — показать без эффектов",
                "OK удерживать — меню",
                "Меню — сохранить, обрезка",
                "Обрезка: стрелки — сдвиг кадра",
                "* и # — масштаб, 1–6 — формат",
        });
    }

    private void about() {
        openInfo("О программе", new String[]{
                "Фоторедактор для CT07",
                "Версия 1.0",
                "Экран 240×320, только кнопки",
                "Без AndroidX и Gradle",
                "Фото: Pictures/KeyPhoto",
        });
    }

    private boolean sheetKeyDown(int code, boolean first) {
        EditorView.Sheet s = view.sheet;
        int n = s.size();
        if (s.plain) {
            return n == 0 || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT;
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: s.sel = (s.sel + n - 1) % n; return true;
            case KeyEvent.KEYCODE_DPAD_DOWN: s.sel = (s.sel + 1) % n; return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (first && s.adjust != null && s.adjust[s.sel]) {
                    adjustSetting(s.ids[s.sel], code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                }
                return true;
        }
        if (isDigit(code) && code != KeyEvent.KEYCODE_0 && first && s.kind == SHEET_MENU) {
            int i = code - KeyEvent.KEYCODE_1;
            if (i < n) {
                s.sel = i;
                sheetOk();
            }
            return true;
        }
        return isDigit(code) || code == KeyEvent.KEYCODE_STAR || code == KeyEvent.KEYCODE_POUND;
    }

    private void sheetOk() {
        EditorView.Sheet s = view.sheet;
        if (s == null) return;
        if (s.size() == 0 || s.plain) {
            view.sheet = null;
            return;
        }
        int id = s.ids[s.sel];
        if (s.kind == SHEET_MENU && view.screen == EditorView.S_GRID) {
            if (id == G_COLOR || id == G_FONT) {
                adjustSetting(id, 1);
                s.value = gridSheetValues();
                view.invalidate();
                return;
            }
            view.sheet = null;
            if (id == G_REFRESH) reload();
            else if (id == G_ABOUT) about();
            view.invalidate();
            return;
        }
        view.sheet = null;
        if (s.kind == SHEET_CONFIRM) {
            switch (id) {
                case C_SAVE_EXIT:
                    savingExit = true;
                    save();
                    break;
                case C_EXIT:
                    closeEditor();
                    break;
                default:
                    break;
            }
            return;
        }
        switch (id) {
            case M_SAVE: save(); break;
            case M_CROP: enterCrop(); break;
            case M_ROT_R: edit.rotateBy(90); markDirty(); break;
            case M_ROT_L: edit.rotateBy(-90); markDirty(); break;
            case M_FLIP: edit.flipHorizontal(); markDirty(); break;
            case M_RESET:
                edit.reset();
                view.dirty = false;
                view.showSnack("Правки сброшены");
                break;
            case M_OTHER:
                if (view.dirty) confirmExit();
                else closeEditor();
                break;
            case M_HELP: help(); break;
        }
        view.invalidate();
    }

    private void adjustSetting(int id, int dir) {
        if (id == G_COLOR) {
            st.seed = (st.seed + dir + ThemeColors.SEEDS.length) % ThemeColors.SEEDS.length;
            applyTheme();
        } else if (id == G_FONT) {
            st.font = Math.max(0, Math.min(Store.FONT.length - 1, st.font + dir));
            view.setFontScale(Store.FONT[st.font]);
        }
        st.save();
        if (view.sheet != null) {
            view.sheet.value = gridSheetValues();
        }
    }
}
