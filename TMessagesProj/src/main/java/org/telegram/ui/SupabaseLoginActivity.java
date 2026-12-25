package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SupabaseClient;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;

/**
 * Simple "phone number + password" sign in / sign up screen backed by Supabase.
 * Replaces Telegram's SMS-code login. No email, OTP or Google sign-in.
 */
public class SupabaseLoginActivity extends BaseFragment {

    private boolean signUpMode = false;
    private boolean busy = false;
    private boolean newAccount = false;

    public SupabaseLoginActivity() {
        super();
    }

    /** Used by "Add account": the login is stored in the given free account slot. */
    public SupabaseLoginActivity(int account) {
        super();
        currentAccount = account;
        newAccount = true;
    }

    private EditText phoneField;
    private EditText firstNameField;
    private EditText lastNameField;
    private EditText passwordField;
    private TextView titleView;
    private TextView errorView;
    private TextView submitButton;
    private TextView toggleView;

    @Override
    public View createView(Context context) {
        actionBar.setAddToContainer(false);

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = root;

        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_VERTICAL);
        column.setPadding(dp(28), dp(48), dp(28), dp(32));
        scroll.addView(column, new ScrollView.LayoutParams(ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        titleView = new TextView(context);
        titleView.setTextSize(26);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        column.addView(titleView, matchWrap(0, 0, 0, 6));

        TextView subtitle = new TextView(context);
        subtitle.setTextSize(15);
        subtitle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        subtitle.setText("Use your phone number and a password.");
        column.addView(subtitle, matchWrap(0, 0, 0, 24));

        phoneField = createField(context, "Phone number with country code", InputType.TYPE_CLASS_PHONE);
        column.addView(phoneField, matchWrap(0, 0, 0, 12));

        firstNameField = createField(context, "First name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        column.addView(firstNameField, matchWrap(0, 0, 0, 12));

        lastNameField = createField(context, "Last name (optional)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        column.addView(lastNameField, matchWrap(0, 0, 0, 12));

        passwordField = createField(context, "Password (at least 6 characters)", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        column.addView(passwordField, matchWrap(0, 0, 0, 12));

        errorView = new TextView(context);
        errorView.setTextSize(14);
        errorView.setTextColor(Theme.getColor(Theme.key_text_RedRegular));
        errorView.setVisibility(View.GONE);
        column.addView(errorView, matchWrap(0, 0, 0, 12));

        submitButton = new TextView(context);
        submitButton.setGravity(Gravity.CENTER);
        submitButton.setTextSize(16);
        submitButton.setTypeface(Typeface.DEFAULT_BOLD);
        submitButton.setTextColor(Theme.getColor(Theme.key_featuredStickers_buttonText));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(Theme.getColor(Theme.key_featuredStickers_addButton));
        submitButton.setBackground(bg);
        submitButton.setOnClickListener(v -> submit());
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50));
        buttonParams.topMargin = dp(8);
        column.addView(submitButton, buttonParams);

        toggleView = new TextView(context);
        toggleView.setGravity(Gravity.CENTER);
        toggleView.setTextSize(15);
        toggleView.setPadding(dp(8), dp(16), dp(8), dp(16));
        toggleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4));
        toggleView.setOnClickListener(v -> {
            if (!busy) {
                signUpMode = !signUpMode;
                updateMode();
            }
        });
        column.addView(toggleView, matchWrap(0, 8, 0, 0));

        updateMode();
        if (!SupabaseClient.isConfigured()) {
            showError("This build has no server configured (SUPABASE_URL / SUPABASE_ANON_KEY missing).");
        }
        return fragmentView;
    }

    private static LinearLayout.LayoutParams matchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(dp(l), dp(t), dp(r), dp(b));
        return p;
    }

    private EditText createField(Context context, String hint, int inputType) {
        EditText f = new EditText(context);
        f.setHint(hint);
        f.setInputType(inputType);
        f.setSingleLine(true);
        f.setTextSize(17);
        f.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        f.setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText));
        f.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), Theme.getColor(Theme.key_windowBackgroundWhiteInputField));
        f.setBackground(bg);
        return f;
    }

    private void updateMode() {
        titleView.setText(signUpMode ? "Create account" : "Sign in");
        submitButton.setText(signUpMode ? "Create account" : "Sign in");
        toggleView.setText(signUpMode ? "Already have an account? Sign in" : "New here? Create an account");
        int vis = signUpMode ? View.VISIBLE : View.GONE;
        firstNameField.setVisibility(vis);
        lastNameField.setVisibility(vis);
        errorView.setVisibility(View.GONE);
    }

    private void showError(String message) {
        errorView.setText(message);
        errorView.setVisibility(View.VISIBLE);
    }

    private void setBusy(boolean value) {
        busy = value;
        submitButton.setEnabled(!value);
        submitButton.setAlpha(value ? 0.6f : 1f);
        if (value) {
            submitButton.setText("Please wait...");
        } else {
            updateMode();
        }
    }

    private void submit() {
        if (busy) {
            return;
        }
        errorView.setVisibility(View.GONE);

        String phone = SupabaseClient.normalizePhone(phoneField.getText().toString());
        String password = passwordField.getText().toString();
        String first = firstNameField.getText().toString().trim();
        String last = lastNameField.getText().toString().trim();

        if (phone == null) {
            showError("Enter a valid phone number (7 to 15 digits, with country code).");
            return;
        }
        if (password.length() < 6) {
            showError("Password must be at least 6 characters.");
            return;
        }
        if (signUpMode && first.isEmpty()) {
            showError("Please enter your first name.");
            return;
        }

        setBusy(true);
        SupabaseClient.Callback callback = (session, error) -> {
            if (getParentActivity() == null) {
                return;
            }
            setBusy(false);
            if (error != null) {
                showError(error);
            } else {
                onLoginSuccess(session, signUpMode);
            }
        };
        if (signUpMode) {
            SupabaseClient.signUp(currentAccount, phone, password, first, last, callback);
        } else {
            SupabaseClient.signIn(currentAccount, phone, password, callback);
        }
    }

    /** Mirrors the relevant part of LoginActivity.onAuthSuccess, without any Telegram network calls. */
    private void onLoginSuccess(SupabaseClient.Session session, boolean afterSignup) {
        TLRPC.TL_user user = new TLRPC.TL_user();
        user.id = session.userId;
        user.self = true;
        user.first_name = session.firstName;
        user.last_name = session.lastName;
        user.phone = session.phone;
        user.flags |= 2 | 4 | 16;

        MessagesController.getInstance(currentAccount).cleanup();
        ConnectionsManager.getInstance(currentAccount).setUserId(user.id);
        UserConfig.getInstance(currentAccount).clearConfig();
        MessagesController.getInstance(currentAccount).cleanup();
        UserConfig.getInstance(currentAccount).setCurrentUser(user);
        UserConfig.getInstance(currentAccount).saveConfig(true);
        MessagesStorage.getInstance(currentAccount).cleanup(true);
        ArrayList<TLRPC.User> users = new ArrayList<>();
        users.add(user);
        MessagesStorage.getInstance(currentAccount).putUsersAndChats(users, null, true, true);
        MessagesController.getInstance(currentAccount).putUser(user, false);

        AndroidUtilities.setLightStatusBar(getParentActivity(), false);
        org.telegram.messenger.SupabaseTransport.startPolling();
        if (newAccount && getParentActivity() instanceof LaunchActivity) {
            // "Add account": switch to the new account and close this screen, like Telegram's own login does.
            newAccount = false;
            ((LaunchActivity) getParentActivity()).switchToAccount(currentAccount, true, obj -> {
                Bundle args = new Bundle();
                args.putBoolean("afterSignup", afterSignup);
                MainTabsActivity mainTabsActivity = new MainTabsActivity();
                mainTabsActivity.prepareDialogsActivity(args);
                return mainTabsActivity;
            });
            finishFragment();
            NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
            return;
        }
        Bundle args = new Bundle();
        args.putBoolean("afterSignup", afterSignup);
        MainTabsActivity mainTabsActivity = new MainTabsActivity();
        mainTabsActivity.prepareDialogsActivity(args);
        presentFragment(mainTabsActivity, true);
        NotificationCenter.getInstance(currentAccount).postNotificationName(NotificationCenter.mainUserInfoChanged);
    }

    @Override
    public boolean isLightStatusBar() {
        return AndroidUtilities.computePerceivedBrightness(Theme.getColor(Theme.key_windowBackgroundWhite)) > 0.721f;
    }
}
