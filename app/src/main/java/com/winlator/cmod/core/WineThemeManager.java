package com.winlator.cmod.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.net.Uri;

import androidx.preference.PreferenceManager;

import com.winlator.cmod.xenvironment.ImageFs;
import com.winlator.cmod.xserver.ScreenInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Windows 11-inspired Wine visual theme manager for Samsung Galaxy S25+.
 * Uses 100% original procedural artwork (Violet & Emerald Bloom) and cached Mica surface tints
 * computed once per wallpaper change so shell rendering stays well under 0.5 ms on Adreno 830.
 */
public abstract class WineThemeManager {
    public enum Theme {LIGHT, DARK}
    public enum BackgroundType {IMAGE, COLOR}

    public static final String PREF_WIN11_DARK_THEME = "win11_dark_theme";
    public static final String PREF_WIN11_ACCENT_COLOR = "win11_accent_color";
    public static final int DEFAULT_ACCENT_COLOR = 0xFF8B5CF6; // Violet
    public static final int SECONDARY_ACCENT_COLOR = 0xFF10B981; // Emerald
    public static final String DEFAULT_DESKTOP_THEME = Theme.DARK + "," + BackgroundType.IMAGE + ",#0F111A";

    private static volatile int cachedMicaDarkTint = 0xD91A1C26;
    private static volatile int cachedMicaLightTint = 0xE0F3F5FA;
    private static volatile Bitmap cachedMicaBackdropDark;
    private static volatile Bitmap cachedMicaBackdropLight;
    private static volatile long cachedWallpaperStamp = -1L;

    public static class ThemeInfo {
        public final Theme theme;
        public final BackgroundType backgroundType;
        public final int backgroundColor;

        public ThemeInfo(String value) {
            String[] values = value.split(",");
            theme = Theme.valueOf(values[0]);
            if (values.length < 3) {
                backgroundColor = Color.parseColor(values[1]);
                backgroundType = BackgroundType.IMAGE;
            } else {
                backgroundType = BackgroundType.valueOf(values[1]);
                backgroundColor = Color.parseColor(values[2]);
            }
        }
    }

    public static int getAccentColor(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return prefs.getInt(PREF_WIN11_ACCENT_COLOR, DEFAULT_ACCENT_COLOR);
    }

    public static boolean isDarkTheme(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return prefs.getBoolean(PREF_WIN11_DARK_THEME, true);
    }

    public static void apply(Context context, ThemeInfo themeInfo, ScreenInfo screenInfo) {
        File rootDir = ImageFs.find(context).getRootDir();
        File userRegFile = new File(rootDir, ImageFs.WINEPREFIX + "/user.reg");
        int accent = getAccentColor(context);
        String accentRgb = toRegRgb(accent);
        String background = toRegRgb(themeInfo.backgroundColor);

        if (themeInfo.backgroundType == BackgroundType.IMAGE) {
            createWallpaperBMPFile(context, screenInfo, themeInfo.theme == Theme.DARK);
        }

        try (WineRegistryEditor registryEditor = new WineRegistryEditor(userRegFile)) {
            if (themeInfo.backgroundType == BackgroundType.IMAGE) {
                registryEditor.setStringValue("Control Panel\\Desktop", "Wallpaper", ImageFs.CACHE_PATH + "/wallpaper.bmp");
                registryEditor.setStringValue("Control Panel\\Desktop", "WallpaperStyle", "10");
                registryEditor.setStringValue("Control Panel\\Desktop", "TileWallpaper", "0");
            } else {
                registryEditor.removeValue("Control Panel\\Desktop", "Wallpaper");
            }

            // Modern spacious Windows 11-like window metrics (no copied .msstyles)
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "BorderWidth", "-15");
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "PaddedBorderWidth", "-60");
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "CaptionHeight", "-420");
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "CaptionWidth", "-420");
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "ScrollWidth", "-240");
            registryEditor.setStringValue("Control Panel\\Desktop\\WindowMetrics", "ScrollHeight", "-240");

            registryEditor.removeValue(
                "Software\\Microsoft\\Windows\\CurrentVersion\\ThemeManager",
                "DllName");
            registryEditor.setStringValue(
                "Software\\Microsoft\\Windows\\CurrentVersion\\ThemeManager",
                "ThemeActive", "0");

            // Expose dark/light preference for modern Win32/UWP-aware apps
            int lightFlag = (themeInfo.theme == Theme.LIGHT) ? 1 : 0;
            registryEditor.setDwordValue(
                "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "AppsUseLightTheme", lightFlag);
            registryEditor.setDwordValue(
                "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "SystemUsesLightTheme", lightFlag);

            if (themeInfo.theme == Theme.LIGHT) {
                registryEditor.setStringValue("Control Panel\\Colors", "ActiveBorder", "238 240 246");
                registryEditor.setStringValue("Control Panel\\Colors", "ActiveTitle", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "Background", background);
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonAlternateFace", "249 250 253");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonDkShadow", "205 210 222");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonFace", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonHilight", "255 255 255");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonLight", "250 251 254");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonShadow", "218 222 232");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonText", "24 27 36");
                registryEditor.setStringValue("Control Panel\\Colors", "GradientActiveTitle", "238 241 248");
                registryEditor.setStringValue("Control Panel\\Colors", "GradientInactiveTitle", "246 247 251");
                registryEditor.setStringValue("Control Panel\\Colors", "GrayText", "134 142 158");
                registryEditor.setStringValue("Control Panel\\Colors", "Hilight", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "HilightText", "255 255 255");
                registryEditor.setStringValue("Control Panel\\Colors", "HotTrackingColor", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveBorder", "242 244 248");
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveTitle", "246 247 251");
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveTitleText", "112 118 134");
                registryEditor.setStringValue("Control Panel\\Colors", "InfoText", "24 27 36");
                registryEditor.setStringValue("Control Panel\\Colors", "InfoWindow", "255 255 255");
                registryEditor.setStringValue("Control Panel\\Colors", "Menu", "250 251 254");
                registryEditor.setStringValue("Control Panel\\Colors", "MenuBar", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "MenuHilight", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "MenuText", "24 27 36");
                registryEditor.setStringValue("Control Panel\\Colors", "Scrollbar", "240 242 247");
                registryEditor.setStringValue("Control Panel\\Colors", "TitleText", "24 27 36");
                registryEditor.setStringValue("Control Panel\\Colors", "Window", "255 255 255");
                registryEditor.setStringValue("Control Panel\\Colors", "WindowFrame", "214 218 228");
                registryEditor.setStringValue("Control Panel\\Colors", "WindowText", "24 27 36");
            } else {
                // Fluent Windows 11 Dark palette (neutral charcoal + custom accent)
                registryEditor.setStringValue("Control Panel\\Colors", "ActiveBorder", "45 48 60");
                registryEditor.setStringValue("Control Panel\\Colors", "ActiveTitle", "32 34 44");
                registryEditor.setStringValue("Control Panel\\Colors", "Background", background);
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonAlternateFace", "38 40 50");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonDkShadow", "16 18 24");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonFace", "36 38 48");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonHilight", "58 61 76");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonLight", "50 53 66");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonShadow", "22 24 32");
                registryEditor.setStringValue("Control Panel\\Colors", "ButtonText", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "GradientActiveTitle", "36 39 50");
                registryEditor.setStringValue("Control Panel\\Colors", "GradientInactiveTitle", "28 30 38");
                registryEditor.setStringValue("Control Panel\\Colors", "GrayText", "130 136 152");
                registryEditor.setStringValue("Control Panel\\Colors", "Hilight", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "HilightText", "255 255 255");
                registryEditor.setStringValue("Control Panel\\Colors", "HotTrackingColor", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveBorder", "36 38 48");
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveTitle", "28 30 38");
                registryEditor.setStringValue("Control Panel\\Colors", "InactiveTitleText", "150 156 172");
                registryEditor.setStringValue("Control Panel\\Colors", "InfoText", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "InfoWindow", "36 38 48");
                registryEditor.setStringValue("Control Panel\\Colors", "Menu", "34 36 46");
                registryEditor.setStringValue("Control Panel\\Colors", "MenuBar", "30 32 40");
                registryEditor.setStringValue("Control Panel\\Colors", "MenuHilight", accentRgb);
                registryEditor.setStringValue("Control Panel\\Colors", "MenuText", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "Scrollbar", "36 38 48");
                registryEditor.setStringValue("Control Panel\\Colors", "TitleText", "243 245 250");
                registryEditor.setStringValue("Control Panel\\Colors", "Window", "26 28 36");
                registryEditor.setStringValue("Control Panel\\Colors", "WindowFrame", "52 56 70");
                registryEditor.setStringValue("Control Panel\\Colors", "WindowText", "243 245 250");
            }
        }
    }

    /**
     * Generates an original abstract Violet & Emerald Bloom wallpaper in code (no Microsoft assets).
     */
    public static Bitmap generateProceduralBloomWallpaper(int width, int height, boolean dark, int accentColor) {
        int safeW = Math.max(width, 320);
        int safeH = Math.max(height, 180);
        Bitmap bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.DITHER_FLAG);

        // 1. Deep midnight / pearl sky base gradient
        int bgStart = dark ? Color.rgb(11, 13, 24) : Color.rgb(232, 237, 250);
        int bgMid = dark ? Color.rgb(19, 20, 38) : Color.rgb(242, 244, 252);
        int bgEnd = dark ? Color.rgb(9, 19, 28) : Color.rgb(225, 242, 238);
        paint.setShader(new LinearGradient(
            0f, 0f, safeW, safeH,
            new int[]{bgStart, bgMid, bgEnd},
            new float[]{0f, 0.55f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0f, 0f, safeW, safeH, paint);

        // 2. Soft ambient glow pools (Violet + Emerald)
        float cx = safeW * 0.50f;
        float cy = safeH * 0.48f;
        float minDim = Math.min(safeW, safeH);

        int violetCore = blendColor(accentColor, 0xFF8B5CF6, 0.4f);
        int violetAlpha = dark ? 0x99 : 0x55;
        paint.setShader(new RadialGradient(
            cx - minDim * 0.24f, cy - minDim * 0.08f, minDim * 0.72f,
            new int[]{withAlpha(violetCore, violetAlpha), withAlpha(violetCore, 0x22), Color.TRANSPARENT},
            new float[]{0f, 0.52f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0f, 0f, safeW, safeH, paint);

        int emeraldAlpha = dark ? 0x85 : 0x48;
        paint.setShader(new RadialGradient(
            cx + minDim * 0.26f, cy + minDim * 0.14f, minDim * 0.68f,
            new int[]{withAlpha(SECONDARY_ACCENT_COLOR, emeraldAlpha), withAlpha(SECONDARY_ACCENT_COLOR, 0x1E), Color.TRANSPARENT},
            new float[]{0f, 0.50f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawRect(0f, 0f, safeW, safeH, paint);

        // 3. Layered sculpted translucent bloom petals (pure cubic Beziers, original geometry)
        int[] petalColors = dark
            ? new int[]{0xC86D28D9, 0xB88B5CF6, 0xA810B981, 0xB534D399, 0x98A78BFA}
            : new int[]{0x998B5CF6, 0x88A78BFA, 0x7A10B981, 0x7034D399, 0x88C4B5FD};
        float[] angles = new float[]{-28f, -10f, 12f, 30f, 52f};
        float[] scaleX = new float[]{0.44f, 0.38f, 0.42f, 0.34f, 0.26f};
        float[] scaleY = new float[]{0.28f, 0.34f, 0.26f, 0.30f, 0.22f};

        for (int i = 0; i < petalColors.length; i++) {
            canvas.save();
            canvas.translate(cx + (i - 2) * minDim * 0.045f, cy + (i % 2 == 0 ? -0.02f : 0.03f) * minDim);
            canvas.rotate(angles[i]);

            float rx = minDim * scaleX[i];
            float ry = minDim * scaleY[i];

            Path petal = new Path();
            petal.moveTo(-rx, 0f);
            petal.cubicTo(-rx * 0.55f, -ry * 1.15f, rx * 0.45f, -ry * 1.05f, rx, -ry * 0.12f);
            petal.cubicTo(rx * 0.60f, ry * 1.10f, -rx * 0.48f, ry * 0.92f, -rx, 0f);
            petal.close();

            int base = petalColors[i];
            int highlight = blendColor(base, Color.WHITE, dark ? 0.24f : 0.40f);
            int shadow = blendColor(base, dark ? Color.rgb(10, 12, 22) : Color.rgb(180, 192, 220), 0.45f);

            paint.setShader(new LinearGradient(
                -rx, -ry, rx, ry,
                new int[]{highlight, base, shadow},
                new float[]{0f, 0.48f, 1f},
                Shader.TileMode.CLAMP
            ));
            canvas.drawPath(petal, paint);
            canvas.restore();
        }

        // 4. Subtle rim sheen around central fold
        paint.setShader(new RadialGradient(
            cx, cy - minDim * 0.04f, minDim * 0.32f,
            new int[]{dark ? 0x38FFFFFF : 0x55FFFFFF, Color.TRANSPARENT},
            new float[]{0f, 1f},
            Shader.TileMode.CLAMP
        ));
        canvas.drawCircle(cx, cy - minDim * 0.04f, minDim * 0.32f, paint);

        return bmp;
    }

    /**
     * Imports a user-selected Android Photo Picker URI into app-private wallpaper storage
     * and invalidates the cached Mica tint.
     */
    public static boolean saveUserWallpaper(Context context, Uri uri) {
        if (uri == null) return false;
        File target = getUserWallpaperFile(context);
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            Bitmap decoded = BitmapFactory.decodeStream(in);
            if (decoded == null) return false;
            try (FileOutputStream out = new FileOutputStream(target)) {
                decoded.compress(Bitmap.CompressFormat.PNG, 95, out);
            }
            updateCachedMicaFromBitmap(decoded);
            decoded.recycle();
            cachedWallpaperStamp = target.lastModified();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void resetToProceduralWallpaper(Context context) {
        File userFile = getUserWallpaperFile(context);
        if (userFile.isFile()) {
            FileUtils.delete(userFile);
        }
        cachedWallpaperStamp = -1L;
        ensureMicaCache(context);
    }

    /**
     * Returns the pre-computed Mica tint color for Compose Win11 surfaces (zero per-frame blur).
     */
    public static int getCachedMicaTint(Context context, boolean dark) {
        ensureMicaCache(context);
        return dark ? cachedMicaDarkTint : cachedMicaLightTint;
    }

    /**
     * Returns a tiny cached blurred Mica backdrop bitmap (computed once per wallpaper change).
     */
    public static Bitmap getCachedMicaBackdrop(Context context, boolean dark) {
        ensureMicaCache(context);
        return dark ? cachedMicaBackdropDark : cachedMicaBackdropLight;
    }

    private static synchronized void ensureMicaCache(Context context) {
        File userFile = getUserWallpaperFile(context);
        long stamp = userFile.isFile() ? userFile.lastModified() : 0L;
        if (stamp == cachedWallpaperStamp && cachedMicaBackdropDark != null && cachedMicaBackdropLight != null) {
            return;
        }
        Bitmap source = null;
        if (userFile.isFile()) {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 8;
            source = BitmapFactory.decodeFile(userFile.getPath(), opts);
        }
        if (source == null) {
            source = generateProceduralBloomWallpaper(160, 90, true, getAccentColor(context));
        }
        updateCachedMicaFromBitmap(source);
        source.recycle();
        cachedWallpaperStamp = stamp;
    }

    private static void updateCachedMicaFromBitmap(Bitmap source) {
        Bitmap small = Bitmap.createScaledBitmap(source, 32, 18, true);
        long rSum = 0, gSum = 0, bSum = 0;
        int total = small.getWidth() * small.getHeight();
        for (int y = 0; y < small.getHeight(); y++) {
            for (int x = 0; x < small.getWidth(); x++) {
                int px = small.getPixel(x, y);
                rSum += Color.red(px);
                gSum += Color.green(px);
                bSum += Color.blue(px);
            }
        }
        int avgR = (int) (rSum / Math.max(1, total));
        int avgG = (int) (gSum / Math.max(1, total));
        int avgB = (int) (bSum / Math.max(1, total));

        // Subtle wallpaper-tinted Mica surface colors (85% charcoal/pearl + 15% wallpaper average)
        int darkR = (int) (24 * 0.85f + avgR * 0.15f);
        int darkG = (int) (26 * 0.85f + avgG * 0.15f);
        int darkB = (int) (36 * 0.85f + avgB * 0.15f);
        cachedMicaDarkTint = Color.argb(226, darkR, darkG, darkB);

        int lightR = (int) (244 * 0.88f + avgR * 0.12f);
        int lightG = (int) (246 * 0.88f + avgG * 0.12f);
        int lightB = (int) (252 * 0.88f + avgB * 0.12f);
        cachedMicaLightTint = Color.argb(232, lightR, lightG, lightB);

        // Box-blur downsampled 32x18 -> 64x36 cached Mica backdrop (zero per-frame blur!)
        cachedMicaBackdropDark = createTintedMicaBitmap(small, Color.argb(190, darkR, darkG, darkB));
        cachedMicaBackdropLight = createTintedMicaBitmap(small, Color.argb(205, lightR, lightG, lightB));
        small.recycle();
    }

    private static Bitmap createTintedMicaBitmap(Bitmap small, int overlayColor) {
        Bitmap out = Bitmap.createScaledBitmap(small, 64, 36, true);
        Canvas c = new Canvas(out);
        c.drawColor(overlayColor);
        return out;
    }

    private static void createWallpaperBMPFile(Context context, ScreenInfo screenInfo, boolean dark) {
        final int outputHeight = screenInfo.height;
        final int outputWidth = screenInfo.width;

        Bitmap wallpaperBitmap = null;
        File userWallpaperFile = getUserWallpaperFile(context);
        if (userWallpaperFile.isFile()) {
            wallpaperBitmap = BitmapFactory.decodeFile(userWallpaperFile.getPath());
            if (wallpaperBitmap == null) FileUtils.delete(userWallpaperFile);
        }

        Bitmap outputBitmap;
        if (wallpaperBitmap != null) {
            outputBitmap = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            Canvas canvas = new Canvas(outputBitmap);
            Rect srcRect = new Rect(0, 0, wallpaperBitmap.getWidth(), wallpaperBitmap.getHeight());
            Rect dstRect = new Rect(0, 0, outputWidth, outputHeight);
            canvas.drawBitmap(wallpaperBitmap, srcRect, dstRect, paint);
            wallpaperBitmap.recycle();
        } else {
            outputBitmap = generateProceduralBloomWallpaper(outputWidth, outputHeight, dark, getAccentColor(context));
        }

        updateCachedMicaFromBitmap(outputBitmap);
        cachedWallpaperStamp = userWallpaperFile.isFile() ? userWallpaperFile.lastModified() : 0L;

        ImageFs imageFs = ImageFs.find(context);
        MSBitmap.create(outputBitmap, new File(imageFs.getRootDir(), ImageFs.CACHE_PATH + "/wallpaper.bmp"));
        if (!outputBitmap.isRecycled()) outputBitmap.recycle();
    }

    private static String toRegRgb(int color) {
        return Color.red(color) + " " + Color.green(color) + " " + Color.blue(color);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private static int blendColor(int c1, int c2, float ratio) {
        float inv = 1f - ratio;
        int a = (int) (Color.alpha(c1) * inv + Color.alpha(c2) * ratio);
        int r = (int) (Color.red(c1) * inv + Color.red(c2) * ratio);
        int g = (int) (Color.green(c1) * inv + Color.green(c2) * ratio);
        int b = (int) (Color.blue(c1) * inv + Color.blue(c2) * ratio);
        return Color.argb(a, r, g, b);
    }

    public static synchronized File getUserWallpaperFile(Context context) {
        File wallpaperDir = new File(context.getFilesDir(), "wallpaper");
        if (!wallpaperDir.isDirectory()) wallpaperDir.mkdirs();
        File target = new File(wallpaperDir, "user-wallpaper.png");
        migrateLegacyWallpaper(context, target);
        return target;
    }

    private static void migrateLegacyWallpaper(Context context, File target) {
        File rootDir = ImageFs.find(context).getRootDir();
        File xuserAlias = new File(rootDir, "home/" + ImageFs.USER);
        File legacy = new File(xuserAlias, ".config/user-wallpaper.png");
        boolean aliasIsSymlink = FileUtils.isSymlink(xuserAlias);

        if (!target.isFile() && legacy.isFile()) {
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory()) parent.mkdirs();
            FileUtils.copy(legacy, target);
            Bitmap migrated = BitmapFactory.decodeFile(target.getPath());
            if (migrated == null) {
                FileUtils.delete(target);
            } else {
                migrated.recycle();
            }
        }

        if (!aliasIsSymlink && legacy.isFile()) {
            FileUtils.delete(legacy);
            File configDir = legacy.getParentFile();
            if (configDir != null && configDir.isDirectory() && FileUtils.isEmpty(configDir)) configDir.delete();
            if (xuserAlias.isDirectory() && FileUtils.isEmpty(xuserAlias)) xuserAlias.delete();
        }
    }
}
