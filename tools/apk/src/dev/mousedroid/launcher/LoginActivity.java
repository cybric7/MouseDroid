package dev.mousedroid.launcher;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import in.dragonbra.javasteam.enums.EOSType;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.IAuthenticator;
import in.dragonbra.javasteam.steam.authentication.QrAuthSession;

/**
 * Steam sign-in (after SilksongAndroid's LoginActivity, QrAuth and CredentialsAuth).
 *
 * Two ways in: account name + password (Steam then asks for approval in the Steam app, or for an
 * emailed / authenticator code), or a QR code scanned with the Steam app on ANOTHER device.
 * Only the refresh token is kept (TokenStore); the password is never stored.
 *
 * Tokens must be issued for the SteamClient platform (the default): only those are accepted by
 * SteamUser.logOn later.
 */
public class LoginActivity extends Activity
{
    private static final String DEVICE = "MouseDroid (Android)";
    private final Handler main = new Handler(Looper.getMainLooper());

    private EditText user, pass, code;
    private Button signIn, submitCode;
    private LinearLayout codeRow;
    private TextView status;
    private ProgressBar progress;
    private ImageView qr;
    private TextView qrHint;

    private volatile SteamSession qrSession, credSession;
    private final AtomicReference<CompletableFuture<String>> pendingCode = new AtomicReference<>();
    private volatile boolean done;

    @Override protected void onCreate(Bundle b)
    {
        super.onCreate(b);
        LauncherLog.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        setContentView(build());
        startQr();
    }

    private View build()
    {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        root.setPadding(p, p, p, p);
        scroll.addView(root);

        root.addView(Ui.text(this, "Sign in to Steam", 26, Ui.TEXT, true));
        root.addView(Ui.text(this, "Used to sync your MOUSE saves with Steam Cloud and to download what you own: the game's files, "
            + "and Lossless.dll if you have Lossless Scaling. "
            + "Your password goes to Steam and is not stored.", 14, Ui.DIM, false), Ui.matchWrap(this, 6));

        LinearLayout creds = Ui.card(this);
        root.addView(creds, Ui.matchWrap(this, 16));
        creds.addView(Ui.text(this, "Account name and password", 16, Ui.TEXT, true));
        user = field("Steam account name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        creds.addView(user, Ui.matchWrap(this, 10));
        pass = field("Password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pass.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pass.setOnEditorActionListener((v, a, e) -> { if (a == EditorInfo.IME_ACTION_DONE) { startCredentials(); return true; } return false; });
        creds.addView(pass, Ui.matchWrap(this, 8));
        signIn = Ui.button(this, "Sign in", true);
        signIn.setOnClickListener(v -> startCredentials());
        creds.addView(signIn, Ui.matchWrap(this, 12));

        codeRow = Ui.row(this);
        code = field("Steam Guard code", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS);
        code.setImeOptions(EditorInfo.IME_ACTION_DONE);
        code.setOnEditorActionListener((v, a, e) -> { if (a == EditorInfo.IME_ACTION_DONE) { submitCode(); return true; } return false; });
        codeRow.addView(code, Ui.weight(this, 0));
        submitCode = Ui.button(this, "Submit", false);
        submitCode.setOnClickListener(v -> submitCode());
        codeRow.addView(submitCode, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        codeRow.setVisibility(View.GONE);
        creds.addView(codeRow, Ui.matchWrap(this, 10));

        LinearLayout st = Ui.row(this);
        progress = new ProgressBar(this);
        progress.setVisibility(View.GONE);
        st.addView(progress, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        status = Ui.text(this, "", 14, Ui.ACCENT, false);
        st.addView(status, Ui.weight(this, 8));
        creds.addView(st, Ui.matchWrap(this, 10));

        LinearLayout qrCard = Ui.card(this);
        qrCard.setGravity(Gravity.CENTER_HORIZONTAL);
        root.addView(qrCard, Ui.matchWrap(this, 16));
        TextView qt = Ui.text(this, "Or scan with the Steam app on another device", 16, Ui.TEXT, true);
        qrCard.addView(qt);
        qr = new ImageView(this);
        qr.setBackgroundColor(Color.WHITE);
        int s = Ui.dp(this, 220);
        LinearLayout.LayoutParams ql = new LinearLayout.LayoutParams(s, s);
        ql.topMargin = Ui.dp(this, 12);
        qrCard.addView(qr, ql);
        qrHint = Ui.text(this, "Getting a code from Steam…", 13, Ui.DIM, false);
        qrHint.setGravity(Gravity.CENTER);
        qrCard.addView(qrHint, Ui.matchWrap(this, 8));
        qrHint.setOnClickListener(v -> { if (qrSession == null && !done) startQr(); });

        Button cancel = Ui.button(this, "Cancel", false);
        cancel.setOnClickListener(v -> finish());
        root.addView(cancel, Ui.matchWrap(this, 16));
        return scroll;
    }

    private EditText field(String hint, int type)
    {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.DIM);
        e.setSingleLine(true);
        return e;
    }

    @Override protected void onDestroy()
    {
        done = true;
        CompletableFuture<String> f = pendingCode.getAndSet(null);
        if (f != null) f.completeExceptionally(new RuntimeException("cancelled"));
        closeQuietly(qrSession);
        closeQuietly(credSession);
        super.onDestroy();
    }

    // ── QR ─────────────────────────────────────────────────────────────────────────────────

    private void startQr()
    {
        qrHint.setText("Getting a code from Steam…");
        SteamSession s = new SteamSession();
        qrSession = s;
        new Thread(() ->
        {
            try
            {
                s.connect();
                AuthSessionDetails d = details();
                QrAuthSession q = s.client().getAuthentication().beginAuthSessionViaQR(d).get(20, TimeUnit.SECONDS);
                showQr(q.getChallengeUrl());
                q.setChallengeUrlChanged(changed -> showQr(changed.getChallengeUrl()));
                AuthPollResult r = q.pollingWaitForResult().get();
                success(r);
            }
            catch (Throwable t)
            {
                if (qrSession != s || done) return;  // replaced or cancelled
                LauncherLog.log("QR sign-in stopped", t);
                main.post(() ->
                {
                    qr.setImageBitmap(null);
                    qrHint.setText("The QR code expired or failed (" + LauncherLog.describe(t) + "). Tap here for a new one.");
                });
            }
            finally
            {
                if (qrSession == s) qrSession = null;
                s.close();
            }
        }, "qr-auth").start();
    }

    private void showQr(String url)
    {
        Bitmap bmp = render(url, 600);
        main.post(() ->
        {
            qr.setImageBitmap(bmp);
            qrHint.setText("Steam app → Steam Guard → scan the QR code, then approve.");
        });
    }

    private static Bitmap render(String data, int size)
    {
        try
        {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix m = new QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, size, size, hints);
            int[] px = new int[size * size];
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++) px[y * size + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565);
        }
        catch (Exception e) { throw new RuntimeException(e); }
    }

    // ── account name + password ────────────────────────────────────────────────────────────

    private void startCredentials()
    {
        String u = user.getText().toString().trim(), pw = pass.getText().toString();
        if (u.isEmpty() || pw.isEmpty()) { setStatus("Enter your account name and password.", false); return; }
        hideKeyboard();
        Ui.enable(signIn, false);
        codeRow.setVisibility(View.GONE);
        setStatus("Signing in…", true);
        closeQuietly(credSession);
        SteamSession s = new SteamSession();
        credSession = s;
        new Thread(() ->
        {
            try
            {
                s.connect();
                AuthSessionDetails d = details();
                d.username = u;
                d.password = pw;
                d.authenticator = new IAuthenticator()
                {
                    @Override public CompletableFuture<String> getDeviceCode(boolean wrong)
                    {
                        return askCode(wrong ? "Wrong code. Enter the current code from the Steam app:" : "Enter the code shown in the Steam app (Steam Guard):");
                    }

                    @Override public CompletableFuture<String> getEmailCode(String email, boolean wrong)
                    {
                        return askCode(wrong ? "Wrong code. Check the newest Steam email and try again:"
                            : "Steam emailed a code" + (email == null || email.isEmpty() ? "" : " to your address at " + email) + ". Enter it:");
                    }

                    // True: Steam polls for the "approve" tap in the Steam app. (False would wait for
                    // a typed code forever even after the tap; see SilksongAndroid's CredentialsAuth.)
                    @Override public CompletableFuture<Boolean> acceptDeviceConfirmation()
                    {
                        main.post(() -> setStatus("Approve the sign-in in the Steam app on your phone…", true));
                        return CompletableFuture.completedFuture(true);
                    }
                };
                CredentialsAuthSession cs = s.client().getAuthentication().beginAuthSessionViaCredentials(d).get(30, TimeUnit.SECONDS);
                AuthPollResult r = cs.pollingWaitForResult().get();
                success(r);
            }
            catch (Throwable t)
            {
                if (credSession != s || done) return;
                LauncherLog.log("Sign-in failed", t);
                String m = LauncherLog.describe(t);
                if (m.contains("InvalidPassword")) m = "Wrong account name or password.";
                else if (m.contains("RateLimit")) m = "Too many attempts. Wait a while and try again.";
                final String msg = m;
                main.post(() ->
                {
                    codeRow.setVisibility(View.GONE);
                    setStatus("Sign-in failed: " + msg, false);
                    Ui.enable(signIn, true);
                });
            }
            finally
            {
                if (credSession == s) credSession = null;
                s.close();
            }
        }, "cred-auth").start();
    }

    private CompletableFuture<String> askCode(String prompt)
    {
        CompletableFuture<String> f = new CompletableFuture<>();
        pendingCode.set(f);
        main.post(() ->
        {
            setStatus(prompt, false);
            code.setText("");
            codeRow.setVisibility(View.VISIBLE);
            code.requestFocus();
        });
        return f;
    }

    private void submitCode()
    {
        String c = code.getText().toString().trim();
        if (c.isEmpty()) return;   // the question stays open
        CompletableFuture<String> f = pendingCode.getAndSet(null);
        if (f == null) return;
        hideKeyboard();
        codeRow.setVisibility(View.GONE);
        setStatus("Checking the code…", true);
        f.complete(c);
    }

    // ── common ─────────────────────────────────────────────────────────────────────────────

    private static AuthSessionDetails details()
    {
        AuthSessionDetails d = new AuthSessionDetails();
        d.deviceFriendlyName = DEVICE + " " + Build.MODEL;
        d.clientOSType = EOSType.Android9;
        d.persistentSession = true;   // a long-lived refresh token ("remember me")
        return d;
    }

    private void success(AuthPollResult r)
    {
        if (done) return;
        done = true;
        new TokenStore(this).write(new TokenStore.Credentials(r.getAccountName(), r.getRefreshToken()));
        LauncherLog.log("Signed in to Steam as " + r.getAccountName());
        main.post(() ->
        {
            setResult(RESULT_OK);
            finish();
        });
    }

    private void setStatus(String s, boolean busy)
    {
        status.setText(s);
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private void hideKeyboard()
    {
        View f = getCurrentFocus();
        if (f != null) ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(f.getWindowToken(), 0);
    }

    private static void closeQuietly(SteamSession s)
    {
        if (s != null) try { s.close(); } catch (Throwable ignored) {}
    }
}
