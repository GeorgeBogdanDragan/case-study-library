package ro.ugal.casestudy;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.hardware.biometrics.BiometricPrompt;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/**
 * Biblioteca de studii de caz: un WebView pe tot ecranul.
 * Pornește cu versiunea inclusă în aplicație sau cu ultima versiune descărcată;
 * când tableta are internet, caută în fundal o versiune nouă (GitHub Pages).
 */
public class MainActivity extends Activity {
    private static final String BASE = "file:///android_asset/www/";
    private WebView web;
    private SharedPreferences prefs;

    /** Punte apelată din pagină (window.Android). */
    public class Bridge {
        /** PDF generat în pagină (cazurile tale): primește conținutul și îl trimite. */
        @JavascriptInterface
        public void sharePdf(String base64, String name) {
            try { share(Base64.decode(base64, Base64.DEFAULT), name); } catch (Exception e) { fail(e); }
        }

        /** Varianta lungă pentru studenți a unui caz inclus (pdf/<fișier>): întâi cea actualizată, apoi cea din aplicație. */
        @JavascriptInterface
        public void shareAssetPdf(String file, String name) {
            try {
                String f = new File(file).getName();
                File updated = new File(getFilesDir(), "www/pdf/" + f);
                byte[] data;
                if (updated.exists()) { try (InputStream in = new java.io.FileInputStream(updated)) { data = readAll(in); } }
                else { try (InputStream in = getAssets().open("www/pdf/" + f)) { data = readAll(in); } }
                share(data, name);
            } catch (Exception e) { fail(e); }
        }

        /** Decriptează partea profesorului cu PIN-ul (PBKDF2-SHA256 + AES-GCM), dacă pagina nu are WebCrypto. */
        @JavascriptInterface
        public String decrypt(String pin, String salt, String iv, String data, int iterations) {
            try {
                javax.crypto.SecretKeyFactory f = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                byte[] k = f.generateSecret(new javax.crypto.spec.PBEKeySpec(pin.toCharArray(), Base64.decode(salt, Base64.DEFAULT), iterations, 256)).getEncoded();
                javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
                c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(k, "AES"), new javax.crypto.spec.GCMParameterSpec(128, Base64.decode(iv, Base64.DEFAULT)));
                return new String(c.doFinal(Base64.decode(data, Base64.DEFAULT)), StandardCharsets.UTF_8);
            } catch (Exception e) { return ""; }
        }

        /** Amprenta: există senzor și o amprentă înregistrată în tabletă. */
        @JavascriptInterface
        public boolean bioAvailable() {
            if (Build.VERSION.SDK_INT < 29) return false;
            android.hardware.biometrics.BiometricManager bm = getSystemService(android.hardware.biometrics.BiometricManager.class);
            return bm != null && bm.canAuthenticate() == android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS;
        }

        /** PIN-ul a fost deja salvat sub amprentă. */
        @JavascriptInterface
        public boolean hasBioPin() { return bioAvailable() && prefs.contains("bioPin"); }

        /** După ce PIN-ul a mers, îl salvăm criptat cu o cheie din seiful tabletei, care se deschide doar cu amprenta. */
        @JavascriptInterface
        public void enableBio(String pin) { runOnUiThread(() -> bioEncrypt(pin)); }

        /** Cere amprenta și, dacă e a ta, deblochează partea profesorului. */
        @JavascriptInterface
        public void bioUnlock() { runOnUiThread(MainActivity.this::bioDecrypt); }

        /** Butonul „Verifică actualizări” din bibliotecă: caută acum cazuri noi și o versiune nouă a aplicației. */
        @JavascriptInterface
        public void checkUpdates() { runOnUiThread(() -> { checkForUpdate(); lastAppCheck = 0; checkForAppUpdate(true); }); }

        /** Versiunea aplicației instalate, afișată lângă buton. */
        @JavascriptInterface
        public String appVersion() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { return ""; }
        }

        /** Copiere în clipboard (în aplicație, browserul intern nu are acces direct). */
        @JavascriptInterface
        public boolean copy(String text) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(ClipData.newPlainText("Case Study Library", text));
            return true;
        }
    }

    /** Salvează PDF-ul în cache și deschide meniul de partajare (WhatsApp etc.). */
    private void share(byte[] data, String name) throws Exception {
        String safe = name.replaceAll("[^A-Za-z0-9 ._-]", "").trim();
        if (!safe.toLowerCase().endsWith(".pdf")) safe = (safe.isEmpty() ? "studiu de caz" : safe) + ".pdf";
        File dir = PdfProvider.dir(this);
        File[] old = dir.listFiles();
        if (old != null) for (File o : old) o.delete();
        File f = new File(dir, safe);
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
        Uri uri = Uri.parse("content://ro.ugal.casestudy.pdf/" + Uri.encode(safe));
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("application/pdf");
        send.putExtra(Intent.EXTRA_STREAM, uri);
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(send, "Trimite studenților");
        runOnUiThread(() -> startActivity(chooser));
    }

    // ---------- amprenta ----------
    private static final String KEY_ALIAS = "csl_bio_pin";

    private SecretKey bioKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) return (SecretKey) ks.getKey(KEY_ALIAS, null);
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)       // cheia se folosește doar după amprentă
                .setInvalidatedByBiometricEnrollment(true); // o amprentă nouă adăugată în tabletă anulează cheia
        if (Build.VERSION.SDK_INT >= 30) b.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        kg.init(b.build());
        return kg.generateKey();
    }

    private void forgetBio() {
        prefs.edit().remove("bioPin").remove("bioIv").apply();
        try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(KEY_ALIAS); } catch (Exception ignored) { }
    }

    private void prompt(String subtitle, Cipher cipher, java.util.function.Consumer<Cipher> ok) {
        if (Build.VERSION.SDK_INT < 29) return;
        BiometricPrompt p = new BiometricPrompt.Builder(this)
                .setTitle("Case Study Library")
                .setSubtitle(subtitle)
                .setNegativeButton("Folosește PIN-ul", getMainExecutor(), (d, w) -> { })
                .build();
        p.authenticate(new BiometricPrompt.CryptoObject(cipher), new CancellationSignal(), getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                        ok.accept(r.getCryptoObject().getCipher());
                    }
                });
    }

    private void bioEncrypt(String pin) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            try { c.init(Cipher.ENCRYPT_MODE, bioKey()); }
            catch (android.security.keystore.KeyPermanentlyInvalidatedException e) { forgetBio(); c.init(Cipher.ENCRYPT_MODE, bioKey()); }
            prompt("Pune degetul ca să deblochezi data viitoare cu amprenta", c, ok -> {
                try {
                    byte[] ct = ok.doFinal(pin.getBytes(StandardCharsets.UTF_8));
                    prefs.edit().putString("bioPin", Base64.encodeToString(ct, Base64.NO_WRAP))
                            .putString("bioIv", Base64.encodeToString(ok.getIV(), Base64.NO_WRAP)).apply();
                    Toast.makeText(this, "Deblocarea cu amprenta e activă.", Toast.LENGTH_SHORT).show();
                } catch (Exception e) { forgetBio(); }
            });
        } catch (Exception e) { forgetBio(); }
    }

    private void bioDecrypt() {
        try {
            String ct = prefs.getString("bioPin", null), iv = prefs.getString("bioIv", null);
            if (ct == null || iv == null) return;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, bioKey(), new GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)));
            prompt("Deblochează partea profesorului", c, ok -> {
                try {
                    String pin = new String(ok.doFinal(Base64.decode(ct, Base64.NO_WRAP)), StandardCharsets.UTF_8);
                    if (pin.matches("[A-Za-z0-9]+")) web.evaluateJavascript("window.cslBioPin && cslBioPin('" + pin + "')", null);
                } catch (Exception e) { forgetBio(); }
            });
        } catch (android.security.keystore.KeyPermanentlyInvalidatedException e) {
            forgetBio();
            Toast.makeText(this, "Amprentele tabletei s-au schimbat. Scrie din nou PIN-ul.", Toast.LENGTH_LONG).show();
            web.evaluateJavascript("window.render && render()", null);
        } catch (Exception e) { forgetBio(); }
    }

    private void fail(Exception e) {
        runOnUiThread(() -> Toast.makeText(this, "PDF-ul nu a putut fi trimis: " + e.getMessage(), Toast.LENGTH_LONG).show());
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); // ecranul nu se stinge în seminar
        prefs = getSharedPreferences("csl", MODE_PRIVATE);
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(10, 23, 36));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);           // echipele, clasamentele și cazurile tale
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        load();
        checkForUpdate();
        checkForAppUpdate();
    }

    // ---------- actualizarea aplicației (APK nou din GitHub Releases) ----------
    private long lastAppCheck = 0;
    private boolean appDialogOpen = false;

    private long installedCode() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) { return Long.MAX_VALUE; }
    }

    private void checkForAppUpdate() { checkForAppUpdate(false); }

    private void checkForAppUpdate(boolean manual) {
        long now = System.currentTimeMillis();
        if ((!manual && now - lastAppCheck < 6 * 3600 * 1000L) || appDialogOpen) return;
        lastAppCheck = now;
        final String url = getString(R.string.app_update_url).trim();
        if (url.isEmpty()) return;
        new Thread(() -> {
            try {
                JSONObject v = new JSONObject(new String(get(url + "?t=" + now), StandardCharsets.UTF_8));
                long code = v.getLong("versionCode");
                if (code <= installedCode()) {
                    if (manual) runOnUiThread(() -> Toast.makeText(this, "Ai deja ultima versiune a aplicației. Cazurile noi se descarcă singure.", Toast.LENGTH_LONG).show());
                    return;
                }
                if (!manual && prefs.getLong("skipApp", 0) == code) return;
                String apk = v.getString("url");
                String name = v.optString("versionName", "");
                String notes = v.optString("notes", "");
                runOnUiThread(() -> askAppUpdate(code, name, notes, apk));
            } catch (Exception e) {
                if (manual) runOnUiThread(() -> Toast.makeText(this, "Nu am putut verifica: tableta nu e conectată la internet.", Toast.LENGTH_LONG).show());
            } // fără internet: încercăm data viitoare
        }).start();
    }

    private void askAppUpdate(long code, String name, String notes, String apk) {
        if (isFinishing()) return;
        appDialogOpen = true;
        new android.app.AlertDialog.Builder(this)
                .setTitle("Versiune nouă a aplicației " + name)
                .setMessage((notes.isEmpty() ? "" : notes + "\n\n") + "Cazurile, echipele și arhiva rămân pe tabletă.")
                .setPositiveButton("Instalează", (d, w) -> { appDialogOpen = false; downloadApk(apk); })
                .setNegativeButton("Mai târziu", (d, w) -> appDialogOpen = false)
                .setNeutralButton("Sari peste", (d, w) -> { appDialogOpen = false; prefs.edit().putLong("skipApp", code).apply(); })
                .setOnCancelListener(d -> appDialogOpen = false)
                .show();
    }

    private void downloadApk(String url) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "Permite instalarea din această aplicație, apoi revino: actualizarea îți va fi propusă din nou.", Toast.LENGTH_LONG).show();
            lastAppCheck = 0;
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        Toast.makeText(this, "Se descarcă noua versiune…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                byte[] b = get(url);
                if (b.length < 100000) throw new java.io.IOException("descărcare incompletă");
                File f = ApkProvider.file(this);
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(Uri.parse("content://ro.ugal.casestudy.apk/app.apk"), "application/vnd.android.package-archive");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                runOnUiThread(() -> startActivity(i));
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "Actualizarea nu s-a putut descărca: " + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private File cached() { return new File(getFilesDir(), "www/index.html"); }

    private long bundledVersion() {
        try (InputStream in = getAssets().open("www/version.json")) {
            return new JSONObject(new String(readAll(in), StandardCharsets.UTF_8)).getLong("version");
        } catch (Exception e) { return 0; }
    }

    /** Folosește versiunea descărcată doar dacă e mai nouă decât cea inclusă în APK. */
    private void load() {
        File f = cached();
        long have = prefs.getLong("version", 0);
        if (f.exists() && have > bundledVersion()) {
            try (InputStream in = new java.io.FileInputStream(f)) {
                web.loadDataWithBaseURL(BASE, new String(readAll(in), StandardCharsets.UTF_8), "text/html", "utf-8", null);
                return;
            } catch (Exception ignored) { }
        }
        web.loadUrl(BASE + "index.html");
    }

    private void checkForUpdate() {
        final String base = getString(R.string.update_url).trim();
        if (base.isEmpty() || base.contains("USERNAME")) return;
        new Thread(() -> {
            try {
                long current = Math.max(prefs.getLong("version", 0), bundledVersion());
                JSONObject v = new JSONObject(new String(get(base + "version.json?t=" + System.currentTimeMillis()), StandardCharsets.UTF_8));
                long latest = v.getLong("version");
                if (latest <= current) return;
                byte[] html = get(base + "index.html?v=" + latest);
                String text = new String(html, StandardCharsets.UTF_8);
                if (!text.contains("Case Study Library") || html.length < 100000) return; // descărcare incompletă
                File f = cached();
                f.getParentFile().mkdirs();
                File tmp = new File(f.getPath() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(html); }
                if (!tmp.renameTo(f)) return;
                // fișele lungi pentru studenți (PDF-urile cazurilor)
                org.json.JSONArray pdfs = v.optJSONArray("pdfs");
                if (pdfs != null) {
                    File pd = new File(getFilesDir(), "www/pdf");
                    pd.mkdirs();
                    for (int i = 0; i < pdfs.length(); i++) {
                        String n = new File(pdfs.getString(i)).getName();
                        try {
                            byte[] b = get(base + "pdf/" + Uri.encode(n) + "?v=" + latest);
                            if (b.length > 1000) try (FileOutputStream o = new FileOutputStream(new File(pd, n))) { o.write(b); }
                        } catch (Exception ignored) { }
                    }
                }
                prefs.edit().putLong("version", latest).apply();
                runOnUiThread(() -> web.evaluateJavascript("window.cslIsHome ? String(cslIsHome()) : 'true'", r -> {
                    if (r != null && r.contains("true")) {
                        load();
                        Toast.makeText(this, "Biblioteca a fost actualizată.", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "Versiune nouă descărcată. Se aplică la următoarea pornire.", Toast.LENGTH_LONG).show();
                    }
                }));
            } catch (Exception ignored) { } // fără internet: rămâne versiunea actuală
        }).start();
    }

    /** Descarcă un fișier; urmează și redirecționările între site-uri (GitHub trimite APK-ul de pe alt server). */
    private static byte[] get(String url) throws Exception {
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(6000);
            c.setReadTimeout(60000);
            c.setUseCaches(false);
            int st = c.getResponseCode();
            String loc = c.getHeaderField("Location");
            if (st >= 300 && st < 400 && loc != null) { url = new URL(new URL(url), loc).toString(); c.disconnect(); continue; }
            if (st >= 400) { c.disconnect(); throw new java.io.IOException("HTTP " + st); }
            try (InputStream in = c.getInputStream()) { return readAll(in); } finally { c.disconnect(); }
        }
        throw new java.io.IOException("prea multe redirecționări");
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[65536];
        int n;
        while ((n = in.read(b)) > 0) out.write(b, 0, n);
        return out.toByteArray();
    }

    /** Înapoi: dintr-un caz revine în bibliotecă; din bibliotecă iese. */
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.cslBack ? String(cslBack()) : 'false'", r -> {
            if (r == null || !r.contains("true")) moveTaskToBack(true);
        });
    }

    @Override protected void onPause() { web.onPause(); super.onPause(); }
    @Override protected void onResume() { super.onResume(); web.onResume(); if (prefs != null) checkForAppUpdate(); }
}
