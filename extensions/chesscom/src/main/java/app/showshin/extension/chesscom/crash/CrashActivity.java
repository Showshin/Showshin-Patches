package app.showshin.extension.chesscom.crash;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.URLEncoder;

import app.showshin.extension.chesscom.UiKit;
import app.showshin.extension.chesscom.logs.AppLog;
import app.showshin.extension.chesscom.settings.Strings;
import app.showshin.extension.chesscom.theme.Accent;

/** The screen the crash handler opens in the Chess Studio palette. */
public final class CrashActivity extends Activity {
    private static final String ISSUES = UiKit.REPO_URL + "/issues/new";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(UiKit.bg());
        getWindow().setNavigationBarColor(UiKit.bg());

        String trace = getIntent().getStringExtra("trace");
        if (trace == null || trace.isEmpty()) trace = Strings.t("No crash details were saved.");
        final String details = trace;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.bg());
        root.setPadding(dp(16), dp(20), dp(16), dp(16));

        TextView title = UiKit.text(this, Strings.t("Chess.com stopped"), 19, UiKit.DANGER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = UiKit.text(this,
            Strings.t("A patch or the app ran into an error. The details below can be copied into a report."),
            13, UiKit.MUTED);
        subtitle.setPadding(0, dp(6), 0, dp(14));
        root.addView(subtitle);

        LinearLayout box = UiKit.card(this);
        box.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams boxParams = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        boxParams.bottomMargin = dp(14);
        box.setLayoutParams(boxParams);

        ScrollView vertical = new ScrollView(this);
        HorizontalScrollView horizontal = new HorizontalScrollView(this);
        TextView text = new TextView(this);
        text.setText(details);
        text.setTextColor(0xFFD5D2CC);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        text.setTypeface(Typeface.MONOSPACE);
        text.setHorizontallyScrolling(true);
        text.setMovementMethod(new ScrollingMovementMethod());
        horizontal.addView(text);
        vertical.addView(horizontal);
        box.addView(vertical);
        root.addView(box);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(buttons);

        TextView copy = UiKit.secondaryButton(this, Strings.t("Copy"));
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        copyParams.setMarginEnd(dp(8));
        copy.setOnClickListener(view -> {
            copy(details);
            Toast.makeText(this, Strings.t("Copied"), Toast.LENGTH_SHORT).show();
        });
        buttons.addView(copy, copyParams);

        TextView report = UiKit.cta(this, Strings.t("Report a bug"), Accent.current());
        LinearLayout.LayoutParams reportParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f);
        report.setOnClickListener(view -> {
            report.setEnabled(false);
            report.setText(Strings.t("Uploading full log…"));
            new Thread(() -> {
                String fullLog = AppLog.full();
                String payload = "=== CRASH TRACE ===\n" + details
                    + (fullLog.isEmpty() ? "" : "\n\n=== FULL APP LOG ===\n" + fullLog);
                String logUrl = AppLog.uploadFullLog(payload);
                runOnUiThread(() -> {
                    report.setEnabled(true);
                    report.setText(Strings.t("Report a bug"));
                    copy(payload);
                    StringBuilder body = new StringBuilder();
                    body.append("### Crash\n```\n")
                        .append(details.length() > 1400 ? details.substring(0, 1400) + "\n..." : details)
                        .append("\n```");
                    if (logUrl != null) {
                        int kb = Math.max(1, (payload.length() + 1023) / 1024);
                        body.append("\n\n**Full crash & app log (").append(kb).append(" KB):** ").append(logUrl);
                    } else {
                        body.append("\n\n_(Full crash & app log copied to clipboard — please paste here)_");
                    }
                    String url = ISSUES;
                    try {
                        url += "?labels=bug&title=" + URLEncoder.encode("[Crash] ", "UTF-8")
                            + "&body=" + URLEncoder.encode(body.toString(), "UTF-8");
                    } catch (Throwable ignored) {}
                    Toast.makeText(this,
                        Strings.t(logUrl != null ? "Full log uploaded and attached." : "Full report copied to clipboard."),
                        Toast.LENGTH_LONG).show();
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                });
            }, "morphe-crash-upload").start();
        });
        buttons.addView(report, reportParams);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            root.setPadding(dp(16), top + dp(16), dp(16), bottom + dp(16));
            return insets;
        });

        setContentView(root);
    }

    private void copy(String value) {
        try {
            ClipboardManager manager = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) manager.setPrimaryClip(ClipData.newPlainText("Chess.com crash", AppLog.clipSafe(value)));
        } catch (Throwable ignored) {}
    }

    private int dp(int value) {
        return UiKit.dp(this, value);
    }
}
