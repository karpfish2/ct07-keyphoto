package io.github.keyphoto;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.media.ExifInterface;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Фото из MediaStore и файл, открытый по ссылке из другого приложения. */
final class Media {

    static final class Item {
        long id = -1;            // -1 — файл не из MediaStore
        Uri uri;
        String path, name, mime;
        long date, size;
        int width, height, orientation;

        String key() {
            return id >= 0 ? "i" + id : "u" + uri;
        }
    }

    static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private static final String[] COLS = {
            "_id", "_data", "_display_name", "mime_type", "datetaken", "date_modified",
            "_size", "width", "height", "orientation",
    };

    private Media() {}

    static List<Item> images(Context c) {
        List<Item> out = new ArrayList<>();
        Cursor q = null;
        try {
            q = c.getContentResolver().query(IMAGES, COLS, null, null, null);
            if (q == null) return out;
            while (q.moveToNext()) {
                Item it = new Item();
                it.id = q.getLong(0);
                it.uri = ContentUris.withAppendedId(IMAGES, it.id);
                it.path = q.getString(1);
                it.name = q.getString(2);
                it.mime = q.getString(3);
                long taken = q.getLong(4);
                it.date = taken > 0 ? taken : q.getLong(5) * 1000;
                it.size = q.getLong(6);
                it.width = q.getInt(7);
                it.height = q.getInt(8);
                it.orientation = norm(q.getInt(9));
                if (it.name == null && it.path != null) it.name = new File(it.path).getName();
                if (it.name == null) it.name = "Фото";
                out.add(it);
            }
        } catch (Exception ignored) {
            // нет доступа к памяти или провайдер недоступен — пустой список
        } finally {
            if (q != null) q.close();
        }
        Collections.sort(out, new Comparator<Item>() {
            @Override
            public int compare(Item a, Item b) {
                int r = Long.compare(b.date, a.date);
                return r != 0 ? r : Long.compare(b.id, a.id);
            }
        });
        return out;
    }

    static int norm(int deg) {
        return ((deg % 360) + 360) % 360 / 90 * 90;
    }

    /** content://media/..., file://..., любой content:// из EDIT/SEND. */
    static Item resolve(Context c, Uri uri, String type) {
        ContentResolver cr = c.getContentResolver();
        List<Item> found = new ArrayList<>();
        String s = uri.toString();
        if ("media".equals(uri.getAuthority())) {
            try {
                long id = ContentUris.parseId(uri);
                query(cr, "_id=?", new String[]{String.valueOf(id)}, found);
            } catch (Exception ignored) {
            }
        } else if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            query(cr, "_data=?", new String[]{uri.getPath()}, found);
        }
        if (!found.isEmpty()) return found.get(0);

        Item it = new Item();
        it.uri = uri;
        try {
            it.mime = type != null ? type : cr.getType(uri);
        } catch (Exception ignored) {
        }
        if ("file".equals(uri.getScheme())) {
            it.path = uri.getPath();
            File f = new File(it.path);
            it.name = f.getName();
            it.size = f.length();
            it.date = f.lastModified();
        } else {
            Cursor q = null;
            try {
                q = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null);
                if (q != null && q.moveToFirst()) {
                    it.name = q.getString(0);
                    it.size = q.getLong(1);
                }
            } catch (Exception ignored) {
            } finally {
                if (q != null) q.close();
            }
        }
        if (it.name == null) it.name = uri.getLastPathSegment();
        if (it.name == null) it.name = "Фото";
        if (it.path != null) it.orientation = exifOrientation(it.path);
        return it;
    }

    private static void query(ContentResolver cr, String sel, String[] args, List<Item> out) {
        Cursor q = null;
        try {
            q = cr.query(IMAGES, COLS, sel, args, null);
            if (q == null) return;
            while (q.moveToNext()) {
                Item it = new Item();
                it.id = q.getLong(0);
                it.uri = ContentUris.withAppendedId(IMAGES, it.id);
                it.path = q.getString(1);
                it.name = q.getString(2);
                it.mime = q.getString(3);
                long taken = q.getLong(4);
                it.date = taken > 0 ? taken : q.getLong(5) * 1000;
                it.size = q.getLong(6);
                it.width = q.getInt(7);
                it.height = q.getInt(8);
                it.orientation = norm(q.getInt(9));
                if (it.name == null && it.path != null) it.name = new File(it.path).getName();
                out.add(it);
            }
        } catch (Exception ignored) {
        } finally {
            if (q != null) q.close();
        }
    }

    static int exifOrientation(String path) {
        try {
            switch (new ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                case ExifInterface.ORIENTATION_ROTATE_90: return 90;
                case ExifInterface.ORIENTATION_ROTATE_180: return 180;
                case ExifInterface.ORIENTATION_ROTATE_270: return 270;
                default: return 0;
            }
        } catch (Exception e) {
            return 0;
        }
    }
}
