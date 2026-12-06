package com.jinay.serve;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Set;
import java.util.UUID;

/** Everything the web app can ask the phone to do. Exposed to JavaScript as window.ServeAndroid. */
public class ServeBridge {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private final MainActivity act;
    private WebView printView; // kept alive until Android's print dialog has the page

    ServeBridge(MainActivity act) { this.act = act; }

    @JavascriptInterface
    public String appVersion() {
        try { return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName; }
        catch (Exception e) { return "1.0"; }
    }

    @JavascriptInterface
    public void keepAwake(boolean on) { act.keepScreenOn(on); }

    private boolean canUseBluetooth() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return act.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothAdapter adapter() {
        BluetoothManager m = (BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE);
        return m == null ? null : m.getAdapter();
    }

    /** Paired Bluetooth devices as JSON: [{name, addr}] or {error}. */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    public String listPrinters() {
        try {
            if (!canUseBluetooth()) {
                act.runOnUiThread(() -> act.requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 9));
                return err("Allow \"Nearby devices\" so SERVE can see your printer");
            }
            BluetoothAdapter a = adapter();
            if (a == null) return err("This device has no Bluetooth");
            if (!a.isEnabled()) return err("Turn on Bluetooth, then open this page again");
            Set<BluetoothDevice> bonded = a.getBondedDevices();
            JSONArray out = new JSONArray();
            if (bonded != null) for (BluetoothDevice d : bonded) {
                JSONObject o = new JSONObject();
                o.put("name", d.getName() == null ? "" : d.getName());
                o.put("addr", d.getAddress());
                out.put(o);
            }
            return out.toString();
        } catch (Exception e) {
            return err("Couldn't read Bluetooth devices");
        }
    }

    private static String err(String msg) {
        try { return new JSONObject().put("error", msg).toString(); } catch (Exception e) { return "{}"; }
    }

    private void result(boolean ok, String msg) {
        act.js("window.__printResult && window.__printResult(" + ok + "," + JSONObject.quote(msg == null ? "" : msg) + ")");
    }

    /** Sends raw ESC/POS bytes (base64) to a paired Bluetooth thermal printer. */
    @SuppressLint("MissingPermission")
    @JavascriptInterface
    public void printEscPos(final String b64, final String addr) {
        new Thread(() -> {
            BluetoothSocket sock = null;
            try {
                if (!canUseBluetooth()) { result(false, "Allow Nearby devices first"); return; }
                BluetoothAdapter a = adapter();
                if (a == null || !a.isEnabled()) { result(false, "Bluetooth is off"); return; }
                byte[] data = Base64.decode(b64, Base64.DEFAULT);
                BluetoothDevice d = a.getRemoteDevice(addr);
                a.cancelDiscovery();
                sock = d.createRfcommSocketToServiceRecord(SPP);
                try {
                    sock.connect();
                } catch (Exception first) {
                    // Some cheap printers only accept the insecure channel.
                    try { sock.close(); } catch (Exception ignore) {}
                    sock = d.createInsecureRfcommSocketToServiceRecord(SPP);
                    sock.connect();
                }
                OutputStream os = sock.getOutputStream();
                for (int i = 0; i < data.length; i += 512) {
                    os.write(data, i, Math.min(512, data.length - i));
                    os.flush();
                    Thread.sleep(20);
                }
                Thread.sleep(300);
                result(true, "");
            } catch (Exception e) {
                result(false, "check the printer is on and paired");
            } finally {
                if (sock != null) try { sock.close(); } catch (Exception ignore) {}
            }
        }).start();
    }

    /** Opens Android's print dialog for a bill (Wi-Fi printers, Save as PDF). */
    @JavascriptInterface
    public void printHtml(final String html) {
        act.runOnUiThread(() -> {
            final WebView v = new WebView(act);
            printView = v;
            v.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView view, String url) {
                    PrintManager pm = (PrintManager) act.getSystemService(Context.PRINT_SERVICE);
                    if (pm == null) { result(false, "Printing isn't available"); return; }
                    PrintDocumentAdapter ad = view.createPrintDocumentAdapter("SERVE bill");
                    pm.print("SERVE bill", ad, new PrintAttributes.Builder().build());
                }
            });
            v.loadDataWithBaseURL("https://appassets.androidplatform.net/", html, "text/html", "utf-8", null);
        });
    }

    /** Saves a file (backup, CSV report) into the phone's Downloads folder. */
    @JavascriptInterface
    public String saveFile(String name, String mime, String b64) {
        try {
            byte[] data = Base64.decode(b64, Base64.DEFAULT);
            String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = act.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SERVE");
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) return "Couldn't save the file";
                try (OutputStream os = cr.openOutputStream(uri)) { os.write(data); }
            } else {
                if (act.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    act.runOnUiThread(() -> act.requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 10));
                    return "Allow storage access, then tap Download again";
                }
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SERVE");
                if (!dir.exists()) dir.mkdirs();
                try (FileOutputStream fo = new FileOutputStream(new File(dir, safe))) { fo.write(data); }
            }
            return "Saved to Downloads/SERVE";
        } catch (Exception e) {
            return "Couldn't save the file";
        }
    }
}
