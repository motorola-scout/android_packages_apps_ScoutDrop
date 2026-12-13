package local.scout.drop;

import android.app.Activity;
import android.app.AlarmManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int RECEIVE_PERMISSIONS = 1;
    private static final int ENABLE_BLUETOOTH = 2;
    private static final int STARTUP_PERMISSIONS = 3;
    private TextView state, stats;
    private Button alarms, receive, diagnostics;
    private Switch master;
    private EditText name;
    private int taps;
    private boolean receiveStarting, statsLoading;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        DropClient.init(this);
        if (getActionBar() != null) getActionBar().hide();

        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setFocusableInTouchMode(true);
        scroll.addView(content);
        setContentView(scroll);
        Insets.fit(this, scroll, dp(20));

        heading(content, "Scout Drop", 28);
        copy(content, "Send files and links to nearby Apple devices from Android’s Share menu.");

        heading(content, "Receive with AirDrop", 20);
        copy(content, "Make this phone visible to everyone nearby for 10 minutes. You can turn visibility off anytime.");
        state = copy(content, "");
        receive = new Button(this);
        content.addView(receive);
        receive.setOnClickListener(v -> {
            if (visibleUntil() > SystemClock.elapsedRealtime()) {
                DropService.command(this, DropService.RECEIVE_OFF);
                return;
            }
            startReceiving();
        });
        alarms = new Button(this);
        alarms.setText("Allow alarms for timed receiving");
        content.addView(alarms);
        alarms.setOnClickListener(v -> startActivity(new Intent(
            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
            Uri.parse("package:" + getPackageName()))));

        heading(content, "Settings", 20);
        master = new Switch(this);
        master.setText("Scout Drop enabled");
        master.setMinHeight(dp(48));
        master.setChecked(DropService.prefs(this).getBoolean("enabled", true));
        content.addView(master);
        master.setOnCheckedChangeListener((v, enabled) -> {
            DropService.prefs(this).edit().putBoolean("enabled", enabled).apply();
            if (!enabled && (receiveStarting || visibleUntil() > SystemClock.elapsedRealtime())) {
                DropService.command(this, DropService.RECEIVE_OFF);
            }
            refresh();
        });

        TextView nameLabel = copy(content, "Device name");
        name = new EditText(this);
        name.setId(View.generateViewId());
        nameLabel.setLabelFor(name.getId());
        name.setSingleLine();
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setText(DropService.deviceName(this));
        content.addView(name);
        name.setOnFocusChangeListener((v, focus) -> { if (!focus) saveName(); });
        name.setOnEditorActionListener((v, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE) saveName();
            return false;
        });
        copy(content, "A name change appears the next time receiving starts.");

        diagnostics = new Button(this);
        diagnostics.setText("Show transfer diagnostics");
        content.addView(diagnostics);
        stats = copy(content, "");
        stats.setVisibility(View.GONE);
        diagnostics.setOnClickListener(v -> {
            if (stats.getVisibility() == View.VISIBLE) {
                stats.setVisibility(View.GONE);
                diagnostics.setText("Show transfer diagnostics");
                return;
            }
            stats.setText("Loading diagnostics…");
            stats.setVisibility(View.VISIBLE);
            diagnostics.setText("Hide transfer diagnostics");
            if (statsLoading) return;
            statsLoading = true;
            new Thread(() -> {
                DropClient.Result r = DropClient.run("stats");
                runOnUiThread(() -> {
                    statsLoading = false;
                    if (!isDestroyed()) stats.setText(r.ok() ? summary(r.out)
                        : "Transfer diagnostics unavailable.");
                });
            }, "scoutdrop-diagnostics").start();
        });
        TextView version = copy(content, "Scout Drop 1.0");
        version.setPadding(0, dp(16), 0, dp(8));
        version.setOnClickListener(v -> {
            if (++taps >= 7) {
                taps = 0;
                startActivity(new Intent(this, DeveloperActivity.class));
            }
        });
        content.requestFocus();
        refresh();
        if (b == null) {
            ArrayList<String> missing = missingReceivePermissions();
            if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), STARTUP_PERMISSIONS);
        }
    }

    private void saveName() {
        String value = name.getText().toString().trim();
        if (value.isEmpty()) {
            if (name.hasFocus()) name.setError("Enter a device name");
            return;
        }
        name.setError(null);
        DropService.prefs(this).edit().putString("name", value).apply();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private TextView copy(LinearLayout parent, String s) {
        TextView view = new TextView(this);
        view.setText(s);
        view.setTextSize(16);
        view.setPadding(0, dp(4), 0, dp(8));
        parent.addView(view);
        return view;
    }
    private void heading(LinearLayout parent, String text, int size) {
        TextView view = copy(parent, text);
        view.setTextSize(size);
        view.setTypeface(null, Typeface.BOLD);
        view.setAccessibilityHeading(true);
        view.setPadding(0, dp(12), 0, dp(4));
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); ui.postDelayed(this, 1000); }
    };
    @Override public void onResume() { super.onResume(); ui.removeCallbacks(tick); ui.post(tick); }
    @Override public void onPause() { ui.removeCallbacks(tick); super.onPause(); }

    private long visibleUntil() {
        return DropService.prefs(this).getLong("receive_until", 0L);
    }

    private boolean canScheduleAlarms() {
        return Build.VERSION.SDK_INT < 31 || getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }

    private void refresh() {
        boolean enabled = master.isChecked();
        long left = (visibleUntil() - SystemClock.elapsedRealtime() + 999) / 1000;
        boolean active = left > 0;
        if (active) receiveStarting = false;
        receive.setEnabled(enabled && !receiveStarting && (active || canScheduleAlarms()));
        receive.setText(active ? "Stop receiving" : "Start receiving");
        alarms.setVisibility(enabled && !active && !canScheduleAlarms() ? View.VISIBLE : View.GONE);
        if (!enabled) state.setText("Scout Drop is off.");
        else if (active) state.setText("Visibility window: " + String.format(Locale.getDefault(),
            "%d:%02d left", left / 60, left % 60) + "\n" + DropService.status);
        else if (receiveStarting) state.setText("Starting receiving…");
        else state.setText("Not visible · " + DropService.status);
    }

    private ArrayList<String> missingReceivePermissions() {
        ArrayList<String> missing = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            addIfMissing(missing, android.Manifest.permission.BLUETOOTH_ADVERTISE);
            addIfMissing(missing, android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33) {
            addIfMissing(missing, android.Manifest.permission.NEARBY_WIFI_DEVICES);
            addIfMissing(missing, android.Manifest.permission.POST_NOTIFICATIONS);
        } else {
            addIfMissing(missing, android.Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return missing;
    }

    private void addIfMissing(ArrayList<String> list, String permission) {
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) list.add(permission);
    }

    private void startReceiving() {
        if (!master.isChecked() || !canScheduleAlarms()) return;
        ArrayList<String> missing = missingReceivePermissions();
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), RECEIVE_PERMISSIONS);
            return;
        }
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        BluetoothAdapter bt = manager == null ? null : manager.getAdapter();
        if (bt == null) {
            Toast.makeText(this, "Bluetooth is unavailable on this phone", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            if (!bt.isEnabled()) {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH);
                return;
            }
            if (name.getText().toString().trim().isEmpty()) {
                name.requestFocus();
                name.setError("Enter a device name");
                return;
            }
            saveName();
            receiveStarting = true;
            DropService.command(this, DropService.RECEIVE_ON);
            refresh();
            ui.postDelayed(() -> { receiveStarting = false; if (!isDestroyed()) refresh(); }, 4000);
        } catch (RuntimeException e) {
            receiveStarting = false;
            refresh();
            Toast.makeText(this, "Couldn’t start receiving. Check Bluetooth and permissions.",
                Toast.LENGTH_LONG).show();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(requestCode, permissions, grants);
        if (requestCode != RECEIVE_PERMISSIONS && requestCode != STARTUP_PERMISSIONS) return;
        if (!missingReceivePermissions().isEmpty()) {
            Toast.makeText(this, "Allow nearby-device access and notifications in App info to receive.",
                Toast.LENGTH_LONG).show();
            return;
        }
        // The first-launch prompt must not turn receiving on by itself.
        if (requestCode == RECEIVE_PERMISSIONS) startReceiving();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != ENABLE_BLUETOOTH) return;
        if (resultCode == RESULT_OK) startReceiving();
        else Toast.makeText(this, "Bluetooth must be on to receive.", Toast.LENGTH_SHORT).show();
    }

    /** One readable line per fact instead of the daemon's raw stats JSON. */
    static String summary(String json) {
        try { org.json.JSONObject o=new org.json.JSONObject(json); StringBuilder b=new StringBuilder();
            boolean active=o.optString("driver").contains("active=1");
            b.append("Radio: ").append(active?"on":"off");
            if(!o.isNull("mode")) b.append(" (").append(o.optString("mode")).append(o.isNull("freq")?"":", "+o.opt("freq")+" MHz").append(')');
            b.append("\nNearby devices: ").append(o.optJSONArray("peers")==null?0:o.optJSONArray("peers").length());
            b.append("\nTransfers this session: ").append(o.optInt("transfers"));
            if(!o.isNull("last_transfer")) b.append("\nLast transfer: ").append(o.opt("last_transfer"));
            return b.toString();
        } catch (Exception e) { return json; } }
}
