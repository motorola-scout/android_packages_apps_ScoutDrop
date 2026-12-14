package local.scout.drop;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.service.quicksettings.TileService;
import android.util.Log;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Owns the radio and the owly processes: the receiver while "receive" is
 * on, and one send at a time. Everything the user sees outside the app is
 * a notification from here.
 */
public final class DropService extends Service {
    private static final long MAC_WAKE_MS = 4000;
    /** Conflict cancels wait for the daemon; don't sit on "Cancelling…" forever. */
    private static final long CANCEL_TIMEOUT_MS = 10000;
    static final String RECEIVE_ON = "local.scout.drop.RECEIVE_ON";
    static final String RECEIVE_OFF = "local.scout.drop.RECEIVE_OFF";
    static final String SEND = "local.scout.drop.SEND";
    static final String CANCEL_SEND = "local.scout.drop.CANCEL_SEND";
    static final String ACCEPT = "local.scout.drop.ACCEPT";
    static final String DECLINE = "local.scout.drop.DECLINE";
    static final String STATE_CHANGED = "local.scout.drop.STATE";

    static final String EXTRA_TARGET = "target", EXTRA_NAME = "name",
        EXTRA_FILES = "files", EXTRA_URL = "url", EXTRA_REQUEST = "request";

    private static final String CH_STATUS = "status", CH_ASK = "ask", CH_DONE = "done";
    private static final int ID_FG = 1, ID_ASK = 2, ID_SEND = 3;
    private static int nextId = 100;

    /** What the UI shows; written from the service only. */
    static volatile String status = "Off";
    static volatile boolean receiving;

    private final Handler main = new Handler(Looper.getMainLooper());
    private NotificationManager nm;
    private DropClient receiver;
    // Main thread only. Each callback belongs to one request, even across cancel/retry.
    private static final class SendRequest {
        final String id;
        boolean advertising, cancelling, radio;
        DropClient client;
        Runnable terminal, giveUp;
        SendRequest(String id) { this.id = id; }
    }
    private SendRequest currentSend;
    private int sendStartsInFlight;
    private boolean destroyed;
    private int failures;
    private int lastStartId;
    private final ReceiveGate receiveGate = new ReceiveGate();
    /** This service holds one radio reference for the receiver. */
    private boolean receiveRadio;
    private Runnable receiveRestart;
    private final android.content.BroadcastReceiver coexist = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a=i.getAction(); String why=null;
            if (android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED.equals(a)) {
                if (i.getIntExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE,-1)==android.bluetooth.BluetoothAdapter.STATE_ON) Ble.onBluetoothOn(c);
                return;
            }
            if (Intent.ACTION_AIRPLANE_MODE_CHANGED.equals(a) && i.getBooleanExtra("state",false)) why="Airplane mode is on";
            if ("android.net.wifi.WIFI_AP_STATE_CHANGED".equals(a) && i.getIntExtra("wifi_state",0)==13) why="Hotspot is active";
            if (android.net.wifi.p2p.WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                android.net.NetworkInfo n=i.getParcelableExtra(android.net.wifi.p2p.WifiP2pManager.EXTRA_NETWORK_INFO);
                if(n!=null && n.isConnected()) why="Wi-Fi Direct is active";
            }
            if (why != null) {
                stopReceiver();
                if (currentSend != null) cancelSend(currentSend);
                else new Thread(() -> DropClient.run("cancel")).start();
                setStatus("Stopped: " + why);
            }
        }
    };

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("drop", MODE_PRIVATE);
    }

    static String deviceName(Context c) {
        return prefs(c).getString("name", "Scout");
    }

    static void command(Context c, String action) {
        command(c, action, null);
    }

    static void command(Context c, String action, String requestId) {
        c.startForegroundService(new Intent(c, DropService.class).setAction(action)
                .putExtra(EXTRA_REQUEST, requestId));
    }

    @Override public void onCreate() {
        super.onCreate();
        DropClient.init(this);
        android.content.IntentFilter filter=new android.content.IntentFilter();
        filter.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
        filter.addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
        filter.addAction(android.net.wifi.p2p.WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(coexist,filter,Context.RECEIVER_EXPORTED);
        else registerReceiver(coexist,filter);
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH_STATUS, "AirDrop status", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel ask = new NotificationChannel(CH_ASK, "Incoming AirDrop", NotificationManager.IMPORTANCE_HIGH);
        ask.enableVibration(true);
        nm.createNotificationChannel(ask);
        nm.createNotificationChannel(new NotificationChannel(CH_DONE, "Finished transfers", NotificationManager.IMPORTANCE_DEFAULT));
    }

    @Override public void onDestroy() {
        destroyed = true;
        unregisterReceiver(coexist);
        main.removeCallbacks(expire);
        if (receiveRestart != null) main.removeCallbacks(receiveRestart);
        clearSend();
        receiveGate.stop();
        if (receiving) Ble.stop();
        receiving = false;
        if (receiver != null) {
            receiver.close();
            receiver = null;
        }
        // A start still queued releases its own hold from its callback.
        if (receiveRadio) {
            receiveRadio = false;
            releaseRadio();
        }
        prefs(this).edit().putBoolean("receive", false).putLong("receive_until", 0).apply();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        foreground();
        if(intent==null){stopSelf(startId);return START_NOT_STICKY;}
        String action = intent.getAction();
        if (action == null) action = RECEIVE_ON;
        switch (action) {
            case RECEIVE_ON:
                int generation = receiveGate.onRequest();
                if (generation == 0) {
                    // Already checking, starting, or receiving. Don't bump the
                    // generation out from under the attempt in flight.
                    joinReceive();
                    break;
                }
                Conflicts.check(this, why -> {
                    if (destroyed || !receiveGate.current(generation)) {
                        if (!destroyed) finishIdleReceive();
                        return;
                    }
                    if (why != null) {
                        stopReceiver("Stopped: " + why);
                        done("Scout Drop unavailable", why, null);
                        return;
                    }
                    continueReceive(generation);
                });
                break;
            case RECEIVE_OFF:
                prefs(this).edit().putBoolean("receive", false).apply();
                stopReceiver();
                break;
            case SEND:
                startSend(intent);
                break;
            case CANCEL_SEND:
                if (currentSend == null) {
                    // A stale notification must not shut down discovery or a receive
                    // attempt that has not taken a send. stopIfIdle leaves the radio
                    // to whoever still holds it.
                    stopIfIdle();
                } else if (java.util.Objects.equals(currentSend.id, intent.getStringExtra(EXTRA_REQUEST))) {
                    cancelSend(currentSend);
                }
                break;
            case ACCEPT:
            case DECLINE:
                nm.cancel(ID_ASK);
                if (receiver != null) receiver.send(ACCEPT.equals(action) ? "accept" : "decline");
                else stopIfIdle();
                break;
        }
        return START_NOT_STICKY;
    }

    // ---- receive ---------------------------------------------------------

    private final Runnable expire = () -> { prefs(this).edit().putBoolean("receive", false).apply(); stopReceiver(); };

    /** A duplicate RECEIVE_ON refreshes the window or repairs a missing receiver. */
    private void joinReceive() {
        ReceiveGate.Phase phase = receiveGate.phase();
        if (phase == ReceiveGate.Phase.CHECKING) return;
        if (phase != ReceiveGate.Phase.STARTING && phase != ReceiveGate.Phase.RUNNING) return;
        armReceiveWindow();
        if (phase == ReceiveGate.Phase.RUNNING && receiver == null) {
            if (receiveRestart != null) main.removeCallbacks(receiveRestart);
            int generation = receiveGate.generation();
            if (receiveGate.restart(generation)) startRadio(generation);
        }
    }

    private void continueReceive(int generation) {
        if (!prefs(this).getBoolean("enabled", true)) {
            abortReceive(generation, "Scout Drop is off", null, null, null);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 31 && !getSystemService(AlarmManager.class).canScheduleExactAlarms()) {
            abortReceive(generation, "Allow alarms and reminders in Scout Drop settings to receive",
                "Scout Drop needs alarm access", "Open Scout Drop to allow alarms and reminders",
                new Intent(this, MainActivity.class));
            return;
        }
        if (!receiveGate.acceptCheck(generation)) {
            finishIdleReceive();
            return;
        }
        receiving = true;
        armReceiveWindow();
        Ble.start(this);
        startRadio(generation);
    }

    private void abortReceive(int generation, String status, String title, String text, Intent open) {
        if (receiveGate.current(generation) && receiveGate.phase() == ReceiveGate.Phase.CHECKING) receiveGate.stop();
        setStatus(status);
        if (title != null) done(title, text, open);
        stopIfIdle();
    }

    private void armReceiveWindow() {
        prefs(this).edit().putBoolean("receive", true).apply();
        failures = 0;
        long until = android.os.SystemClock.elapsedRealtime() + 600000;
        getSystemService(AlarmManager.class).setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, until, self(RECEIVE_OFF));
        prefs(this).edit().putLong("receive_until", until).apply();
        main.removeCallbacks(expire);
        main.postDelayed(expire, 600000);
    }

    private void startRadio(int generation) {
        setStatus("Starting AirDrop…");
        // A restart already holds one reference. Start again in case the daemon
        // dropped the link, but don't take a second hold.
        if (receiveRadio) {
            RadioQueue.enqueue(() -> {
                DropClient.Result up = DropClient.run("start");
                String error = up.ok() ? null
                    : (up.err == null || up.err.isEmpty() ? "Couldn't start receiving" : up.err);
                main.post(() -> finishRadioStart(generation, error, false));
            });
            return;
        }
        RadioQueue.acquire(() -> {
            DropClient.Result up = DropClient.run("start");
            if (up.ok()) return null;
            return up.err == null || up.err.isEmpty() ? "Couldn't start receiving" : up.err;
        }, error -> main.post(() -> finishRadioStart(generation, error, true)));
    }

    private void finishRadioStart(int generation, String error, boolean acquired) {
        boolean held = acquired && error == null;
        if (destroyed) {
            receiving = false;
            if (held && !receiveRadio) releaseRadio();
            return;
        }
        if (!receiveGate.current(generation) || receiveGate.phase() != ReceiveGate.Phase.STARTING) {
            if (held && !receiveRadio) releaseRadio();
            finishIdleReceive();
            return;
        }
        if (error != null) {
            stopReceiver("Couldn't start receiving: " + error);
            return;
        }
        if (!receiveGate.acceptStart(generation)) {
            if (held) releaseRadio();
            finishIdleReceive();
            return;
        }
        receiveRadio = true;
        final DropClient[] self = new DropClient[1];
        self[0] = DropClient.stream(new DropClient.Listener() {
            @Override public void onEvent(JSONObject e) {
                main.post(() -> { if (!destroyed && receiver == self[0]) onReceiveEvent(e); });
            }
            @Override public void onExit(int code, String err) {
                main.post(() -> { if (!destroyed && receiver == self[0]) onReceiverExit(code, err); });
            }
        }, "receive", deviceName(this));
        receiver = self[0];
    }

    private void stopReceiver() { stopReceiver("Off"); }

    private void stopReceiver(String message) {
        receiveGate.stop();
        if (receiveRestart != null) main.removeCallbacks(receiveRestart);
        if (receiving) Ble.stop();
        receiving = false;
        getSystemService(AlarmManager.class).cancel(self(RECEIVE_OFF));
        main.removeCallbacks(expire);
        prefs(this).edit().putBoolean("receive",false).putLong("receive_until",0).apply();
        if (receiver != null) {
            receiver.close();
            receiver = null;
        }
        if (receiveRadio) {
            receiveRadio = false;
            releaseRadio();
        }
        nm.cancel(ID_ASK);
        setStatus(message);
        stopIfIdle();
    }

    private void finishIdleReceive() {
        if (receiveGate.phase() != ReceiveGate.Phase.IDLE || receiving || receiver != null) return;
        stopIfIdle();
    }

    private void onReceiverExit(int code, String err) {
        receiver = null;
        if (receiveGate.phase() != ReceiveGate.Phase.RUNNING) return;
        final int generation = receiveGate.generation();
        if (++failures <= 3) {
            setStatus("Restarting receiving…");
            if (receiveRestart != null) main.removeCallbacks(receiveRestart);
            receiveRestart = () -> {
                receiveRestart = null;
                if (receiver != null || !receiveGate.current(generation)) return;
                if (receiveGate.phase() == ReceiveGate.Phase.RUNNING && receiveGate.restart(generation))
                    startRadio(generation);
            };
            main.postDelayed(receiveRestart, 3000);
        } else stopReceiver("Receiving stopped: " + err);
    }

    private void onReceiveEvent(JSONObject e) {
        switch (e.optString("event")) {
            case "ready":
                failures = 0;
                setStatus("Visible as “" + e.optString("name") + "”");
                break;
            case "request":
                ask(e);
                break;
            case "accepted":
                nm.cancel(ID_ASK);
                setStatus("Receiving…");
                break;
            case "declined":
            case "withdrawn":
                nm.cancel(ID_ASK);
                setStatus("Visible as “" + deviceName(this) + "”");
                break;
            case "received":
                received(e);
                setStatus("Visible as “" + deviceName(this) + "”");
                break;
            case "urls":
                urls(e.optJSONArray("urls"));
                break;
            case "failed":
                done("Transfer failed", e.optString("reason"), null);
                setStatus("Visible as “" + deviceName(this) + "”");
                break;
        }
    }

    private void ask(JSONObject e) {
        String from = e.optString("from", "Someone");
        JSONObject offer = e.optJSONObject("offer");
        String what = "something";
        if (offer != null) {
            JSONArray files = offer.optJSONArray("files");
            JSONArray urls = offer.optJSONArray("urls");
            if (files != null && files.length() == 1) {
                JSONObject f = files.optJSONObject(0);
                what = "“" + f.optString("name") + "”" + size(f.optLong("size", -1));
            } else if (files != null) {
                long total = 0;
                for (int i = 0; i < files.length(); i++) total += Math.max(0, files.optJSONObject(i).optLong("size", 0));
                what = files.length() + " files" + size(total);
            } else if (urls != null && urls.length() > 0) {
                what = urls.optString(0);
            }
        }
        Notification n = new Notification.Builder(this, CH_ASK)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(from + " wants to AirDrop")
            .setContentText(what)
            .setStyle(new Notification.BigTextStyle().bigText(what))
            .setCategory(Notification.CATEGORY_CALL)
            .setTimeoutAfter(14000)
            .setAutoCancel(true)
            .addAction(new Notification.Action.Builder(null, "Decline", self(DECLINE)).build())
            .addAction(new Notification.Action.Builder(null, "Accept", self(ACCEPT)).build())
            .build();
        nm.notify(ID_ASK, n);
    }

    private void received(JSONObject event) {
        new Thread(() -> {
            JSONArray files=event.optJSONArray("files"), paths=event.optJSONArray("paths");
            String transfer=event.optString("transfer");
            ArrayList<Uri> pending=new ArrayList<>();
            try {
                int count=files!=null?files.length():(DropClient.debug() && paths!=null?paths.length():0);
                if(count==0) throw new java.io.IOException("Missing received files");
                for(int i=0;i<count;i++) {
                    JSONObject f=files!=null?files.getJSONObject(i):null;
                    String path=paths!=null?paths.optString(i):null;
                    String name=f!=null?f.optString("name","file"):new java.io.File(path).getName();
                    String mime=mimeFor(name,f!=null?f.optString("mime",null):null);
                    android.content.ContentValues values=new android.content.ContentValues();
                    values.put(android.provider.MediaStore.Downloads.DISPLAY_NAME,name);
                    values.put(android.provider.MediaStore.Downloads.MIME_TYPE,mime);
                    values.put(android.provider.MediaStore.Downloads.RELATIVE_PATH,"Download/AirDrop");
                    values.put(android.provider.MediaStore.Downloads.IS_PENDING,1);
                    Uri uri=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                    if(uri==null)throw new java.io.IOException("MediaStore insert failed");
                    pending.add(uri);
                    if(f!=null) {
                        try(android.os.ParcelFileDescriptor out=getContentResolver().openFileDescriptor(uri,"w")) {
                            if(out==null)throw new java.io.IOException("MediaStore open failed");
                            DropClient.fetch(transfer,i,out);
                        }
                    } else {
                        // The legacy root script writes its own files outside the app's
                        // scoped-storage ownership. Read them through the selected su transport.
                        Process cat=new ProcessBuilder("su","-c","cat -- "+Owly.quote(path))
                            .redirectError(new java.io.File("/dev/null")).start();
                        try(java.io.OutputStream out=getContentResolver().openOutputStream(uri);
                            java.io.InputStream in=cat.getInputStream()) {
                            if(out==null)throw new java.io.IOException("MediaStore open failed");
                            byte[] buf=new byte[65536];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);
                            if(cat.waitFor()!=0)throw new java.io.IOException("Legacy file read failed");
                        } finally { cat.destroy(); }
                    }
                }
                for(Uri uri:pending){android.content.ContentValues v=new android.content.ContentValues();v.put(android.provider.MediaStore.Downloads.IS_PENDING,0);if(getContentResolver().update(uri,v,null,null)!=1)throw new java.io.IOException("MediaStore publish failed");}
                if(files!=null){DropClient.Result ack=DropClient.run("ack",transfer);if(!ack.ok())throw new java.io.IOException("ack failed: "+ack.err);}
                main.post(()->done("Files received","Saved to Download/AirDrop",null));
            } catch(Exception ex) {
                for(Uri uri:pending) getContentResolver().delete(uri,null,null);
                main.post(()->done("Couldn't save received file",ex.toString(),null));
            }
        }).start();
    }

    private void urls(JSONArray urls) {
        if (urls == null) return;
        for (int i = 0; i < urls.length(); i++) {
            String u = urls.optString(i);
            Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            // Never opened by itself (owly's SEC-4): the user taps it.
            done("Link received", u, open);
        }
    }

    // ---- send ------------------------------------------------------------

    private void startSend(Intent intent) {
        String id = intent.getStringExtra(EXTRA_REQUEST);
        if (currentSend != null) {
            if (!java.util.Objects.equals(currentSend.id, id)) {
                sendState(id, "Another send is still running. Try this share again once it finishes.", "busy");
            }
            return;
        }
        SendRequest request = new SendRequest(id);
        currentSend = request;
        foreground();
        Conflicts.check(this, why -> {
            if (currentSend != request) return;
            if (why != null) {
                sendDone("Scout Drop unavailable", why, "failed");
                return;
            }
            prepareSend(request, intent);
        });
    }

    private void prepareSend(SendRequest request, Intent intent) {
        progress("Waiting for " + intent.getStringExtra(EXTRA_NAME) + "…", -1, -1);
        Ble.start(this);
        request.advertising = true;
        sendStartsInFlight++;
        RadioQueue.acquire(() -> {
            DropClient.Result up = DropClient.run("start");
            if (up.ok()) return null;
            return up.err == null || up.err.isEmpty() ? "Can't send" : up.err;
        }, error -> main.post(() -> {
            sendStartsInFlight--;
            boolean held = error == null;
            if (destroyed || currentSend != request) {
                // The start already ran. Drop the hold even if this service is gone,
                // unless a newer owner (discovery, receive) still needs the radio.
                if (held) releaseRadio();
                if (!destroyed) stopIfIdle();
                return;
            }
            if (error != null) { sendDone("Can't send", error, "failed"); return; }
            request.radio = true;
            // Give the Mac time to open its listener after a fresh advert.
            Ble.kick(this);
            main.postDelayed(() -> {
                if (currentSend == request) transmit(request, intent);
            }, MAC_WAKE_MS);
        }));
    }

    private void transmit(SendRequest request, Intent intent) {
        final String target = intent.getStringExtra(EXTRA_TARGET);
        final String name = intent.getStringExtra(EXTRA_NAME);
        final ArrayList<Uri> files = intent.getParcelableArrayListExtra(EXTRA_FILES);
        final String url = intent.getStringExtra(EXTRA_URL);
        DropClient.Listener listener = new DropClient.Listener() {
            String result;
            @Override public void onEvent(JSONObject e) { main.post(() -> {
                if (currentSend != request) return;
                switch (e.optString("event")) {
                    case "asking": progress("Waiting for " + name + " to accept…", -1, -1); break;
                    case "accepted": progress("Sending to " + name + "…", 0, 1); break;
                    case "progress": progress("Sending to " + name + "…", e.optLong("sent"), e.optLong("total")); break;
                    case "result":
                        result = e.optString("result");
                        if ("failed".equals(result)) result += ": " + e.optString("reason");
                        break;
                }
            }); }
            @Override public void onExit(int code, String err) { main.post(() -> {
                if (currentSend != request) return;
                Runnable complete = () -> {
                    if ("delivered".equals(result)) sendDone("Sent to " + name, null, "delivered");
                    else if ("declined".equals(result)) sendDone(name + " declined", null, "declined");
                    else if ("cancelled".equals(result) || "canceled".equals(result)) {
                        sendDone("Send cancelled", null, "cancelled");
                    } else sendDone("Couldn't send to " + name, result != null ? result : err, "failed");
                };
                if (request.cancelling) request.terminal = complete;
                else complete.run();
            }); }
        };
        request.client = url != null ? DropClient.stream(listener, "sendurl", target, url)
                                     : DropClient.sendFiles(listener, target, files);
    }

    /**
     * The sender's MIME type when it is specific; otherwise one from the file extension. macOS
     * labels many types (Markdown, source code, ...) only with a UTI, which arrives as
     * application/octet-stream, and MediaStore then files them without a usable type.
     */
    static String mimeFor(String name, String sent) {
        if (sent != null && !sent.isEmpty() && !"application/octet-stream".equals(sent)) return sent;
        int dot = name == null ? -1 : name.lastIndexOf('.');
        if (dot >= 0) {
            String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
            String m = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
            if (m != null) return m;
            switch (ext) {
                case "md": case "markdown": return "text/markdown";
                case "log": case "conf": case "ini": case "toml": case "yaml": case "yml": return "text/plain";
            }
        }
        return "application/octet-stream";
    }

    private void cancelSend(SendRequest request) {
        if (request.cancelling) return;
        if (request.client == null) {
            sendDone("Send cancelled", null, "cancelled");
            return;
        }
        request.cancelling = true;
        progress("Cancelling…", -1, -1);
        request.giveUp = () -> {
            if (currentSend != request) return;
            sendDone("Send cancelled", null, "cancelled");
        };
        main.postDelayed(request.giveUp, CANCEL_TIMEOUT_MS);
        request.client.cancelTransfer((prevented, error) -> main.post(() -> {
            if (currentSend != request) return;
            if (prevented || request.terminal != null) main.removeCallbacks(request.giveUp);
            request.cancelling = false;
            if (prevented) sendDone("Send cancelled", null, "cancelled");
            else if (request.terminal != null) request.terminal.run();
            else if (error != null) progress("Couldn't cancel. You can try again.", -1, -1);
        }));
    }

    private void clearSend() {
        if (currentSend == null) return;
        if (currentSend.giveUp != null) main.removeCallbacks(currentSend.giveUp);
        if (currentSend.advertising) Ble.stop();
        if (currentSend.radio) {
            currentSend.radio = false;
            releaseRadio();
        }
        if (currentSend.client != null) currentSend.client.close();
        currentSend = null;
        nm.cancel(ID_SEND);
    }

    private void sendDone(String title, String text, String outcome) {
        String id = currentSend.id;
        clearSend();
        // Remove the Cancel action if we still have to wait for daemon startup.
        if (sendStartsInFlight != 0 && !receiving) foreground();
        done(title, text, null);
        sendState(id, title + (text == null ? "" : ": " + text), outcome);
        stopIfIdle();
    }

    private void sendState(String id, String message, String outcome) {
        sendBroadcast(new Intent(STATE_CHANGED).setPackage(getPackageName())
                .putExtra(EXTRA_REQUEST, id).putExtra("progress", message).putExtra("sendResult", outcome));
    }

    private long lastProgress;

    private void progress(String title, long sent, long total) {
        long now = System.currentTimeMillis();
        if (sent >= 0 && sent < total && now - lastProgress < 400) return;
        lastProgress = now;
        Notification.Builder b = new Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Cancel", sendCancelIntent()).build());
        if (total > 0) {
            int pct = (int) (sent * 100 / total);
            b.setProgress(100, pct, false).setContentText(size(sent).trim() + " of " + size(total).trim());
        } else {
            b.setProgress(0, 0, true);
        }
        nm.notify(ID_SEND, b.build());
        sendState(currentSend.id, title + (total > 0 ? " " + size(sent) + " /" + size(total) : ""), null);
    }

    // ---- plumbing --------------------------------------------------------

    private void done(String title, String text, Intent open) {
        Notification.Builder b = new Notification.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setAutoCancel(true);
        if (text != null && !text.isEmpty()) b.setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        if (open != null) b.setContentIntent(PendingIntent.getActivity(this, nextId, open,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        nm.notify(nextId++, b.build());
    }

    private PendingIntent sendCancelIntent() {
        String id = currentSend.id;
        Intent intent = new Intent(this, DropService.class).setAction(CANCEL_SEND)
                .setData(Uri.fromParts("scoutdrop-send", id == null ? "legacy" : id, null))
                .putExtra(EXTRA_REQUEST, id);
        return PendingIntent.getForegroundService(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent self(String action) {
        return PendingIntent.getForegroundService(this, action.hashCode(),
            new Intent(this, DropService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * The foreground notification describes what the service is doing right now: receiving
     * (with Turn off), sending only (with Cancel), or briefly starting up (no action). It must
     * never show the receive status "Off" next to a "Turn off" button while a send runs.
     */
    private void foreground() {
        Intent open = new Intent(this, MainActivity.class);
        Notification.Builder b = new Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        if (receiving) {
            b.setContentTitle("AirDrop receiving").setContentText(status)
             .addAction(new Notification.Action.Builder(null, "Turn off", self(RECEIVE_OFF)).build());
        } else if (currentSend != null) {
            b.setContentTitle("AirDrop").setContentText("Sending\u2026")
             .addAction(new Notification.Action.Builder(null, "Cancel", sendCancelIntent()).build());
        } else {
            b.setContentTitle("AirDrop").setContentText("Starting\u2026");
        }
        startForeground(ID_FG, b.build());
    }

    private void setStatus(String s) {
        status = s;
        Log.i(Owly.TAG, "status: " + s);
        if (receiving || currentSend != null) foreground();
        sendBroadcast(new Intent(STATE_CHANGED).setPackage(getPackageName()));
        try {
            TileService.requestListeningState(this, new ComponentName(this, ReceiveTile.class));
        } catch (Exception ignored) { }
    }

    private void releaseRadio() {
        RadioQueue.release(() -> DropClient.run("stop"));
    }

    private void stopIfIdle() {
        // Leave the radio to whoever still holds it (a picker, a receive, a send).
        // stopSelf(startId) keeps the service if a newer command, such as a second
        // tap, has already been delivered.
        if (receiver == null && currentSend == null && sendStartsInFlight == 0 && !receiving
                && receiveGate.phase() == ReceiveGate.Phase.IDLE) {
            sendBroadcast(new Intent(STATE_CHANGED).setPackage(getPackageName()));
            try {
                TileService.requestListeningState(this, new ComponentName(this, ReceiveTile.class));
            } catch (Exception ignored) { }
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(lastStartId);
        }
    }

    static String size(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return " " + bytes + " B";
        if (bytes < 1024 * 1024) return String.format(" %.0f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(" %.1f MB", bytes / 1048576.0);
        return String.format(" %.2f GB", bytes / 1073741824.0);
    }
}
