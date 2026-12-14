package local.scout.drop;
import android.app.*; import android.os.*; import android.content.*; import android.net.Uri; import android.widget.*; import java.util.*; import org.json.*;
public final class ShareActivity extends Activity {
 private LinearLayout layout; private TextView status; private DropClient browse; private final ArrayList<Uri> uris=new ArrayList<>(); private String url; private boolean ble, sending, done; private Button cancelButton;
 @Override public void onCreate(Bundle b) { super.onCreate(b); DropClient.init(this); layout=new LinearLayout(this); layout.setOrientation(1); layout.setPadding(24,24,24,24); setContentView(layout); status=new TextView(this); status.setText("Looking for devices…"); layout.addView(status);
 Intent i=getIntent(); if(Intent.ACTION_SEND_MULTIPLE.equals(i.getAction())) { ArrayList<Uri> u=i.getParcelableArrayListExtra(Intent.EXTRA_STREAM); if(u!=null)uris.addAll(u); } else { Uri u=i.getParcelableExtra(Intent.EXTRA_STREAM); if(u!=null)uris.add(u); else { String t=i.getStringExtra(Intent.EXTRA_TEXT); if(t!=null && (t.startsWith("https://")||t.startsWith("http://")))url=t; } }
 if(uris.isEmpty() && url==null) { status.setText("Share a file or HTTP link."); return; }
 if(!DropService.prefs(this).getBoolean("enabled",true)) { status.setText("Scout Drop is off."); return; }
 Conflicts.check(this,why->{if(why!=null){status.setText("Stopped: "+why);return;} Ble.start(this); ble=true; Ble.kick(this); ui.postDelayed(kicker,KICK_MS); new Thread(()->{ DropClient.Result r=DropClient.run("start"); if(!r.ok()) { runOnUiThread(()->status.setText("Can't start: "+r.err)); return; } runOnUiThread(this::browse); }).start(); }); }
 private static final long KICK_MS=20000, AUTO_CLOSE_MS=1500; private static final int MAX_BROWSES=8;
 private final android.os.Handler ui=new android.os.Handler(android.os.Looper.getMainLooper());
 private final java.util.HashSet<String> seen=new java.util.HashSet<>(); private int browses; private boolean closed;
 // Keep waking Macs while the device list is open: their listener closes about a minute after an advert.
 private final Runnable kicker=new Runnable(){ public void run(){ if(closed||sending)return; Ble.kick(ShareActivity.this); ui.postDelayed(this,KICK_MS);} };
 /** Browse in 15 s rounds until the user picks a device, so a Mac that wakes late still shows up. */
 private void browse() { if(closed||sending)return; browses++; status.setText(seen.isEmpty()?"Looking for devices…":"Choose a device");
  browse=DropClient.stream(new DropClient.Listener() { public void onEvent(JSONObject e) { if("found".equals(e.optString("event")))runOnUiThread(()->peer(e)); }
   public void onExit(int c,String err) { runOnUiThread(()->{ if(sending||done||closed)return; if(c!=0){status.setText("Browse failed: "+err);return;}
    if(browses<MAX_BROWSES){ if(seen.isEmpty())Ble.kick(ShareActivity.this); browse(); } else status.setText(seen.isEmpty()?"No devices found. Open AirDrop on the Mac and try again.":"Choose a device"); }); } },"browse","15"); }
 private void peer(JSONObject e) {
  if (sending || done || closed) return;
  String id=e.optString("id"); String target=id.length()==17?id:e.optString("addr",id); /* AWDL MAC: the daemon sends with --mac */
  String name=e.optString("name",target);
  if(target.isEmpty()||!seen.add(target))return;
  status.setText("Choose a device");
  Button b=new Button(this); b.setText(name); layout.addView(b);
  b.setOnClickListener(v->{
   if (sending || done || closed) return;
   sending=true;
   ui.removeCallbacks(kicker);
   // Only the status and peer buttons are present until we add Cancel.
   for (int k=1; k<layout.getChildCount(); k++) layout.getChildAt(k).setEnabled(false);
   status.setText("Preparing files…");
   new Thread(()->send(target,name)).start();
  });
 }
 private void send(String target,String name) {
 Intent x=new Intent(this,DropService.class).setAction(DropService.SEND).putExtra(DropService.EXTRA_TARGET,target).putExtra(DropService.EXTRA_NAME,name).putParcelableArrayListExtra(DropService.EXTRA_FILES,uris).putExtra(DropService.EXTRA_URL,url).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
 if(!uris.isEmpty()){ android.content.ClipData clip=android.content.ClipData.newRawUri("files",uris.get(0)); for(int i=1;i<uris.size();i++)clip.addItem(new android.content.ClipData.Item(uris.get(i)));x.setClipData(clip); }
 startForegroundService(x); runOnUiThread(()->{
  if (done || closed) return;
  status.setText("Sending to "+name);cancelButton=new Button(this);cancelButton.setText("Cancel");layout.addView(cancelButton);
  cancelButton.setOnClickListener(v->DropService.command(this,DropService.CANCEL_SEND));
 });
 }
 private final BroadcastReceiver updates=new BroadcastReceiver(){public void onReceive(Context c,Intent i){if(done)return;String p=i.getStringExtra("progress");if(p!=null)status.setText(p);String r=i.getStringExtra("sendResult");if(r!=null&&sending)finished(r,p);}};
 /** The send ended: say how, swap Cancel for Done, and close by itself after a delivery. */
 private void finished(String result,String text) { sending=false; done=true; /* the browse that the send replaced exits (often SIGKILL); that is not news */ if(browse!=null){browse.close();browse=null;} boolean ok="delivered".equals(result);
  status.setText((ok?"\u2713 ":"")+(text==null?result:text)); if(cancelButton!=null){layout.removeView(cancelButton);cancelButton=null;}
  for(int k=layout.getChildCount()-1;k>0;k--)layout.removeViewAt(k); /* drop the device list: this share is over */
  Button done=new Button(this); done.setText(ok?"Done":"Close"); done.setOnClickListener(v->finish()); layout.addView(done);
  if(ok) ui.postDelayed(()->{ if(!isFinishing())finish(); },AUTO_CLOSE_MS); }
 @Override protected void onStart(){super.onStart();if(Build.VERSION.SDK_INT>=33)registerReceiver(updates,new IntentFilter(DropService.STATE_CHANGED),Context.RECEIVER_NOT_EXPORTED);else registerReceiver(updates,new IntentFilter(DropService.STATE_CHANGED));}
 @Override protected void onStop(){unregisterReceiver(updates);super.onStop();}
 @Override public void onDestroy() { closed=true; ui.removeCallbacksAndMessages(null); if(browse!=null)browse.close(); if(ble)Ble.stop(); super.onDestroy(); }
}
