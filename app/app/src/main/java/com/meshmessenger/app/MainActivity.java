package com.meshmessenger.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.SpinnerAdapter;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import com.meshmessenger.app.Direct;
import com.meshmessenger.app.Engine;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;

/* loaded from: classes.dex */
public class MainActivity extends Activity implements Engine.Listener, Direct.Listener {
    private ChatAdapter adapter;
    private EditText composer;
    private TextView counter;
    private TextView deviceDiscoveryView;
    private LinearLayout deviceFoundLayout;
    private TextView deviceStatusView;
    private Direct direct;
    private Engine engine;
    private ListView listView;
    private TextView pillView;
    private Button sendButton;
    private TextView statusView;
    private TextView stepLogView;
    private Button stopButton;
    private Switcher switcher;
    private String selectedLockedTag = "";
    private String lastPlainSentKey = "";
    private long lastPlainSentAt = 0;
    // Outbox timer: retry waiting locked/public frames every
    // 30 s while this activity is alive, so a pending message
    // does not sit waiting for the next mesh event.
    private final Handler outboxHandler =
            new Handler(Looper.getMainLooper());
    private final Runnable outboxTick = new Runnable() {
        @Override public void run() {
            flushLockedPending();
            outboxHandler.postDelayed(this, 30000L);
        }
    };
    private long lastSosSentAtMs = 0;
    private boolean sosFetchRunning = false;
    private int pendingSosDecimals = Logic.LOCATION_EXACT;
    private TextView pendingSosStatus;
    private String scannedInviteUsername = "";
    private EditText lockedComposer;
    private String lockedComposerDraft = "";
    private int lockedSeenCount = -1;
    // Location attach: only ever from an explicit tap on an
    // attach button, into the composer that tap belonged to.
    private EditText pendingLocationComposer;
    private int pendingLocationLimit = 0;
    private int pendingLocationDecimals = Logic.LOCATION_EXACT;
    private boolean locationFetchRunning = false;
    private static final int BG = Color.rgb(9, 13, 18);
    private static final int SURFACE = Color.rgb(17, 25, 34);
    private static final int SURFACE2 = Color.rgb(26, 37, 49);
    private static final int BORDER = Color.rgb(35, 49, 63);
    private static final int BUBBLE_IN = Color.rgb(30, 43, 57);
    private static final int BUBBLE_OUT = Color.rgb(16, 92, 60);
    private static final int TEXT = Color.rgb(240, 245, 248);
    private static final int MUTED = Color.rgb(148, 163, 180);
    private static final int ACCENT = Color.rgb(52, 211, 153);
    private static final int ACCENT_DARK = Color.rgb(8, 32, 22);
    private static final int AMBER = Color.rgb(245, 181, 68);
    private static final int DANGER = Color.rgb(255, 107, 107);
    private String screen = "";
    private int shownCount = 0;
    private double markerTs = 0.0d;
    private String restoredDraft = "";
    private String restoredScreen = "";
    private String deviceTransport = null;
    private LinearLayout peopleLayout;
    private String peopleSignature = "";
    private boolean stepLogOpen = false;
    private TextView stepLogToggle;
    private NodeMapView mapView;
    private LinearLayout mapListLayout;
    private TextView mapDetailView;
    private Button mapChatButton;
    private int mapSelectedNum = 0;
    private String mapSignature = "";
    private boolean chatThreadOpen = false;
    private LinearLayout conversationListLayout;
    private TextView gatewayRowView;
    private String conversationSearch = "";
    private String conversationSignature = "";
    private String meshAdminSeen = "";

    public int dp(int i) {
        return (int) (i * getResources().getDisplayMetrics().density);
    }

    @Override // android.app.Activity
    protected void onCreate(Bundle bundle) {
        super.onCreate(bundle);
        this.engine = Engine.get(this);
        this.direct = Direct.get(this);
        this.switcher = Switcher.get(this);
        this.engine.addListener(this);
        this.direct.addListener(this);
        if (bundle != null) {
            this.restoredDraft = bundle.getString("draft", "");
            this.restoredScreen = bundle.getString("screen", "");
        }
        // v1.15: ask once at launch for permissions, so manual
        // Bluetooth is not silently dead until the Device tab.
        java.util.ArrayList<String> perms = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
            perms.add("android.permission.POST_NOTIFICATIONS");
        }
        if (!hasBlePermission()) {
            if (Build.VERSION.SDK_INT >= 31) {
                perms.add("android.permission.BLUETOOTH_SCAN");
                perms.add("android.permission.BLUETOOTH_CONNECT");
            } else {
                perms.add("android.permission.ACCESS_FINE_LOCATION");
            }
        }
        if (Build.VERSION.SDK_INT >= 36
                && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != 0) {
            perms.add("android.permission.ACCESS_LOCAL_NETWORK");
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), 8);
        }
        if (bundle == null) {
            // Fresh launch (not rotation): automatic Home
            // Assistant TCP proxy only, overrides cleared.
            this.direct.onFreshLaunch();
        }
        // No login. Automatic: Home Assistant TCP proxy only.
        // Direct Wi-Fi/Bluetooth only when sir picks a device.
        // The only first-run question is the username people will see.
        this.switcher.start();
        ensureService();
        this.outboxHandler.removeCallbacks(this.outboxTick);
        this.outboxHandler.postDelayed(this.outboxTick, 30000L);
        if (this.engine.username().isEmpty()) {
            showUsername();
        } else if ("device".equals(this.restoredScreen)) {
            showSettings();
        } else if ("map".equals(this.restoredScreen)) {
            showMap();
        } else if ("settings".equals(this.restoredScreen)) {
            showSettings();
        } else if ("locked".equals(this.restoredScreen)) {
            showLockedGroups();
        } else {
            showChat();
        }
    }

    @Override // android.app.Activity
    protected void onSaveInstanceState(Bundle bundle) {
        super.onSaveInstanceState(bundle);
        EditText editText = this.composer;
        if (editText != null) {
            bundle.putString("draft", editText.getText().toString());
        }
        bundle.putString("screen", this.screen);
    }

    @Override // android.app.Activity
    protected void onResume() {
        super.onResume();
        this.engine.appForeground = true;
        this.switcher.start();
        this.switcher.tickNow();
        ensureService();
        if ("settings".equals(this.screen)) {
            // Opening/resuming Settings lists direct devices by itself
            // when not connected. While latched it never searches.
            // (HA auto-discovery runs in the connection cycle.)
            if (!this.direct.latchedConnected()) {
                startDiscoveryForTransport(true);
            }
            refreshDeviceScreen();
        }
        if ("chat".equals(this.screen)) {
            if (this.chatThreadOpen) {
                this.markerTs = this.direct.lastRead(selectedConversation());
                this.direct.markRead(selectedConversation());
            }
            refreshChat(false);
        }
    }

    @Override // android.app.Activity
    protected void onPause() {
        this.engine.appForeground = false;
        // v1.15: do not kill discovery the connection loop owns
        // (permission/pairing dialogs pause us mid-search).
        if (!this.direct.isRunning()) {
            this.direct.stopScan();
            this.direct.stopWifiDiscovery();
        }
        if (!this.engine.notificationsOn() && !isChangingConfigurations()) {
            this.switcher.stop();
            this.direct.stop();
            this.engine.stopSpeaking();
        }
        super.onPause();
    }

    @Override // android.app.Activity
    public void onRequestPermissionsResult(int i, String[] strArr, int[] iArr) {
        super.onRequestPermissionsResult(i, strArr, iArr);
        if (i == 44) {
            // SOS location: granted -> fetch then send; denied ->
            // offer sending without location, never fake one.
            if (hasLocationPermission()) {
                fetchSosLocation();
            } else {
                offerSosWithoutLocation(
                        "Location permission was not allowed.");
            }
            return;
        }
        if (i == 41) {
            // Location attach tap: granted -> get one fix for that
            // composer; denied -> attach nothing, send nothing.
            if (hasLocationPermission()) {
                fetchLocationForPending();
            } else {
                this.pendingLocationComposer = null;
                Toast.makeText(this, "Location permission was not allowed, so no location was attached. Nothing was sent.", 1).show();
            }
            return;
        }
        if (i == 8) {
            if (hasBlePermission()) {
                if ("settings".equals(this.screen)) {
                    showSettings();
                    // Granting permission paused the app and killed any
                    // scan; start listing again now.
                    if ("ble".equals(this.deviceTransport) && !this.direct.latchedConnected()) {
                        this.direct.startScan(false); // listing only, never auto-connect
                    }
                    return;
                }
                return;
            } else {
                Toast.makeText(this, "Bluetooth permission was not allowed, so the app cannot find or connect to your device. Allow Bluetooth for Mesh Messenger in the phone Settings → Apps → Mesh Messenger → Permissions.", 1).show();
                if ("settings".equals(this.screen)) {
                    showSettings();
                    return;
                }
                return;
            }
        }
        if ("settings".equals(this.screen)) {
            showSettings();
        }
    }

    @Override // android.app.Activity
    protected void onDestroy() {
        this.outboxHandler.removeCallbacks(this.outboxTick);
        this.engine.removeListener(this);
        this.direct.removeListener(this);
        if (isFinishing()) {
            this.engine.releaseSpeaker();
        }
        super.onDestroy();
    }

    @Override // com.meshmessenger.app.Engine.Listener, com.meshmessenger.app.Direct.Listener
    public void onChanged() {
        runOnUiThread(new Runnable() { // from class: com.meshmessenger.app.MainActivity.1
            @Override // java.lang.Runnable
            public final void run() {
                MainActivity.this.lambda$onChanged$0();
            }
        });
    }

    public void lambda$onChanged$0() {
        String strConsumeTtsNotice = this.engine.consumeTtsNotice();
        if (!strConsumeTtsNotice.isEmpty()) {
            Toast.makeText(this, strConsumeTtsNotice, 1).show();
        }
        flushLockedPending();
        if ("locked".equals(this.screen)
                && lockedMessageCount() != this.lockedSeenCount) {
            if (this.lockedComposer != null) {
                this.lockedComposerDraft =
                        this.lockedComposer.getText().toString();
            }
            showLockedGroups();
        } else if ("meshadmin".equals(this.screen)) {
            LockedBook adminBook = LockedStore.get(this).book();
            if (!meshAdminSignature(adminBook)
                    .equals(this.meshAdminSeen)) {
                showMeshAdmin();
            }
        } else if ("chat".equals(this.screen)) {
            refreshChat(true);
        } else if ("settings".equals(this.screen)) {
            refreshDeviceScreen();
        } else if ("map".equals(this.screen)) {
            refreshMap();
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public void ensureService() {
        if (this.engine.notificationsOn() && !this.direct.userDisconnected()) {
            startForegroundService(new Intent(this, (Class<?>) MeshService.class));
        } else {
            stopService(new Intent(this, (Class<?>) MeshService.class));
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
        }
    }

    private boolean hasBlePermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission("android.permission.BLUETOOTH_SCAN") == 0 && checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == 0) {
                return true;
            }
        } else if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") == 0) {
            return true;
        }
        return false;
    }

    private void requestBlePermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{"android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT"}, 8);
        } else {
            requestPermissions(new String[]{"android.permission.ACCESS_FINE_LOCATION"}, 8);
        }
    }

    private LinearLayout rootLayout() {
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setBackgroundColor(BG);
        return linearLayout;
    }

    public TextView label(String str, int i, int i2, boolean z) {
        TextView textView = new TextView(this);
        textView.setText(str);
        textView.setTextSize(i);
        textView.setTextColor(i2);
        if (z) {
            textView.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return textView;
    }

    public GradientDrawable rounded(int i, int i2) {
        GradientDrawable gradientDrawable = new GradientDrawable();
        gradientDrawable.setColor(i);
        gradientDrawable.setCornerRadius(dp(i2));
        return gradientDrawable;
    }

    // v1.23 polish helpers: soft elevation-free surfaces, tinted
    // pills and asymmetric chat bubbles (small tail corner).
    public GradientDrawable roundedStroke(int fill, int radius, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radius));
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    public GradientDrawable bubbleBg(boolean outgoing) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(outgoing ? BUBBLE_OUT : BUBBLE_IN);
        float r = dp(20);
        float tail = dp(6);
        g.setCornerRadii(outgoing
                ? new float[]{r, r, r, r, tail, tail, r, r}
                : new float[]{r, r, r, r, r, r, tail, tail});
        if (!outgoing) {
            g.setStroke(Math.max(1, dp(1)), BORDER);
        }
        return g;
    }

    private EditText field(String str, String str2, boolean z) {
        EditText editText = new EditText(this);
        editText.setHint(str);
        editText.setText(str2);
        editText.setTextColor(TEXT);
        editText.setHintTextColor(MUTED);
        editText.setBackground(rounded(SURFACE2, 14));
        editText.setMinHeight(dp(52));
        editText.setPadding(dp(14), dp(12), dp(14), dp(12));
        editText.setSingleLine(true);
        if (z) {
            editText.setInputType(129);
        } else {
            editText.setInputType(524305);
        }
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
        layoutParams.bottomMargin = dp(12);
        editText.setLayoutParams(layoutParams);
        return editText;
    }

    private Button primaryButton(String str) {
        Button button = new Button(this);
        button.setText(str);
        button.setTextColor(Color.rgb(8, 26, 18));
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setBackground(rounded(ACCENT, 16));
        button.setAllCaps(false);
        button.setTextSize(15.0f);
        button.setMinHeight(dp(52));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        return button;
    }

    // Deleting a chat or deleting/removing a person always asks
    // TWICE: two separate dialogs, the second one clear it is
    // permanent. Cancel at either step deletes nothing; the
    // action only runs after the second confirm.
    private void confirmTwice(String firstTitle, String firstMessage,
            String firstPositive, final String secondTitle,
            final String secondMessage, final String secondPositive,
            final Runnable action) {
        new AlertDialog.Builder(this)
                .setTitle(firstTitle)
                .setMessage(firstMessage)
                .setPositiveButton(firstPositive,
                        new android.content.DialogInterface
                                .OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d,
                                    int which) {
                                new AlertDialog.Builder(
                                        MainActivity.this)
                                        .setTitle(secondTitle)
                                        .setMessage(secondMessage
                                                + "\n\nThis is permanent"
                                                + " and cannot be"
                                                + " undone.")
                                        .setPositiveButton(secondPositive,
                                                new android.content
                                                        .DialogInterface
                                                        .OnClickListener() {
                                                    @Override
                                                    public void onClick(
                                                            android.content
                                                                    .DialogInterface
                                                                    d2,
                                                            int which2) {
                                                        action.run();
                                                    }
                                                })
                                        .setNegativeButton("Cancel", null)
                                        .show();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private Button plainButton(String str) {
        Button button = new Button(this);
        button.setText(str);
        button.setTextColor(TEXT);
        GradientDrawable gradientDrawable = new GradientDrawable();
        gradientDrawable.setColor(SURFACE2);
        gradientDrawable.setCornerRadius(dp(16));
        gradientDrawable.setStroke(Math.max(1, dp(1)), BORDER);
        button.setBackground(gradientDrawable);
        button.setAllCaps(false);
        button.setTextSize(15.0f);
        button.setMinHeight(dp(48));
        button.setPadding(dp(14), dp(10), dp(14), dp(10));
        return button;
    }

    private GradientDrawable cardBg() {
        GradientDrawable gradientDrawable = new GradientDrawable();
        gradientDrawable.setColor(SURFACE);
        gradientDrawable.setCornerRadius(dp(20));
        gradientDrawable.setStroke(Math.max(1, dp(1)), BORDER);
        return gradientDrawable;
    }

    private LinearLayout card() {
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setBackground(cardBg());
        linearLayout.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
        layoutParams.bottomMargin = dp(14);
        linearLayout.setLayoutParams(layoutParams);
        return linearLayout;
    }

    private TextView sectionTitle(String str) {
        TextView textViewLabel = label(str.toUpperCase(Locale.ROOT), 12, ACCENT, true);
        textViewLabel.setLetterSpacing(0.08f);
        textViewLabel.setPadding(dp(2), dp(6), 0, dp(8));
        return textViewLabel;
    }

    private TextView statusPill(String str, int i) {
        TextView textViewLabel = label("●  " + str, 12, i, true);
        textViewLabel.setBackground(pillBg(i));
        textViewLabel.setPadding(dp(12), dp(7), dp(12), dp(7));
        return textViewLabel;
    }

    private GradientDrawable pillBg(int i) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.argb(36, Color.red(i), Color.green(i), Color.blue(i)));
        g.setCornerRadius(dp(999));
        g.setStroke(Math.max(1, dp(1)),
                Color.argb(110, Color.red(i), Color.green(i), Color.blue(i)));
        return g;
    }

    private int statusColor() {
        if (this.direct.connected && this.direct.setupDone) {
            return ACCENT;
        }
        String lowerCase = this.direct.status == null ? "" : this.direct.status.toLowerCase(Locale.ROOT);
        if (lowerCase.contains("search") || lowerCase.contains("looking")
                || lowerCase.contains("connecting") || lowerCase.contains("reconnect")
                || lowerCase.contains("reading")) {
            return AMBER;
        }
        return MUTED;
    }

    private void updatePill() {
        TextView textView = this.pillView;
        if (textView != null) {
            textView.setText("●  " + statusShort());
            this.pillView.setTextColor(statusColor());
            this.pillView.setBackground(pillBg(statusColor()));
        }
    }

    private String statusShort() {
        int iStatusColor = statusColor();
        return iStatusColor == ACCENT ? "Connected" : iStatusColor == AMBER ? ("ha".equals(this.direct.activePath) ? "Connecting" : "Searching") : "Not connected";
    }

    private LinearLayout bottomNav(String str) {
        int iUnreadCount;
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(0);
        linearLayout.setBackgroundColor(SURFACE);
        linearLayout.setPadding(dp(12), dp(6), dp(12), dp(8));
        String[][] strArr = {new String[]{"chat", "💬", "Chat"}, new String[]{"map", "🗺", "Map"}, new String[]{"settings", "⚙", "Settings"}};
        for (int i = 0; i < strArr.length; i++) {
            String[] strArr2 = strArr[i];
            boolean zEquals = strArr2[0].equals(str);
            Button button = new Button(this);
            String str2 = strArr2[2];
            if ("chat".equals(strArr2[0]) && (iUnreadCount = this.direct.unreadCount()) > 0) {
                str2 = str2 + " (" + iUnreadCount + ")";
            }
            button.setText(strArr2[1] + "\n" + str2);
            button.setTextSize(13.0f);
            button.setTypeface(zEquals ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            button.setTextColor(zEquals ? ACCENT : MUTED);
            button.setAllCaps(false);
            GradientDrawable gradientDrawable = new GradientDrawable();
            gradientDrawable.setColor(zEquals ? Color.argb(38, 52, 211, 153) : SURFACE);
            gradientDrawable.setCornerRadius(dp(16));
            button.setBackground(gradientDrawable);
            button.setMinHeight(dp(54));
            button.setContentDescription(strArr2[2] + " tab" + (zEquals ? ", selected" : ""));
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(0, -2, 1.0f);
            layoutParams.setMargins(dp(3), 0, dp(3), 0);
            button.setLayoutParams(layoutParams);
            final String str3 = strArr2[0];
            button.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.2
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$bottomNav$1(str3, view);
                }
            });
            linearLayout.addView(button);
        }
        return linearLayout;
    }

    public void lambda$bottomNav$1(String str, View view) {
        if (str.equals(this.screen)) {
            return;
        }
        if (!"settings".equals(str)) {
            this.direct.stopScan();
            this.direct.stopWifiDiscovery();
            this.direct.clearManualSuppress();
        }
        if (this.engine.username().isEmpty() && !"settings".equals(str)) {
            showUsername();
            return;
        }
        if ("chat".equals(str)) {
            this.chatThreadOpen = false;
            showChat();
        } else if ("map".equals(str)) {
            showMap();
        } else {
            showSettings();
        }
    }

    private void setShellContent(View view, String str) {
        LinearLayout linearLayoutRootLayout = rootLayout();
        linearLayoutRootLayout.addView(view, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        linearLayoutRootLayout.addView(bottomNav(str));
        setContentView(linearLayoutRootLayout);
    }

    private LinearLayout screenHeader(String str, String str2) {
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(0);
        linearLayout.setGravity(16);
        linearLayout.setPadding(dp(16), dp(14), dp(16), dp(8));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.logo);
        mark.setContentDescription(null);
        LinearLayout.LayoutParams markParams = new LinearLayout.LayoutParams(dp(38), dp(38));
        markParams.rightMargin = dp(11);
        mark.setLayoutParams(markParams);
        linearLayout.addView(mark);
        LinearLayout linearLayout2 = new LinearLayout(this);
        linearLayout2.setOrientation(1);
        TextView title = label(str, 21, TEXT, true);
        title.setLetterSpacing(-0.01f);
        linearLayout2.addView(title);
        if (str2 != null && !str2.isEmpty()) {
            TextView textViewLabel = label(str2, 12, MUTED, false);
            textViewLabel.setPadding(0, dp(2), 0, 0);
            linearLayout2.addView(textViewLabel);
        }
        linearLayout.addView(linearLayout2, new LinearLayout.LayoutParams(0, -2, 1.0f));
        TextView textViewStatusPill = statusPill(statusShort(), statusColor());
        this.pillView = textViewStatusPill;
        linearLayout.addView(textViewStatusPill);
        return linearLayout;
    }

    private ImageView logoView(int i) {
        ImageView imageView = new ImageView(this);
        imageView.setImageResource(R.drawable.logo);
        imageView.setContentDescription("Mesh Messenger logo");
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(dp(i), dp(i));
        layoutParams.bottomMargin = dp(14);
        imageView.setLayoutParams(layoutParams);
        return imageView;
    }

    // First run only: pick the username people will see on messages.
    // It is not a login — no password, nothing is checked anywhere.
    private void showUsername() {
        this.screen = "username";
        LinearLayout linearLayoutRootLayout = rootLayout();
        ScrollView scrollView = new ScrollView(this);
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setPadding(dp(20), dp(28), dp(20), dp(20));
        scrollView.addView(linearLayout);
        linearLayoutRootLayout.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        linearLayout.addView(logoView(72));
        linearLayout.addView(label("Mesh Messenger", 28, TEXT, true));
        TextView intro = label("Messages over the radio. The app connects straight to your Meshtastic device by Wi-Fi or Bluetooth — no login needed.", 15, MUTED, false);
        intro.setPadding(0, dp(8), 0, dp(18));
        linearLayout.addView(intro);
        LinearLayout linearLayoutCard = card();
        linearLayoutCard.addView(label("Username", 13, MUTED, true));
        final EditText usernameField = field("Your username", this.engine.username(), false);
        usernameField.setInputType(8193);
        usernameField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(32)});
        usernameField.setContentDescription("Username people will see on your messages");
        linearLayoutCard.addView(usernameField);
        TextView note = label("This username is shown on every message you send, so people know who's messaging. You can change it later in Settings.", 13, MUTED, false);
        note.setPadding(0, 0, 0, dp(14));
        linearLayoutCard.addView(note);
        final TextView errorView = label("", 14, DANGER, false);
        errorView.setPadding(0, 0, 0, dp(10));
        linearLayoutCard.addView(errorView);
        Button saveButton = primaryButton("Save username and start");
        saveButton.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                String name = usernameField.getText().toString().trim();
                if (name.isEmpty()) {
                    errorView.setText("Type a username first — that's the name people will see on your messages.");
                    return;
                }
                MainActivity.this.saveUsername(name);
                MainActivity.this.switcher.start();
                MainActivity.this.ensureService();
                MainActivity.this.showChat();
            }
        });
        linearLayoutCard.addView(saveButton);
        linearLayout.addView(linearLayoutCard);
        setContentView(linearLayoutRootLayout);
    }

    // Changing the username drops waiting messages written under the old
    // name, so nothing sends under the wrong name.
    private void saveUsername(String name) {
        if (!name.equals(this.engine.username())) {
            this.switcher.clearQueue();
        }
        this.engine.setUsername(name);
    }

    // Settings cleanup: Device lives inside Settings. Old call sites that
    // refreshed the Device screen now refresh Settings.
    private void showDevice() {
        showSettings();
    }

    private void addDeviceSection(LinearLayout linearLayout) {
        String str;
        Button buttonPrimaryButton;
        Button buttonPrimaryButton2;
        if (this.deviceTransport == null) {
            this.deviceTransport = this.direct.transport();
        }
        LinearLayout linearLayoutCard = card();
        linearLayoutCard.addView(sectionTitle("Connection & device"));
        TextView textViewLabel = label(currentConnectionText(), 15, TEXT, false);
        this.deviceStatusView = textViewLabel;
        linearLayoutCard.addView(textViewLabel);
        LinearLayout linearLayout2 = new LinearLayout(this);
        linearLayout2.setOrientation(0);
        linearLayout2.setPadding(0, dp(12), 0, 0);
        Button buttonPlainButton = plainButton("Reconnect");
        buttonPlainButton.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.13
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$showDevice$12(view);
            }
        });
        linearLayout2.addView(buttonPlainButton, new LinearLayout.LayoutParams(0, -2, 1.0f));
        if (!this.direct.userDisconnected()) {
            Button buttonPlainButton2 = plainButton("Disconnect");
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(0, -2, 1.0f);
            layoutParams.leftMargin = dp(8);
            buttonPlainButton2.setLayoutParams(layoutParams);
            buttonPlainButton2.setTextColor(DANGER);
            buttonPlainButton2.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.14
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$showDevice$13(view);
                }
            });
            linearLayout2.addView(buttonPlainButton2);
        }
        linearLayoutCard.addView(linearLayout2);
        TextView modeNote = label(connectionModeText()
                + " Automatic connection is Home Assistant TCP proxy only — direct Wi-Fi/Bluetooth connect only when you tap Connect on a device yourself. While connected, nothing searches.", 13, MUTED, false);
        modeNote.setPadding(0, dp(12), 0, 0);
        linearLayoutCard.addView(modeNote);
        linearLayout.addView(linearLayoutCard);
        int i = MUTED;
        LinearLayout linearLayoutCard3 = card();
        linearLayoutCard3.addView(sectionTitle("Find a device"));
        LinearLayout linearLayout3 = new LinearLayout(this);
        linearLayout3.setOrientation(0);
        linearLayout3.setBackground(rounded(BG, 14));
        linearLayout3.setPadding(dp(4), dp(4), dp(4), dp(4));
        Button haTab = "ha".equals(this.deviceTransport) ? primaryButton("Home Assistant") : plainButton("Home Assistant");
        haTab.setContentDescription("Home Assistant connection");
        haTab.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                MainActivity.this.direct.stopScan();
                MainActivity.this.direct.stopWifiDiscovery();
                MainActivity.this.deviceTransport = "ha";
                MainActivity.this.showDevice();
            }
        });
        // tab order: Wi-Fi, Bluetooth, Home Assistant (added below)
        buttonPrimaryButton2 = "wifi".equals(this.deviceTransport) ? primaryButton("Wi-Fi") : plainButton("Wi-Fi");
        buttonPrimaryButton2.setOnClickListener(new View.OnClickListener() {
            @Override
            public final void onClick(View view) {
                MainActivity.this.lambda$showDevice$17(view);
            }
        });
        linearLayout3.addView(buttonPrimaryButton2, new LinearLayout.LayoutParams(0, -2, 1.0f));
        buttonPrimaryButton = "ble".equals(this.deviceTransport) ? primaryButton("Bluetooth") : plainButton("Bluetooth");
        buttonPrimaryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public final void onClick(View view) {
                MainActivity.this.lambda$showDevice$16(view);
            }
        });
        linearLayout3.addView(buttonPrimaryButton, new LinearLayout.LayoutParams(0, -2, 1.0f));
        linearLayout3.addView(haTab, new LinearLayout.LayoutParams(0, -2, 1.0f));
        linearLayoutCard3.addView(linearLayout3);
        TextView textViewLabel3 = label("", 14, i, false);
        this.deviceDiscoveryView = textViewLabel3;
        textViewLabel3.setPadding(0, dp(12), 0, dp(4));
        linearLayoutCard3.addView(this.deviceDiscoveryView);
        LinearLayout linearLayout4 = new LinearLayout(this);
        this.deviceFoundLayout = linearLayout4;
        linearLayout4.setOrientation(1);
        linearLayoutCard3.addView(this.deviceFoundLayout);
        Button buttonPlainButton3 = plainButton("Search");
        LinearLayout.LayoutParams layoutParams2 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams2.topMargin = dp(10);
        buttonPlainButton3.setLayoutParams(layoutParams2);
        buttonPlainButton3.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.17
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$showDevice$18(view);
            }
        });
        if (!"ha".equals(this.deviceTransport)) {
            linearLayoutCard3.addView(buttonPlainButton3);
        }
        if ("ble".equals(this.deviceTransport) && !this.direct.bluetoothOn()) {
            Button buttonPrimaryButton3 = primaryButton("Open Bluetooth settings");
            LinearLayout.LayoutParams layoutParams3 = new LinearLayout.LayoutParams(-1, -2);
            layoutParams3.topMargin = dp(8);
            buttonPrimaryButton3.setLayoutParams(layoutParams3);
            buttonPrimaryButton3.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.18
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$showDevice$19(view);
                }
            });
            linearLayoutCard3.addView(buttonPrimaryButton3);
        }
        if ("wifi".equals(this.deviceTransport)) {
            Button buttonPlainButton4 = plainButton("Advanced — type address myself");
            LinearLayout.LayoutParams layoutParams4 = new LinearLayout.LayoutParams(-1, -2);
            layoutParams4.topMargin = dp(8);
            buttonPlainButton4.setLayoutParams(layoutParams4);
            linearLayoutCard3.addView(buttonPlainButton4);
            final LinearLayout linearLayout5 = new LinearLayout(this);
            linearLayout5.setOrientation(1);
            linearLayout5.setVisibility(8);
            linearLayout5.setPadding(0, dp(12), 0, 0);
            linearLayout5.addView(label("Device IP or hostname", 13, i, true));
            final EditText editTextField = field("192.168.1.50", this.direct.wifiHost(), false);
            linearLayout5.addView(editTextField);
            Button buttonPrimaryButton4 = primaryButton("Connect to this address");
            buttonPrimaryButton4.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            buttonPrimaryButton4.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.19
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$showDevice$20(editTextField, view);
                }
            });
            linearLayout5.addView(buttonPrimaryButton4);
            linearLayoutCard3.addView(linearLayout5);
            buttonPlainButton4.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.20
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    LinearLayout linearLayout6 = linearLayout5;
                    linearLayout6.setVisibility(linearLayout6.getVisibility() == 0 ? 8 : 0);
                }
            });
        }
        linearLayout.addView(linearLayoutCard3);
        linearLayout.addView(channelCard());
        refreshDeviceScreen();
        if (!this.direct.latchedConnected()
                && ("wifi".equals(this.deviceTransport) || "ble".equals(this.deviceTransport))) {
            startDiscoveryForTransport(true);
        }
    }

    public void lambda$showDevice$12(View view) {
        // Explicit Reconnect: automatic Home Assistant TCP
        // proxy again (clears any manual direct session).
        this.direct.reconnectDirect();
        this.switcher.start();
        ensureService();
        refreshDeviceScreen();
    }

    public void lambda$showDevice$13(View view) {
        this.direct.disconnectDevice();
        this.switcher.tickNow();
        ensureService();
        showDevice();
    }

    public void lambda$showDevice$16(View view) {
        this.direct.stopWifiDiscovery();
        this.deviceTransport = "ble";
        showDevice();
        if (!hasBlePermission() && this.direct.bluetoothOn()) {
            Toast.makeText(this, "Mesh Messenger needs Bluetooth permission to find and connect to your device.", 1).show();
            requestBlePermission();
        }
    }

    public void lambda$showDevice$17(View view) {
        this.direct.stopScan();
        this.deviceTransport = "wifi";
        showDevice();
    }

    public void lambda$showDevice$18(View view) {
        if (!"ha".equals(this.deviceTransport)) {
            startDiscoveryForTransport(false, true);
        }
        refreshDeviceScreen();
    }

    public void lambda$showDevice$19(View view) {
        try {
            startActivity(new Intent("android.settings.BLUETOOTH_SETTINGS"));
        } catch (Exception e) {
        }
    }

    public void lambda$showDevice$20(EditText editText, View view) {
        Logic.HostPort parsed = Logic.parseHostPort(editText.getText().toString(), Direct.TCP_PORT);
        if (parsed == null) {
            Toast.makeText(this, "Type the device IP address or hostname, with no spaces.", 1).show();
            return;
        }
        // Explicit manual choice: use this device now. Direct
        // Manual pick: direct only this session.
        this.direct.chooseWifiHost(parsed.host + ":" + parsed.port);
        ensureService();
        this.switcher.start();
        showChat();
    }

    private String connectionModeText() {
        return Logic.pathModeLabel(this.direct.haManual(), this.direct.deviceManual(), this.direct.haConfigured());
    }

    private String currentConnectionText() {
        StringBuilder sb = new StringBuilder();
        sb.append(this.direct.status);
        sb.append("\nNow using: ").append(this.switcher.activeLabel());
        sb.append("\n").append(connectionModeText());
        if ("ha".equals(this.direct.activePath) && !this.direct.haAddressText().isEmpty()) {
            sb.append(" · ").append(this.direct.haAddressText());
        }
        if (!this.direct.myNodeName.isEmpty()) {
            sb.append("\nDevice name: ").append(this.direct.myNodeName);
        }
        if (!this.engine.username().isEmpty()) {
            sb.append("\nMessaging as: ").append(this.engine.username());
        }
        if (!this.direct.haProxyStatus.isEmpty()
                && !this.direct.status.contains("TCP proxy")) {
            sb.append("\n").append(this.direct.haProxyStatus);
        }
        return sb.toString();
    }

    private LinearLayout channelCard() {
        String str;
        LinearLayout linearLayoutCard = card();
        linearLayoutCard.addView(sectionTitle("Message channel"));
        ArrayList arrayList = new ArrayList();
        final ArrayList arrayList2 = new ArrayList();
        List<Engine.ChannelInfo> listChannels = this.direct.channels();
        if (!listChannels.isEmpty()) {
            for (Engine.ChannelInfo channelInfo : listChannels) {
                arrayList2.add(Integer.valueOf(channelInfo.index));
                int i = channelInfo.index;
                String str2 = channelInfo.name.isEmpty() ? "" : " — " + channelInfo.name;
                String str3 = channelInfo.primary ? " (primary)" : "";
                if (channelInfo.isPublic) {
                    str = channelInfo.simpleKey ? " (public, simple key)" : " (public)";
                } else {
                    str = " (private)";
                }
                arrayList.add(Logic.channelLabel(i) + str2 + str3 + str);
            }
        } else {
            for (int i2 = 0; i2 < 8; i2++) {
                arrayList2.add(Integer.valueOf(i2));
                arrayList.add(Logic.channelLabel(i2));
            }
        }
        final Spinner spinner = new Spinner(this);
        ArrayAdapter<String> arrayAdapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, arrayList) { // from class: com.meshmessenger.app.MainActivity.21
            @Override // android.widget.ArrayAdapter, android.widget.Adapter
            public View getView(int i3, View view, ViewGroup viewGroup) {
                TextView textView = (TextView) super.getView(i3, view, viewGroup);
                textView.setTextColor(MainActivity.TEXT);
                textView.setTextSize(16.0f);
                textView.setPadding(MainActivity.this.dp(14), MainActivity.this.dp(12), MainActivity.this.dp(14), MainActivity.this.dp(12));
                return textView;
            }
        };
        arrayAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter((SpinnerAdapter) arrayAdapter);
        spinner.setBackground(rounded(SURFACE2, 14));
        spinner.setMinimumHeight(dp(52));
        int iIndexOf = arrayList2.indexOf(Integer.valueOf(this.direct.effectiveChannel()));
        if (iIndexOf >= 0) {
            spinner.setSelection(iIndexOf);
        }
        linearLayoutCard.addView(spinner);
        Button buttonPrimaryButton = primaryButton("Use this channel");
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
        layoutParams.topMargin = dp(10);
        buttonPrimaryButton.setLayoutParams(layoutParams);
        buttonPrimaryButton.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.22
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                try {
                    MainActivity.this.lambda$channelCard$22(arrayList2, spinner, view);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        linearLayoutCard.addView(buttonPrimaryButton);
        TextView textViewLabel = label("Must match the private channel on both radios. The app picks the first private channel on its own the first time.", 13, MUTED, false);
        textViewLabel.setPadding(0, dp(10), 0, 0);
        linearLayoutCard.addView(textViewLabel);
        return linearLayoutCard;
    }

    public void lambda$channelCard$22(List list, Spinner spinner, View view) throws Exception {
        int iIntValue = ((Integer) list.get(spinner.getSelectedItemPosition())).intValue();
        this.direct.setChannel(iIntValue);
        Toast.makeText(this, "Now using channel " + iIntValue, 0).show();
        goChatGuarded();
    }

    private void startDiscoveryForTransport(boolean z) {
        startDiscoveryForTransport(z, false);
    }

    // Lists direct devices for the Wi-Fi/Bluetooth tab, listing
    // only: automatic connection is HA TCP proxy only, so this
    // screen never connects by itself. Tapping Connect on a
    // listed device is sir's manual choice. Never while latched.
    private void startDiscoveryForTransport(boolean z, boolean z2) {
        z = false;
        if (this.direct.latchedConnected()) {
            refreshDeviceScreen();
            return;
        }
        if ("ha".equals(this.deviceTransport)) {
            refreshDeviceScreen();
            return;
        }
        if ("wifi".equals(this.deviceTransport)) {
            this.direct.startWifiDiscovery(z);
            return;
        }
        if (!this.direct.bluetoothOn()) {
            refreshDeviceScreen();
            return;
        }
        if (!hasBlePermission()) {
            if (z2) {
                Toast.makeText(this, "Mesh Messenger needs Bluetooth permission to find and connect to your device.", 1).show();
                requestBlePermission();
            }
            refreshDeviceScreen();
            return;
        }
        this.direct.startScan(z);
    }

    private void refreshDeviceScreen() {
        String str;
        updatePill();
        TextView textView = this.deviceStatusView;
        if (textView != null) {
            textView.setText(currentConnectionText());
        }
        if (this.deviceDiscoveryView != null) {
            if ("ha".equals(this.deviceTransport)) {
                this.deviceDiscoveryView.setText(!this.direct.haProxyStatus.isEmpty()
                        ? this.direct.haProxyStatus
                        : this.direct.haConfigured()
                                ? "Home Assistant is set up at " + this.direct.haAddressText() + " — no login on your own Wi-Fi."
                                : "No Home Assistant address saved yet — the app searches this Wi-Fi for it by itself and connects to the TCP proxy automatically.");
            } else if ("ble".equals(this.deviceTransport) && !hasBlePermission()) {
                this.deviceDiscoveryView.setText("Bluetooth permission is needed to find your device. Tap Search to allow it.");
            } else {
                this.deviceDiscoveryView.setText("wifi".equals(this.deviceTransport) ? this.direct.wifiDiscoveryStatus : this.direct.bleDiscoveryStatus);
            }
        }
        LinearLayout linearLayout = this.deviceFoundLayout;
        if (linearLayout == null) {
            return;
        }
        linearLayout.removeAllViews();
        List<Direct.Found> listWifiFoundDevices = "ha".equals(this.deviceTransport)
                ? new ArrayList<Direct.Found>()
                : "wifi".equals(this.deviceTransport) ? this.direct.wifiFoundDevices() : this.direct.foundDevices();
        if (listWifiFoundDevices.isEmpty()) {
            if ("ha".equals(this.deviceTransport)) {
                return;
            } else if ("wifi".equals(this.deviceTransport)) {
                str = "No device shown yet. It should appear here by itself — no address to type.";
            } else {
                str = "No device shown yet. Tap Search when Bluetooth is on.";
            }
            TextView textViewLabel = label(str, 14, MUTED, false);
            textViewLabel.setPadding(0, dp(8), 0, dp(4));
            this.deviceFoundLayout.addView(textViewLabel);
            return;
        }
        for (final Direct.Found found : listWifiFoundDevices) {
            LinearLayout linearLayout2 = new LinearLayout(this);
            linearLayout2.setOrientation(0);
            linearLayout2.setGravity(16);
            linearLayout2.setBackground(rounded(SURFACE2, 14));
            linearLayout2.setPadding(dp(14), dp(10), dp(10), dp(10));
            LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-1, -2);
            layoutParams.topMargin = dp(8);
            linearLayout2.setLayoutParams(layoutParams);
            LinearLayout linearLayout3 = new LinearLayout(this);
            linearLayout3.setOrientation(1);
            linearLayout3.addView(label(found.name, 17, TEXT, true));
            String str2 = found.detail == null ? "" : found.detail;
            if ("ble".equals(found.kind) && found.rssi != 0) {
                str2 = (str2.isEmpty() ? "" : str2 + " · ") + "signal " + found.rssi + " dBm";
            }
            if (!str2.isEmpty()) {
                linearLayout3.addView(label(str2, 13, MUTED, false));
            }
            linearLayout2.addView(linearLayout3, new LinearLayout.LayoutParams(0, -2, 1.0f));
            Button buttonPrimaryButton = primaryButton("Connect");
            buttonPrimaryButton.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.23
                @Override // android.view.View.OnClickListener
                public final void onClick(View view) {
                    MainActivity.this.lambda$refreshDeviceScreen$23(found, view);
                }
            });
            linearLayout2.addView(buttonPrimaryButton);
            this.deviceFoundLayout.addView(linearLayout2);
        }
    }

    public void lambda$refreshDeviceScreen$23(Direct.Found found, View view) {
        // Explicit manual choice (Connect tap): that direct
        // device only for this session. Fresh launch/Reconnect
        // returns to automatic Home Assistant TCP proxy.
        if ("wifi".equals(found.kind)) {
            this.direct.chooseWifiDevice(found, true);
        } else {
            this.direct.chooseBleDevice(found.address, found.name, true);
        }
        ensureService();
        this.switcher.start();
        showChat();
    }

    private String selectedConversation() {
        return this.direct.selectedConversation();
    }

    private String conversationLabel(String conversation) {
        if (Logic.isEmergencyConversation(conversation)) {
            return "Emergency";
        }
        if (Logic.isNodeConversation(conversation)) {
            String name = this.direct.personName(conversation);
            return name.isEmpty() ? "Node " + Logic.conversationNode(conversation) : name;
        }
        int index = Logic.conversationChannel(conversation, this.direct.effectiveChannel());
        for (Engine.ChannelInfo channel : this.direct.channels()) {
            if (channel.index == index && channel.primary) {
                return "Everyone (" + channelLabel(index) + ")";
            }
        }
        return channelLabel(index);
    }

    private void openConversation(String conversation) {
        this.chatThreadOpen = true;
        selectConversation(conversation);
        showChat();
    }

    private void selectConversation(String conversation) {
        this.markerTs = this.direct.lastRead(conversation);
        this.direct.setSelectedConversation(conversation);
        this.direct.markRead(conversation);
        this.peopleSignature = "";
        refreshChat(false);
        if (this.listView != null && this.adapter != null) {
            this.listView.post(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.listView.setSelection(MainActivity.this.adapter.getCount() - 1);
                }
            });
        }
    }

    // Separate chats like the integration Mesh Chat: one button
    // per channel (Everyone = primary) plus one per person/node,
    // each with its own history and unread count. Rebuilt only
    // when something changed.
    private void refreshPeoplePicker() {
        if (this.peopleLayout == null) {
            return;
        }
        String selected = selectedConversation();
        List<Engine.Person> people = this.direct.people();
        List<Engine.ChannelInfo> channels = this.direct.channels();
        StringBuilder signature = new StringBuilder();
        signature.append(selected);
        for (Engine.ChannelInfo channel : channels) {
            String conv = Logic.channelConversation(channel.index);
            signature.append('|').append(conv).append(':').append(channel.name)
                    .append(':').append(channel.primary)
                    .append(':').append(this.direct.unreadCount(conv));
        }
        if (channels.isEmpty()) {
            signature.append("|fallback-channel");
        }
        for (Engine.Person person : people) {
            signature.append('|').append(person.conversation).append(':')
                    .append(person.name).append(':').append(person.favorite)
                    .append(':').append(this.direct.unreadCount(person.conversation));
        }
        if (signature.toString().equals(this.peopleSignature)) {
            return;
        }
        this.peopleSignature = signature.toString();
        this.peopleLayout.removeAllViews();
        if (channels.isEmpty()) {
            String group = Logic.channelConversation(this.direct.effectiveChannel());
            addPeopleButton("Everyone", group,
                    this.direct.unreadCount(group), selected.equals(group),
                    "Everyone, group channel");
        } else {
            for (Engine.ChannelInfo channel : channels) {
                String conv = Logic.channelConversation(channel.index);
                String label = channel.primary
                        ? "Everyone"
                        : channelLabel(channel.index);
                if (channel.primary && !channel.name.isEmpty()) {
                    label += " (" + channel.name + ")";
                }
                addPeopleButton(label, conv, this.direct.unreadCount(conv),
                        selected.equals(conv),
                        "Group chat " + channelLabel(channel.index));
            }
        }
        for (final Engine.Person person : people) {
            int unread = this.direct.unreadCount(person.conversation);
            addPeopleButton(person.name
                            + (person.favorite ? " \u2605" : ""),
                    person.conversation, unread,
                    selected.equals(person.conversation),
                    "Separate chat with " + person.name + " only");
        }
        if (people.isEmpty()) {
            TextView hint = label(this.direct.connected
                    ? "No other nodes known yet — separate chats appear here as the radio learns nodes."
                    : "No people yet — they appear here once connected and the radio knows their nodes.",
                    13, MUTED, false);
            hint.setPadding(dp(8), dp(10), dp(8), dp(10));
            this.peopleLayout.addView(hint);
        }
    }

    private void addPeopleButton(String text, final String conversation, int unread, boolean selected, String description) {
        // v1.23: slim conversation chips; unread as a badge count.
        TextView chip = label(text + (unread > 0 ? "  " + unread : ""), 14,
                selected ? ACCENT_DARK : TEXT, selected);
        chip.setBackground(selected ? rounded(ACCENT, 999)
                : roundedStroke(SURFACE2, 999, BORDER));
        chip.setPadding(dp(14), dp(9), dp(14), dp(9));
        chip.setMinHeight(dp(40));
        chip.setGravity(17);
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setContentDescription(description + (unread > 0 ? ", " + unread + " unread" : "") + (selected ? ", selected" : ""));
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-2, -2);
        layoutParams.setMargins(dp(3), dp(3), dp(3), dp(3));
        chip.setLayoutParams(layoutParams);
        chip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                MainActivity.this.selectConversation(conversation);
            }
        });
        this.peopleLayout.addView(chip);
    }

    // v1.24 node map like the official app: positioned nodes on
    // OSM tiles, own node starred, tap a marker (or a list row)
    // for details. Nodes with no GPS fix stay in the list below.
    private void showMap() {
        this.screen = "map";
        this.mapSignature = "";
        LinearLayout root = rootLayout();
        root.addView(screenHeader("Node map",
                "Nodes the radio knows, where they last reported"));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(0);
        controls.setPadding(dp(12), dp(2), dp(12), dp(6));
        Button fit = plainButton("Fit all");
        fit.setContentDescription("Fit all positioned nodes on the map");
        fit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (MainActivity.this.mapView != null) {
                    MainActivity.this.mapView.fitToNodes();
                }
            }
        });
        controls.addView(fit, new LinearLayout.LayoutParams(0, -2, 1.0f));
        Button zoomOut = plainButton("−");
        zoomOut.setContentDescription("Zoom map out");
        zoomOut.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (MainActivity.this.mapView != null) MainActivity.this.mapView.zoomBy(-1);
            }
        });
        LinearLayout.LayoutParams zp = new LinearLayout.LayoutParams(dp(56), -2);
        zp.leftMargin = dp(8);
        controls.addView(zoomOut, zp);
        Button zoomIn = plainButton("+");
        zoomIn.setContentDescription("Zoom map in");
        zoomIn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (MainActivity.this.mapView != null) MainActivity.this.mapView.zoomBy(1);
            }
        });
        LinearLayout.LayoutParams zp2 = new LinearLayout.LayoutParams(dp(56), -2);
        zp2.leftMargin = dp(8);
        controls.addView(zoomIn, zp2);
        root.addView(controls);
        final TextView mapDownloadStatus = label("", 14, MUTED,
                false);
        mapDownloadStatus.setPadding(dp(12), dp(2), dp(12), dp(6));
        Button downloadMap = plainButton(
                "Download this map area for offline (at home)");
        downloadMap.setMinHeight(dp(56));
        downloadMap.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (MainActivity.this.mapView == null) {
                    mapDownloadStatus.setText(
                            "Map is not ready yet.");
                    return;
                }
                final NodeMapView.DownloadPlan plan =
                        MainActivity.this.mapView.downloadPlan();
                if (plan.overCap) {
                    mapDownloadStatus.setText(plan.status);
                    Toast.makeText(MainActivity.this, plan.status,
                            1).show();
                    return;
                }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Download map area?")
                        .setMessage(plan.status
                                + " Tiles come from OpenStreetMap "
                                + "over the internet \u2014 do this "
                                + "at home, not on the mesh.")
                        .setPositiveButton("Download",
                                new android.content.DialogInterface
                                        .OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d,
                                    int w) {
                                mapDownloadStatus.setText(
                                        "Downloading map tiles\u2026");
                                MainActivity.this.mapView
                                        .downloadArea(
                                        new NodeMapView
                                                .DownloadCallback() {
                                    @Override public void onProgress(
                                            int done, int failed,
                                            int cached, int total) {
                                        mapDownloadStatus.setText(
                                                "Downloading map "
                                                + "tiles: "
                                                + (done + failed
                                                        + cached)
                                                + " / " + total
                                                + " (" + done
                                                + " new, " + cached
                                                + " cached, "
                                                + failed
                                                + " failed)\u2026");
                                    }
                                    @Override public void onComplete(
                                            int done, int failed,
                                            int cached, int total) {
                                        String text = failed == 0
                                                ? "Map area downloaded: "
                                                        + total
                                                        + " tiles ("
                                                        + done
                                                        + " new, "
                                                        + cached
                                                        + " already "
                                                        + "cached). "
                                                        + "Ready "
                                                        + "offline."
                                                : "Map download "
                                                        + "incomplete: "
                                                        + done
                                                        + " new, "
                                                        + cached
                                                        + " cached, "
                                                        + failed
                                                        + " of "
                                                        + total
                                                        + " failed. "
                                                        + "The area "
                                                        + "is NOT "
                                                        + "complete "
                                                        + "\u2014 try "
                                                        + "again at "
                                                        + "home.";
                                        mapDownloadStatus.setText(
                                                text);
                                        Toast.makeText(
                                                MainActivity.this,
                                                text, 1).show();
                                    }
                                });
                            }
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            }
        });
        root.addView(downloadMap);
        root.addView(mapDownloadStatus);

        NodeMapView map = new NodeMapView(this);
        this.mapView = map;
        map.setSelectedNum(this.mapSelectedNum);
        map.setListener(new NodeMapView.Listener() {
            @Override public void onNodeTapped(Engine.Person person) {
                MainActivity.this.mapSelectedNum = person.num;
                MainActivity.this.mapSignature = "";
                MainActivity.this.refreshMap();
            }
        });
        LinearLayout.LayoutParams mapParams = new LinearLayout.LayoutParams(-1, 0, 1.35f);
        mapParams.setMargins(dp(12), 0, dp(12), dp(8));
        map.setLayoutParams(mapParams);
        root.addView(map);

        LinearLayout detailCard = card();
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(-1, -2);
        detailParams.setMargins(dp(12), 0, dp(12), dp(8));
        detailCard.setLayoutParams(detailParams);
        TextView detail = label("", 14, TEXT, false);
        detail.setLineSpacing(0.0f, 1.3f);
        this.mapDetailView = detail;
        detailCard.addView(detail);
        Button chatButton = primaryButton("Open separate chat");
        this.mapChatButton = chatButton;
        LinearLayout.LayoutParams chatParams = new LinearLayout.LayoutParams(-1, -2);
        chatParams.topMargin = dp(10);
        chatButton.setLayoutParams(chatParams);
        chatButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Engine.Person selected = MainActivity.this.mapSelectedPerson();
                if (selected != null && !selected.isSelf) {
                    MainActivity.this.openConversation(selected.conversation);
                }
            }
        });
        detailCard.addView(chatButton);
        root.addView(detailCard);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(1);
        list.setPadding(dp(12), dp(2), dp(12), dp(12));
        this.mapListLayout = list;
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        setShellContent(root, "map");
        refreshMap();
    }

    private Engine.Person mapSelectedPerson() {
        for (Engine.Person person : this.direct.mapNodes()) {
            if (person.num == this.mapSelectedNum) return person;
        }
        return null;
    }

    private String mapPersonLine(Engine.Person person) {
        StringBuilder sb = new StringBuilder();
        sb.append(person.isSelf ? "★ " : person.favorite ? "★ " : "");
        sb.append(person.name);
        if (person.shortName != null && !person.shortName.isEmpty()
                && !person.shortName.equals(person.name)) {
            sb.append(" (").append(person.shortName).append(")");
        }
        sb.append("  ").append(Proto.nodeIdHex(person.num));
        if (person.isSelf) sb.append("  ·  your node");
        sb.append("\nLast heard: ").append(Logic.agoLabel(person.lastHeard,
                System.currentTimeMillis() / 1000L));
        sb.append("  ·  Hops: ").append(person.hopsAway < 0
                ? "unknown" : String.valueOf(person.hopsAway));
        if (person.batteryLevel >= 0) {
            sb.append("  ·  Battery: ").append(person.batteryLevel > 100
                    ? "plugged in" : person.batteryLevel + "%");
            if (person.voltage > 0.0f) {
                sb.append(String.format(Locale.US, " (%.2f V)", person.voltage));
            }
        }
        if (!Float.isNaN(person.snr)) {
            sb.append(String.format(Locale.US, "  ·  SNR %.1f dB", person.snr));
        }
        if (person.hasPosition) {
            sb.append(String.format(Locale.US, "\n%.5f, %.5f",
                    person.latitude, person.longitude));
            if (person.hasAltitude) {
                sb.append("  ·  ").append(person.altitude).append(" m");
            }
            if (person.positionTime > 0) {
                sb.append("  ·  fix ").append(Logic.agoLabel(person.positionTime,
                        System.currentTimeMillis() / 1000L));
            }
        } else {
            sb.append("\nNo GPS position reported yet");
        }
        return sb.toString();
    }

    private void refreshMap() {
        if (this.mapView == null || this.mapListLayout == null) return;
        updatePill();
        List<Engine.Person> nodes = this.direct.mapNodes();
        this.mapView.setNodes(nodes);
        this.mapView.setSelectedNum(this.mapSelectedNum);
        StringBuilder signature = new StringBuilder();
        signature.append(this.mapSelectedNum).append('|')
                .append(this.direct.connected).append('|')
                .append(System.currentTimeMillis() / 60000L);
        for (Engine.Person person : nodes) {
            signature.append('|').append(person.num).append(':')
                    .append(person.name).append(':').append(person.hasPosition)
                    .append(':').append(person.latitude).append(':')
                    .append(person.longitude).append(':').append(person.lastHeard)
                    .append(':').append(person.hopsAway).append(':')
                    .append(person.batteryLevel).append(':').append(person.isSelf);
        }
        if (signature.toString().equals(this.mapSignature)) return;
        this.mapSignature = signature.toString();

        Engine.Person selected = mapSelectedPerson();
        int positioned = 0;
        for (Engine.Person person : nodes) if (person.hasPosition) positioned++;
        if (this.mapDetailView != null) {
            if (selected != null) {
                this.mapDetailView.setText(mapPersonLine(selected));
            } else if (nodes.isEmpty()) {
                this.mapDetailView.setText(this.direct.connected
                        ? "Connected, but the radio has not sent its node list yet. Nodes appear here as it learns them."
                        : "Not connected yet. Once the automatic Home Assistant TCP connection is up, nodes the radio knows appear here.");
            } else if (positioned == 0) {
                this.mapDetailView.setText(nodes.size()
                        + (nodes.size() == 1 ? " node known, but no GPS position reported yet. It is listed below."
                        : " nodes known, but no GPS positions reported yet. They are listed below."));
            } else {
                this.mapDetailView.setText(positioned + " of " + nodes.size()
                        + " nodes on the map. Tap a marker or a name below for details.");
            }
        }
        if (this.mapChatButton != null) {
            this.mapChatButton.setVisibility(
                    selected != null && !selected.isSelf ? 0 : 8);
        }
        this.mapListLayout.removeAllViews();
        if (nodes.isEmpty()) {
            TextView empty = label("No nodes yet.", 14, MUTED, false);
            empty.setPadding(dp(6), dp(10), dp(6), dp(10));
            this.mapListLayout.addView(empty);
            return;
        }
        TextView heading = sectionTitle("All nodes");
        this.mapListLayout.addView(heading);
        for (final Engine.Person person : nodes) {
            TextView row = label(mapPersonLine(person), 14,
                    person.num == this.mapSelectedNum ? ACCENT : TEXT,
                    person.num == this.mapSelectedNum);
            row.setLineSpacing(0.0f, 1.3f);
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            row.setBackground(roundedStroke(
                    person.num == this.mapSelectedNum ? SURFACE2 : SURFACE, 16, BORDER));
            row.setClickable(true);
            row.setFocusable(true);
            row.setContentDescription("Node " + person.name + ". "
                    + (person.hasPosition ? "On the map." : "No GPS position yet."));
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
            rowParams.bottomMargin = dp(8);
            row.setLayoutParams(rowParams);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    MainActivity.this.mapSelectedNum = person.num;
                    if (person.hasPosition && MainActivity.this.mapView != null) {
                        MainActivity.this.mapView.centerOn(person);
                    }
                    MainActivity.this.mapSignature = "";
                    MainActivity.this.refreshMap();
                }
            });
            this.mapListLayout.addView(row);
        }
    }

    private void showChat() {
        if (!this.chatThreadOpen) {
            showConversationList();
            return;
        }
        showChatThread();
    }

    // v1.24 separate chats the integration Mesh Chat way, app
    // only: gateway row, Channels section, Direct messages
    // section, search, last-message preview/time, unread dot.
    // Tap a row to open that chat; back returns to this list.
    private void showConversationList() {
        this.screen = "chat";
        this.conversationSignature = "";
        this.peopleLayout = null;
        this.composer = null;
        this.listView = null;
        this.adapter = null;
        LinearLayout root = rootLayout();
        root.addView(screenHeader("Chats",
                this.switcher.activeLabel()
                        + (this.engine.username().isEmpty() ? ""
                                : " · messaging as " + this.engine.username())));
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(0);
        statusRow.setGravity(16);
        statusRow.setPadding(dp(16), dp(2), dp(16), dp(4));
        TextView status = label(this.direct.status, 12, MUTED, false);
        status.setLineSpacing(0.0f, 1.25f);
        this.statusView = status;
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1.0f));
        Button stop = plainButton("⏹ Stop");
        this.stopButton = stop;
        stop.setContentDescription("Stop reading out loud");
        stop.setVisibility(this.engine.isSpeaking() ? 0 : 8);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.this.engine.stopSpeaking();
            }
        });
        statusRow.addView(stop);
        root.addView(statusRow);
        TextView toggle = label("", 12, MUTED, true);
        toggle.setPadding(dp(14), dp(7), dp(14), dp(7));
        toggle.setBackground(roundedStroke(SURFACE, 999, BORDER));
        toggle.setClickable(true);
        toggle.setFocusable(true);
        toggle.setContentDescription("Show or hide connection details");
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(-2, -2);
        toggleParams.setMargins(dp(14), dp(2), dp(14), dp(4));
        toggle.setLayoutParams(toggleParams);
        this.stepLogToggle = toggle;
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.this.stepLogOpen = !MainActivity.this.stepLogOpen;
                MainActivity.this.refreshChat(false);
            }
        });
        root.addView(toggle);
        TextView stepLog = label(this.direct.stepLogText(), 11, MUTED, false);
        stepLog.setTypeface(Typeface.MONOSPACE);
        stepLog.setBackground(roundedStroke(SURFACE, 14, BORDER));
        stepLog.setPadding(dp(12), dp(9), dp(12), dp(9));
        stepLog.setLineSpacing(0.0f, 1.3f);
        LinearLayout.LayoutParams stepParams = new LinearLayout.LayoutParams(-1, -2);
        stepParams.setMargins(dp(14), 0, dp(14), dp(6));
        stepLog.setLayoutParams(stepParams);
        this.stepLogView = stepLog;
        root.addView(stepLog);

        EditText search = new EditText(this);
        search.setHint("Search chats");
        search.setText(this.conversationSearch);
        search.setSelection(search.getText().length());
        search.setTextColor(TEXT);
        search.setHintTextColor(MUTED);
        search.setBackground(roundedStroke(SURFACE2, 999, BORDER));
        search.setSingleLine(true);
        search.setTextSize(15.0f);
        search.setPadding(dp(16), dp(11), dp(16), dp(11));
        search.setContentDescription("Search channels and direct messages");
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(-1, -2);
        searchParams.setMargins(dp(14), dp(4), dp(14), dp(8));
        search.setLayoutParams(searchParams);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                MainActivity.this.conversationSearch = s.toString();
                MainActivity.this.conversationSignature = "";
                MainActivity.this.refreshConversationList();
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        root.addView(search);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(1);
        list.setPadding(dp(12), dp(2), dp(12), dp(14));
        this.conversationListLayout = list;
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        setShellContent(root, "chat");
        refreshChat(false);
    }

    private Engine.Msg lastMessageFor(String conversation) {
        Engine.Msg last = null;
        for (Engine.Msg msg : this.direct.messagesForConversation(conversation)) {
            if (last == null || msg.ts >= last.ts) last = msg;
        }
        for (Engine.Msg msg : this.switcher.queuedMessages(conversation)) {
            if (last == null || msg.ts >= last.ts) last = msg;
        }
        return last;
    }

    private void addConversationRow(String avatar, String title,
                                    final String conversation, String fallback,
                                    String searchExtra) {
        Engine.Msg last = lastMessageFor(conversation);
        String previewText = last == null ? ""
                : Logic.expandEmojiShortcodes(
                        Logic.isEmergencyConversation(conversation)
                        ? Logic.emergencyDisplayText(last.text)
                        : last.text);
        String preview = last == null ? fallback
                : Logic.conversationPreview(last.fromName, previewText,
                        last.outgoing, fallback);
        if (!Logic.matchesSearch(this.conversationSearch, title, preview, searchExtra)) {
            return;
        }
        int unread = this.direct.unreadCount(conversation);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(0);
        row.setGravity(16);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        row.setBackground(roundedStroke(SURFACE, 18, BORDER));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(title + ". " + preview
                + (unread > 0 ? ". " + unread + " unread." : ""));
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(-1, -2);
        rowParams.bottomMargin = dp(8);
        row.setLayoutParams(rowParams);
        TextView avatarView = label(avatar, 15, ACCENT_DARK, true);
        avatarView.setGravity(17);
        avatarView.setBackground(rounded(ACCENT, 999));
        LinearLayout.LayoutParams avatarParams = new LinearLayout.LayoutParams(dp(46), dp(46));
        avatarParams.rightMargin = dp(12);
        avatarView.setLayoutParams(avatarParams);
        row.addView(avatarView);
        LinearLayout middle = new LinearLayout(this);
        middle.setOrientation(1);
        TextView titleView = label(title, 16, TEXT, unread > 0);
        titleView.setSingleLine(true);
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        middle.addView(titleView);
        TextView previewView = label(preview, 13, unread > 0 ? TEXT : MUTED, false);
        previewView.setSingleLine(true);
        previewView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        previewView.setPadding(0, dp(3), 0, 0);
        middle.addView(previewView);
        row.addView(middle, new LinearLayout.LayoutParams(0, -2, 1.0f));
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(1);
        right.setGravity(5);
        String time = last == null ? "" : Logic.listTimeLabel((long) last.ts,
                System.currentTimeMillis() / 1000L, java.util.TimeZone.getDefault());
        TextView timeView = label(time, 12, unread > 0 ? ACCENT : MUTED, unread > 0);
        timeView.setGravity(5);
        right.addView(timeView);
        TextView dot = label(unread > 0 ? "● " + unread : "", 13, ACCENT, true);
        dot.setGravity(5);
        dot.setPadding(0, dp(5), 0, 0);
        right.addView(dot);
        row.addView(right);
        row.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.this.openConversation(conversation);
            }
        });
        this.conversationListLayout.addView(row);
    }

    private void refreshConversationList() {
        if (this.conversationListLayout == null) return;
        List<Engine.ChannelInfo> channels = this.direct.channels();
        List<Engine.Person> people = this.direct.people();
        StringBuilder signature = new StringBuilder();
        signature.append(this.conversationSearch).append('|')
                .append(this.direct.connected).append('|')
                .append(this.switcher.activeLabel()).append('|')
                .append(this.direct.myNodeName).append('|')
                .append(System.currentTimeMillis() / 60000L);
        for (Engine.ChannelInfo channel : channels) {
            String conv = Logic.channelConversation(channel.index);
            Engine.Msg last = lastMessageFor(conv);
            signature.append('|').append(conv).append(':').append(channel.name)
                    .append(':').append(channel.primary).append(':')
                    .append(this.direct.unreadCount(conv)).append(':')
                    .append(last == null ? "" : last.id + last.ts + last.text);
        }
        for (LockedBook.Group locked
                : LockedStore.get(this).book().groups.values()) {
            signature.append("|locked:").append(locked.tagHex)
                    .append(':').append(locked.messages.size());
        }
        Engine.Msg lastEmergency =
                lastMessageFor(Logic.EMERGENCY_CONVERSATION);
        signature.append("|emergency:")
                .append(this.direct.unreadCount(
                        Logic.EMERGENCY_CONVERSATION)).append(':')
                .append(lastEmergency == null ? ""
                        : lastEmergency.id + lastEmergency.ts
                                + lastEmergency.text);
        for (Engine.Person person : people) {
            Engine.Msg last = lastMessageFor(person.conversation);
            signature.append('|').append(person.conversation).append(':')
                    .append(person.name).append(':').append(person.favorite)
                    .append(':').append(this.direct.unreadCount(person.conversation))
                    .append(':').append(last == null ? "" : last.id + last.ts + last.text);
        }
        if (signature.toString().equals(this.conversationSignature)) return;
        this.conversationSignature = signature.toString();
        this.conversationListLayout.removeAllViews();

        // Gateway row: which gateway/node this phone is talking
        // through, like the integration's gateway header.
        String gatewayName = this.direct.myNodeName == null
                || this.direct.myNodeName.isEmpty()
                ? (this.direct.myNodeNum() != 0
                        ? "Meshtastic " + Proto.nodeIdHex(this.direct.myNodeNum()).substring(5)
                        : "Meshtastic gateway")
                : this.direct.myNodeName;
        LinearLayout gateway = new LinearLayout(this);
        gateway.setOrientation(0);
        gateway.setGravity(16);
        gateway.setPadding(dp(14), dp(12), dp(14), dp(12));
        gateway.setBackground(roundedStroke(SURFACE2, 18, BORDER));
        gateway.setClickable(true);
        gateway.setFocusable(true);
        gateway.setContentDescription("Gateway " + gatewayName + ", "
                + this.switcher.activeLabel() + ". Tap for device and connection.");
        LinearLayout.LayoutParams gatewayParams = new LinearLayout.LayoutParams(-1, -2);
        gatewayParams.bottomMargin = dp(14);
        gateway.setLayoutParams(gatewayParams);
        TextView gatewayAvatar = label("📡", 18, TEXT, false);
        gatewayAvatar.setGravity(17);
        gatewayAvatar.setBackground(rounded(SURFACE, 999));
        LinearLayout.LayoutParams gaParams = new LinearLayout.LayoutParams(dp(46), dp(46));
        gaParams.rightMargin = dp(12);
        gatewayAvatar.setLayoutParams(gaParams);
        gateway.addView(gatewayAvatar);
        LinearLayout gatewayMiddle = new LinearLayout(this);
        gatewayMiddle.setOrientation(1);
        gatewayMiddle.addView(label(gatewayName, 16, TEXT, true));
        TextView gatewaySub = label(this.switcher.activeReady()
                ? "Gateway · " + this.switcher.activeLabel()
                        + " · automatic TCP proxy"
                : "Gateway · not connected · looking for Home Assistant TCP proxy",
                13, MUTED, false);
        gatewaySub.setPadding(0, dp(3), 0, 0);
        gatewayMiddle.addView(gatewaySub);
        this.gatewayRowView = gatewaySub;
        gateway.addView(gatewayMiddle, new LinearLayout.LayoutParams(0, -2, 1.0f));
        gateway.addView(label(this.switcher.activeReady() ? "●" : "○", 18,
                this.switcher.activeReady() ? ACCENT : MUTED, true));
        gateway.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.this.showDevice();
            }
        });
        this.conversationListLayout.addView(gateway);

        // Emergency block: its own block, plain public-channel
        // EMERGENCY: messages only, never duplicated in Public.
        this.conversationListLayout.addView(sectionTitle("Emergency"));
        addConversationRow("⚠", "Emergency",
                Logic.EMERGENCY_CONVERSATION,
                "Emergency warnings — no messages yet",
                "emergency warnings verified unverified");

        int beforeChannels = this.conversationListLayout.getChildCount();
        this.conversationListLayout.addView(sectionTitle("Channels"));
        if (channels.isEmpty()) {
            String group = Logic.channelConversation(this.direct.effectiveChannel());
            addConversationRow("#", "Everyone", group,
                    "Group channel — no messages yet", "channel everyone");
        } else {
            for (Engine.ChannelInfo channel : channels) {
                String conv = Logic.channelConversation(channel.index);
                String title = channel.primary ? "Everyone" : channelLabel(channel.index);
                if (channel.primary && !channel.name.isEmpty()) {
                    title += " (" + channel.name + ")";
                }
                addConversationRow("#", title, conv,
                        channelLabel(channel.index) + " — no messages yet",
                        "channel " + channel.name);
            }
        }
        if (this.conversationListLayout.getChildCount() == beforeChannels + 1) {
            TextView none = label("No channels match your search.", 13, MUTED, false);
            none.setPadding(dp(6), dp(8), dp(6), dp(8));
            this.conversationListLayout.addView(none);
        }

        int beforeDms = this.conversationListLayout.getChildCount();
        this.conversationListLayout.addView(sectionTitle("Direct messages"));
        for (Engine.Person person : people) {
            addConversationRow(initials(person.name),
                    person.name + (person.favorite ? " ★" : ""),
                    person.conversation,
                    "Separate chat with " + person.name + " only",
                    person.userId + " " + person.shortName);
        }
        if (people.isEmpty()) {
            TextView none = label(this.direct.connected
                    ? "No other nodes known yet — direct messages appear here as the radio learns nodes."
                    : "No people yet — they appear here once connected and the radio knows their nodes.",
                    13, MUTED, false);
            none.setPadding(dp(6), dp(8), dp(6), dp(8));
            this.conversationListLayout.addView(none);
        } else if (this.conversationListLayout.getChildCount() == beforeDms + 1) {
            TextView none = label("No direct messages match your search.", 13, MUTED, false);
            none.setPadding(dp(6), dp(8), dp(6), dp(8));
            this.conversationListLayout.addView(none);
        }

        // Locked group blocks: only this person's own groups.
        LockedBook lockedBook = LockedStore.get(this).book();
        if (!lockedBook.groups.isEmpty()) {
            this.conversationListLayout.addView(sectionTitle("Locked groups"));
            for (final LockedBook.Group locked : lockedBook.groups.values()) {
                if (!Logic.matchesSearch(this.conversationSearch,
                        locked.name, "", "locked")) {
                    continue;
                }
                String preview = locked.messages.isEmpty()
                        ? "Locked group — no messages yet"
                        : Logic.expandEmojiShortcodes(
                                locked.messages.get(
                                locked.messages.size() - 1).text);
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(0);
                row.setGravity(16);
                row.setPadding(dp(12), dp(11), dp(12), dp(11));
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        MainActivity.this.selectedLockedTag = locked.tagHex;
                        MainActivity.this.showLockedGroups();
                    }
                });
                row.setBackground(roundedStroke(SURFACE, 18, BORDER));
                row.setClickable(true);
                row.setFocusable(true);
                row.setContentDescription("Locked group " + locked.name);
                LinearLayout.LayoutParams rowParams =
                        new LinearLayout.LayoutParams(-1, -2);
                rowParams.bottomMargin = dp(8);
                row.setLayoutParams(rowParams);
                TextView avatar = label("🔒", 15, TEXT, true);
                avatar.setGravity(17);
                avatar.setBackground(rounded(SURFACE2, 999));
                LinearLayout.LayoutParams ap =
                        new LinearLayout.LayoutParams(dp(46), dp(46));
                ap.rightMargin = dp(12);
                avatar.setLayoutParams(ap);
                row.addView(avatar);
                LinearLayout middle = new LinearLayout(this);
                middle.setOrientation(1);
                middle.addView(label(locked.name, 16, TEXT, false));
                TextView previewView = label(preview, 13, MUTED, false);
                previewView.setSingleLine(true);
                previewView.setEllipsize(
                        android.text.TextUtils.TruncateAt.END);
                previewView.setPadding(0, dp(3), 0, 0);
                middle.addView(previewView);
                row.addView(middle,
                        new LinearLayout.LayoutParams(0, -2, 1.0f));
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        MainActivity.this.selectedLockedTag = locked.tagHex;
                        MainActivity.this.showLockedGroups();
                    }
                });
                this.conversationListLayout.addView(row);
            }
        }
    }

    private void showChatThread() {
        this.screen = "chat";
        this.markerTs = this.direct.lastRead(selectedConversation());
        this.peopleSignature = "";
        LinearLayout linearLayoutRootLayout = rootLayout();
        linearLayoutRootLayout.addView(screenHeader(conversationLabel(selectedConversation()), this.switcher.activeLabel() + (this.engine.username().isEmpty() ? "" : " · messaging as " + this.engine.username())));
        Button backButton = plainButton("‹ Chats");
        backButton.setContentDescription("Back to conversation list");
        LinearLayout.LayoutParams backParams = new LinearLayout.LayoutParams(-2, -2);
        backParams.setMargins(dp(14), dp(2), dp(14), dp(4));
        backButton.setLayoutParams(backParams);
        backButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.this.chatThreadOpen = false;
                MainActivity.this.showChat();
            }
        });
        linearLayoutRootLayout.addView(backButton);
        if (Logic.isEmergencyConversation(selectedConversation())) {
            TextView emergencyNote = label("Plain emergency messages "
                    + "from the public channel show here, prefix "
                    + "removed. Anyone can type EMERGENCY:, so a "
                    + "warning shows Verified only when it carries "
                    + "the server's signature; the rest are "
                    + "Unverified. Sending here goes plain on the "
                    + "public channel and is unverified.",
                    13, AMBER, false);
            emergencyNote.setPadding(dp(16), dp(2), dp(16), dp(6));
            emergencyNote.setLineSpacing(0.0f, 1.3f);
            linearLayoutRootLayout.addView(emergencyNote);
        }
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(0);
        linearLayout.setGravity(16);
        linearLayout.setPadding(dp(16), dp(2), dp(16), dp(4));
        String str = this.direct.status;
        int i = MUTED;
        TextView textViewLabel = label(str, 12, i, false);
        textViewLabel.setLineSpacing(0.0f, 1.25f);
        this.statusView = textViewLabel;
        linearLayout.addView(textViewLabel, new LinearLayout.LayoutParams(0, -2, 1.0f));
        Button buttonPlainButton = plainButton("⏹ Stop");
        this.stopButton = buttonPlainButton;
        buttonPlainButton.setContentDescription("Stop reading out loud");
        this.stopButton.setVisibility(this.engine.isSpeaking() ? 0 : 8);
        this.stopButton.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.24
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$showChat$24(view);
            }
        });
        linearLayout.addView(this.stopButton);
        linearLayoutRootLayout.addView(linearLayout);
        // v1.23: step log collapsed behind a slim toggle so the
        // chat owns the screen; one tap shows the exact steps.
        TextView toggle = label("", 12, MUTED, true);
        toggle.setPadding(dp(14), dp(7), dp(14), dp(7));
        toggle.setBackground(roundedStroke(SURFACE, 999, BORDER));
        toggle.setClickable(true);
        toggle.setFocusable(true);
        toggle.setContentDescription("Show or hide connection details");
        LinearLayout.LayoutParams toggleParams = new LinearLayout.LayoutParams(-2, -2);
        toggleParams.setMargins(dp(14), dp(2), dp(14), dp(4));
        toggle.setLayoutParams(toggleParams);
        this.stepLogToggle = toggle;
        toggle.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                MainActivity.this.stepLogOpen = !MainActivity.this.stepLogOpen;
                MainActivity.this.refreshChat(false);
            }
        });
        linearLayoutRootLayout.addView(toggle);
        TextView stepLog = label(this.direct.stepLogText(), 11, MUTED, false);
        stepLog.setTypeface(Typeface.MONOSPACE);
        stepLog.setBackground(roundedStroke(SURFACE, 14, BORDER));
        stepLog.setPadding(dp(12), dp(9), dp(12), dp(9));
        stepLog.setLineSpacing(0.0f, 1.3f);
        LinearLayout.LayoutParams stepParams = new LinearLayout.LayoutParams(-1, -2);
        stepParams.setMargins(dp(14), 0, dp(14), dp(6));
        stepLog.setLayoutParams(stepParams);
        this.stepLogView = stepLog;
        linearLayoutRootLayout.addView(stepLog);
        // Separate chats live in the conversation list now
        // (integration way); no chips row inside a thread.
        this.peopleLayout = null;
        ListView listView = new ListView(this);
        this.listView = listView;
        listView.setDivider(null);
        ListView listView2 = this.listView;
        int i2 = BG;
        listView2.setBackgroundColor(i2);
        this.listView.setPadding(dp(10), dp(4), dp(10), dp(4));
        this.listView.setTranscriptMode(1);
        ChatAdapter chatAdapter = new ChatAdapter();
        this.adapter = chatAdapter;
        this.listView.setAdapter((ListAdapter) chatAdapter);
        linearLayoutRootLayout.addView(this.listView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        LinearLayout linearLayout2 = new LinearLayout(this);
        linearLayout2.setOrientation(0);
        linearLayout2.setGravity(80);
        linearLayout2.setPadding(dp(10), dp(8), dp(10), dp(10));
        linearLayout2.setBackgroundColor(SURFACE);
        linearLayout2.setPadding(dp(12), dp(8), dp(12), dp(10));
        LinearLayout linearLayout3 = new LinearLayout(this);
        linearLayout3.setOrientation(1);
        EditText editText = new EditText(this);
        this.composer = editText;
        editText.setHint("Type a message");
        this.composer.setTextColor(TEXT);
        this.composer.setHintTextColor(i);
        this.composer.setBackground(roundedStroke(i2, 24, BORDER));
        this.composer.setTextSize(16.0f);
        this.composer.setPadding(dp(16), dp(12), dp(16), dp(12));
        this.composer.setMaxLines(4);
        if (!this.restoredDraft.isEmpty()) {
            this.composer.setText(this.restoredDraft);
            this.composer.setSelection(this.restoredDraft.length());
            this.restoredDraft = "";
        }
        linearLayout3.addView(this.composer);
        TextView textViewLabel2 = label("", 11, i, false);
        this.counter = textViewLabel2;
        textViewLabel2.setPadding(dp(4), dp(3), 0, 0);
        linearLayout3.addView(this.counter);
        Button locationButton = plainButton("📍");
        locationButton.setContentDescription(
                "Attach my location to this message");
        locationButton.setTextSize(18.0f);
        locationButton.setMinHeight(dp(52));
        locationButton.setMinWidth(dp(52));
        LinearLayout.LayoutParams locationParams =
                new LinearLayout.LayoutParams(-2, -2);
        locationParams.rightMargin = dp(8);
        locationButton.setLayoutParams(locationParams);
        locationButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.attachLocationTapped(
                        MainActivity.this.composer,
                        MainActivity.this.plainComposerTextLimit());
            }
        });
        linearLayout2.addView(locationButton);
        linearLayout2.addView(linearLayout3, new LinearLayout.LayoutParams(0, -2, 1.0f));
        Button buttonPrimaryButton = primaryButton("\u2191");
        buttonPrimaryButton.setContentDescription("Send message");
        buttonPrimaryButton.setTextSize(20.0f);
        buttonPrimaryButton.setBackground(rounded(ACCENT, 999));
        this.sendButton = buttonPrimaryButton;
        buttonPrimaryButton.setMinHeight(dp(52));
        buttonPrimaryButton.setMinWidth(dp(52));
        LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(-2, -2);
        layoutParams.leftMargin = dp(8);
        this.sendButton.setLayoutParams(layoutParams);
        this.sendButton.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.25
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                try {
                    MainActivity.this.lambda$showChat$25(view);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        });
        linearLayout2.addView(this.sendButton);
        linearLayoutRootLayout.addView(emojiRow(this.composer,
                new java.util.function.IntSupplier() {
                    @Override public int getAsInt() {
                        return MainActivity.this
                                .plainComposerTextLimit();
                    }
                }));
        linearLayoutRootLayout.addView(linearLayout2);
        this.composer.addTextChangedListener(new TextWatcher() { // from class: com.meshmessenger.app.MainActivity.26
            @Override // android.text.TextWatcher
            public void beforeTextChanged(CharSequence charSequence, int i3, int i4, int i5) {
            }

            @Override // android.text.TextWatcher
            public void onTextChanged(CharSequence charSequence, int i3, int i4, int i5) {
                MainActivity.this.updateCounter();
            }

            @Override // android.text.TextWatcher
            public void afterTextChanged(Editable editable) {
            }
        });
        setShellContent(linearLayoutRootLayout, "chat");
        updateCounter();
        refreshChat(false);
        this.listView.post(new Runnable() { // from class: com.meshmessenger.app.MainActivity.27
            @Override // java.lang.Runnable
            public final void run() {
                MainActivity.this.lambda$showChat$26();
            }
        });
    }

    public void lambda$showChat$24(View view) {
        this.engine.stopSpeaking();
    }

    public void lambda$showChat$25(View view) throws JSONException {
        // Wire form is the shortcode (:smile:); typed emoji are
        // converted here and the cap is checked on the wire form.
        String strTrim = Logic.encodeEmojiShortcodes(
                this.composer.getText().toString().trim());
        if (strTrim.isEmpty()) {
            return;
        }
        if (byteCount(strTrim) > maxBytes()) {
            Toast.makeText(this, "Too long. Radio messages are " + maxBytes() + " bytes max, name included.", 1).show();
            return;
        }
        // Only emergencies may send multiple times.
        String repeatKey = selectedConversation() + "|" + strTrim;
        long nowMs = System.currentTimeMillis();
        if (!composerIsEmergency(strTrim)
                && repeatKey.equals(this.lastPlainSentKey)
                && nowMs - this.lastPlainSentAt < Logic.REPEAT_BLOCK_MS) {
            Toast.makeText(this, "Already sent that exact message. "
                    + "Only emergencies can repeat.", 1).show();
            return;
        }
        this.lastPlainSentKey = repeatKey;
        this.lastPlainSentAt = nowMs;
        this.composer.setText("");
        if (!this.switcher.send(strTrim)) {
            Toast.makeText(this, "Waiting for a connection — your message will send once connected.", 1).show();
        }
        refreshChat(true);
    }

    public void lambda$showChat$26() {
        this.listView.setSelection(this.adapter.getCount() - 1);
    }

    private int maxBytes() {
        return Direct.MAX_BYTES;
    }

    private boolean composerIsEmergency(String str) {
        String selected = selectedConversation();
        if (Logic.isEmergencyConversation(selected)) {
            return true;
        }
        return Logic.isChannelConversation(selected)
                && this.direct.isPublicChannel(Logic.conversationChannel(
                        selected, this.direct.effectiveChannel()))
                && Logic.isEmergencyText(str == null ? "" : str.trim());
    }

    // Longest composer text that still fits, location included:
    // plain messages carry the username stamp, emergency ones
    // carry "EMERGENCY: Name: " instead.
    private int plainComposerTextLimit() {
        String name = this.engine.prefixForCounter();
        if (Logic.isEmergencyConversation(selectedConversation())) {
            return maxBytes() - Logic.utf8Bytes(
                    Logic.emergencyWireText(name, ""));
        }
        return maxBytes() - (name.isEmpty() ? 0
                : Logic.utf8Bytes(name + ": "));
    }

    private int byteCount(String str) {
        String strTrim = str.trim();
        if (composerIsEmergency(strTrim)) {
            return Logic.utf8Bytes(Logic.emergencyWireText(
                    this.engine.prefixForCounter(), strTrim));
        }
        String strPrefixForCounter = this.engine.prefixForCounter();
        if (!strPrefixForCounter.isEmpty()) {
            strTrim = strPrefixForCounter + ": " + strTrim;
        }
        return Engine.utf8Bytes(strTrim);
    }

    public void updateCounter() {
        EditText editText;
        if (this.counter == null || (editText = this.composer) == null) {
            return;
        }
        int iByteCount = byteCount(editText.getText().toString());
        String strPrefixForCounter = this.engine.prefixForCounter();
        this.counter.setText(iByteCount + " / " + maxBytes() + " bytes"
                + (composerIsEmergency(editText.getText().toString())
                        ? " (sent plain as \"EMERGENCY: "
                                + (strPrefixForCounter.isEmpty() ? ""
                                        : strPrefixForCounter + ": ")
                                + "…\", unverified)"
                        : strPrefixForCounter.isEmpty() ? ""
                        : " (sent as \"" + strPrefixForCounter + ": …\")"));
        this.counter.setTextColor(iByteCount > maxBytes() ? DANGER : MUTED);
        Button button = this.sendButton;
        if (button != null) {
            button.setEnabled(iByteCount <= maxBytes());
        }
    }

    private String statusLineText() {
        StringBuilder sb = new StringBuilder();
        if (this.switcher.activeReady()) {
            // Connected: one quiet line; details live in the log.
            sb.append(conversationLabel(selectedConversation()));
            int queued = this.switcher.queuedCount();
            if (queued > 0) {
                sb.append("  ·  ").append(queued)
                        .append(queued == 1 ? " waiting to send" : " waiting to send");
            }
            return sb.toString();
        }
        sb.append(this.direct.status);
        if (!this.switcher.activeReady()) {
            long j = this.direct.lastConnectedAtMs;
            if (j > 0) {
                sb.append("  ·  Last connected ").append(new SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(new Date(j)));
            }
        }
        int iQueuedCount = this.switcher.queuedCount();
        if (iQueuedCount > 0) {
            sb.append("  ·  ").append(iQueuedCount).append(iQueuedCount == 1 ? " message waiting to send" : " messages waiting to send");
        }
        if (!this.switcher.switchStatus.isEmpty()) {
            sb.append("\n").append(this.switcher.switchStatus);
        }
        if (!this.switcher.activeReady()) {
            sb.append("\n").append(connectionModeText());
        }
        return sb.toString();
    }

    private void refreshChat(boolean z) {
        ListView listView;
        updatePill();
        if (!this.chatThreadOpen) {
            if (this.stopButton != null) {
                this.stopButton.setVisibility(this.engine.isSpeaking() ? 0 : 8);
            }
            if (this.statusView != null) {
                this.statusView.setText(statusLineText());
            }
            if (this.stepLogView != null) {
                String log = this.direct.stepLogText();
                this.stepLogView.setText(log);
                this.stepLogView.setVisibility(!log.isEmpty() && this.stepLogOpen ? 0 : 8);
                if (this.stepLogToggle != null) {
                    this.stepLogToggle.setVisibility(log.isEmpty() ? 8 : 0);
                    this.stepLogToggle.setText(this.stepLogOpen
                            ? "Connection details  \u25BE" : "Connection details  \u25B8");
                }
            }
            refreshConversationList();
            return;
        }
        refreshPeoplePicker();
        if (this.composer != null) {
            String selected = selectedConversation();
            this.composer.setHint(Logic.isEmergencyConversation(selected)
                    ? "Type an emergency message (plain, unverified)"
                    : Logic.isNodeConversation(selected)
                    ? "Message " + conversationLabel(selected) + " only"
                    : "Type a message to " + conversationLabel(selected));
        }
        Button button = this.stopButton;
        if (button != null) {
            button.setVisibility(this.engine.isSpeaking() ? 0 : 8);
        }
        if (this.statusView != null) {
            this.statusView.setText(statusLineText());
        }
        if (this.stepLogView != null) {
            String log = this.direct.stepLogText();
            this.stepLogView.setText(log);
            this.stepLogView.setVisibility(!log.isEmpty() && this.stepLogOpen ? 0 : 8);
            if (this.stepLogToggle != null) {
                this.stepLogToggle.setVisibility(log.isEmpty() ? 8 : 0);
                this.stepLogToggle.setText(this.stepLogOpen
                        ? "Connection details  \u25BE" : "Connection details  \u25B8");
            }
        }
        ChatAdapter chatAdapter = this.adapter;
        if (chatAdapter != null) {
            int i = this.shownCount;
            chatAdapter.reload();
            int count = this.adapter.getCount();
            this.shownCount = count;
            if (z && count > i && (listView = this.listView) != null) {
                listView.post(new Runnable() { // from class: com.meshmessenger.app.MainActivity.28
                    @Override // java.lang.Runnable
                    public final void run() {
                        MainActivity.this.lambda$refreshChat$27();
                    }
                });
            }
        }
        updateCounter();
        if (this.engine.appForeground && this.chatThreadOpen) {
            this.direct.markRead(selectedConversation());
        }
    }

    public void lambda$refreshChat$27() {
        this.listView.setSelection(this.adapter.getCount() - 1);
    }

    private String channelLabel(int i) {
        for (Engine.ChannelInfo channelInfo : this.direct.channels()) {
            if (channelInfo.index == i) {
                return Logic.channelLabel(i) + (channelInfo.name.isEmpty() ? "" : " (" + channelInfo.name + ")");
            }
        }
        return Logic.channelLabel(i);
    }

    public static String initials(String str) {
        if (str == null || str.trim().isEmpty()) {
            return "?";
        }
        String[] strArrSplit = str.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String str2 : strArrSplit) {
            if (!str2.isEmpty() && sb.length() < 2) {
                sb.append(Character.toUpperCase(str2.charAt(0)));
            }
        }
        return sb.length() == 0 ? "?" : sb.toString();
    }

    class ChatAdapter extends BaseAdapter {
        private List<Object> rows;

        private ChatAdapter() {
            this.rows = new ArrayList();
        }

        void reload() {
            String conversation = MainActivity.this.selectedConversation();
            List<Engine.Msg> listMessagesForChannel = MainActivity.this.direct.messagesForConversation(conversation);
            ArrayList arrayList = new ArrayList();
            double d = MainActivity.this.markerTs;
            boolean z = false;
            for (Engine.Msg msg : listMessagesForChannel) {
                if (!z && !msg.outgoing && msg.ts > d && d > 0.0d) {
                    arrayList.add("unread");
                    z = true;
                }
                arrayList.add(msg);
            }
            Iterator<Engine.Msg> it = MainActivity.this.switcher.queuedMessages(conversation).iterator();
            while (it.hasNext()) {
                arrayList.add(it.next());
            }
            if (arrayList.isEmpty()) {
                arrayList.add("empty");
            }
            this.rows = arrayList;
            notifyDataSetChanged();
        }

        @Override // android.widget.Adapter
        public int getCount() {
            return this.rows.size();
        }

        @Override // android.widget.Adapter
        public Object getItem(int i) {
            return this.rows.get(i);
        }

        @Override // android.widget.Adapter
        public long getItemId(int i) {
            return i;
        }

        /* JADX WARN: Failed to restore switch over string. Please report as a decompilation issue */
        @Override // android.widget.Adapter
        public View getView(int i, View view, ViewGroup viewGroup) {
            String str;
            String str2;
            String str3;
            Object obj = this.rows.get(i);
            char c = 1;
            if (obj instanceof String && "empty".equals(obj)) {
                TextView empty = MainActivity.this.label(
                        Logic.isEmergencyConversation(
                                MainActivity.this.selectedConversation())
                                ? "No emergency messages yet.\nPlain "
                                        + "EMERGENCY: messages from the "
                                        + "public channel will show here, "
                                        + "unverified."
                                : "No messages here yet.\nSay hello \u2014 it goes out over the radio.",
                        14, MainActivity.MUTED, false);
                empty.setGravity(17);
                empty.setLineSpacing(0.0f, 1.4f);
                empty.setPadding(MainActivity.this.dp(24), MainActivity.this.dp(48),
                        MainActivity.this.dp(24), MainActivity.this.dp(24));
                return empty;
            }
            if (obj instanceof String) {
                TextView textViewLabel = MainActivity.this.label("— New messages —", 12, MainActivity.ACCENT, true);
                textViewLabel.setGravity(17);
                textViewLabel.setPadding(0, MainActivity.this.dp(8), 0, MainActivity.this.dp(8));
                return textViewLabel;
            }
            final Engine.Msg msg = (Engine.Msg) obj;
            LinearLayout linearLayout = new LinearLayout(MainActivity.this);
            linearLayout.setOrientation(1);
            linearLayout.setGravity(msg.outgoing ? 8388613 : 8388611);
            linearLayout.setPadding(MainActivity.this.dp(6), MainActivity.this.dp(4), MainActivity.this.dp(6), MainActivity.this.dp(4));
            if (msg.outgoing) {
                str = msg.sentBy.isEmpty() ? "You" : msg.sentBy;
            } else {
                str = msg.fromName.isEmpty() ? "Radio" : msg.fromName;
            }
            String str4 = new SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(new Date((long) (msg.ts * 1000.0d)));
            LinearLayout linearLayout2 = new LinearLayout(MainActivity.this);
            linearLayout2.setOrientation(0);
            linearLayout2.setGravity(16);
            if (!msg.outgoing) {
                TextView textViewLabel2 = MainActivity.this.label(MainActivity.initials(str), 13, MainActivity.ACCENT_DARK, true);
                textViewLabel2.setGravity(17);
                GradientDrawable gradientDrawable = new GradientDrawable();
                gradientDrawable.setShape(1);
                gradientDrawable.setColor(MainActivity.ACCENT);
                textViewLabel2.setBackground(gradientDrawable);
                LinearLayout.LayoutParams layoutParams = new LinearLayout.LayoutParams(MainActivity.this.dp(34), MainActivity.this.dp(34));
                layoutParams.rightMargin = MainActivity.this.dp(8);
                textViewLabel2.setLayoutParams(layoutParams);
                textViewLabel2.setContentDescription("Sender " + str);
                linearLayout2.addView(textViewLabel2);
            }
            boolean emergencyMsg = Logic.isEmergencyConversation(
                    MainActivity.this.selectedConversation());
            boolean emergencyVerified = msg.verified || (emergencyMsg
                    && Logic.isEmergencyText(msg.text)
                    && Mlg1.verifyEmergency(
                            msg.text.substring(
                                    Logic.EMERGENCY_PREFIX.length()),
                            LockedStore.get(MainActivity.this)
                                    .book().serverPublicKey));
            TextView meta = MainActivity.this.label(str + "  ·  " + str4
                    + (emergencyMsg ? "  ·  " + Logic
                            .emergencyVerifiedLabel(emergencyVerified)
                            : ""),
                    11, emergencyMsg && !emergencyVerified
                            ? MainActivity.AMBER : MainActivity.MUTED,
                    emergencyMsg);
            meta.setPadding(MainActivity.this.dp(4), 0, MainActivity.this.dp(4), MainActivity.this.dp(3));
            linearLayout2.addView(meta);
            linearLayout.addView(linearLayout2);
            TextView textViewLabel3 = MainActivity.this.label(
                    Logic.expandEmojiShortcodes(emergencyMsg
                            ? Logic.emergencyDisplayText(msg.text)
                            : msg.text), 16, MainActivity.TEXT, false);
            textViewLabel3.setBackground(MainActivity.this.bubbleBg(msg.outgoing));
            textViewLabel3.setPadding(MainActivity.this.dp(15), MainActivity.this.dp(10), MainActivity.this.dp(15), MainActivity.this.dp(10));
            textViewLabel3.setLineSpacing(0.0f, 1.15f);
            textViewLabel3.setMaxWidth((int) (MainActivity.this.getResources().getDisplayMetrics().widthPixels * 0.78d));
            linearLayout.addView(textViewLabel3);
            final double[] msgLocation = Logic.parseLocation(msg.text);
            if (msgLocation != null) {
                Button locationView = new Button(MainActivity.this);
                locationView.setText("📍 " + Logic.locationLabel(
                        msgLocation[0], msgLocation[1])
                        + " — open in maps");
                locationView.setAllCaps(false);
                locationView.setContentDescription("Location "
                        + Logic.locationLabel(msgLocation[0], msgLocation[1])
                        + ". Tap to open in maps");
                locationView.setTextColor(MainActivity.ACCENT);
                locationView.setTextSize(12.0f);
                locationView.setTypeface(Typeface.DEFAULT_BOLD);
                locationView.setBackground(MainActivity.this
                        .roundedStroke(MainActivity.SURFACE, 999,
                                MainActivity.BORDER));
                locationView.setPadding(MainActivity.this.dp(12),
                        MainActivity.this.dp(5), MainActivity.this.dp(12),
                        MainActivity.this.dp(5));
                locationView.setMinHeight(MainActivity.this.dp(36));
                LinearLayout.LayoutParams locParams =
                        new LinearLayout.LayoutParams(-2, -2);
                locParams.topMargin = MainActivity.this.dp(4);
                locationView.setLayoutParams(locParams);
                locationView.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view2) {
                        MainActivity.this.openLocationInMaps(
                                msgLocation[0], msgLocation[1]);
                    }
                });
                linearLayout.addView(locationView);
            }
            boolean zIsSpeaking = MainActivity.this.engine.isSpeaking(msg);
            Button button = new Button(MainActivity.this);
            button.setText(zIsSpeaking ? "\u23F9 Stop" : "\uD83D\uDD0A Hear it");
            button.setAllCaps(false);
            if (zIsSpeaking) {
                str2 = "Stop reading this message out loud";
            } else {
                str2 = "Read this message out loud";
            }
            button.setContentDescription(str2);
            button.setTextColor(zIsSpeaking ? Color.rgb(8, 26, 18) : MainActivity.ACCENT);
            button.setTextSize(12.0f);
            button.setTypeface(Typeface.DEFAULT_BOLD);
            button.setBackground(zIsSpeaking ? MainActivity.this.rounded(MainActivity.ACCENT, 999) : MainActivity.this.roundedStroke(MainActivity.SURFACE, 999, MainActivity.BORDER));
            button.setPadding(MainActivity.this.dp(12), MainActivity.this.dp(5), MainActivity.this.dp(12), MainActivity.this.dp(5));
            button.setMinHeight(MainActivity.this.dp(36));
            LinearLayout.LayoutParams layoutParams2 = new LinearLayout.LayoutParams(-2, -2);
            layoutParams2.topMargin = MainActivity.this.dp(4);
            button.setLayoutParams(layoutParams2);
            button.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.ChatAdapter.1
                @Override // android.view.View.OnClickListener
                public final void onClick(View view2) {
                    ChatAdapter.this.lambda$getView$0(msg, view2);
                }
            });
            linearLayout.addView(button);
            if (msg.outgoing) {
                String str5 = msg.status;
                if ("queued".equals(str5)) {
                    TextView textViewLabel4 = MainActivity.this.label("Waiting for a connection — will send once connected", 11, MainActivity.AMBER, false);
                    textViewLabel4.setPadding(MainActivity.this.dp(6), MainActivity.this.dp(2), MainActivity.this.dp(6), 0);
                    linearLayout.addView(textViewLabel4);
                    return linearLayout;
                }
                if ("unknown".equals(str5)) {
                    TextView textViewLabel5 = MainActivity.this.label("May already have sent — " + msg.error, 11, MainActivity.AMBER, false);
                    textViewLabel5.setPadding(MainActivity.this.dp(6), MainActivity.this.dp(2), MainActivity.this.dp(6), 0);
                    linearLayout.addView(textViewLabel5);
                    linearLayout.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.ChatAdapter.2
                        @Override // android.view.View.OnClickListener
                        public final void onClick(View view2) {
                            try {
                                ChatAdapter.this.lambda$getView$1(msg, view2);
                            } catch (Exception e) {
                            }
                        }
                    });
                    return linearLayout;
                }
                switch (str5.hashCode()) {
                    case -1281977283:
                        if (!str5.equals("failed")) {
                            c = 65535;
                            break;
                        } else {
                            c = 4;
                            break;
                        }
                    case -1040323317:
                        if (str5.equals("no_ack")) {
                            c = 3;
                            break;
                        }
                        break;
                    case -242327420:
                        if (str5.equals("delivered")) {
                            c = 2;
                            break;
                        }
                        break;
                    case 3526552:
                        str5.equals("sent");
                        break;
                    case 1979923290:
                        if (str5.equals("sending")) {
                            c = 0;
                            break;
                        }
                        break;
                }
                switch (c) {
                    case Speaker.STARTED /* 0 */:
                        str3 = "Sending…";
                        break;
                    case 1:
                        str3 = "Sent ✓";
                        break;
                    case Speaker.UNAVAILABLE /* 2 */:
                        str3 = "Heard back ✓✓";
                        break;
                    case 3:
                        str3 = "Sent, no answer back — may have arrived. Check before tapping to retry.";
                        break;
                    case 4:
                        str3 = "Failed — " + msg.error;
                        break;
                    default:
                        str3 = msg.status;
                        break;
                }
                TextView textViewLabel6 = MainActivity.this.label(str3, 11, "failed".equals(msg.status) ? MainActivity.DANGER : "no_ack".equals(msg.status) ? MainActivity.AMBER : MainActivity.MUTED, false);
                textViewLabel6.setPadding(MainActivity.this.dp(6), MainActivity.this.dp(2), MainActivity.this.dp(6), 0);
                linearLayout.addView(textViewLabel6);
                if ("failed".equals(msg.status) || "no_ack".equals(msg.status)) {
                    linearLayout.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.ChatAdapter.3
                        @Override // android.view.View.OnClickListener
                        public final void onClick(View view2) {
                            try {
                                ChatAdapter.this.lambda$getView$1(msg, view2);
                            } catch (Exception e) {
                                if (e instanceof InterruptedException) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                        }
                    });
                }
            }
            return linearLayout;
        }

        public void lambda$getView$0(Engine.Msg msg, View view) {
            if (MainActivity.this.engine.toggleSpeak(msg) == 2) {
                Toast.makeText(MainActivity.this, "Text-to-speech isn't available on this phone.", 1).show();
            }
        }

        public void lambda$getView$1(Engine.Msg msg, View view) throws JSONException, IOException {
            MainActivity.this.direct.retry(msg);
        }
    }

    private String speechRateLabel() {
        float fSpeechRate = this.engine.speechRate();
        return fSpeechRate < 0.9f ? "Slow" : fSpeechRate < 1.1f ? "Normal" : "Fast";
    }

    /* JADX INFO: Access modifiers changed from: private */

    // Node-network server login screen. Separate from the at-home
    // connection: that one is for multiple people at home sharing
    // that home's own Home Assistant. This one logs in to the Home
    // Assistant server on the node network, for locked groups, for
    // everybody who does not have their own Home Assistant. Nothing
    // here connects by itself; every step is a tap.

    private int lockedMessageCount() {
        int count = 0;
        LockedBook book = LockedStore.get(this).book();
        for (LockedBook.Group g : book.groups.values()) {
            count += g.messages.size();
        }
        return count + book.pending.size();
    }

    // Sends waiting locked uplinks if a mesh connection is already
    // up. Never connects anything by itself; waiting messages stay
    // waiting, plainly, until a connection exists.
    private void flushLockedPending() {
        LockedStore store = LockedStore.get(this);
        synchronized (store) {
            LockedBook book = store.book();
            if (!this.direct.latchedConnected()) {
                return;
            }
            if (!book.publicPendingFrames.isEmpty()) {
                java.util.List<String> frames =
                        new java.util.ArrayList<>(
                                book.publicPendingFrames);
                book.publicPendingFrames.clear();
                for (String frame : frames) {
                    this.direct.sendLockedEnvelope(
                            frame, book.publicTransportSlot);
                }
                store.save();
            }
            if (book.pending.isEmpty()) {
                return;
            }
            boolean changed = false;
            for (LockedBook.Pending pending
                    : new java.util.ArrayList<>(book.pending)) {
                if (this.direct.sendLockedEnvelope(
                        pending.envelope, pending.channelSlot)) {
                    book.markPendingSent(pending);
                    changed = true;
                }
            }
            if (changed) {
                store.save();
            }
        }
    }

    // ---- v1.26 location attach (explicit tap only) ----
    // Tapping attach puts compact coordinates into that composer;
    // the message sends only when the user then taps Send. No
    // permission, location off, no fix, or over the byte limit:
    // nothing is attached and nothing is sent, said plainly.
    private boolean hasLocationPermission() {
        return checkSelfPermission(
                "android.permission.ACCESS_FINE_LOCATION") == 0
                || checkSelfPermission(
                "android.permission.ACCESS_COARSE_LOCATION") == 0;
    }

    private boolean hasPreciseLocationPermission() {
        return checkSelfPermission(
                "android.permission.ACCESS_FINE_LOCATION") == 0;
    }

    private void attachLocationTapped(final EditText composer,
                                      final int maxTextBytes) {
        if (composer == null) {
            return;
        }
        // User chooses how exact it is before anything is fetched
        // or attached. Coarse choices are rounded before sending.
        new AlertDialog.Builder(this)
                .setTitle("Attach location")
                .setItems(new String[]{
                        "Exact location",
                        "Approximate (about 1 km)",
                        "Area only (about 11 km)"},
                        new android.content.DialogInterface
                                .OnClickListener() {
                            @Override public void onClick(
                                    android.content.DialogInterface d,
                                    int which) {
                                MainActivity.this
                                        .pendingLocationDecimals =
                                        which == 1
                                                ? Logic.LOCATION_APPROXIMATE
                                                : which == 2
                                                ? Logic.LOCATION_AREA
                                                : Logic.LOCATION_EXACT;
                                MainActivity.this
                                        .pendingLocationComposer = composer;
                                MainActivity.this.pendingLocationLimit =
                                        maxTextBytes;
                                String action = Logic
                                        .locationAttachAction(
                                                hasLocationPermission(),
                                                true);
                                if ("request-permission".equals(action)) {
                                    requestPermissions(new String[]{
                                            "android.permission.ACCESS_FINE_LOCATION",
                                            "android.permission.ACCESS_COARSE_LOCATION"},
                                            41);
                                    return;
                                }
                                fetchLocationForPending();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private interface LocationCallback {
        void onFix(Location location);
        void onFail(String message);
    }

    private void fetchLocationForPending() {
        final EditText composer = this.pendingLocationComposer;
        final int limit = this.pendingLocationLimit;
        if (composer == null) {
            return;
        }
        fetchLocation(new LocationCallback() {
            @Override public void onFix(Location location) {
                applyLocationFix(composer, limit, location);
            }
            @Override public void onFail(String message) {
                locationAttachFailed(message
                        + " Nothing was attached or sent.");
            }
        });
    }

    // One location fix, shared by attach and SOS: fresh
    // last-known, else one current-location request with a
    // plain timeout. Never invents a position.
    private void fetchLocation(final LocationCallback callback) {
        if (this.locationFetchRunning) {
            callback.onFail("Already getting your location.");
            return;
        }
        LocationManager manager = (LocationManager)
                getSystemService(Context.LOCATION_SERVICE);
        if (manager == null) {
            callback.onFail("This phone has no location service.");
            return;
        }
        boolean gpsOn = false;
        boolean networkOn = false;
        try {
            gpsOn = manager.isProviderEnabled(LocationManager.GPS_PROVIDER);
            networkOn = manager.isProviderEnabled(
                    LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {
        }
        if (!gpsOn && !networkOn) {
            callback.onFail("Location is turned off on this phone.");
            return;
        }
        // A fresh last-known fix is enough; an old one is not
        // passed off as where the user is now.
        Location last = null;
        try {
            for (String provider : new String[]{
                    LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                Location candidate = manager.getLastKnownLocation(provider);
                if (candidate != null && (last == null
                        || candidate.getTime() > last.getTime())) {
                    last = candidate;
                }
            }
        } catch (SecurityException ignored) {
        }
        if (last != null && System.currentTimeMillis() - last.getTime()
                <= 60000L && Logic.validPosition(
                        last.getLatitude(), last.getLongitude())) {
            callback.onFix(last);
            return;
        }
        this.locationFetchRunning = true;
        Toast.makeText(this, "Getting your location\u2026", 0).show();
        final Handler handler = new Handler(Looper.getMainLooper());
        if (Build.VERSION.SDK_INT >= 30) {
            final CancellationSignal cancel = new CancellationSignal();
            final boolean[] done = {false};
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!done[0]) {
                        done[0] = true;
                        cancel.cancel();
                        MainActivity.this.locationFetchRunning = false;
                        callback.onFail("No location fix. Try again "
                                + "where the phone can see the sky.");
                    }
                }
            }, 15000L);
            try {
                manager.getCurrentLocation(
                        gpsOn ? LocationManager.GPS_PROVIDER
                                : LocationManager.NETWORK_PROVIDER,
                        cancel,
                        new java.util.concurrent.Executor() {
                            @Override public void execute(Runnable command) {
                                handler.post(command);
                            }
                        },
                        new java.util.function.Consumer<Location>() {
                            @Override public void accept(Location location) {
                                if (done[0]) {
                                    return;
                                }
                                done[0] = true;
                                MainActivity.this.locationFetchRunning = false;
                                if (location == null
                                        || !Logic.validPosition(
                                                location.getLatitude(),
                                                location.getLongitude())) {
                                    callback.onFail("No location fix.");
                                } else {
                                    callback.onFix(location);
                                }
                            }
                        });
            } catch (SecurityException e) {
                done[0] = true;
                this.locationFetchRunning = false;
                callback.onFail("Location permission was not allowed.");
            }
            return;
        }
        // API 26-29: one single update, with the same plain timeout.
        final LocationListener[] listenerRef = new LocationListener[1];
        final boolean[] done = {false};
        LocationListener listener = new LocationListener() {
            @Override public void onLocationChanged(Location location) {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                MainActivity.this.locationFetchRunning = false;
                try {
                    ((LocationManager) MainActivity.this.getSystemService(
                            Context.LOCATION_SERVICE))
                            .removeUpdates(listenerRef[0]);
                } catch (Exception ignored) {
                }
                if (location == null || !Logic.validPosition(
                        location.getLatitude(),
                        location.getLongitude())) {
                    callback.onFail("No location fix.");
                } else {
                    callback.onFix(location);
                }
            }
            @Override public void onProviderDisabled(String provider) { }
            @Override public void onProviderEnabled(String provider) { }
            @Override public void onStatusChanged(String provider,
                                                  int status,
                                                  Bundle extras) { }
        };
        listenerRef[0] = listener;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!done[0]) {
                    done[0] = true;
                    MainActivity.this.locationFetchRunning = false;
                    try {
                        ((LocationManager) MainActivity.this
                                .getSystemService(
                                        Context.LOCATION_SERVICE))
                                .removeUpdates(listenerRef[0]);
                    } catch (Exception ignored) {
                    }
                    callback.onFail("No location fix. Try again "
                            + "where the phone can see the sky.");
                }
            }
        }, 15000L);
        try {
            manager.requestSingleUpdate(
                    gpsOn ? LocationManager.GPS_PROVIDER
                            : LocationManager.NETWORK_PROVIDER,
                    listener, Looper.getMainLooper());
        } catch (SecurityException e) {
            done[0] = true;
            this.locationFetchRunning = false;
            callback.onFail("Location permission was not allowed.");
        }
    }

    private void applyLocationFix(EditText composer, int limit,
                                  Location location) {
        this.pendingLocationComposer = null;
        if (location == null || !Logic.validPosition(
                location.getLatitude(), location.getLongitude())) {
            locationAttachFailed("No location fix, so no location was "
                    + "attached. Nothing was sent.");
            return;
        }
        String joined = Logic.appendLocationWithinLimit(
                composer.getText().toString(), location.getLatitude(),
                location.getLongitude(), limit,
                this.pendingLocationDecimals);
        if (joined == null) {
            Toast.makeText(this, "That message plus location is too long "
                    + "(max " + limit + " bytes), so location was not "
                    + "attached. Shorten the message and tap attach "
                    + "again. Nothing was sent.", 1).show();
            return;
        }
        composer.setText(joined);
        composer.setSelection(joined.length());
        Toast.makeText(this, (this.pendingLocationDecimals
                == Logic.LOCATION_AREA
                ? "Area location attached to your message."
                : this.pendingLocationDecimals
                == Logic.LOCATION_APPROXIMATE
                || !hasPreciseLocationPermission()
                ? "Approximate location attached to your message."
                : "Exact location attached to your message.")
                + " It sends only when you tap Send.", 1).show();
    }

    private void locationAttachFailed(String message) {
        this.pendingLocationComposer = null;
        Toast.makeText(this, message, 1).show();
    }

    // ---- SOS with a real location, or plainly without ----
    // Uses the own node's reported position when the radio has
    // one; otherwise asks exact/approximate/area and fetches a
    // phone fix. Never sends a made-up 0,0. Taps coalesce:
    // one SOS per minute from this phone.
    private void sosTapped(final LockedBook book,
                           final TextView status) {
        long nowMs = System.currentTimeMillis();
        if (!Logic.sosDue(this.lastSosSentAtMs, nowMs)) {
            long waitSec = (Logic.sosWaitMs(
                    this.lastSosSentAtMs, nowMs) + 999L) / 1000L;
            status.setText("SOS already sent. Wait " + waitSec
                    + "s before sending another \u2014 not sent again.");
            return;
        }
        if (this.sosFetchRunning) {
            status.setText("Already getting your location for "
                    + "the SOS \u2014 not sent twice.");
            return;
        }
        this.pendingSosStatus = status;
        final double[] self = selfNodePosition();
        new AlertDialog.Builder(this)
                .setTitle("Send SOS?")
                .setMessage("SOS goes plain on the emergency "
                        + "channel. It is not 911 and delivery is "
                        + "never guaranteed."
                        + (self != null
                                ? " Your node's position will be "
                                        + "included at the precision "
                                        + "you pick."
                                : " Your phone location will be "
                                        + "fetched at the precision "
                                        + "you pick."))
                .setItems(new String[]{
                        "Send SOS, exact location",
                        "Send SOS, approximate (about 1 km)",
                        "Send SOS, area only (about 11 km)",
                        "Send SOS without location"},
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int which) {
                        if (which == 3) {
                            sendSos(book, status, Double.NaN,
                                    Double.NaN, -1);
                            return;
                        }
                        MainActivity.this.pendingSosDecimals =
                                which == 1
                                        ? Logic.LOCATION_APPROXIMATE
                                        : which == 2
                                                ? Logic.LOCATION_AREA
                                                : Logic.LOCATION_EXACT;
                        if (self != null) {
                            sendSos(book, status, self[0], self[1],
                                    MainActivity.this
                                            .pendingSosDecimals);
                        } else if (!hasLocationPermission()) {
                            requestPermissions(new String[]{
                                    "android.permission.ACCESS_FINE_LOCATION",
                                    "android.permission.ACCESS_COARSE_LOCATION"},
                                    44);
                        } else {
                            fetchSosLocation();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private double[] selfNodePosition() {
        for (Engine.Person person : this.direct.mapNodes()) {
            if (person.isSelf && person.hasPosition
                    && Logic.validPosition(person.latitude,
                            person.longitude)) {
                return new double[]{person.latitude,
                        person.longitude};
            }
        }
        return null;
    }

    private void fetchSosLocation() {
        final TextView status = this.pendingSosStatus;
        this.sosFetchRunning = true;
        fetchLocation(new LocationCallback() {
            @Override public void onFix(Location location) {
                MainActivity.this.sosFetchRunning = false;
                LockedStore store = LockedStore.get(
                        MainActivity.this);
                sendSos(store.book(), status,
                        location.getLatitude(),
                        location.getLongitude(),
                        MainActivity.this.pendingSosDecimals);
            }
            @Override public void onFail(String message) {
                MainActivity.this.sosFetchRunning = false;
                offerSosWithoutLocation(message);
            }
        });
    }

    private void offerSosWithoutLocation(String reason) {
        final TextView status = this.pendingSosStatus;
        new AlertDialog.Builder(this)
                .setTitle("No location for SOS")
                .setMessage(reason + " No location will be made "
                        + "up. Send the SOS without location?")
                .setPositiveButton("Send without location",
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int w) {
                        LockedStore store = LockedStore.get(
                                MainActivity.this);
                        sendSos(store.book(), status, Double.NaN,
                                Double.NaN, -1);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sendSos(LockedBook book, TextView status,
                         double lat, double lon, int decimals) {
        long nowMs = System.currentTimeMillis();
        if (!Logic.sosDue(this.lastSosSentAtMs, nowMs)) {
            if (status != null) {
                status.setText("SOS already sent \u2014 not sent "
                        + "again so soon.");
            }
            return;
        }
        boolean hasFix = decimals >= 0
                && Logic.validPosition(lat, lon);
        String name = book != null
                && !book.publicUsername.isEmpty()
                ? book.publicUsername : this.engine.username();
        String text = Logic.sosTextWithinLimit(name, "need help",
                hasFix ? lat : Double.NaN,
                hasFix ? lon : Double.NaN,
                hasFix ? decimals : -1,
                nowMs / 1000L,
                "sos" + (nowMs / 1000L), 200);
        if (text == null) {
            if (status != null) {
                status.setText("SOS was too long to send. "
                        + "Nothing was sent.");
            }
            return;
        }
        this.direct.send(text, Logic.EMERGENCY_CONVERSATION);
        this.lastSosSentAtMs = nowMs;
        if (status != null) {
            status.setText(hasFix
                    ? "SOS sent on emergency channel with "
                            + (decimals == Logic.LOCATION_AREA
                                    ? "area" : decimals
                                            == Logic.LOCATION_APPROXIMATE
                                            ? "approximate" : "exact")
                            + " location."
                    : "SOS sent on emergency channel without "
                            + "location.");
        }
    }

    // Quick emoji row: big tap targets, tap inserts at the
    // cursor. Works in every composer (public plain cap via the
    // caller's limit, private/locked 608). Over the cap: nothing
    // inserted, said plainly; the byte counter updates itself.
    private HorizontalScrollView emojiRow(
            final EditText composer,
            final java.util.function.IntSupplier limitBytes) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(0);
        row.setPadding(dp(8), dp(4), dp(8), dp(4));
        row.setBackgroundColor(SURFACE);
        for (final String emoji : Logic.QUICK_EMOJIS) {
            Button button = plainButton(emoji);
            button.setContentDescription("Insert emoji " + emoji);
            button.setTextSize(24.0f);
            button.setMinHeight(dp(56));
            button.setMinWidth(dp(56));
            button.setPadding(dp(4), dp(4), dp(4), dp(4));
            LinearLayout.LayoutParams params =
                    new LinearLayout.LayoutParams(-2, -2);
            params.rightMargin = dp(4);
            button.setLayoutParams(params);
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    int start = composer.getSelectionStart();
                    int end = composer.getSelectionEnd();
                    if (start < 0) {
                        start = composer.getText().length();
                    }
                    if (end < start) {
                        end = start;
                    }
                    // Picker inserts the short form (:smile:) —
                    // that is what travels on the wire, so the
                    // byte counter shows the true sent size.
                    String insert = Logic.shortcodeForEmoji(emoji);
                    if (insert == null) {
                        insert = emoji;
                    }
                    String joined = Logic.insertEmojiWithinLimit(
                            composer.getText().toString(), start, end,
                            insert, limitBytes.getAsInt());
                    if (joined == null) {
                        Toast.makeText(MainActivity.this,
                                "No room for that emoji — message is "
                                        + "at the size limit.",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    composer.setText(joined);
                    composer.setSelection(
                            Math.min(start + insert.length(),
                                    joined.length()));
                    composer.requestFocus();
                }
            });
            row.addView(button);
        }
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(row);
        return scroll;
    }

    private Button locationAttachButton(final EditText composer,
                                        final int maxTextBytes,
                                        String description) {
        Button button = plainButton("📍 Attach location");
        button.setContentDescription(description);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        button.setLayoutParams(params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.attachLocationTapped(
                        composer, maxTextBytes);
            }
        });
        return button;
    }

    // Receiving: a location in a message shows plainly and a tap
    // opens it in a maps app (plain geo intent, no new library).
    private void openLocationInMaps(double lat, double lon) {
        String label = Logic.locationLabel(lat, lon);
        Intent intent = new Intent(Intent.ACTION_VIEW,
                Uri.parse("geo:" + lat + "," + lon + "?q="
                        + Uri.encode(label)));
        try {
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "No maps app on this phone. "
                    + "Location: " + label, 1).show();
        }
    }



    // ---- show QR codes (generated on this phone) ----
    private android.graphics.Bitmap qrBitmap(String text) {
        boolean[][] modules = QrEncoder.encode(text);
        if (modules == null) {
            return null;
        }
        int quiet = 4;
        int scale = Math.max(4, 720 / (modules.length + quiet * 2));
        int px = (modules.length + quiet * 2) * scale;
        android.graphics.Bitmap bmp = android.graphics.Bitmap
                .createBitmap(px, px,
                        android.graphics.Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        android.graphics.Canvas canvas =
                new android.graphics.Canvas(bmp);
        android.graphics.Paint paint = new android.graphics.Paint();
        paint.setColor(Color.BLACK);
        for (int r = 0; r < modules.length; r++) {
            for (int c = 0; c < modules.length; c++) {
                if (modules[r][c]) {
                    canvas.drawRect((c + quiet) * scale,
                            (r + quiet) * scale,
                            (c + quiet + 1) * scale,
                            (r + quiet + 1) * scale, paint);
                }
            }
        }
        return bmp;
    }

    // Shows a QR bitmap when the payload fits one code; when it
    // honestly does not (a full bundle usually does not), shows
    // the text with Copy instead of a broken code.
    private void showQrDialog(String title, final String qrText,
                              String note) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(1);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        android.graphics.Bitmap bmp = qrText == null ? null
                : qrBitmap(qrText);
        if (bmp != null) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(bmp);
            image.setBackgroundColor(Color.WHITE);
            image.setContentDescription(title + " QR code");
            image.setAdjustViewBounds(true);
            layout.addView(image);
            layout.addView(label(note, 14, MUTED, false));
        } else {
            layout.addView(label(note + " It is too large for one "
                    + "QR code this app can draw (max "
                    + QrEncoder.maxPayloadBytes() + " bytes), so "
                    + "copy the text instead.", 14, TEXT, false));
            TextView text = label(qrText == null ? "" : qrText,
                    12, TEXT, false);
            text.setTextIsSelectable(true);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(text);
            layout.addView(scroll,
                    new LinearLayout.LayoutParams(-1, dp(220)));
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(layout)
                .setPositiveButton("Copy text",
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int w) {
                        ClipboardManager cm = (ClipboardManager)
                                getSystemService(
                                        Context.CLIPBOARD_SERVICE);
                        if (cm != null && qrText != null) {
                            cm.setPrimaryClip(ClipData.newPlainText(
                                    "Mesh Messenger QR text",
                                    qrText));
                            Toast.makeText(MainActivity.this,
                                    "Copied.", 0).show();
                        }
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void showInviteQr(LockedBook book) {
        String username = !book.publicUsername.isEmpty()
                ? book.publicUsername : this.engine.username();
        if (username.isEmpty()) {
            Toast.makeText(this, "Set a username first.",
                    1).show();
            return;
        }
        showQrDialog("My invite QR",
                Logic.qrInviteText(username),
                "Scan this to add " + username + ".");
    }

    // Policy: same words as POLICY.md and the setup web page.
    private void showPolicy() {
        TextView text = label(PublicAccess.POLICY_TEXT, 15, TEXT, false);
        text.setPadding(dp(20), dp(12), dp(20), dp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        new AlertDialog.Builder(this)
                .setTitle("Policy")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .show();
    }

    // Public Access: everybody makes their own account and logs in
    // over the mesh.  Private/group chats ride the locked relay;
    // public + emergency channels are under this sign-in.
    private LinearLayout publicAccessCard(final LockedBook book,
                                          final LockedStore store) {
        LinearLayout card = card();
        card.addView(sectionTitle("Public Access"));
        final TextView status = label(book.publicStatus, 14, TEXT, false);
        status.setPadding(0, dp(4), 0, dp(10));
        boolean loggedIn = !book.publicUsername.isEmpty()
                && book.accountSecret != null;
        if (!loggedIn) {
            card.addView(label("Make your own account, or log in. "
                    + "Tell people your username and they can add you.",
                    14, MUTED, false));
            final EditText username = field("Username", "", false);
            username.setContentDescription("Public Access username");
            card.addView(username);
            final EditText password = field("Password", "", true);
            password.setContentDescription("Public Access password");
            card.addView(password);
            Button connect = plainButton("Connect to network");
            connect.setMinHeight(dp(56));
            connect.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    synchronized (store) {
                        PublicAccess.queueHello(book);
                        store.save();
                    }
                    flushLockedPending();
                    status.setText("Connecting over the mesh…");
                }
            });
            card.addView(connect);
            final CheckBox agree = new CheckBox(this);
            agree.setText("I read and agree to the policy");
            agree.setTextColor(TEXT);
            agree.setTextSize(16.0f);
            agree.setMinHeight(dp(56));
            card.addView(agree);
            Button readPolicy = plainButton("Read the policy");
            readPolicy.setMinHeight(dp(56));
            readPolicy.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    showPolicy();
                }
            });
            card.addView(readPolicy);
            Button create = primaryButton("Create account");
            create.setMinHeight(dp(64));
            create.setTextSize(18.0f);
            create.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String name = username.getText().toString().trim();
                    String pass = password.getText().toString();
                    String agreeProblem =
                            PublicAccess.signupAgreeProblem(
                                    agree.isChecked());
                    if (agreeProblem != null) {
                        status.setText(agreeProblem);
                        return;
                    }
                    String problem = PublicAccess.usernameProblem(name);
                    if (problem != null) {
                        status.setText(problem);
                        return;
                    }
                    if (pass.length() < 6) {
                        status.setText("Password needs 6+ characters.");
                        return;
                    }
                    byte[] salt = PublicAccess.randomBytes(16);
                    byte[] secret = PublicAccess.randomBytes(32);
                    String recovery = PublicAccess.newRecoveryCode();
                    String payload = "{\"op\":\"signup\",\"username\":\""
                            + JsonMini.jsonEscape(name)
                            + "\",\"salt\":\"" + b64(salt)
                            + "\",\"verifier\":\""
                            + b64(PublicAccess.verifier(pass, salt))
                            + "\",\"account_secret\":\"" + b64(secret)
                            + "\",\"recovery_hash\":\""
                            + PublicAccess.recoveryHash(recovery) + "\"}";
                    String error;
                    synchronized (store) {
                        book.publicUsername = name;
                        book.accountSecret = secret;
                        error = PublicAccess.queueSealed(
                                book, "signup", payload);
                        store.save();
                    }
                    if (error != null) {
                        status.setText(error);
                        return;
                    }
                    flushLockedPending();
                    status.setText("Creating account over the mesh. "
                            + "Write down your recovery code: " + recovery);
                }
            });
            card.addView(create);
            Button login = plainButton("Log in");
            login.setMinHeight(dp(64));
            login.setTextSize(18.0f);
            login.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    final String name = username.getText().toString().trim();
                    final String pass = password.getText().toString();
                    // Two steps over the mesh: salt first, then the
                    // verifier.  The salt reply is handled by
                    // re-tapping Log in after Connect if needed; the
                    // common path stores the salt from signup.
                    status.setText("Logging in over the mesh…");
                    new Thread(new Runnable() {
                        @Override public void run() {
                            String error;
                            synchronized (store) {
                                error = PublicAccess.queueSealed(book,
                                        "login_salt",
                                        "{\"op\":\"login_salt\","
                                        + "\"username\":\""
                                        + JsonMini.jsonEscape(name)
                                        + "\"}");
                                book.publicPendingNonce = name + "\n" + pass;
                                store.save();
                            }
                            if (error == null) {
                                flushLockedPending();
                            }
                        }
                    }).start();
                }
            });
            card.addView(login);
            final EditText recoveryField = field(
                    "Recovery code (only if login was reset)", "", false);
            card.addView(recoveryField);
            Button recover = plainButton("Set new password with recovery code");
            recover.setMinHeight(dp(56));
            recover.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String name = username.getText().toString().trim();
                    String pass = password.getText().toString();
                    if (pass.length() < 6) {
                        status.setText("Type a new password (6+).");
                        return;
                    }
                    byte[] salt = PublicAccess.randomBytes(16);
                    String payload = "{\"op\":\"recover\",\"username\":\""
                            + JsonMini.jsonEscape(name)
                            + "\",\"recovery_code\":\""
                            + JsonMini.jsonEscape(
                                    recoveryField.getText().toString())
                            + "\",\"salt\":\"" + b64(salt)
                            + "\",\"verifier\":\""
                            + b64(PublicAccess.verifier(pass, salt))
                            + "\"}";
                    String error;
                    synchronized (store) {
                        error = PublicAccess.queueSealed(
                                book, "recover", payload);
                        store.save();
                    }
                    status.setText(error != null ? error
                            : "Recovering over the mesh…");
                    if (error == null) {
                        flushLockedPending();
                    }
                }
            });
            card.addView(recover);
        } else {
            card.addView(label("Logged in as " + book.publicUsername,
                    16, TEXT, true));
            card.addView(label("Admin can join a chat only with a "
                    + "reason you will see.", 14, MUTED, false));
            Button sync = plainButton("Sync chats");
            sync.setMinHeight(dp(56));
            sync.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    queuePublicOp(book, store, "sync", "", status);
                }
            });
            card.addView(sync);
            card.addView(sectionTitle("Private"));
            boolean anyPrivate = false;
            for (final LockedBook.Group group : book.groups.values()) {
                if (!"public_private".equals(group.kind)) {
                    continue;
                }
                anyPrivate = true;
                card.addView(publicChatButton(group));
            }
            if (!anyPrivate) {
                card.addView(label("No private chats yet. Add someone "
                        + "by username below.", 14, MUTED, false));
            }
            card.addView(sectionTitle("Groups"));
            boolean anyGroup = false;
            for (final LockedBook.Group group : book.groups.values()) {
                if (!"public_group".equals(group.kind)) {
                    continue;
                }
                anyGroup = true;
                card.addView(publicChatButton(group));
            }
            if (!anyGroup) {
                card.addView(label("No group chats yet.", 14, MUTED, false));
            }
            for (final String invite : book.publicInvites) {
                final String[] parts = invite.split("\t", -1);
                if (parts.length < 3) {
                    continue;
                }
                card.addView(label(parts[2] + " invited you to "
                        + parts[1], 14, TEXT, false));
                Button acceptInvite = primaryButton("Join " + parts[1]);
                acceptInvite.setMinHeight(dp(56));
                acceptInvite.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        queuePublicOp(book, store, "accept_invite",
                                "\"group_tag\":\"" + parts[0] + "\"",
                                status);
                    }
                });
                card.addView(acceptInvite);
                Button declineInvite = plainButton("Decline invite");
                declineInvite.setMinHeight(dp(56));
                declineInvite.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        queuePublicOp(book, store, "decline_invite",
                                "\"group_tag\":\"" + parts[0] + "\"",
                                status);
                    }
                });
                card.addView(declineInvite);
            }
            card.addView(sectionTitle("Public"));
            Button publicButton = plainButton("Public channel — everybody");
            publicButton.setMinHeight(dp(56));
            publicButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    goChatGuarded();
                }
            });
            card.addView(publicButton);
            card.addView(sectionTitle("Emergency"));
            Button emergencyButton = plainButton("Emergency channel");
            emergencyButton.setMinHeight(dp(56));
            emergencyButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    goChatGuarded();
                }
            });
            card.addView(emergencyButton);
            card.addView(sectionTitle("Add by username"));
            for (final String requester : book.publicRequestsIn) {
                card.addView(label(requester + " wants to add you",
                        14, TEXT, false));
                Button accept = primaryButton("Accept " + requester);
                accept.setMinHeight(dp(56));
                accept.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        queuePublicOp(book, store, "accept",
                                "\"target\":\""
                                        + JsonMini.jsonEscape(requester)
                                        + "\"", status);
                    }
                });
                card.addView(accept);
                Button decline = plainButton("Decline");
                decline.setMinHeight(dp(56));
                decline.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        queuePublicOp(book, store, "decline",
                                "\"target\":\""
                                        + JsonMini.jsonEscape(requester)
                                        + "\"", status);
                    }
                });
                card.addView(decline);
                Button block = plainButton("Block " + requester);
                block.setMinHeight(dp(56));
                block.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        queuePublicOp(book, store, "block",
                                "\"target\":\""
                                        + JsonMini.jsonEscape(requester)
                                        + "\"", status);
                    }
                });
                card.addView(block);
            }
            final EditText addField = field("Their username",
                    this.scannedInviteUsername, false);
            card.addView(addField);
            Button add = primaryButton("Add by username");
            add.setMinHeight(dp(64));
            add.setTextSize(18.0f);
            add.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    queuePublicOp(book, store, "add",
                            "\"target\":\"" + JsonMini.jsonEscape(
                                    addField.getText().toString().trim())
                                    + "\"", status);
                }
            });
            card.addView(add);
            final EditText groupName = field("New group name", "", false);
            card.addView(groupName);
            final EditText inviteNames = field(
                    "Invite usernames, comma-separated", "", false);
            card.addView(inviteNames);
            Button createGroup = plainButton("Start group chat");
            createGroup.setMinHeight(dp(64));
            createGroup.setTextSize(18.0f);
            createGroup.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    StringBuilder invites = new StringBuilder();
                    for (String name : inviteNames.getText().toString()
                            .split(",")) {
                        String clean = name.trim();
                        if (!clean.isEmpty()) {
                            if (invites.length() > 0) {
                                invites.append(',');
                            }
                            invites.append('"')
                                    .append(JsonMini.jsonEscape(clean))
                                    .append('"');
                        }
                    }
                    queuePublicOp(book, store, "create_group",
                            "\"name\":\"" + JsonMini.jsonEscape(
                                    groupName.getText().toString().trim())
                                    + "\",\"invite\":[" + invites + "]",
                            status);
                }
            });
            card.addView(createGroup);
            // SOS / safety / location / HA command / QR.
            Button sos = plainButton("SOS \u2014 send on emergency channel (not 911)");
            sos.setTextColor(DANGER);
            sos.setMinHeight(dp(64));
            sos.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    sosTapped(book, status);
                }
            });
            card.addView(sos);
            Button safety = plainButton("Safety check-in (1 hour timer)");
            safety.setMinHeight(dp(56));
            safety.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    queuePublicOp(book, store, "safety_checkin",
                            "\"interval_seconds\":3600", status);
                }
            });
            card.addView(safety);
            Button locPoll = plainButton("Who was last seen? (location poll)");
            locPoll.setMinHeight(dp(56));
            locPoll.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    queuePublicOp(book, store, "loc_poll", "", status);
                }
            });
            card.addView(locPoll);
            Button haCmd = plainButton("Home Assistant command (admin only)");
            haCmd.setMinHeight(dp(56));
            haCmd.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    final EditText field = field(
                            "ha:light.turn_on:light.kitchen", "", false);
                    new AlertDialog.Builder(MainActivity.this)
                            .setTitle("HA command")
                            .setMessage("Allowlisted only. No shell, "
                                    + "locks or alarms. Admin-listed "
                                    + "accounts only.")
                            .setView(field)
                            .setPositiveButton("Send over mesh",
                                    new android.content.DialogInterface
                                            .OnClickListener() {
                                @Override public void onClick(
                                        android.content.DialogInterface d,
                                        int w) {
                                    queuePublicOp(book, store,
                                            "ha_command",
                                            "\"command\":\""
                                                    + JsonMini.jsonEscape(
                                                            field.getText()
                                                                    .toString()
                                                                    .trim())
                                                    + "\"", status);
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                }
            });
            card.addView(haCmd);
            Button qrShow = plainButton("Show my invite QR code");
            qrShow.setMinHeight(dp(56));
            qrShow.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    showInviteQr(book);
                }
            });
            card.addView(qrShow);
            Button qrScan = plainButton("Scan bundle/invite QR code");
            qrScan.setMinHeight(dp(56));
            qrScan.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    // Camera is used only for this scan, when tapped.
                    if (checkSelfPermission(
                            "android.permission.CAMERA") != 0) {
                        requestPermissions(new String[]{
                                "android.permission.CAMERA"}, 42);
                        status.setText("Camera permission is only "
                                + "for scanning the QR code. "
                                + "Tap scan again after allowing.");
                        return;
                    }
                    try {
                        Intent intent = new Intent(
                                "com.google.zxing.client.android.SCAN");
                        intent.putExtra("SCAN_MODE", "QR_CODE_MODE");
                        startActivityForResult(intent, 43);
                    } catch (Exception e) {
                        status.setText("No QR scanner app found. "
                                + "Paste the bundle/invite text "
                                + "instead.");
                    }
                }
            });
            card.addView(qrScan);
            if (book.meshRole.isEmpty()) {
                Button claimRole = plainButton(
                        "Claim admin/head role with a code");
                claimRole.setMinHeight(dp(56));
                claimRole.setOnClickListener(
                        new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        showMeshAdmin();
                    }
                });
                card.addView(claimRole);
            } else {
                Button adminSetup = primaryButton(
                        "admin".equals(book.meshRole)
                                ? "Admin setup over mesh"
                                : "deputy".equals(book.meshRole)
                                ? "Deputy setup over mesh "
                                        + "(own body)"
                                : "Head setup over mesh "
                                        + "(own body)");
                adminSetup.setMinHeight(dp(64));
                adminSetup.setTextSize(17.0f);
                adminSetup.setLayoutParams(
                        new LinearLayout.LayoutParams(-1, -2));
                adminSetup.setOnClickListener(
                        new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        showMeshAdmin();
                    }
                });
                card.addView(adminSetup);
            }
            Button logout = plainButton("Log out of Public Access");
            logout.setMinHeight(dp(56));
            logout.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    synchronized (store) {
                        book.publicUsername = "";
                        book.accountSecret = null;
                        book.meshRole = "";
                        book.meshRoleBody = "";
                        book.meshAdminReply = "";
                        book.meshAdminOnceLabel = "";
                        book.meshAdminOnceText = "";
                        store.save();
                    }
                    showLockedGroups();
                }
            });
            card.addView(logout);
            Button deleteAccount = plainButton("Delete my account");
            deleteAccount.setTextColor(DANGER);
            deleteAccount.setMinHeight(dp(56));
            deleteAccount.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    confirmTwice("Delete my account?",
                            "Your Public Access account, its keys, "
                                    + "and your private/group chats "
                                    + "on the network are deleted "
                                    + "for good. Messages other "
                                    + "people already received stay "
                                    + "on their phones.",
                            "Delete account",
                            "Delete my account for good?",
                            "Your account and its keys are gone "
                                    + "and you are removed from "
                                    + "every private/group chat.",
                            "Yes, delete for good",
                            new Runnable() {
                                @Override public void run() {
                                    queuePublicOp(book, store,
                                            "delete_account", "",
                                            status);
                                }
                            });
                }
            });
            card.addView(deleteAccount);
        }
        card.addView(status);
        return card;
    }

    // ---- Admin/head setup over mesh ---------------------------------
    // Entry shows only when a role is bound server-side to this
    // Public Access account (claim code claimed in the app).  The
    // server re-checks proof + binding + scope on every op; this
    // screen holds no authority.  No internet, no HA password.
    private interface AdminText {
        void run(String text);
    }

    private interface AdminTwoText {
        void run(String first, String second);
    }

    private interface AdminChoice {
        void run(int which);
    }

    private String meshAdminSignature(LockedBook book) {
        return book.meshRole + "|" + book.meshRoleBody + "|"
                + book.meshAdminStatus + "|" + book.meshAdminReply
                + "|" + book.meshAdminOnceText.length();
    }

    private Button adminButton(LinearLayout parent, String text,
                               final Runnable action) {
        Button button = plainButton(text);
        button.setMinHeight(dp(64));
        button.setTextSize(16.0f);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        button.setLayoutParams(params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                action.run();
            }
        });
        parent.addView(button);
        return button;
    }

    private void confirmOnce(String title, String message,
                             String positive, final Runnable action) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(positive,
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int which) {
                        action.run();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptAdminText(String title, String hint,
                                 final AdminText action) {
        final EditText input = field(hint, "", false);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(1);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        layout.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(layout)
                .setPositiveButton("Send over mesh",
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int which) {
                        action.run(input.getText().toString().trim());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void promptAdminTwo(String title, String hintA,
                                String hintB,
                                final AdminTwoText action) {
        final EditText inputA = field(hintA, "", false);
        final EditText inputB = field(hintB, "", false);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(1);
        layout.setPadding(dp(16), dp(8), dp(16), dp(8));
        layout.addView(inputA);
        layout.addView(inputB);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(layout)
                .setPositiveButton("Send over mesh",
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int which) {
                        action.run(
                                inputA.getText().toString().trim(),
                                inputB.getText().toString().trim());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void choiceAdmin(String title, String[] options,
                             final AdminChoice action) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(options,
                        new android.content.DialogInterface
                                .OnClickListener() {
                    @Override public void onClick(
                            android.content.DialogInterface d,
                            int which) {
                        action.run(which);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String adminExtra(String key, String value) {
        return "\"" + key + "\":\"" + JsonMini.jsonEscape(value)
                + "\"";
    }

    private void showMeshAdmin() {
        this.screen = "meshadmin";
        final LockedStore store = LockedStore.get(this);
        final LockedBook book = store.book();
        this.meshAdminSeen = meshAdminSignature(book);
        boolean isAdmin = "admin".equals(book.meshRole);
        boolean isDeputy = "deputy".equals(book.meshRole);
        LinearLayout root = rootLayout();
        root.addView(screenHeader(
                book.meshRole.isEmpty() ? "Claim admin/head role"
                        : isAdmin ? "Admin setup"
                        : isDeputy ? "Deputy setup" : "Head setup",
                "Over the Meshtastic mesh only — no internet"));
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(1);
        layout.setPadding(dp(16), dp(4), dp(16), dp(20));
        scroll.addView(layout);
        root.addView(scroll,
                new LinearLayout.LayoutParams(-1, 0, 1.0f));
        final TextView status = label(
                book.meshAdminStatus.isEmpty()
                        ? book.publicStatus : book.meshAdminStatus,
                15, TEXT, false);
        status.setPadding(0, dp(4), 0, dp(10));

        if (book.meshRole.isEmpty()) {
            LinearLayout card = card();
            card.addView(sectionTitle("Claim a role"));
            card.addView(label(
                    "A Public Access account alone grants no admin "
                    + "or head role. The admin (local setup page) "
                    + "or your head gives you a one-time claim code; "
                    + "claim it here and the role is bound on the "
                    + "server to this account. Codes expire in 15 "
                    + "minutes and work once. No Home Assistant "
                    + "password ever travels over the mesh.",
                    15, MUTED, false));
            final EditText codeField = field(
                    "Claim code, e.g. ABCD-EFGH-JKLM", "", false);
            codeField.setMinHeight(dp(64));
            card.addView(codeField);
            Button claim = primaryButton("Claim role over mesh");
            claim.setMinHeight(dp(64));
            claim.setLayoutParams(
                    new LinearLayout.LayoutParams(-1, -2));
            claim.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String code = codeField.getText().toString().trim();
                    codeField.setText("");
                    if (code.isEmpty()) {
                        status.setText("Type the claim code first.");
                        return;
                    }
                    queuePublicOp(book, store, "admin_claim",
                            adminExtra("code", code), status);
                }
            });
            card.addView(claim);
            card.addView(status);
            layout.addView(card);
            adminButton(layout, "Back", new Runnable() {
                @Override public void run() {
                    showLockedGroups();
                }
            });
            setShellContent(root, "settings");
            return;
        }

        LinearLayout top = card();
        top.addView(sectionTitle(isAdmin ? "Admin — all bodies"
                : (isDeputy ? "Deputy" : "Head")
                        + " — your own body only"));
        top.addView(label(
                "Signed in as " + book.publicUsername + ". Every "
                + "action is proof-gated and checked on the server. "
                + "Lists come in small pages. No message content, "
                + "passwords, or keys are shown here — except a "
                + "provisioning bundle or claim code shown once to "
                + "you when you ask for it.",
                15, MUTED, false));
        top.addView(status);
        layout.addView(top);

        if (!book.meshAdminOnceText.isEmpty()) {
            LinearLayout once = card();
            once.addView(sectionTitle("Shown once"));
            once.addView(label(book.meshAdminOnceLabel, 15, AMBER,
                    true));
            TextView onceText = label(book.meshAdminOnceText, 13,
                    TEXT, false);
            onceText.setTextIsSelectable(true);
            onceText.setPadding(0, dp(8), 0, dp(8));
            once.addView(onceText);
            adminButton(once, "Copy shown-once text", new Runnable() {
                @Override public void run() {
                    ClipboardManager cm = (ClipboardManager)
                            getSystemService(
                                    Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText(
                                "Mesh Messenger shown once",
                                book.meshAdminOnceText));
                        Toast.makeText(MainActivity.this, "Copied.",
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
            adminButton(once, "Show QR / text", new Runnable() {
                @Override public void run() {
                    showQrDialog("Shown once", book.meshAdminOnceText,
                            book.meshAdminOnceLabel);
                }
            });
            adminButton(once, "Clear shown-once text", new Runnable() {
                @Override public void run() {
                    synchronized (store) {
                        book.meshAdminOnceLabel = "";
                        book.meshAdminOnceText = "";
                        store.save();
                    }
                    showMeshAdmin();
                }
            });
            layout.addView(once);
        }

        LinearLayout lists = card();
        lists.addView(sectionTitle("Look"));
        adminButton(lists, "Who am I / refresh role", new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_whoami", "", status);
            }
        });
        adminButton(lists, "Diagnostics (counts only)",
                new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_diagnostics", "",
                        status);
            }
        });
        if (isAdmin) {
            adminButton(lists, "Bodies waiting for approval",
                    new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "pending_bodies"),
                            status);
                }
            });
        }
        adminButton(lists, isAdmin ? "Bodies" : "My body",
                new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_list",
                        adminExtra("kind", "bodies"), status);
            }
        });
        adminButton(lists, "Chats", new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_list",
                        adminExtra("kind", "chats"), status);
            }
        });
        if (isAdmin) {
            adminButton(lists, "Public Access accounts",
                    new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "accounts"), status);
                }
            });
            adminButton(lists, "Restore a deleted account",
                    new Runnable() {
                @Override public void run() {
                    promptAdminText("Restore deleted account",
                            "Username", new AdminText() {
                        @Override public void run(String text) {
                            if (!text.isEmpty()) {
                                queuePublicOp(book, store,
                                        "admin_restore_account",
                                        adminExtra("target", text),
                                        status);
                            }
                        }
                    });
                }
            });
        }
        adminButton(lists, "Delete requests waiting", new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_list",
                        adminExtra("kind", "pending_deletes"), status);
            }
        });
        if (!isDeputy) {
            adminButton(lists, "Deleted backups (30 days)",
                    new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "backups"), status);
                }
            });
        }
        adminButton(lists, "Role bindings", new Runnable() {
            @Override public void run() {
                queuePublicOp(book, store, "admin_list",
                        adminExtra("kind", "bindings"), status);
            }
        });
        if (!isDeputy) {
            adminButton(lists, "Outstanding claim codes",
                    new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "claim_codes"), status);
                }
            });
        }
        layout.addView(lists);

        if (!isDeputy) {
            LinearLayout create = card();
            create.addView(sectionTitle("Set up"));
            adminButton(create, "Create body", new Runnable() {
                @Override public void run() {
                    if (isAdmin) {
                        promptAdminTwo("Create body (live now)",
                                "Body name",
                                "Channel slot (blank = default)",
                                new AdminTwoText() {
                            @Override public void run(String name,
                                                      String slot) {
                                String extra = adminExtra("name", name);
                                if (!slot.isEmpty()) {
                                    extra += ",\"channel_slot\":"
                                            + slot;
                                }
                                queuePublicOp(book, store,
                                        "admin_create_body", extra,
                                        status);
                            }
                        });
                    } else {
                        promptAdminText(
                                "Create body (waits for admin "
                                        + "approval + channel)",
                                "Body name", new AdminText() {
                            @Override public void run(String name) {
                                if (!name.isEmpty()) {
                                    queuePublicOp(book, store,
                                            "admin_create_body",
                                            adminExtra("name", name),
                                            status);
                                }
                            }
                        });
                    }
                }
            });
            adminButton(create, "Create private chat (two people)",
                    new Runnable() {
                @Override public void run() {
                    promptAdminTwo("Create private chat",
                            "First person name", "Second person name",
                            new AdminTwoText() {
                        @Override public void run(String a, String b) {
                            queuePublicOp(book, store,
                                    "admin_create_private",
                                    adminExtra("member_a", a) + ","
                                            + adminExtra("member_b", b),
                                    status);
                        }
                    });
                }
            });
            adminButton(create,
                    "Issue one-time claim code (shown once)",
                    new Runnable() {
                @Override public void run() {
                    if (isAdmin) {
                        promptAdminTwo("Issue claim code",
                                "Role: admin, head, or deputy",
                                "Body id (blank for admin)",
                                new AdminTwoText() {
                            @Override public void run(String role,
                                                      String body) {
                                queuePublicOp(book, store,
                                        "admin_issue_code",
                                        adminExtra("role", role) + ","
                                                + adminExtra("body_id",
                                                        body),
                                        status);
                            }
                        });
                    } else {
                        choiceAdmin("Issue claim code for your body",
                                new String[]{"Head", "Deputy"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                queuePublicOp(book, store,
                                        "admin_issue_code",
                                        adminExtra("role",
                                                which == 0 ? "head"
                                                        : "deputy"),
                                        status);
                            }
                        });
                    }
                }
            });
            if (isAdmin) {
                adminButton(create, "Allowed transport channels",
                        new Runnable() {
                    @Override public void run() {
                        promptAdminText(
                                "Allowed transport channels",
                                "Slots, e.g. 1,2 — set each up on "
                                        + "the radios by hand",
                                new AdminText() {
                            @Override public void run(String text) {
                                if (!text.isEmpty()) {
                                    queuePublicOp(book, store,
                                            "admin_set_transport",
                                            adminExtra(
                                                    "transport_channels",
                                                    text),
                                            status);
                                }
                            }
                        });
                    }
                });
                adminButton(create, "Web setup page on/off",
                        new Runnable() {
                    @Override public void run() {
                        choiceAdmin("Web setup page",
                                new String[]{
                                        "Turn ON (default)",
                                        "Turn OFF — app setup over "
                                                + "mesh still works"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                queuePublicOp(book, store,
                                        "admin_set_web_setup",
                                        "\"enabled\":"
                                                + (which == 0),
                                        status);
                            }
                        });
                    }
                });
                adminButton(create,
                        "Web setup remote access on/off",
                        new Runnable() {
                    @Override public void run() {
                        choiceAdmin("Web setup remote access",
                                new String[]{
                                        "Local network only "
                                                + "(default)",
                                        "Allow remote/internet "
                                                + "(HA login still "
                                                + "required)"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                queuePublicOp(book, store,
                                        "admin_set_web_setup",
                                        "\"remote\":"
                                                + (which == 1),
                                        status);
                            }
                        });
                    }
                });
                adminButton(create, "Plain channel relay on/off",
                        new Runnable() {
                    @Override public void run() {
                        choiceAdmin("Plain channel relay",
                                new String[]{"Turn ON", "Turn OFF"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                queuePublicOp(book, store,
                                        "admin_set_plain_relay",
                                        "\"enabled\":"
                                                + (which == 0),
                                        status);
                            }
                        });
                    }
                });
            }
            layout.addView(create);
        }

        addMeshAdminItems(layout, book, store, status, isAdmin,
                isDeputy);

        LinearLayout danger = card();
        danger.addView(sectionTitle("My role"));
        Button unbind = adminButton(danger,
                "Unbind my " + book.meshRole + " role",
                new Runnable() {
            @Override public void run() {
                confirmTwice("Unbind my role?",
                        "This account loses admin/head setup over "
                                + "the mesh. You would need a new "
                                + "claim code to get it back.",
                        "Unbind role",
                        "Unbind my role for good?",
                        "The server binding for this account is "
                                + "revoked right away.",
                        "Yes, unbind for good",
                        new Runnable() {
                    @Override public void run() {
                        queuePublicOp(book, store, "admin_unbind",
                                "", status);
                    }
                });
            }
        });
        unbind.setTextColor(DANGER);
        layout.addView(danger);
        adminButton(layout, "Back", new Runnable() {
            @Override public void run() {
                showLockedGroups();
            }
        });
        setShellContent(root, "settings");
    }

    private void addMeshAdminItems(LinearLayout layout,
                                   final LockedBook book,
                                   final LockedStore store,
                                   final TextView status,
                                   final boolean isAdmin,
                                   final boolean isDeputy) {
        String reply = book.meshAdminReply;
        if (reply.isEmpty() || !reply.contains("\"items\":")) {
            return;
        }
        final String kind = JsonMini.jsonString(reply, "kind");
        java.util.List<String> items =
                PublicAccess.objectsIn(reply, "items");
        LinearLayout card = card();
        card.addView(sectionTitle(kind.replace('_', ' ') + " — "
                + items.size() + " of "
                + JsonMini.jsonLong(reply, "total", items.size())));
        if (items.isEmpty()) {
            card.addView(label("Nothing here.", 15, MUTED, false));
        }
        for (final String item : items) {
            card.addView(label(meshAdminItemLabel(kind, item), 15,
                    TEXT, true));
            addMeshAdminItemButtons(card, kind, item, reply, book,
                    store, status, isAdmin, isDeputy);
        }
        if (reply.contains("\"has_more\":true")) {
            final long next = JsonMini.jsonLong(reply, "next_cursor",
                    0);
            final String bodyId = JsonMini.jsonString(reply,
                    "body_id");
            final String groupTag = JsonMini.jsonString(reply,
                    "group_tag");
            adminButton(card, "Next page", new Runnable() {
                @Override public void run() {
                    String extra = adminExtra("kind", kind)
                            + ",\"cursor\":" + next;
                    if (!bodyId.isEmpty()) {
                        extra += "," + adminExtra("body_id", bodyId);
                    }
                    if (!groupTag.isEmpty()) {
                        extra += ","
                                + adminExtra("group_tag", groupTag);
                    }
                    queuePublicOp(book, store, "admin_list", extra,
                            status);
                }
            });
        }
        layout.addView(card);
    }

    private String meshAdminItemLabel(String kind, String item) {
        if ("pending_bodies".equals(kind)) {
            return JsonMini.jsonString(item, "body_name")
                    + " — waiting for admin approval\nHead: "
                    + String.join(", ",
                            PublicAccess.stringArray(item, "heads"))
                    + " · " + JsonMini.jsonLong(item, "chats", 0)
                    + " chat(s), "
                    + JsonMini.jsonLong(item, "members", 0)
                    + " member(s)\nBody id: "
                    + JsonMini.jsonString(item, "body_id");
        }
        if ("bodies".equals(kind)) {
            return JsonMini.jsonString(item, "body_name") + " — "
                    + JsonMini.jsonString(item, "status")
                    + ", channel "
                    + JsonMini.jsonLong(item, "channel_slot", 0)
                    + "\n" + JsonMini.jsonLong(item, "chats", 0)
                    + " chat(s), "
                    + JsonMini.jsonLong(item, "members", 0)
                    + " member(s)\nBody id: "
                    + JsonMini.jsonString(item, "body_id");
        }
        if ("chats".equals(kind)) {
            return JsonMini.jsonString(item, "name") + " ("
                    + JsonMini.jsonString(item, "kind") + ") — "
                    + JsonMini.jsonString(item, "status")
                    + ", channel "
                    + JsonMini.jsonLong(item, "channel_slot", 0)
                    + ", " + JsonMini.jsonLong(item, "members", 0)
                    + " member(s)"
                    + (item.contains("\"ended\":true")
                            ? ", ended" : "");
        }
        if ("members".equals(kind)) {
            return "#" + JsonMini.jsonLong(item, "member_id", 0)
                    + " " + JsonMini.jsonString(item, "name")
                    + " (" + JsonMini.jsonString(item, "role") + ")"
                    + (item.contains("\"revoked\":true")
                            ? " — revoked" : "");
        }
        if ("accounts".equals(kind)) {
            return JsonMini.jsonString(item, "username") + " — "
                    + JsonMini.jsonString(item, "status") + "\n"
                    + JsonMini.jsonLong(item, "contacts", 0)
                    + " contact(s), "
                    + JsonMini.jsonLong(item, "blocked", 0)
                    + " blocked, "
                    + JsonMini.jsonLong(item, "reports", 0)
                    + " report(s)";
        }
        if ("pending_deletes".equals(kind)) {
            return "Delete "
                    + JsonMini.jsonString(item, "kind_label") + ": "
                    + JsonMini.jsonString(item, "name")
                    + "\nNothing is deleted until the admin "
                    + "approves.";
        }
        if ("backups".equals(kind)) {
            return JsonMini.jsonString(item, "name") + " ("
                    + JsonMini.jsonString(item, "kind") + ") — "
                    + JsonMini.jsonLong(item, "chats", 0)
                    + " chat(s), kept 30 days";
        }
        if ("bindings".equals(kind)) {
            return JsonMini.jsonString(item, "username") + " — "
                    + JsonMini.jsonString(item, "role")
                    + (JsonMini.jsonString(item, "body_id").isEmpty()
                            ? "" : " (own body only)");
        }
        if ("claim_codes".equals(kind)) {
            return "Outstanding "
                    + JsonMini.jsonString(item, "role")
                    + " claim code";
        }
        return item;
    }

    private void addMeshAdminItemButtons(
            LinearLayout card, String kind, final String item,
            String reply, final LockedBook book,
            final LockedStore store, final TextView status,
            final boolean isAdmin, final boolean isDeputy) {
        final String bodyId = JsonMini.jsonString(item, "body_id");
        final String groupTag = JsonMini.jsonString(item,
                "group_tag").isEmpty()
                ? JsonMini.jsonString(reply, "group_tag")
                : JsonMini.jsonString(item, "group_tag");
        final String name = JsonMini.jsonString(item, "name");
        if ("pending_bodies".equals(kind) && isAdmin) {
            adminButton(card, "Approve and choose channel",
                    new Runnable() {
                @Override public void run() {
                    promptAdminText("Approve and choose channel",
                            "Channel slot", new AdminText() {
                        @Override public void run(String slot) {
                            if (!slot.isEmpty()) {
                                queuePublicOp(book, store,
                                        "admin_approve_body",
                                        adminExtra("body_id", bodyId)
                                                + ",\"channel_slot\":"
                                                + slot,
                                        status);
                            }
                        }
                    });
                }
            });
            Button reject = adminButton(card, "Reject and delete",
                    new Runnable() {
                @Override public void run() {
                    confirmTwice("Reject this pending body?",
                            "The body, its chats and members are "
                                    + "deleted.",
                            "Reject body",
                            "Delete this pending body for good?",
                            "Every chat and member in it is gone. "
                                    + "(A backup is kept 30 days.)",
                            "Yes, delete for good",
                            new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_reject_body",
                                    adminExtra("body_id", bodyId),
                                    status);
                        }
                    });
                }
            });
            reject.setTextColor(DANGER);
        } else if ("bodies".equals(kind)) {
            adminButton(card, "Chats in this body", new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "chats") + ","
                                    + adminExtra("body_id", bodyId),
                            status);
                }
            });
            if (!isDeputy) {
                adminButton(card, "Create room in this body",
                        new Runnable() {
                    @Override public void run() {
                        promptAdminText("Create room", "Room name",
                                new AdminText() {
                            @Override public void run(String text) {
                                if (!text.isEmpty()) {
                                    queuePublicOp(book, store,
                                            "admin_create_room",
                                            adminExtra("body_id",
                                                    bodyId) + ","
                                                    + adminExtra(
                                                            "name",
                                                            text),
                                            status);
                                }
                            }
                        });
                    }
                });
            }
            if (isAdmin) {
                adminButton(card, "Assign body to a channel",
                        new Runnable() {
                    @Override public void run() {
                        promptAdminText("Assign body to a channel",
                                "Channel slot", new AdminText() {
                            @Override public void run(String slot) {
                                if (!slot.isEmpty()) {
                                    queuePublicOp(book, store,
                                            "admin_set_body_channel",
                                            adminExtra("body_id",
                                                    bodyId)
                                                    + ",\"channel_slot\":"
                                                    + slot,
                                            status);
                                }
                            }
                        });
                    }
                });
                if ("suspended".equals(
                        JsonMini.jsonString(item, "status"))) {
                    adminButton(card,
                            "Reactivate and choose channel",
                            new Runnable() {
                        @Override public void run() {
                            promptAdminText(
                                    "Reactivate and choose channel",
                                    "Channel slot", new AdminText() {
                                @Override public void run(
                                        String slot) {
                                    if (!slot.isEmpty()) {
                                        queuePublicOp(book, store,
                                                "admin_approve_body",
                                                adminExtra("body_id",
                                                        bodyId)
                                                        + ",\"channel_slot\":"
                                                        + slot,
                                                status);
                                    }
                                }
                            });
                        }
                    });
                } else if ("active".equals(
                        JsonMini.jsonString(item, "status"))) {
                    adminButton(card, "Suspend this body",
                            new Runnable() {
                        @Override public void run() {
                            confirmOnce("Suspend this body?",
                                    "Relay and bundles stop until "
                                            + "you reactivate it.",
                                    "Suspend",
                                    new Runnable() {
                                @Override public void run() {
                                    queuePublicOp(book, store,
                                            "admin_suspend_body",
                                            adminExtra("body_id",
                                                    bodyId),
                                            status);
                                }
                            });
                        }
                    });
                }
            }
            if (!isDeputy) {
                Button delete = adminButton(card,
                        isAdmin ? "Delete this whole body"
                                : "Ask admin to delete my body",
                        new Runnable() {
                    @Override public void run() {
                        confirmTwice("Delete this whole body?",
                                isAdmin
                                        ? "Every chat and member "
                                                + "in it is gone. (A "
                                                + "backup is kept 30 "
                                                + "days.)"
                                        : "Nothing is deleted until "
                                                + "the admin approves, "
                                                + "and the admin is "
                                                + "notified.",
                                "Delete body",
                                "Delete this body for good?",
                                "This cannot be undone from the "
                                        + "app.",
                                "Yes, delete for good",
                                new Runnable() {
                            @Override public void run() {
                                queuePublicOp(book, store,
                                        "admin_delete_body",
                                        adminExtra("body_id", bodyId),
                                        status);
                            }
                        });
                    }
                });
                delete.setTextColor(DANGER);
            }
        } else if ("chats".equals(kind)) {
            adminButton(card, "Members", new Runnable() {
                @Override public void run() {
                    queuePublicOp(book, store, "admin_list",
                            adminExtra("kind", "members") + ","
                                    + adminExtra("group_tag",
                                            groupTag),
                            status);
                }
            });
            adminButton(card, "Rename chat", new Runnable() {
                @Override public void run() {
                    promptAdminText("Rename chat", "New name",
                            new AdminText() {
                        @Override public void run(String text) {
                            if (!text.isEmpty()) {
                                queuePublicOp(book, store,
                                        "admin_rename",
                                        adminExtra("group_tag",
                                                groupTag) + ","
                                                + adminExtra("name",
                                                        text),
                                        status);
                            }
                        }
                    });
                }
            });
            adminButton(card, "Add member", new Runnable() {
                @Override public void run() {
                    promptAdminTwo("Add member", "Member name",
                            "Role: worker, deputy, or head",
                            new AdminTwoText() {
                        @Override public void run(String memberName,
                                                  String role) {
                            queuePublicOp(book, store,
                                    "admin_add_member",
                                    adminExtra("group_tag", groupTag)
                                            + "," + adminExtra("name",
                                                    memberName)
                                            + "," + adminExtra("role",
                                                    role.isEmpty()
                                                            ? "worker"
                                                            : role),
                                    status);
                        }
                    });
                }
            });
            adminButton(card, "Rotate lock", new Runnable() {
                @Override public void run() {
                    confirmOnce("Rotate lock?",
                            "Members get a new lock over the mesh. "
                                    + "Revoked members get nothing.",
                            "Rotate", new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_rotate",
                                    adminExtra("group_tag", groupTag),
                                    status);
                        }
                    });
                }
            });
            if (!isDeputy) {
                boolean isPrivate = "private".equals(
                        JsonMini.jsonString(item, "kind"));
                Button delete = adminButton(card,
                        isPrivate ? "End private chat"
                                : isAdmin ? "Delete this chat"
                                : "Ask admin to delete this chat",
                        new Runnable() {
                    @Override public void run() {
                        confirmTwice("Delete this chat?",
                                isAdmin
                                        ? "Members are revoked and "
                                                + "the chat is gone. "
                                                + "(A backup is kept "
                                                + "30 days.)"
                                        : "Nothing is deleted until "
                                                + "the admin approves.",
                                "Delete chat",
                                "Delete this chat for good?",
                                "This cannot be undone from the "
                                        + "app.",
                                "Yes, delete for good",
                                new Runnable() {
                            @Override public void run() {
                                queuePublicOp(book, store,
                                        isPrivate
                                                ? "admin_end_private"
                                                : "admin_delete_room",
                                        adminExtra("group_tag",
                                                groupTag),
                                        status);
                            }
                        });
                    }
                });
                delete.setTextColor(DANGER);
            }
        } else if ("members".equals(kind)) {
            final long memberId = JsonMini.jsonLong(item,
                    "member_id", 0);
            if (!isDeputy) {
                adminButton(card,
                        "Provision bundle (shown once to me)",
                        new Runnable() {
                    @Override public void run() {
                        choiceAdmin("Provision bundle",
                                new String[]{
                                        "First show only",
                                        "Reissue (already shown)"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                queuePublicOp(book, store,
                                        "admin_provision",
                                        adminExtra("group_tag",
                                                groupTag)
                                                + ",\"member_id\":"
                                                + memberId
                                                + ",\"reissue\":"
                                                + (which == 1),
                                        status);
                            }
                        });
                    }
                });
                adminButton(card, "Set role", new Runnable() {
                    @Override public void run() {
                        choiceAdmin("Set role",
                                new String[]{"Head", "Deputy",
                                        "Worker"},
                                new AdminChoice() {
                            @Override public void run(int which) {
                                String role = which == 0 ? "head"
                                        : which == 1 ? "deputy"
                                        : "worker";
                                queuePublicOp(book, store,
                                        "admin_set_role",
                                        adminExtra("group_tag",
                                                groupTag)
                                                + ",\"member_id\":"
                                                + memberId + ","
                                                + adminExtra("role",
                                                        role),
                                        status);
                            }
                        });
                    }
                });
            }
            Button remove = adminButton(card, "Remove member",
                    new Runnable() {
                @Override public void run() {
                    confirmTwice("Remove this member?",
                            "Their key is revoked and the lock "
                                    + "rotates without them.",
                            "Remove member",
                            "Remove this member for good?",
                            "They cannot read or send in this chat.",
                            "Yes, remove for good",
                            new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_remove_member",
                                    adminExtra("group_tag", groupTag)
                                            + ",\"member_id\":"
                                            + memberId,
                                    status);
                        }
                    });
                }
            });
            remove.setTextColor(DANGER);
        } else if ("accounts".equals(kind) && isAdmin) {
            final String username = JsonMini.jsonString(item,
                    "username");
            String[][] actions = {
                    {"Disable account", "disable"},
                    {"Enable account", "enable"}};
            for (final String[] pair : actions) {
                adminButton(card, pair[0], new Runnable() {
                    @Override public void run() {
                        queuePublicOp(book, store,
                                "admin_account_action",
                                adminExtra("action", pair[1]) + ","
                                        + adminExtra("target",
                                                username),
                                status);
                    }
                });
            }
            adminButton(card, "Reset login", new Runnable() {
                @Override public void run() {
                    confirmOnce("Reset login?",
                            "They set a new password with their "
                                    + "recovery code. No password is "
                                    + "shown or set here.",
                            "Reset login", new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_account_action",
                                    adminExtra("action",
                                            "reset_login") + ","
                                            + adminExtra("target",
                                                    username),
                                    status);
                        }
                    });
                }
            });
            Button delete = adminButton(card, "Delete account",
                    new Runnable() {
                @Override public void run() {
                    confirmTwice("Delete this account?",
                            "Their account and keys are gone and "
                                    + "they are removed from every "
                                    + "private/group chat. (A backup "
                                    + "is kept 30 days.)",
                            "Delete account",
                            "Delete this account for good?",
                            "This cannot be undone from the app.",
                            "Yes, delete for good",
                            new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_account_action",
                                    adminExtra("action", "delete")
                                            + "," + adminExtra(
                                                    "target",
                                                    username),
                                    status);
                        }
                    });
                }
            });
            delete.setTextColor(DANGER);
        } else if ("pending_deletes".equals(kind)) {
            final String requestId = JsonMini.jsonString(item,
                    "request_id");
            if (isAdmin) {
                Button approve = adminButton(card,
                        "Approve delete", new Runnable() {
                    @Override public void run() {
                        confirmTwice("Approve this delete?",
                                "It is deleted now. (A backup is "
                                        + "kept 30 days.)",
                                "Approve delete",
                                "Delete it for good now?",
                                "This cannot be undone from the "
                                        + "app.",
                                "Yes, delete for good",
                                new Runnable() {
                            @Override public void run() {
                                queuePublicOp(book, store,
                                        "admin_approve_delete",
                                        adminExtra("request_id",
                                                requestId),
                                        status);
                            }
                        });
                    }
                });
                approve.setTextColor(DANGER);
                adminButton(card, "Reject — keep it", new Runnable() {
                    @Override public void run() {
                        confirmOnce("Reject this delete request?",
                                "Nothing is deleted; the body/chat "
                                        + "stays exactly as it was.",
                                "Reject — keep it", new Runnable() {
                            @Override public void run() {
                                queuePublicOp(book, store,
                                        "admin_reject_delete",
                                        adminExtra("request_id",
                                                requestId),
                                        status);
                            }
                        });
                    }
                });
            } else {
                adminButton(card, "Cancel my delete request",
                        new Runnable() {
                    @Override public void run() {
                        queuePublicOp(book, store,
                                "admin_cancel_delete",
                                adminExtra("request_id", requestId),
                                status);
                    }
                });
            }
        } else if ("backups".equals(kind) && !isDeputy) {
            final String backupId = JsonMini.jsonString(item,
                    "backup_id");
            adminButton(card, "Restore this backup", new Runnable() {
                @Override public void run() {
                    confirmOnce("Restore this deleted backup?",
                            "Its account/chats, members and keys "
                                    + "come back as they were before "
                                    + "the delete.",
                            "Restore", new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_restore_backup",
                                    adminExtra("backup_id", backupId),
                                    status);
                        }
                    });
                }
            });
            Button purge = adminButton(card,
                    "Delete this backup for good", new Runnable() {
                @Override public void run() {
                    confirmTwice("Delete this backup?",
                            "The backup and its sealed history "
                                    + "are deleted. After this it "
                                    + "cannot be restored.",
                            "Delete backup",
                            "Delete this backup for good?",
                            "This cannot be undone.",
                            "Yes, delete for good",
                            new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_purge_backup",
                                    adminExtra("backup_id", backupId),
                                    status);
                        }
                    });
                }
            });
            purge.setTextColor(DANGER);
        } else if ("bindings".equals(kind) && !isDeputy) {
            final String bindingId = JsonMini.jsonString(item,
                    "binding_id");
            Button revoke = adminButton(card,
                    "Revoke this role binding", new Runnable() {
                @Override public void run() {
                    confirmTwice("Revoke this role binding?",
                            "That account loses admin/head setup "
                                    + "over the mesh right away.",
                            "Revoke binding",
                            "Revoke this binding for good?",
                            "They would need a new claim code.",
                            "Yes, revoke for good",
                            new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_revoke_binding",
                                    adminExtra("binding_id",
                                            bindingId),
                                    status);
                        }
                    });
                }
            });
            revoke.setTextColor(DANGER);
        } else if ("claim_codes".equals(kind) && !isDeputy) {
            final String codeId = JsonMini.jsonString(item,
                    "code_id");
            adminButton(card, "Revoke this claim code",
                    new Runnable() {
                @Override public void run() {
                    confirmOnce("Revoke this claim code?",
                            "It stops working right away.",
                            "Revoke code", new Runnable() {
                        @Override public void run() {
                            queuePublicOp(book, store,
                                    "admin_revoke_code",
                                    adminExtra("code_id", codeId),
                                    status);
                        }
                    });
                }
            });
        }
    }

    private Button publicChatButton(final LockedBook.Group group) {
        Button button = group.tagHex.equals(this.selectedLockedTag)
                ? primaryButton("🔒 " + group.name)
                : plainButton("🔒 " + group.name);
        button.setMinHeight(dp(56));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        button.setLayoutParams(params);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.selectedLockedTag = group.tagHex;
                MainActivity.this.showLockedGroups();
            }
        });
        return button;
    }

    private void queuePublicOp(LockedBook book, LockedStore store,
                               String op, String extra, TextView status) {
        String error;
        synchronized (store) {
            error = PublicAccess.queueAuthed(book, op, extra);
            store.save();
        }
        status.setText(error != null ? error : "Sending over the mesh…");
        if (error == null) {
            flushLockedPending();
        }
    }

    private static String b64(byte[] data) {
        return java.util.Base64.getEncoder().encodeToString(data);
    }

    // Two sections, mesh only: Public Access above, locked groups
    // below.  This app and the integration connect over the
    // Meshtastic mesh only, never the internet.
    private void showLockedGroups() {
        this.screen = "locked";
        LinearLayout root = rootLayout();
        root.addView(screenHeader("Public Access",
                "Meshtastic mesh only — no internet"));
        ScrollView scroll = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(1);
        layout.setPadding(dp(16), dp(4), dp(16), dp(20));
        scroll.addView(layout);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1.0f));

        // Locked groups on this phone: provisioned offline with
        // a bundle from the admin/head, pasted below.  The keys
        // below lock and unlock messages on the mesh; the signed
        // mesh downlink is the only way locked messages arrive.
        flushLockedPending();
        this.lockedSeenCount = lockedMessageCount();
        final LockedStore lockedStore = LockedStore.get(this);
        final LockedBook book = lockedStore.book();
        layout.addView(publicAccessCard(book, lockedStore));
        LinearLayout lockedCard = card();
        lockedCard.addView(sectionTitle("Locked groups"));
        lockedCard.addView(label("Private organizations", 13, MUTED, false));
        TextView lockedNote = label("Only your own locked groups show "
                + "here. Each one needs its provisioning bundle from "
                + "the admin — paste it below. Keys stay locked on "
                + "this phone and are never shown. Locked messages "
                + "travel on their body's channel (shown with each "
                + "group, from its bundle); public and emergency "
                + "stay plain. Your node must have that channel "
                + "name/key in that slot.", 14, MUTED, false);
        lockedNote.setPadding(0, 0, 0, dp(12));
        lockedCard.addView(lockedNote);
        final TextView lockedStatus = label("", 14, TEXT, false);
        lockedStatus.setPadding(0, dp(4), 0, dp(10));
        lockedCard.addView(label("Provisioning bundle — paste it here", 15, TEXT, true));
        final EditText bundleField = field("Paste the bundle here", "", false);
        bundleField.setSingleLine(false);
        bundleField.setMinLines(3);
        bundleField.setContentDescription("Provisioning bundle");
        LinearLayout.LayoutParams bundleParams =
                new LinearLayout.LayoutParams(-1, -2);
        bundleParams.topMargin = dp(12);
        bundleField.setLayoutParams(bundleParams);
        lockedCard.addView(bundleField);
        Button importButton = primaryButton("Add locked group from bundle");
        importButton.setMinHeight(dp(64));
        importButton.setTextSize(18.0f);
        importButton.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        importButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                String[] error = {""};
                Mlg1.Bundle bundle = Mlg1.parseBundle(
                        bundleField.getText().toString(), error);
                bundleField.setText("");
                if (bundle == null) {
                    lockedStatus.setText(error[0]);
                    return;
                }
                synchronized (lockedStore) {
                    book.importBundle(bundle);
                    lockedStore.save();
                }
                MainActivity.this.selectedLockedTag = bundle.groupTagHex;
                MainActivity.this.showLockedGroups();
                Toast.makeText(MainActivity.this,
                        "Locked group added: " + bundle.groupName,
                        Toast.LENGTH_LONG).show();
            }
        });
        lockedCard.addView(importButton);
        Button bundleQr = plainButton(
                "Show bundle QR / text (from box above)");
        bundleQr.setMinHeight(dp(56));
        bundleQr.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                String bundleText = bundleField.getText()
                        .toString().trim();
                String[] error = {""};
                if (Mlg1.parseBundle(bundleText, error) == null) {
                    lockedStatus.setText(bundleText.isEmpty()
                            ? "Paste a provisioning bundle above "
                                    + "first."
                            : error[0]);
                    return;
                }
                // Bundle carries group secrets: show only on
                // this tap, never log it.
                String bundleQrText =
                        Logic.qrBundleText(bundleText);
                showQrDialog("Bundle QR",
                        bundleQrText != null ? bundleQrText
                                : bundleText,
                        "This bundle holds group secrets. Show it "
                                + "only to the person joining.");
            }
        });
        lockedCard.addView(bundleQr);
        lockedCard.addView(lockedStatus);
        if (book.groups.values().stream()
                .noneMatch(g -> !g.kind.startsWith("public_"))) {
            lockedCard.addView(label("No locked groups on this phone yet. "
                    + "Paste a provisioning bundle above to add one.",
                    14, MUTED, false));
        }
        for (final LockedBook.Group group : book.groups.values()) {
            if (group.kind.startsWith("public_")) {
                continue;
            }
            Button groupButton = group.tagHex.equals(this.selectedLockedTag)
                    ? primaryButton("🔒 " + group.name
                            + " — " + Logic.channelLabel(group.channelSlot))
                    : plainButton("🔒 " + group.name
                            + " — " + Logic.channelLabel(group.channelSlot));
            LinearLayout.LayoutParams gp =
                    new LinearLayout.LayoutParams(-1, -2);
            gp.topMargin = dp(8);
            groupButton.setLayoutParams(gp);
            groupButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    MainActivity.this.selectedLockedTag = group.tagHex;
                    MainActivity.this.showLockedGroups();
                }
            });
            lockedCard.addView(groupButton);
        }
        final LockedBook.Group selected =
                book.groups.get(this.selectedLockedTag);
        if (selected != null) {
            TextView groupTitle = label("🔒 " + selected.name
                    + " — " + Logic.channelLabel(selected.channelSlot), 17, TEXT, true);
            groupTitle.setPadding(0, dp(16), 0, dp(4));
            lockedCard.addView(groupTitle);
            if (!selected.notice.isEmpty()) {
                TextView notice = label(selected.notice, 14, AMBER, false);
                notice.setPadding(0, 0, 0, dp(10));
                lockedCard.addView(notice);
            }
            if (selected.messages.isEmpty()) {
                lockedCard.addView(label("No locked messages yet.",
                        14, MUTED, false));
            }
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat(
                    "MMM d, h:mm a", Locale.ROOT);
            for (final LockedBook.Message m : book.visibleMessages(selected)) {
                final double[] lockedLoc = Logic.parseLocation(m.text);
                TextView row = label(book.senderLabel(selected, m)
                        + "  ·  " + fmt.format(new Date(m.ts * 1000L))
                        + (m.status.isEmpty() ? "" : "  ·  " + m.status)
                        + "\n" + Logic.displayTextForMessage(m.text)
                        + (lockedLoc == null ? ""
                                : "\n📍 " + Logic.locationLabel(
                                        lockedLoc[0], lockedLoc[1])
                                        + " — tap to open in maps"),
                        14, TEXT, false);
                if (lockedLoc != null) {
                    row.setClickable(true);
                    row.setFocusable(true);
                    row.setContentDescription("Locked message with location "
                            + Logic.locationLabel(lockedLoc[0], lockedLoc[1])
                            + ". Tap to open in maps");
                    row.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View view) {
                            MainActivity.this.openLocationInMaps(
                                    lockedLoc[0], lockedLoc[1]);
                        }
                    });
                }
                if (lockedLoc == null) {
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        final String ref = Logic.messageRef(
                                selected.tagHex, m.senderMemberId, m.ts);
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("Message")
                                .setItems(new String[]{
                                        "React 👍", "React ❤️",
                                        "Quote reply",
                                        "Mute/unmute sender (this phone)"},
                                        new android.content.DialogInterface
                                                .OnClickListener() {
                                    @Override public void onClick(
                                            android.content.DialogInterface d,
                                            int which) {
                                        try {
                                            if (which < 2) {
                                                String rx = Logic.reactionText(
                                                        ref, which == 0
                                                                ? "thumbsup"
                                                                : "heart");
                                                synchronized (lockedStore) {
                                                    book.sealOutgoing(
                                                            selected, rx,
                                                            System.currentTimeMillis() / 1000L);
                                                    lockedStore.save();
                                                }
                                                flushLockedPending();
                                            } else if (which == 2) {
                                                String q = Logic.quoteText(
                                                        ref, m.text,
                                                        "Reply: ", 608);
                                                if (q != null
                                                        && lockedComposer != null) {
                                                    lockedComposer.setText(
                                                            q);
                                                }
                                            } else {
                                                synchronized (lockedStore) {
                                                    book.toggleMute(
                                                            "member:"
                                                                    + m.senderMemberId);
                                                    lockedStore.save();
                                                }
                                            }
                                        } catch (Exception e) {
                                            Toast.makeText(
                                                    MainActivity.this,
                                                    e.getMessage(), 1)
                                                    .show();
                                        }
                                        showLockedGroups();
                                    }
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    }
                });
                }
                row.setBackground(roundedStroke(
                        m.outgoing ? BUBBLE_OUT : BUBBLE_IN, 14, BORDER));
                row.setPadding(dp(12), dp(9), dp(12), dp(9));
                LinearLayout.LayoutParams rp =
                        new LinearLayout.LayoutParams(-1, -2);
                rp.topMargin = dp(8);
                row.setLayoutParams(rp);
                lockedCard.addView(row);
            }
            final TextView byteCount = label("", 13, MUTED, false);
            byteCount.setPadding(0, dp(12), 0, dp(4));
            lockedCard.addView(byteCount);
            final EditText composer = field("Locked message",
                    this.lockedComposerDraft, false);
            this.lockedComposer = composer;
            composer.setSingleLine(false);
            composer.setContentDescription("Locked message");
            composer.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(
                        CharSequence s, int a, int b, int c) { }
                @Override public void onTextChanged(
                        CharSequence s, int a, int b, int c) {
                    int bytes = Logic.utf8Bytes(s.toString());
                    byteCount.setText(bytes + " / " + Mlg1.MAX_MESSAGE_BYTES
                            + " bytes");
                    byteCount.setTextColor(
                            bytes > Mlg1.MAX_MESSAGE_BYTES ? DANGER : MUTED);
                }
                @Override public void afterTextChanged(Editable s) { }
            });
            byteCount.setText(Logic.utf8Bytes(this.lockedComposerDraft)
                    + " / " + Mlg1.MAX_MESSAGE_BYTES + " bytes");
            lockedCard.addView(composer);
            lockedCard.addView(emojiRow(composer,
                    new java.util.function.IntSupplier() {
                        @Override public int getAsInt() {
                            return Mlg1.MAX_MESSAGE_BYTES;
                        }
                    }));
            lockedCard.addView(locationAttachButton(composer,
                    Mlg1.MAX_MESSAGE_BYTES,
                    "Attach my location to this locked message"));
            Button sendLocked = primaryButton("Send locked");
            sendLocked.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
            sendLocked.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String text = composer.getText().toString();
                    try {
                        synchronized (lockedStore) {
                            book.sealOutgoing(selected, text,
                                    System.currentTimeMillis() / 1000L);
                            // Counter must persist before radio send.
                            if (!lockedStore.save()) {
                                lockedStatus.setText("Could not save on "
                                        + "this phone, so nothing was sent.");
                                return;
                            }
                        }
                    } catch (IllegalArgumentException e) {
                        lockedStatus.setText(e.getMessage());
                        return;
                    }
                    composer.setText("");
                    MainActivity.this.lockedComposerDraft = "";
                    MainActivity.this.flushLockedPending();
                    MainActivity.this.showLockedGroups();
                    Toast.makeText(MainActivity.this,
                            MainActivity.this.direct.latchedConnected()
                                    ? "Locked message sent to the radio."
                                    : "Locked message waiting — it will "
                                            + "send once a mesh connection "
                                            + "is up. Nothing connects by "
                                            + "itself.",
                            Toast.LENGTH_LONG).show();
                }
            });
            lockedCard.addView(sendLocked);
            // Catch up missed messages: every group, public and
            // restricted alike. Public rides the account op with
            // a cursor; restricted seals a locked request.
            {
                Button catchUp = plainButton(
                        "Catch up missed messages");
                catchUp.setMinHeight(dp(56));
                catchUp.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        long[] cursor = LockedBook
                                .catchUpCursor(selected);
                        if (selected.kind.startsWith("public_")) {
                            queuePublicOp(book, lockedStore,
                                    "catch_up",
                                    "\"group_tag\":\""
                                            + selected.tagHex
                                            + "\",\"after_ts\":"
                                            + cursor[0]
                                            + ",\"after_id\":"
                                            + cursor[1]
                                            + ",\"limit\":20",
                                    lockedStatus);
                        } else {
                            synchronized (lockedStore) {
                                book.sealCatchUpRequest(selected,
                                        System.currentTimeMillis()
                                                / 1000L);
                                // Counter must persist before
                                // the radio send.
                                if (!lockedStore.save()) {
                                    lockedStatus.setText(
                                            "Could not save on "
                                            + "this phone, so "
                                            + "nothing was sent.");
                                    return;
                                }
                            }
                            flushLockedPending();
                            lockedStatus.setText(
                                    "Catch-up asked over the mesh. "
                                    + "Missed messages will file "
                                    + "here when the server "
                                    + "answers.");
                        }
                    }
                });
                lockedCard.addView(catchUp);
            }
            if ("public_group".equals(selected.kind)) {
                // Leaving / creator removing a member asks TWICE.
                Button leaveButton = plainButton(
                        "Leave this group chat");
                leaveButton.setTextColor(DANGER);
                leaveButton.setMinHeight(dp(56));
                LinearLayout.LayoutParams lvParams =
                        new LinearLayout.LayoutParams(-1, -2);
                lvParams.topMargin = dp(10);
                leaveButton.setLayoutParams(lvParams);
                leaveButton.setOnClickListener(
                        new View.OnClickListener() {
                    @Override public void onClick(View view) {
                        confirmTwice(
                                "Leave this group chat?",
                                "Leave " + selected.name + "?",
                                "Leave group",
                                "Leave this group chat for good?",
                                "You are removed from "
                                        + selected.name
                                        + " and its lock rotates "
                                        + "without you. You would "
                                        + "need a new invite to "
                                        + "join again.",
                                "Yes, leave for good",
                                new Runnable() {
                                    @Override public void run() {
                                        queuePublicOp(book,
                                                lockedStore, "leave",
                                                "\"group_tag\":\""
                                                        + selected.tagHex
                                                        + "\"",
                                                lockedStatus);
                                    }
                                });
                    }
                });
                lockedCard.addView(leaveButton);
                if (selected.creator.equalsIgnoreCase(
                        book.publicUsername)) {
                    for (final String memberName
                            : selected.memberNames.values()) {
                        if (memberName.equalsIgnoreCase(
                                book.publicUsername)
                                || memberName.equals("Admin")) {
                            continue;
                        }
                        Button removeMember = plainButton(
                                "Remove " + memberName
                                        + " from this group");
                        removeMember.setTextColor(DANGER);
                        removeMember.setMinHeight(dp(56));
                        LinearLayout.LayoutParams rm2Params =
                                new LinearLayout.LayoutParams(-1, -2);
                        rm2Params.topMargin = dp(8);
                        removeMember.setLayoutParams(rm2Params);
                        removeMember.setOnClickListener(
                                new View.OnClickListener() {
                            @Override public void onClick(View view) {
                                confirmTwice(
                                        "Remove " + memberName
                                                + " from this group?",
                                        "Remove " + memberName
                                                + " from "
                                                + selected.name + "?",
                                        "Remove member",
                                        "Remove " + memberName
                                                + " for good?",
                                        memberName
                                                + " is removed and "
                                                + "the lock rotates "
                                                + "without them. They "
                                                + "cannot read or send "
                                                + "in this chat.",
                                        "Yes, remove for good",
                                        new Runnable() {
                                            @Override
                                            public void run() {
                                                queuePublicOp(book,
                                                        lockedStore,
                                                        "remove_member",
                                                        "\"group_tag\":\""
                                                                + selected.tagHex
                                                                + "\",\"target\":\""
                                                                + JsonMini.jsonEscape(memberName)
                                                                + "\"",
                                                        lockedStatus);
                                            }
                                        });
                            }
                        });
                        lockedCard.addView(removeMember);
                    }
                }
            }
            Button removeButton = plainButton("Remove this locked group");
            removeButton.setTextColor(DANGER);
            LinearLayout.LayoutParams rmParams =
                    new LinearLayout.LayoutParams(-1, -2);
            rmParams.topMargin = dp(10);
            removeButton.setLayoutParams(rmParams);
            removeButton.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    confirmTwice(
                            "Remove this locked group?",
                            "Remove " + selected.name
                                    + " from this phone?",
                            "Remove group",
                            "Remove this locked group for good?",
                            "The group, its keys and its "
                                    + "messages on this phone are "
                                    + "gone. You would need a new "
                                    + "provisioning bundle to join "
                                    + "again.",
                            "Yes, remove for good",
                            new Runnable() {
                                @Override public void run() {
                                    synchronized (lockedStore) {
                                        book.removeGroup(
                                                selected.tagHex);
                                        lockedStore.save();
                                    }
                                    MainActivity.this
                                            .selectedLockedTag = "";
                                    MainActivity.this
                                            .showLockedGroups();
                                }
                            });
                }
            });
            lockedCard.addView(removeButton);
        }
        layout.addView(lockedCard);
        Button backButton = plainButton("Back to Settings");
        backButton.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        backButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.showSettings();
            }
        });
        layout.addView(backButton);
        setShellContent(root, "settings");
    }

    @Override protected void onActivityResult(int requestCode,
            int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 43 || resultCode != RESULT_OK
                || data == null) {
            return;
        }
        String scanned = data.getStringExtra("SCAN_RESULT");
        Logic.QrText qr = Logic.parseQrText(scanned);
        LockedStore store = LockedStore.get(this);
        synchronized (store) {
            LockedBook book = store.book();
            if (qr != null && Logic.QR_KIND_BUNDLE.equals(qr.kind)) {
                String[] error = {""};
                Mlg1.Bundle bundle = Mlg1.parseBundle(qr.payload, error);
                if (bundle != null) {
                    book.importBundle(bundle);
                    book.publicStatus = "Locked group added from QR.";
                } else {
                    book.publicStatus = error[0];
                }
            } else if (qr != null
                    && Logic.QR_KIND_INVITE.equals(qr.kind)) {
                this.scannedInviteUsername = qr.payload.trim();
                book.publicStatus = "Invite scanned: " + qr.payload
                        + " — tap Add by username to add them.";
            } else {
                book.publicStatus = "That QR code is not a "
                        + "bundle/invite for this app.";
            }
            store.save();
        }
        showLockedGroups();
    }

    public void showSettings() {
        this.screen = "settings";
        LinearLayout linearLayoutRootLayout = rootLayout();
        linearLayoutRootLayout.addView(screenHeader("Settings", "Now using: " + this.switcher.activeLabel()));
        ScrollView scrollView = new ScrollView(this);
        LinearLayout linearLayout = new LinearLayout(this);
        linearLayout.setOrientation(1);
        linearLayout.setPadding(dp(16), dp(4), dp(16), dp(20));
        scrollView.addView(linearLayout);
        linearLayoutRootLayout.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1.0f));
        // Connection & device first (was the Device tab).
        addDeviceSection(linearLayout);
        // Locked groups: offline bundle + mesh only.
        LinearLayout nodeCard = card();
        nodeCard.addView(sectionTitle("Locked groups"));
        nodeCard.addView(label("Locked groups work over the "
                + "Meshtastic mesh only. No login and no internet: "
                + "paste the provisioning bundle your admin or head "
                + "gave you, then send and receive over the mesh.",
                14, MUTED, false));
        Button nodeButton = primaryButton("Locked groups");
        LinearLayout.LayoutParams nodeParams =
                new LinearLayout.LayoutParams(-1, -2);
        nodeParams.topMargin = dp(12);
        nodeButton.setLayoutParams(nodeParams);
        nodeButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                MainActivity.this.showLockedGroups();
            }
        });
        nodeCard.addView(nodeButton);
        linearLayout.addView(nodeCard);
        LinearLayout linearLayoutCard = card();
        linearLayoutCard.addView(sectionTitle("Username"));
        linearLayoutCard.addView(label(this.engine.username().isEmpty()
                ? "No username set yet."
                : "Messaging as: " + this.engine.username(), 15, TEXT, false));
        TextView usernameLabel = label("Username people see on your messages", 13, MUTED, true);
        usernameLabel.setPadding(0, dp(16), 0, dp(6));
        linearLayoutCard.addView(usernameLabel);
        final EditText usernameField = field("Your username", this.engine.username(), false);
        usernameField.setInputType(8193);
        usernameField.setFilters(new InputFilter[]{new InputFilter.LengthFilter(32)});
        usernameField.setContentDescription("Username people will see on your messages");
        linearLayoutCard.addView(usernameField);
        Button saveUsernameButton = plainButton("Save username");
        saveUsernameButton.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        saveUsernameButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                String name = usernameField.getText().toString().trim();
                if (name.isEmpty()) {
                    Toast.makeText(MainActivity.this, "Type a username first — that's the name people will see.", 1).show();
                    return;
                }
                MainActivity.this.saveUsername(name);
                Toast.makeText(MainActivity.this, "Username saved. New messages will show \"" + name + "\".", 0).show();
                MainActivity.this.showSettings();
            }
        });
        linearLayoutCard.addView(saveUsernameButton);
        TextView usernameNote = label("The username is stamped on every message you send so people know who's messaging. It is not a login and is not locked — anyone can type any username on their own phone.", 13, MUTED, false);
        usernameNote.setPadding(0, dp(10), 0, 0);
        linearLayoutCard.addView(usernameNote);
        int i = TEXT;
        linearLayout.addView(linearLayoutCard);
        LinearLayout linearLayoutCard3 = card();
        linearLayoutCard3.addView(sectionTitle("Notifications"));
        int i2 = MUTED;
        Switch r72 = new Switch(this);
        r72.setText("Notify me about new messages");
        r72.setTextColor(i);
        r72.setTextSize(16.0f);
        r72.setMinHeight(dp(52));
        r72.setChecked(this.engine.notificationsOn());
        r72.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: com.meshmessenger.app.MainActivity.36
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$showSettings$34(compoundButton, z);
            }
        });
        linearLayoutCard3.addView(r72);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0 && this.engine.notificationsOn()) {
            TextView textViewLabel5 = label("⚠ This phone is blocking notifications for Mesh Messenger, so new-message alerts will not show. Turn them on in the phone Settings → Apps → Mesh Messenger → Notifications.", 14, DANGER, true);
            textViewLabel5.setPadding(0, dp(6), 0, 0);
            linearLayoutCard3.addView(textViewLabel5);
        }
        TextView textViewLabel6 = label("On: the connection (automatic Home Assistant TCP proxy, or a direct device you picked) stays up in the background with a steady \"Listening for messages\" notification. If alerts are late overnight, set Mesh Messenger battery use to Unrestricted in the phone settings. Off: no background connection, no alerts while the app is closed.", 13, i2, false);
        textViewLabel6.setPadding(0, dp(6), 0, 0);
        linearLayoutCard3.addView(textViewLabel6);
        linearLayout.addView(linearLayoutCard3);
        LinearLayout linearLayoutCard2 = card();
        linearLayoutCard2.addView(sectionTitle("Read aloud"));
        Switch r7 = new Switch(this);
        r7.setText("Read new messages out loud");
        r7.setTextColor(i);
        r7.setTextSize(16.0f);
        r7.setMinHeight(dp(52));
        r7.setChecked(this.engine.autoReadOn());
        r7.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() { // from class: com.meshmessenger.app.MainActivity.33
            @Override // android.widget.CompoundButton.OnCheckedChangeListener
            public final void onCheckedChanged(CompoundButton compoundButton, boolean z) {
                MainActivity.this.lambda$showSettings$32(compoundButton, z);
            }
        });
        linearLayoutCard2.addView(r7);
        i2 = MUTED;
        TextView textViewLabel4 = label("Off by default. On: each new message is read out loud with the sender's name. Your own messages are never read out automatically. For reading while the app is closed, notifications below must also be on. Tap 🔊 Hear it under any message to hear just that one.", 13, i2, false);
        textViewLabel4.setPadding(0, dp(6), 0, dp(12));
        linearLayoutCard2.addView(textViewLabel4);
        Button buttonPlainButton4 = plainButton("🔊 Hear a test message");
        buttonPlainButton4.setContentDescription("Hear a test message read out loud");
        buttonPlainButton4.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        buttonPlainButton4.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.34
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                MainActivity.this.lambda$showSettings$33(view);
            }
        });
        linearLayoutCard2.addView(buttonPlainButton4);
        Button buttonPlainButton5 = plainButton("Reading speed: " + speechRateLabel());
        buttonPlainButton5.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        buttonPlainButton5.setContentDescription("Change reading speed");
        buttonPlainButton5.setOnClickListener(new View.OnClickListener() { // from class: com.meshmessenger.app.MainActivity.35
            @Override // android.view.View.OnClickListener
            public final void onClick(View view) {
                float fSpeechRate = MainActivity.this.engine.speechRate();
                MainActivity.this.engine.setSpeechRate(fSpeechRate < 0.9f ? 1.0f : fSpeechRate < 1.1f ? 1.2f : 0.8f);
                MainActivity.this.showSettings();
            }
        });
        LinearLayout.LayoutParams layoutParams3 = new LinearLayout.LayoutParams(-1, -2);
        layoutParams3.topMargin = dp(8);
        buttonPlainButton5.setLayoutParams(layoutParams3);
        linearLayoutCard2.addView(buttonPlainButton5);
        linearLayout.addView(linearLayoutCard2);
        LinearLayout linearLayoutCard4 = card();
        linearLayoutCard4.addView(sectionTitle("About & diagnostics"));
        linearLayoutCard4.addView(label("Mesh Messenger version 1.33\nAutomatic Home Assistant TCP proxy only — direct Wi-Fi/Bluetooth only when you pick a device above. Separate chats per channel and person, and a node map. Your username is shown on every message you send. Public Access accounts and locked groups work over the Meshtastic mesh only. No internet.", 14, i, false));
        Button diagButton = plainButton("Copy connection diagnostics");
        LinearLayout.LayoutParams diagParams = new LinearLayout.LayoutParams(-1, -2);
        diagParams.topMargin = dp(12);
        diagButton.setLayoutParams(diagParams);
        diagButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Mesh Messenger diagnostics",
                            MainActivity.this.direct.diagnostics()));
                    Toast.makeText(MainActivity.this,
                            "Diagnostics copied. Paste them in a message to share.", 1).show();
                }
            }
        });
        linearLayoutCard4.addView(diagButton);
        Button policyButton = plainButton("Read the policy");
        LinearLayout.LayoutParams policyParams =
                new LinearLayout.LayoutParams(-1, -2);
        policyParams.topMargin = dp(8);
        policyButton.setLayoutParams(policyParams);
        policyButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                showPolicy();
            }
        });
        linearLayoutCard4.addView(policyButton);
        linearLayout.addView(linearLayoutCard4);
        setShellContent(linearLayoutRootLayout, "settings");
    }

    public void lambda$showSettings$32(CompoundButton compoundButton, boolean z) {
        this.engine.setAutoReadOn(z);
        if (!z) {
            this.engine.stopSpeaking();
        }
    }

    public void lambda$showSettings$33(View view) {
        if (this.engine.speakTest() == 2) {
            Toast.makeText(this, "Text-to-speech isn't available on this phone.", 1).show();
        }
    }

    public void lambda$showSettings$34(CompoundButton compoundButton, boolean z) {
        this.engine.setNotificationsOn(z);
        if (z) {
            requestNotificationPermission();
            this.switcher.start();
        } else if (!this.engine.appForeground) {
            this.direct.stop();
        }
        ensureService();
    }

    public void lambda$showSettings$35(View view) {
        this.direct.reconnectDirect();
        Toast.makeText(this, "Looking for Home Assistant (TCP proxy)…", 0).show();
        this.switcher.start();
        ensureService();
    }

    private void goChatGuarded() {
        this.direct.stopScan();
        this.direct.stopWifiDiscovery();
        if (this.engine.username().isEmpty()) {
            showUsername();
        } else {
            showChat();
        }
    }

    @Override // android.app.Activity
    public void onBackPressed() {
        if ("chat".equals(this.screen) && this.chatThreadOpen) {
            this.chatThreadOpen = false;
            showChat();
        } else if ("meshadmin".equals(this.screen)) {
            showLockedGroups();
        } else if ("locked".equals(this.screen)) {
            showSettings();
        } else if ("settings".equals(this.screen)
                || "map".equals(this.screen)) {
            goChatGuarded();
        } else {
            super.onBackPressed();
        }
    }
}
