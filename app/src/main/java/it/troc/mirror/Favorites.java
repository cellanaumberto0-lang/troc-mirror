package it.troc.mirror;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** App preferite da aprire dal display dell'auto. */
final class Favorites {
    static final class AppEntry {
        final String packageName;
        final String label;
        AppEntry(String p, String l) { packageName = p; label = l; }
    }

    private Favorites() {}

    /** Tutte le app con un'icona nel menu del telefono, in ordine alfabetico. */
    static List<AppEntry> launchableApps(Context c) {
        PackageManager pm = c.getPackageManager();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> seen = new HashSet<>();
        List<AppEntry> out = new ArrayList<>();
        for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(c.getPackageName()) || !seen.add(pkg)) continue;
            out.add(new AppEntry(pkg, String.valueOf(ri.loadLabel(pm))));
        }
        Collator col = Collator.getInstance(Locale.ITALY);
        Collections.sort(out, (a, b) -> col.compare(a.label, b.label));
        return out;
    }

    static Set<String> get(Context c) {
        String s = MirrorState.prefs().getString("favorites", "");
        Set<String> out = new HashSet<>();
        if (!s.isEmpty()) out.addAll(Arrays.asList(s.split(",")));
        return out;
    }

    static void set(Set<String> packages) {
        MirrorState.prefs().edit().putString("favorites", String.join(",", packages)).apply();
    }

    /** Le preferite (se scelte), altrimenti tutte le app. */
    static List<AppEntry> forCar(Context c) {
        List<AppEntry> all = launchableApps(c);
        Set<String> fav = get(c);
        if (fav.isEmpty()) return all;
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry a : all) if (fav.contains(a.packageName)) out.add(a);
        return out.isEmpty() ? all : out;
    }

    static Bitmap icon(Context c, String pkg, int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        try {
            Drawable d = c.getPackageManager().getApplicationIcon(pkg);
            d.setBounds(0, 0, size, size);
            d.draw(new Canvas(b));
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        return b;
    }

    static Intent launchIntent(Context c, String pkg) {
        return c.getPackageManager().getLaunchIntentForPackage(pkg);
    }
}
