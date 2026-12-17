// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.externalvnc.hpbridge;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.Editable;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import io.github.externalvnc.BuildConfig;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Separate launcher for the user-selected Apple HP experiment. */
public final class AppleHpActivity extends Activity {
    private HpSurfacePlayer player;
    private long choiceOwner, choiceIntent;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int dp = (int)(12 * getResources().getDisplayMetrics().density);
        panel.setPadding(dp, dp, dp, dp);
        panel.setSaveEnabled(false);
        TextView banner = new TextView(this);
        banner.setText(BuildConfig.APPLE_HP_LOCAL_PROOF
                ? "Apple HP · 离线两阶段验证\n" + BuildConfig.VERSION_NAME
                : "Apple 高性能屏幕共享 · Rust 实验");
        panel.addView(banner);
        var remoteFields = new LinearLayout(this);
        remoteFields.setOrientation(LinearLayout.VERTICAL);
        panel.addView(remoteFields);
        EditText address = field(remoteFields, "填自己已知的局域网 IP（不扫描）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        EditText pin = field(remoteFields, "已独立核对的主机 DER SHA-256 指纹（64 位十六进制）", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        CheckBox verified = new CheckBox(this);
        verified.setText("我已从独立可信来源核对这枚指纹。若没有，请勿连接。");
        verified.setSaveEnabled(false);
        remoteFields.addView(verified);
        var resetVerification = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                verified.setChecked(false);
            }
            @Override public void afterTextChanged(Editable text) { }
        };
        address.addTextChangedListener(resetVerification);
        pin.addTextChangedListener(resetVerification);
        EditText account = field(remoteFields, "Mac 系统账号，应用不保存", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        EditText password = field(remoteFields, "Mac 系统密码，应用不保存", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);

        Button connect = button(remoteFields, "连接 Apple 高性能模式");
        if (BuildConfig.APPLE_HP_LOCAL_PROOF) remoteFields.setVisibility(View.GONE);
        Button stop = button(panel, "断开");
        Button fixture = button(panel, "本地硬解与 Surface 验证（不联网）");
        Button shared = button(panel, "使用对方共享的桌面");
        Button own = button(panel, "进入自己的会话");
        shared.setVisibility(View.GONE);
        own.setVisibility(View.GONE);
        stop.setEnabled(false);
        TextView status = new TextView(this);
        status.setText(BuildConfig.APPLE_HP_LOCAL_PROOF
                ? "仅开放本地硬解与 Surface 验证。此包不能连接 Mac，未开放键鼠。"
                : "实验入口。未验证 Apple 实机互通，未开放鼠标和键盘。");
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status);
        FrameLayout display = new FrameLayout(this);
        View cover = new View(this);
        cover.setBackgroundColor(Color.BLACK);
        cover.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        display.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        var scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(panel, new FrameLayout.LayoutParams(-1, -2));
        var main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.2f));
        main.addView(display, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(main);

        player = new HpSurfacePlayer(display, cover, (message, choices, canStart, owner, intent) -> {
            choiceOwner = owner;
            choiceIntent = intent;
            status.setText(message);
            connect.setEnabled(canStart);
            fixture.setEnabled(canStart);
            stop.setEnabled(!canStart);
            shared.setVisibility((choices & HpNative.SHARED) == 0 ? View.GONE : View.VISIBLE);
            own.setVisibility((choices & HpNative.OWN) == 0 ? View.GONE : View.VISIBLE);
        });
        connect.setOnClickListener(v -> {
            if (BuildConfig.APPLE_HP_LOCAL_PROOF) return;
            byte[] fingerprint = hex(pin.getText());
            if (fingerprint == null || !verified.isChecked() || address.length() == 0 || account.length() == 0 || password.length() == 0) {
                status.setText("请先填写独立核对的指纹和账号。不要把凭据发给任何人。");
                return;
            }
            byte[] host = address.getText().toString().trim().getBytes(StandardCharsets.UTF_8);
            byte[] user = utf8(account.getText(), 255);
            byte[] secret = utf8(password.getText(), 512);
            password.getText().clear();
            account.getText().clear();
            if (host.length == 0 || host.length > 64 || user.length == 0 || secret.length == 0) {
                Arrays.fill(user, (byte)0);
                Arrays.fill(secret, (byte)0);
                status.setText("地址或账号内容无效。");
                return;
            }
            connect.setEnabled(false);
            fixture.setEnabled(false);
            stop.setEnabled(true);
            player.open(host, fingerprint, user, secret);
        });
        fixture.setOnClickListener(v -> {
            connect.setEnabled(false);
            fixture.setEnabled(false);
            stop.setEnabled(true);
            player.test(this);
        });
        stop.setOnClickListener(v -> player.stop());
        shared.setOnClickListener(v -> player.choose(choiceOwner, choiceIntent, HpNative.SHARED));
        own.setOnClickListener(v -> player.choose(choiceOwner, choiceIntent, HpNative.OWN));
    }

    /** Encoder starts from the EditText's CharSequence, not a secret String. */
    private static byte[] utf8(CharSequence text, int max) {
        if (text.length() == 0 || text.length() > max) return new byte[0];
        char[] chars = new char[text.length()];
        byte[] result = new byte[0];
        java.nio.ByteBuffer encoded = null;
        try {
            for (int i = 0; i < chars.length; i++) chars[i] = text.charAt(i);
            encoded = StandardCharsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(chars));
            if (encoded.remaining() > 0 && encoded.remaining() <= max) {
                result = new byte[encoded.remaining()];
                encoded.get(result);
            }
            return result;
        } catch (java.nio.charset.CharacterCodingException e) {
            return result;
        } finally {
            Arrays.fill(chars, '\0');
            if (encoded != null && encoded.hasArray()) Arrays.fill(encoded.array(), (byte)0);
        }
    }

    private static byte[] hex(CharSequence text) {
        if (text.length() != 64) return null;
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            int high = asciiHex(text.charAt(i * 2));
            int low = asciiHex(text.charAt(i * 2 + 1));
            if (high < 0 || low < 0) return null;
            out[i] = (byte)(high * 16 + low);
        }
        return out;
    }

    private static int asciiHex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private EditText field(LinearLayout parent, String hint, int inputType) {
        EditText t = new EditText(this);
        t.setSingleLine(true);
        t.setSaveEnabled(false);
        t.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        t.setHint(hint);
        t.setInputType(inputType);
        parent.addView(t);
        return t;
    }

    private Button button(LinearLayout parent, String label) {
        Button b = new Button(this);
        b.setText(label);
        parent.addView(b);
        return b;
    }

    @Override protected void onStop() {
        if (player != null) player.stop();
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (player != null) player.close();
        super.onDestroy();
    }
}
