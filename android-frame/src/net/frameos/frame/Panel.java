package net.frameos.frame;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * The panel's own settings, drawn over the picture: what the Android side
 * knows and the runtime does not. It is opened and closed by a finger held in
 * the top-left corner (see MainActivity.adminGesture), and by nothing else, so
 * a scene never shows a way into it.
 *
 * Only the settings the app owns live here. The runtime's own frame page
 * (rotation, scale, Wi-Fi, restart) is built for a Linux frame and is not
 * reachable on Android; the two actions that still make sense here go
 * through the runtime's frame API on localhost.
 */
final class Panel extends FrameLayout {
    private static final int ACCENT = 0xFF2F6FEB;
    private static final int BUTTON = 0xFF2A2A2E;
    private static final int TEXT = 0xFFECECEC;
    private static final int MUTED = 0xFF9A9A9A;
    /** Auto, then the frame.json rotates the runtime already uses. */
    private static final int[] ANGLES = {-1, 0, 90, 180, 270};
    private static final String[] LABELS = {"Auto", "0\u00b0", "90\u00b0", "180\u00b0", "270\u00b0"};

    private final MainActivity host;
    private final Button[] angleButtons = new Button[ANGLES.length];
    private final SeekBar brightness;
    // A Button, not a Switch: the theme these frames run has no switch thumb
    // drawable, so a Switch lays out 22 px tall with nothing to tap.
    private final Button keepOn;
    // Night dimming: on or off, and the hours it covers (whole hours, the
    // window may cross midnight). Two bars, as the brightness one.
    private final Button nightOn;
    private final SeekBar nightFrom, nightTo;
    private final TextView nightFromText, nightToText;
    private final TextView diagnostics;
    private final TextView credentials;
    private final TextView cloud;
    private final Button cloudButton;
    private final Button unlinkButton;
    private final TextView title;
    private final ImageView qr;
    private final ImageView adminQr;

    private long cloudRetryMs;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            // The name arrives with the first frame.json, and so do the access
            // key and the QR. A QR fetch that failed while the runtime was
            // still coming up (a first start saves the rotation once, and that
            // reload closes the door just then) is tried again.
            updateName();
            String link = host.frameUrl();
            boolean newLink = !link.equals(shownLink);
            boolean noQr = !link.isEmpty()
                    && (qr.getVisibility() != View.VISIBLE || adminQr.getVisibility() != View.VISIBLE)
                    && System.currentTimeMillis() - qrAttemptMs > 4000;
            if (newLink || noQr) refresh();
            diagnostics.setText(host.diagnostics());
            // The runtime may still be starting when the first-run panel opens.
            String state = cloud.getText().toString();
            if ((state.startsWith("FrameOS is starting") || state.startsWith("Cloud status unavailable"))
                    && System.currentTimeMillis() - cloudRetryMs > 3000) {
                cloudRetryMs = System.currentTimeMillis();
                host.refreshCloudStatus();
            }
            postDelayed(this, 1000);
        }
    };
    private String shownLink = "";
    private long qrAttemptMs;

    Panel(MainActivity host) {
        super(host);
        this.host = host;
        setBackgroundColor(0xF2000000);

        // The header stays where it is while the settings scroll under it: a
        // QR that arrives a second after the panel opened must not move the
        // button a finger is already on.
        LinearLayout column = new LinearLayout(host);
        column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        LinearLayout header = row();
        header.setPadding(dp(40), dp(24), dp(40), dp(8));
        // The frame's own name (frame.json's), not "Panel": two frames on one
        // network are told apart by what they show here.
        title = text("Panel", 26, TEXT);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button done = button("Done", v -> host.hidePanel());
        done.setLayoutParams(new LinearLayout.LayoutParams(dp(140), LinearLayout.LayoutParams.WRAP_CONTENT));
        header.addView(done);
        column.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout body = new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(40), dp(0), dp(40), dp(24));
        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        scroll.addView(body, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        body.addView(text("Hold a finger in the top-left corner to open and close this panel. The picture keeps running behind it.",
                14, MUTED));

        body.addView(text("Orientation", 18, TEXT));
        body.addView(text("Auto follows the sensor. A fixed angle turns the picture: pick one for a frame hung on its side.",
                13, MUTED));
        LinearLayout angles = row();
        for (int i = 0; i < ANGLES.length; i++) {
            final int deg = ANGLES[i];
            angleButtons[i] = button(LABELS[i], v -> host.setOrientation(deg));
            angles.addView(angleButtons[i]);
        }
        body.addView(angles);

        body.addView(text("Brightness in the day", 18, TEXT));
        brightness = new SeekBar(host);
        brightness.setMax(95);
        brightness.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                host.setBrightness(0.05f + progress / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        body.addView(brightness);

        body.addView(text("Night", 18, TEXT));
        body.addView(text("Between these hours the screen is at its dimmest. The brightness above is the day level.",
                13, MUTED));
        nightOn = button("", v -> host.setNightOn(!host.nightOn()));
        nightOn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        body.addView(nightOn);
        nightFromText = text("", 14, TEXT);
        body.addView(nightFromText);
        nightFrom = hourBar(host.nightFrom(), nightFromText, "Dim from ", hour -> host.setNightFrom(hour));
        body.addView(nightFrom);
        nightToText = text("", 14, TEXT);
        body.addView(nightToText);
        nightTo = hourBar(host.nightTo(), nightToText, "Dim until ", hour -> host.setNightTo(hour));
        body.addView(nightTo);

        keepOn = button("", v -> host.setKeepOn(!host.keepOn()));
        keepOn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        body.addView(keepOn);

        body.addView(text("Cloud", 18, TEXT));
        cloud = text("Checking FrameOS Cloud…", 14, MUTED);
        body.addView(cloud);
        cloudButton = button("Link to cloud", v -> host.linkCloud());
        unlinkButton = button("Unlink from cloud", v -> confirmUnlink());
        unlinkButton.setVisibility(View.GONE);
        LinearLayout cloudActions = row();
        cloudActions.addView(cloudButton);
        cloudActions.addView(unlinkButton);
        body.addView(cloudActions);

        body.addView(text("Sign in", 18, TEXT));
        body.addView(text("The frame page and its scene API ask for the key below; the first QR opens it. The second QR signs a phone in to the frame page's own settings.",
                13, MUTED));
        credentials = text("", 14, TEXT);
        credentials.setTypeface(Typeface.MONOSPACE);
        credentials.setTextIsSelectable(true);
        body.addView(credentials);
        qr = new ImageView(host);
        qr.setAdjustViewBounds(true);
        LinearLayout.LayoutParams qrParams = new LinearLayout.LayoutParams(dp(220), dp(220));
        qrParams.setMargins(0, dp(8), 0, 0);
        body.addView(qr, qrParams);

        body.addView(text("Admin", 18, TEXT));
        body.addView(text("One scan, one sign-in: the link behind this QR is spent by the first phone that opens it and expires in five minutes.",
                13, MUTED));
        adminQr = new ImageView(host);
        adminQr.setAdjustViewBounds(true);
        LinearLayout.LayoutParams adminQrParams = new LinearLayout.LayoutParams(dp(220), dp(220));
        adminQrParams.setMargins(0, dp(8), 0, 0);
        body.addView(adminQr, adminQrParams);

        body.addView(text("Status", 18, TEXT));
        diagnostics = text("", 14, MUTED);
        diagnostics.setTypeface(Typeface.MONOSPACE);
        body.addView(diagnostics);

        LinearLayout actions = row();
        actions.addView(button("Redraw", v -> host.redraw()));
        actions.addView(button("Restart FrameOS", v -> host.restartRuntime()));
        body.addView(actions);

        LinearLayout system = row();
        system.addView(button("Network", v -> host.openWifiSettings()));
        system.addView(button("Android settings", v -> host.openAndroidSettings()));
        system.addView(button("Leave the frame", v -> host.leaveFrame()));
        body.addView(system);
    }

    /** Puts the controls where the app's own state is, then refreshes the status. */
    void refresh() {
        updateName();
        String link = host.frameUrl();
        shownLink = link;
        credentials.setText("Page: " + (link.isEmpty() ? "(no address yet)" : link)
                + "\nAdmin: " + MainActivity.ADMIN_USER + " / " + host.adminPassword());
        qr.setImageBitmap(null);
        qr.setVisibility(View.GONE);
        adminQr.setImageBitmap(null);
        adminQr.setVisibility(View.GONE);
        if (!link.isEmpty()) {
            // The runtime draws them; the requests are network calls to this
            // device's own server, so they do not run on the UI thread.
            qrAttemptMs = System.currentTimeMillis();
            new Thread(() -> {
                android.graphics.Bitmap page = host.frameQr(link);
                android.graphics.Bitmap admin = host.adminQr();
                host.runOnUiThread(() -> {
                    qr.setImageBitmap(page);
                    qr.setVisibility(page == null ? View.GONE : View.VISIBLE);
                    adminQr.setImageBitmap(admin);
                    adminQr.setVisibility(admin == null ? View.GONE : View.VISIBLE);
                });
            }, "frame-qr").start();
        }
        int current = host.storedRotation();
        for (int i = 0; i < ANGLES.length; i++) {
            angleButtons[i].setBackground(background(ANGLES[i] == current ? ACCENT : BUTTON));
        }
        brightness.setProgress(Math.round((host.brightness() - 0.05f) * 100f));
        nightOn.setText("Night dimming: " + (host.nightOn() ? "On" : "Off"));
        nightOn.setBackground(background(host.nightOn() ? ACCENT : BUTTON));
        nightFrom.setProgress(host.nightFrom());
        nightTo.setProgress(host.nightTo());
        nightFromText.setText("Dim from " + hourText(host.nightFrom()));
        nightToText.setText("Dim until " + hourText(host.nightTo()));
        keepOn.setText("Keep the screen on: " + (host.keepOn() ? "On" : "Off"));
        keepOn.setBackground(background(host.keepOn() ? ACCENT : BUTTON));
        diagnostics.setText(host.diagnostics());
    }

    /** The cloud row: what the link is, and the actions it still allows. */
    void cloudUpdated(String line, String action, boolean canUnlink) {
        cloud.setText(line);
        cloudButton.setVisibility(action.isEmpty() ? View.GONE : View.VISIBLE);
        if (!action.isEmpty()) cloudButton.setText(action);
        unlinkButton.setVisibility(canUnlink ? View.VISIBLE : View.GONE);
    }

    /** Unlink is asked twice: the frame stops taking the cloud's scenes. */
    private void confirmUnlink() {
        new android.app.AlertDialog.Builder(host)
                .setTitle("Unlink from FrameOS Cloud?")
                .setMessage("The frame stops receiving scenes and settings from the cloud. "
                        + "Its scenes and local settings stay on the frame.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Unlink", (dialog, which) -> host.unlinkCloud())
                .show();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (changed != this) return;
        removeCallbacks(tick);
        if (visibility == View.VISIBLE) post(tick);
    }

    /** The header carries the frame's name once frame.json has one. */
    private void updateName() {
        String name = host.frameName();
        String text = name.isEmpty() ? "Panel" : name;
        if (!text.contentEquals(title.getText())) title.setText(text);
    }

    /** A bar picking an hour of the day, with the label saying which. */
    private SeekBar hourBar(int hour, TextView label, String prefix, HourSetter setter) {
        label.setText(prefix + hourText(hour));
        SeekBar bar = new SeekBar(host);
        bar.setMax(23);
        bar.setProgress(hour);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                label.setText(prefix + hourText(progress));
                if (fromUser) setter.set(progress);
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        return bar;
    }

    private static String hourText(int hour) {
        return (hour < 10 ? "0" : "") + hour + ":00";
    }

    private interface HourSetter {
        void set(int hour);
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(host);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        view.setPadding(0, dp(6), 0, dp(6));
        return view;
    }

    private Button button(String label, View.OnClickListener onClick) {
        Button button = new Button(host);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        button.setTextColor(0xFFFFFFFF);
        button.setBackground(background(BUTTON));
        button.setOnClickListener(onClick);
        button.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        params.setMargins(dp(4), dp(4), dp(4), dp(4));
        button.setLayoutParams(params);
        return button;
    }

    private GradientDrawable background(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(10));
        return drawable;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
