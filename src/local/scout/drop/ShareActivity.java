package local.scout.drop;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;

public final class ShareActivity extends Activity {
    private static final int MAX_BROWSES = 8;
    private static final long KICK_MS = 20000L;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ArrayList<Uri> uris = new ArrayList<>();
    private final HashSet<String> seen = new HashSet<>();
    private LinearLayout peers;
    private TextView status;
    private Button action, close;
    private DropClient browse;
    private String url, requestId;
    private int browses, discovery;
    private boolean ble, radioHeld, sending, closed, delivered;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        DropClient.init(this);
        setTitle("Send with AirDrop");
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(16), dp(20), dp(12));
        scroll.addView(content);
        setContentView(scroll);

        Intent i = getIntent();
        if (Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) {
            ArrayList<Uri> shared = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (shared != null) uris.addAll(shared);
        } else {
            Uri shared = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (shared != null) uris.add(shared);
            else {
                String link = i.getStringExtra(Intent.EXTRA_TEXT);
                if (link != null && (link.startsWith("https://") || link.startsWith("http://"))) url = link;
            }
        }
        TextView title = new TextView(this);
        title.setText("Send with AirDrop");
        title.setTextSize(24);
        title.setTypeface(null, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        content.addView(title);
        TextView details = new TextView(this);
        details.setText(url != null ? "1 link" : uris.size() == 1 ? "1 file"
                : uris.isEmpty() ? "No files or link" : uris.size() + " files");
        details.setPadding(0, dp(4), 0, dp(12));
        content.addView(details);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);
        peers = new LinearLayout(this);
        peers.setOrientation(LinearLayout.VERTICAL);
        content.addView(peers);
        action = new Button(this);
        content.addView(action);
        close = new Button(this);
        close.setText("Close");
        close.setOnClickListener(v -> finish());
        content.addView(close);

        IntentFilter filter = new IntentFilter(DropService.STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(updates, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(updates, filter, "local.scout.drop.permission.CONTROL", null);

        if (state != null && state.getBoolean("sending")) {
            requestId = state.getString("requestId");
            sending = true;
            status.setText(state.getCharSequence("status", "Sending…"));
            showCancel();
        } else if (state != null && state.getBoolean("delivered")) {
            delivered = true;
            status.setText(state.getCharSequence("status", "Sent"));
            action.setVisibility(Button.GONE);
        } else if (uris.isEmpty() && url == null) {
            status.setText("Share a file or an HTTP link from another app.");
            action.setVisibility(Button.GONE);
        } else if (!DropService.prefs(this).getBoolean("enabled", true)) {
            status.setText("Scout Drop is off. Turn it on to share.");
            setAction("Open Scout Drop", () -> {
                startActivity(new Intent(this, MainActivity.class));
                finish();
            });
        } else startDiscovery();
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private void setAction(String label, Runnable callback) {
        action.setText(label);
        action.setVisibility(Button.VISIBLE);
        action.setEnabled(true);
        action.setOnClickListener(v -> callback.run());
    }

    private void startDiscovery() {
        stopDiscovery();
        int attempt = ++discovery;
        peers.removeAllViews();
        seen.clear();
        browses = 0;
        action.setVisibility(Button.GONE);
        status.setText("Looking for nearby devices. Open AirDrop on the receiving device.");
        Conflicts.check(this, why -> {
            if (closed || sending || discovery != attempt) return;
            if (why != null) { discoveryFailed(why); return; }
            Ble.start(this);
            ble = true;
            Ble.kick(this);
            ui.postDelayed(kicker, KICK_MS);
            RadioQueue.acquire(() -> {
                DropClient.Result start = DropClient.run("start");
                if (start.ok()) return null;
                return "Couldn’t start discovery. Check Bluetooth and Wi-Fi.";
            }, error -> ui.post(() -> {
                if (closed || sending || discovery != attempt) {
                    if (error == null) RadioQueue.release(() -> DropClient.run("stop"));
                    return;
                }
                if (error == null) {
                    radioHeld = true;
                    browse(attempt);
                } else discoveryFailed(error);
            }));
        });
    }

    private final Runnable kicker = new Runnable() {
        @Override public void run() {
            if (closed || sending || !ble) return;
            Ble.kick(ShareActivity.this);
            ui.postDelayed(this, KICK_MS);
        }
    };

    private void stopDiscovery() {
        ++discovery;
        ui.removeCallbacks(kicker);
        if (browse != null) { browse.close(); browse = null; }
        if (ble) { Ble.stop(); ble = false; }
        if (radioHeld) {
            radioHeld = false;
            RadioQueue.release(() -> DropClient.run("stop"));
        }
    }

    private void discoveryFailed(String message) {
        stopDiscovery();
        status.setText(message);
        setAction("Search again", this::startDiscovery);
    }

    private void browse(int attempt) {
        browses++;
        browse = DropClient.stream(new DropClient.Listener() {
            @Override public void onEvent(JSONObject event) {
                if ("found".equals(event.optString("event"))) {
                    ui.post(() -> { if (discovery == attempt && !sending && !closed) peer(event); });
                }
            }

            @Override public void onExit(int code, String error) {
                ui.post(() -> {
                    if (closed || sending || discovery != attempt) return;
                    if (code != 0) {
                        discoveryFailed("Discovery stopped. Check Bluetooth and Wi-Fi, then try again.");
                    } else if (browses < MAX_BROWSES) {
                        if (seen.isEmpty()) Ble.kick(ShareActivity.this);
                        browse(attempt);
                    } else if (seen.isEmpty()) {
                        discoveryFailed("No devices found. Check AirDrop visibility and try again.");
                    } else {
                        setAction("Search again", ShareActivity.this::startDiscovery);
                    }
                });
            }
        }, "browse", "15");
    }

    private void peer(JSONObject event) {
        String id = event.optString("id");
        String target = id.length() == 17 ? id : event.optString("addr", id);
        String name = event.optString("name", target);
        if (target.isEmpty() || !seen.add(target)) return;
        status.setText("Choose a device. The recipient will be asked to accept.");
        Button button = new Button(this);
        button.setText(name);
        button.setAllCaps(false);
        peers.addView(button);
        button.setOnClickListener(v -> startSend(target, name));
    }

    private void startSend(String target, String name) {
        if (sending || closed || delivered) return;
        sending = true;
        requestId = UUID.randomUUID().toString();
        // Ignore late discovery callbacks immediately; keep the advert until the service
        // acquires its own reference or completes the request.
        ++discovery;
        ui.removeCallbacks(kicker);
        if (browse != null) { browse.close(); browse = null; }
        peers.removeAllViews();
        status.setText("Preparing to send to " + name + "…");
        Intent intent = new Intent(this, DropService.class).setAction(DropService.SEND)
                .putExtra(DropService.EXTRA_REQUEST, requestId)
                .putExtra(DropService.EXTRA_TARGET, target)
                .putExtra(DropService.EXTRA_NAME, name)
                .putParcelableArrayListExtra(DropService.EXTRA_FILES, uris)
                .putExtra(DropService.EXTRA_URL, url)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (!uris.isEmpty()) {
            ClipData clip = ClipData.newRawUri("files", uris.get(0));
            for (int j = 1; j < uris.size(); j++) clip.addItem(new ClipData.Item(uris.get(j)));
            intent.setClipData(clip);
        }
        try {
            startForegroundService(intent);
            showCancel();
        } catch (RuntimeException e) {
            finishSend("failed", "Couldn’t start this share. Check permissions and try again.");
        }
    }

    private void showCancel() {
        close.setText("Close window");
        setAction("Cancel send", () -> {
            try {
                DropService.command(this, DropService.CANCEL_SEND, requestId);
                status.setText("Cancelling…");
            } catch (RuntimeException e) {
                status.setText("Couldn’t request cancellation. Try again.");
            }
        });
    }

    private final BroadcastReceiver updates = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!sending || closed || requestId == null
                    || !requestId.equals(intent.getStringExtra(DropService.EXTRA_REQUEST))) return;
            String message = intent.getStringExtra("progress");
            String result = intent.getStringExtra("sendResult");
            if (result != null) finishSend(result, message);
            else if (message != null) status.setText(message);
        }
    };

    private void finishSend(String result, String message) {
        sending = false;
        delivered = "delivered".equals(result);
        stopDiscovery();
        status.setText(message == null ? (delivered ? "Sent" : "Send ended") : message);
        close.setText(delivered ? "Done" : "Close");
        if (delivered) action.setVisibility(Button.GONE);
        else setAction("Choose a device again", this::startDiscovery);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("sending", sending);
        state.putBoolean("delivered", delivered);
        state.putString("requestId", requestId);
        state.putCharSequence("status", status.getText());
    }

    @Override protected void onDestroy() {
        closed = true;
        unregisterReceiver(updates);
        stopDiscovery();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
