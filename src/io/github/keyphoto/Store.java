package io.github.keyphoto;

import android.content.Context;
import android.content.SharedPreferences;

/** Настройки: общий цвет Key*-приложений и размер шрифта. */
final class Store {
    static final float[] FONT = {0.88f, 1f, 1.12f, 1.25f};
    static final String[] FONT_NAMES = {"Мелкий", "Обычный", "Крупный", "Огромный"};

    private final SharedPreferences p;
    int seed, font;

    Store(Context c) {
        p = c.getSharedPreferences("prefs", Context.MODE_PRIVATE);
        seed = clamp(p.getInt("seed", ThemeColors.defaultSeed(c, 2)), ThemeColors.SEEDS.length);
        font = clamp(p.getInt("font", 1), FONT.length);
    }

    private static int clamp(int v, int n) {
        return v < 0 || v >= n ? 0 : v;
    }

    void save() {
        p.edit().putInt("seed", seed).putInt("font", font).apply();
    }
}
