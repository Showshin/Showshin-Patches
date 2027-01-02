package app.showshin.extension.chesscom.theme;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.TextView;

import app.showshin.extension.chesscom.Utils;

/**
 * The older (View-based) screens: their accent greens come from fixed resources, so the custom
 * accent colour is applied to the views themselves as they lay out.
 */
public final class Recolor {
    private Recolor() {}

    /** Called for every activity of the app as it is created. */
    public static void onActivityCreated(Activity activity) {
        if (activity == null) return;
        // Our own screens already read UiKit/Accent/Amoled tokens directly.
        if (activity.getClass().getName().startsWith("app.showshin.extension.chesscom.")) return;
        boolean amoled = Amoled.enabled();
        boolean accent = Accent.enabled();
        if (!amoled && !accent) return;
        try {
            Window window = activity.getWindow();
            if (window == null) return;
            if (amoled) window.setBackgroundDrawable(new ColorDrawable(Color.BLACK));
            View decor = window.getDecorView();
            final boolean[] pending = {false};
            final boolean[] ranOnce = {false};
            final Runnable pass = () -> {
                pending[0] = false;
                ranOnce[0] = true;
                recolor(decor, amoled, accent ? Accent.currentLadder() : null);
            };
            decor.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
                if (pending[0]) return;
                pending[0] = true;
                if (!ranOnce[0]) decor.post(pass);
                else decor.postDelayed(pass, 120L);
            });
        } catch (Throwable throwable) {
            Utils.logError("Recolouring failed", throwable);
        }
    }

    private static int map(int color, boolean amoled, int[] ladder) {
        if (amoled) color = Amoled.legacy(color);
        if (ladder != null) color = Accent.legacy(color, ladder);
        return color;
    }

    private static ColorStateList map(ColorStateList list, boolean amoled, int[] ladder) {
        if (list == null) return null;
        int color = list.getDefaultColor();
        int mapped = map(color, amoled, ladder);
        return mapped == color ? null : ColorStateList.valueOf(mapped);
    }

    private static void recolor(View view, boolean amoled, int[] ladder) {
        // Compose screens are already themed via Amoled/Accent tokens; skip walking them.
        if (view.getClass().getName().contains("ComposeView")) return;
        Drawable background = view.getBackground();
        if (background instanceof ColorDrawable) {
            int color = ((ColorDrawable) background).getColor();
            int mapped = map(color, amoled, ladder);
            if (mapped != color) ((ColorDrawable) background.mutate()).setColor(mapped);
        } else if (background instanceof GradientDrawable && Build.VERSION.SDK_INT >= 24) {
            ColorStateList replaced = map(((GradientDrawable) background).getColor(), amoled, ladder);
            if (replaced != null) ((GradientDrawable) background.mutate()).setColor(replaced);
        }
        if (ladder != null) {
            ColorStateList tint = map(view.getBackgroundTintList(), false, ladder);
            if (tint != null) view.setBackgroundTintList(tint);
            if (view instanceof TextView) {
                TextView text = (TextView) view;
                int color = text.getCurrentTextColor();
                int mapped = Accent.legacy(color, ladder);
                if (mapped != color) text.setTextColor(mapped);
            } else if (view instanceof ImageView) {
                ColorStateList imageTint = map(((ImageView) view).getImageTintList(), false, ladder);
                if (imageTint != null) ((ImageView) view).setImageTintList(imageTint);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) recolor(group.getChildAt(i), amoled, ladder);
        }
    }
}
