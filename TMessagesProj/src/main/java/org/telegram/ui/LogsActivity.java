package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AppLog;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Settings, Logs: shows the app log and lets the user export it. */
public class LogsActivity extends BaseFragment {

    private TextView logView;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("Logs");
        actionBar.setAllowOverlayTitle(true);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = root;

        ScrollView scroll = new ScrollView(context);
        root.addView(scroll, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(16), dp(12), dp(16), dp(24));
        scroll.addView(column, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        TextView info = new TextView(context);
        info.setTextSize(14);
        info.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        info.setText("Errors and crashes are always saved here. If something goes wrong, tap Export log and send the file. "
                + "The log never contains passwords or login tokens.");
        column.addView(info, params(0, 0, 0, 12));

        CheckBox detailed = new CheckBox(context);
        detailed.setText("Detailed logging (records every server request)");
        detailed.setTextSize(15);
        detailed.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        detailed.setChecked(AppLog.isDetailed());
        detailed.setOnCheckedChangeListener((button, checked) -> {
            AppLog.setDetailed(checked);
            refresh();
        });
        column.addView(detailed, params(0, 0, 0, 8));

        column.addView(button(context, "Export log", true, v -> share(context)), params(0, 4, 0, 8));
        column.addView(button(context, "Save to Downloads", false, v -> saveToDownloads(context)), params(0, 0, 0, 8));
        column.addView(button(context, "Clear log", false, v -> {
            AppLog.clear();
            refresh();
        }), params(0, 0, 0, 16));

        TextView title = new TextView(context);
        title.setTextSize(13);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        title.setText("LATEST ENTRIES");
        column.addView(title, params(0, 0, 0, 6));

        logView = new TextView(context);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(11);
        logView.setTextIsSelectable(true);
        logView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        column.addView(logView, params(0, 0, 0, 0));

        refresh();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        if (logView == null) {
            return;
        }
        String text = AppLog.tail(12000);
        logView.setText(text.isEmpty() ? "(log is empty)" : text);
    }

    private static LinearLayout.LayoutParams params(int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }

    private TextView button(Context context, String text, boolean primary, View.OnClickListener listener) {
        TextView b = new TextView(context);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(46));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        if (primary) {
            bg.setColor(Theme.getColor(Theme.key_featuredStickers_addButton));
            b.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
        } else {
            bg.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            bg.setStroke(dp(1), Theme.getColor(Theme.key_windowBackgroundWhiteInputField));
            b.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
        }
        b.setBackground(bg);
        b.setOnClickListener(listener);
        return b;
    }

    private void share(Context context) {
        try {
            File file = AppLog.exportFile();
            Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".provider", file);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.putExtra(Intent.EXTRA_SUBJECT, "App log");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (getParentActivity() != null) {
                getParentActivity().startActivity(Intent.createChooser(intent, "Export log"));
            }
        } catch (Throwable e) {
            AppLog.e("logs", "Export failed", e);
            toast(context, "Could not export the log");
        }
    }

    private void saveToDownloads(Context context) {
        try {
            File file = AppLog.exportFile();
            String name = "nibir-log-" + System.currentTimeMillis() / 1000 + ".txt";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Downloads.DISPLAY_NAME, name);
                values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                Uri target = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (target == null) {
                    throw new IllegalStateException("insert returned null");
                }
                try (InputStream in = new FileInputStream(file); OutputStream out = context.getContentResolver().openOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) != -1) {
                        out.write(buffer, 0, n);
                    }
                }
                toast(context, "Saved to Downloads: " + name);
            } else {
                share(context);   // older Android: use the share sheet instead
            }
        } catch (Throwable e) {
            AppLog.e("logs", "Save to Downloads failed", e);
            toast(context, "Could not save the log");
        }
    }

    private static void toast(Context context, String text) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show();
    }
}
