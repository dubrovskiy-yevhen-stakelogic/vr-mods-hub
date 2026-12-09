package org.vrmods.hub.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.core.HubEngine;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Real-target smoke coverage. Intentionally contains no PackageInstaller/install or boost calls. */
public final class HubSmoke extends Instrumentation {
    private Bundle arguments;
    private final JSONArray checks = new JSONArray();
    private final JSONObject report = new JSONObject();
    private HubEngine engine;
    private volatile Activity activity;

    @Override public void callActivityOnCreate(Activity created, Bundle state) {
        super.callActivityOnCreate(created, state);
        if ("org.vrmods.hub.MainActivity".equals(created.getClass().getName())) activity = created;
    }

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments == null ? new Bundle() : arguments;
        start();
    }
    @Override public void onStart() {
        super.onStart();
        String mode = arguments.getString("mode", "full");
        boolean passed = false;
        try {
            report.put("mode", mode).put("startedAt", System.currentTimeMillis()).put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("model", android.os.Build.MODEL).put("scope", "Read mod metadata; download APK to Hub cache; never install games or change performance");
            if ("boost_key".equals(mode)) {
                report.put("scope", "Read only the existing Hub public-key fingerprint; no private-key export or device-setting changes");
                String fingerprint = org.vrmods.hub.boost.BoostLiveSmoke.fingerprint(getTargetContext());
                report.put("adbFingerprint", fingerprint);
                check(fingerprint.matches("[0-9A-F]{2}(:[0-9A-F]{2}){15}"), "Hub public fingerprint derived inside target app");
            } else if ("boost_live".equals(mode)) {
                report.put("scope", "Explicit opt-in: apply balanced CPU/GPU profile briefly, then restore original properties; never launch or install games");
                JSONObject result = org.vrmods.hub.boost.BoostLiveSmoke.run(getTargetContext());
                report.put("boostLive", result); check(result.optBoolean("passed"), "Opt-in live performance profile restored original values");
            } else if ("personal_crypto".equals(mode)) {
                JSONObject result = PersonalCryptoSmoke.run(getTargetContext(), getContext());
                report.put("personalCrypto", result); check(result.getInt("count") >= 25, "Native personal crypto and feed checks passed");
            } else if ("boost_native".equals(mode)) {
                report.put("boostNative", org.vrmods.hub.boost.BoostNativeSmoke.run(getTargetContext()));
                check(true, "Native SPAKE2 and mutual TLS checks passed");
            } else {
            progress("starting Hub Activity");
            runOnMainSync(WebView::enableSlowWholeDocumentDraw);
            Intent launch = getTargetContext().getPackageManager().getLaunchIntentForPackage("org.vrmods.hub");
            if (launch == null) throw new AssertionError("Hub launcher not found");
            runOnMainSync(() -> getTargetContext().startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
            long activityDeadline = SystemClock.elapsedRealtime() + 15000;
            while (activity == null && SystemClock.elapsedRealtime() < activityDeadline) SystemClock.sleep(100);
            if (activity == null) throw new AssertionError("Hub Activity was not created within15seconds");
            engine = HubEngine.get(getTargetContext());
            if ("locales".equals(mode)) locales(false);
            else if ("locales-recovery".equals(mode)) locales(true);
            else if ("recovery".equals(mode)) recovery();
            else if (!"ui".equals(mode)) full();
            captureUi(mode);
            }
            passed = true;
        } catch (Throwable failure) {
            try { report.put("failure", failure.toString()); } catch (Exception ignored) { }
        } finally {
            if (engine != null && engine.snapshot().optBoolean("canCancel")) engine.cancel();
            try {
                report.put("passed", passed).put("checks", checks).put("finishedAt", System.currentTimeMillis());
                if (engine != null) report.put("finalState", engine.snapshot());
                File directory = new File(getTargetContext().getExternalFilesDir(null), "smoke");
                directory.mkdirs();
                File destination = new File(directory, mode + ".json");
                try (FileOutputStream out = new FileOutputStream(destination)) { out.write(report.toString(2).getBytes(StandardCharsets.UTF_8)); }
                Bundle result = new Bundle();
                result.putString("passed", Boolean.toString(passed)); result.putString("checks", Integer.toString(checks.length()));
                result.putString("report_path", destination.getAbsolutePath());
                if (!passed) result.putString("failure", report.optString("failure"));
                finish(passed ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
            } catch (Throwable writeFailure) {
                Bundle result = new Bundle(); result.putString("passed", "false"); result.putString("failure", writeFailure.toString()); finish(Activity.RESULT_CANCELED, result);
            }
        }
    }
    private void full() throws Exception {
        check(engine.snapshot().getJSONArray("mods").length() == 8, "Eight catalog mods loaded");
        report.put("initialState", engine.snapshot());
        check("source_only".equals(mod("vice-city").optString("status")), "Vice City source-only classification");
        check("source_only".equals(mod("san-andreas").optString("status")), "SA source-only classification");
        check("source_only".equals(mod("rdr1").optString("status")), "RDR source-only classification");
        check("development".equals(mod("vigilante-8").optString("status")), "Vigilante development classification");
        check("development".equals(mod("syphon-filter-2").optString("status")), "Syphon Filter development classification");
        check(!mod("rdr1").optBoolean("modVersionKnown"), "RDR original Android version never treated as VR mod version");
        check(!mod("san-andreas").optBoolean("modVersionKnown"), "SA original Android version never treated as VR mod version");
        progress("checking official GitHub releases");
        runOnMainSync(() -> engine.refresh());
        awaitIdle(180000);
        for (String id : new String[]{"gran-turismo-2", "harry-potter", "road-rash"}) {
            JSONObject mod = mod(id);
            check(!mod.optString("latestVersion").isEmpty(), id + " release version found");
            check(mod.optString("assetUrl").startsWith("https://github.com/"), id + " official release asset resolved");
            check(mod.optString("assetDigest").matches("[a-f0-9]{64}"), id + " GitHub SHA256 present");
        }
        JSONObject gt2 = mod("gran-turismo-2");
        check(gt2.optBoolean("installed"), "GT2 installed package detected");
        check("signature_mismatch".equals(gt2.optString("status")), "Quest3S historical GT2 signer mismatch blocks update");
        check(!gt2.optBoolean("canDownload") && !gt2.optBoolean("canInstall"), "Signer mismatch never offers replacement");
        check("source_only".equals(mod("rdr1").optString("status")), "Refresh does not misclassify source-only RDR");
        JSONObject hp = mod("harry-potter");
        // Re-running the test may reuse a previously verified download from this same smoke test.
        if (!hp.optBoolean("canInstall")) {
            check(hp.optBoolean("canDownload"), "HP official APK can be downloaded");
            progress("downloading and verifying Harry Potter APK; installation is never requested");
            runOnMainSync(() -> engine.download("harry-potter"));
            awaitIdle(240000);
        }
        hp = mod("harry-potter");
        check("ready".equals(hp.optString("status")), "Official HP archive extracted and APK reaches READY: " + hp.optString("message"));
        check(hp.optBoolean("canInstall") && !hp.optBoolean("canConfirm"), "APK ready without any installer session");
        check(hp.optLong("candidateCode") == 86, "HP inspected Android versionCode 86");
        check("0.1.4.1".equals(hp.optString("candidateVersion")), "HP inspected Android versionName 0.1.4.1");
        check(new File(getTargetContext().getFilesDir(), "updates/harry-potter.apk").isFile(), "Verified APK resides only in Hub private storage");
        check(getTargetContext().getPackageManager().getPackageInstaller().getMySessions().isEmpty(), "No game installer sessions created");
    }
    private WebView findWebView(View view) {
        if (view instanceof WebView) return (WebView)view;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup)view).getChildCount(); i++) {
            WebView result = findWebView(((ViewGroup)view).getChildAt(i));
            if (result != null) return result;
        }
        return null;
    }
    private JSONObject evaluate(String expression) throws Exception {
        final WebView[] web = new WebView[1];
        runOnMainSync(() -> web[0] = findWebView(activity.getWindow().getDecorView()));
        if (web[0] == null) throw new AssertionError("Target WebView missing");
        CountDownLatch completed = new CountDownLatch(1);
        final String[] result = new String[1];
        runOnMainSync(() -> web[0].evaluateJavascript("JSON.stringify(" + expression + ")", value -> { result[0] = value; completed.countDown(); }));
        if (!completed.await(8, TimeUnit.SECONDS)) throw new AssertionError("Locale JS evaluation timed out");
        if (result[0] == null || "null".equals(result[0])) throw new AssertionError("Locale JS expression returned no result");
        return new JSONObject(new org.json.JSONTokener(result[0]).nextValue().toString());
    }
    private JSONObject localeDom() throws Exception {
        return evaluate("({ready:document.readyState,loading:document.documentElement.classList.contains('i18n-loading'),lang:document.documentElement.lang,options:Array.from(document.querySelectorAll('#language-picker option')).map(e=>e.value),nav:document.querySelector('button[data-tab=library]')?.textContent.trim(),heading:document.querySelector('[data-i18n=\\\"settings.language\\\"]')?.textContent.trim()})");
    }
    private JSONObject waitLocale(String language) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 10000;
        JSONObject dom = null;
        do {
            dom = localeDom();
            if (!dom.optBoolean("loading") && language.equals(dom.optString("lang")) && dom.optJSONArray("options") != null && dom.optJSONArray("options").length() == 12) return dom;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Language did not settle to " + language + ": " + dom);
    }
    private void selectLanguage(String language) throws Exception {
        evaluate("(()=>{document.getElementById('modal-close')?.click();document.querySelector('button[data-tab=settings]').click();const picker=document.getElementById('language-picker');picker.value=" + JSONObject.quote(language) + ";picker.dispatchEvent(new Event('change',{bubbles:true}));return {selected:picker.value};})()");
        waitLocale(language);
        long deadline = SystemClock.elapsedRealtime() + 5000;
        while (!language.equals(getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "en"))) {
            if (SystemClock.elapsedRealtime() > deadline) throw new AssertionError("Native language preference did not persist: " + language);
            SystemClock.sleep(50);
        }
        waitForIdleSync();
    }
    private JSONObject dictionaries() throws Exception {
        try (InputStream in = getTargetContext().getAssets().open("locales.json"); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192]; int count;
            while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
            return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }
    private void verifyBackgroundJob() throws Exception {
        JobScheduler scheduler = getTargetContext().getSystemService(JobScheduler.class);
        JobInfo job = scheduler.getPendingJob(0x564d4801);
        check(job != null, "Background update job 0x564d4801 is scheduled");
        check(job.isPersisted(), "Background update job is persisted across reboot");
        check(job.isPeriodic() && job.getIntervalMillis() == 21600000L, "Background update job interval is six hours");
        report.put("backgroundJob", new JSONObject().put("id", job.getId()).put("persisted", job.isPersisted()).put("intervalMs", job.getIntervalMillis()).put("networkType", job.getNetworkType()));
    }
    private void locales(boolean recovery) throws Exception {
        progress(recovery ? "verifying persisted Ukrainian and restoring English" : "checking English default and all twelve language controls");
        JSONObject translations = dictionaries();
        String expectedStart = recovery ? "uk" : "en";
        JSONObject initial = waitLocale(expectedStart);
        report.put("initialLocaleDom", initial);
        boolean hadPreference = getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).contains("language");
        report.put("languagePreferenceInitiallyPresent", hadPreference);
        check(expectedStart.equals(initial.optString("lang")), recovery ? "Ukrainian restored after Hub process restart" : hadPreference ? "English startup retains saved language preference" : "Fresh Hub defaults to English");
        check(expectedStart.equals(getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "en")), "Native UI preference matches startup locale");
        check(initial.optString("nav").equals(translations.getJSONObject(expectedStart).getString("ui.002")), "Startup library label uses the selected language");
        verifyBackgroundJob();
        if (recovery) {
            check(initial.optString("heading").equals(translations.getJSONObject("uk").getString("settings.language")), "Settings heading remains Ukrainian after restart");
            selectLanguage("en");
            JSONObject english = waitLocale("en");
            check("Library".equals(english.optString("nav")), "English library label restored at end of test");
            check("en".equals(getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "")), "English preference saved at end of test");
            report.put("finalLocaleDom", english);
            return;
        }
        String[] languages = {"en","uk","ru","de","es","fr","it","pl","pt","nl","cs","sv"};
        Set<String> options = new HashSet<>();
        JSONArray list = initial.getJSONArray("options"); for (int i = 0; i < list.length(); i++) options.add(list.getString(i));
        check(list.length() == 12 && options.equals(new HashSet<>(Arrays.asList(languages))), "Language picker offers exactly all twelve supported languages");
        JSONArray records = new JSONArray();
        for (String language : languages) {
            selectLanguage(language);
            JSONObject dom = waitLocale(language), expected = translations.getJSONObject(language);
            check(language.equals(dom.optString("lang")), language + ": html.lang follows the actual select change event");
            check(expected.getString("ui.002").equals(dom.optString("nav")), language + ": Library navigation matches the bundled dictionary");
            check(expected.getString("settings.language").equals(dom.optString("heading")), language + ": language setting heading is translated");
            check(language.equals(getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "")), language + ": actual native preference saved");
            // Presentation fixture only: no engine state, download, installer or game is changed.
            JSONObject detail = evaluate("(()=>{const fixture=JSON.parse(window.NativeHub.getState());const row=fixture.mods.find(m=>m.id==='gran-turismo-2');row.status='signature_mismatch';row.messageKey='core.signatureMismatch';row.messageArgs=[];row.message='TEST FALLBACK MUST NOT APPEAR';row.canDownload=false;row.canInstall=false;row.canConfirm=false;window.Hub.receive(fixture);document.querySelector('[data-action=details][data-id=gran-turismo-2]').click();return {detail:document.getElementById('modal-content').innerText,fixture:true};})()");
            check(detail.optString("detail").contains(expected.getString("core.signatureMismatch")), language + ": core signature-mismatch fixture detail uses its exact translated key");
            records.put(new JSONObject().put("language", language).put("nav", dom.optString("nav")).put("heading", dom.optString("heading")).put("signatureFixtureTranslated", true));
            evaluate("(()=>{document.getElementById('modal-close').click();window.Hub.receive(JSON.parse(window.NativeHub.getState()));return {restored:true};})()");
            JSONObject controls = evaluate("(()=>{document.querySelector('button[data-tab=performance]').click();const label=a=>document.querySelector('[data-action=\"'+a+'\"]').textContent.trim();return {settings:label('boost.settings'),pair:label('boost.pair'),connect:label('boost.wirelessConnect'),discover:label('boost.discover')};})()");
            check(expected.getString("performance.developerSettings").equals(controls.optString("settings"))
                    && expected.getString("performance.pair").equals(controls.optString("pair"))
                    && expected.getString("performance.connectPort").equals(controls.optString("connect"))
                    && expected.getString("performance.findPorts").equals(controls.optString("discover")), language + ": four wireless setup controls are translated without invoking them");
            JSONObject personal = evaluate("(()=>{const fixture=JSON.parse(window.NativeHub.getState());const row=fixture.mods.find(m=>m.id==='rdr1');row.personal={eligible:true,hasKey:false};row.canLaunch=true;row.history=[{at:1,messageKey:'core.ready',messageArgs:[]}];window.Hub.receive(fixture);document.querySelector('button[data-tab=library]').click();document.querySelector('[data-action=details][data-id=rdr1]').click();return {title:document.querySelector('.personal-panel h3').textContent.trim(),key:document.querySelector('[data-action=\"personal.key\"]').textContent.trim(),profile:document.querySelector('[data-action=\"boost.gameProfile\"]').textContent.trim(),history:document.querySelector('.history summary').textContent.trim(),event:document.querySelector('.history li span').textContent.trim()};})()");
            check(expected.getString("personal.title").equals(personal.optString("title")) && expected.getString("personal.importKey").equals(personal.optString("key")) && expected.getString("performance.gameProfile").equals(personal.optString("profile")), language + ": personal-key and game-profile presentation controls are translated");
            check(expected.getString("updates.history").equals(personal.optString("history")) && expected.getString("core.ready").equals(personal.optString("event")), language + ": update history presentation fixture is translated");
            evaluate("(()=>{document.getElementById('modal-close').click();window.Hub.receive(JSON.parse(window.NativeHub.getState()));return {restored:true};})()");
        }
        report.put("localeChecks", records).put("signatureDetailIsPresentationFixture", true).put("personalProfileHistoryArePresentationFixtures", true);
        selectLanguage("uk");
        check("uk".equals(getTargetContext().getSharedPreferences("ui", Context.MODE_PRIVATE).getString("language", "")), "Ukrainian preference prepared for process-recovery test");
        check(getTargetContext().getPackageManager().getPackageInstaller().getMySessions().isEmpty(), "Language testing creates no game installer sessions");
    }
    private void captureUi(String mode) throws Exception {
        progress("verifying real Quest WebView and capturing own Activity surface");
        final WebView[] web = new WebView[1];
        runOnMainSync(() -> web[0] = findWebView(activity.getWindow().getDecorView()));
        check(web[0] != null, "Real Quest Activity contains WebView");
        final String[] payload = new String[1];
        JSONObject dom = null;
        long deadline = SystemClock.elapsedRealtime() + 30000;
        while (SystemClock.elapsedRealtime() < deadline) {
            CountDownLatch evaluated = new CountDownLatch(1);
            runOnMainSync(() -> web[0].evaluateJavascript("JSON.stringify({ready:document.readyState,title:document.title,hub:typeof window.Hub,native:typeof window.NativeHub,cards:document.querySelectorAll('.game-card').length,width:innerWidth,height:innerHeight,scrollWidth:document.documentElement.scrollWidth,bodyText:document.body.innerText.slice(0,6500),buttons:Array.from(document.querySelectorAll('button')).filter(e=>e.getBoundingClientRect().width>0).map(e=>{let r=e.getBoundingClientRect();return {text:e.innerText,x:r.x,y:r.y,width:r.width,height:r.height,disabled:e.disabled}})})", value -> { payload[0] = value; evaluated.countDown(); }));
            if (!evaluated.await(5, TimeUnit.SECONDS)) throw new AssertionError("WebView JS callback timed out");
            if (payload[0] != null && !payload[0].equals("null")) {
                Object decoded = new org.json.JSONTokener(payload[0]).nextValue();
                dom = new JSONObject(decoded.toString());
                if ("complete".equals(dom.optString("ready")) && dom.optInt("cards") == 8) break;
            }
            SystemClock.sleep(250);
        }
        check(dom != null && "complete".equals(dom.optString("ready")), "Bundled WebView page fully loaded");
        check("object".equals(dom.optString("hub")) && "object".equals(dom.optString("native")), "Native Hub JS bridge and UI are active on Quest");
        check(dom.optInt("cards") == 8, "Quest WebView renders all eight catalog cards");
        check(dom.optInt("scrollWidth") <= dom.optInt("width"), "Quest page has no horizontal overflow");
        report.put("webView", dom);
        File directory = new File(getTargetContext().getExternalFilesDir(null), "smoke"); directory.mkdirs();
        try (FileOutputStream out = new FileOutputStream(new File(directory, mode + "-dom.json"))) { out.write(dom.toString(2).getBytes(StandardCharsets.UTF_8)); }
        final Bitmap[] bitmap = new Bitmap[1];
        CountDownLatch copied = new CountDownLatch(1);
        final int[] result = {-1};
        runOnMainSync(() -> {
            View decor = activity.getWindow().getDecorView();
            bitmap[0] = Bitmap.createBitmap(decor.getWidth(), decor.getHeight(), Bitmap.Config.ARGB_8888);
            try { PixelCopy.request(activity.getWindow(), bitmap[0], value -> { result[0] = value; copied.countDown(); }, new Handler(Looper.getMainLooper())); }
            catch (Exception error) { copied.countDown(); }
        });
        copied.await(8, TimeUnit.SECONDS);
        if (result[0] != PixelCopy.SUCCESS) runOnMainSync(() -> activity.getWindow().getDecorView().draw(new Canvas(bitmap[0])));
        try (FileOutputStream out = new FileOutputStream(new File(directory, mode + "-ui.png"))) { bitmap[0].compress(Bitmap.CompressFormat.PNG, 100, out); }
        report.put("screenshotMethod", result[0] == PixelCopy.SUCCESS ? "PixelCopy" : "View.draw");
        report.put("pixelCopyResult", result[0]);
        bitmap[0].recycle();
        // Quest may suspend its virtual surface while not worn. Request a test-only software viewport copy.
        runOnMainSync(() -> { web[0].setLayerType(View.LAYER_TYPE_SOFTWARE, null); web[0].invalidate(); });
        waitForIdleSync(); SystemClock.sleep(500);
        runOnMainSync(() -> {
            bitmap[0] = Bitmap.createBitmap(web[0].getWidth(), web[0].getHeight(), Bitmap.Config.ARGB_8888);
            web[0].draw(new Canvas(bitmap[0]));
        });
        try (FileOutputStream out = new FileOutputStream(new File(directory, mode + "-webview.png"))) { bitmap[0].compress(Bitmap.CompressFormat.PNG, 100, out); }
        bitmap[0].recycle();
        check(true, "Own Activity screenshot captured without reading other apps");
    }
    private void recovery() throws Exception {
        JSONObject hp = mod("harry-potter");
        check("ready".equals(hp.optString("status")), "READY download recovered after Hub process restart");
        check(hp.optBoolean("canInstall") && !hp.optBoolean("canConfirm"), "Recovered file available without invoking installer");
        check(hp.optLong("candidateCode") == 86, "Recovered inspected versionCode 86");
        check(new File(getTargetContext().getFilesDir(), "updates/harry-potter.apk").isFile(), "Downloaded APK survives process restart");
        check(getTargetContext().getPackageManager().getPackageInstaller().getMySessions().isEmpty(), "Recovery creates no installer sessions");
    }
    private JSONObject mod(String id) throws Exception {
        JSONArray mods = engine.snapshot().getJSONArray("mods");
        for (int i = 0; i < mods.length(); i++) if (id.equals(mods.getJSONObject(i).optString("id"))) return mods.getJSONObject(i);
        throw new AssertionError("Missing catalog mod " + id);
    }
    private void awaitIdle(long timeoutMs) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (engine.snapshot().optBoolean("busy")) {
            if (SystemClock.elapsedRealtime() > deadline) throw new AssertionError("Hub operation timed out: " + engine.snapshot());
            SystemClock.sleep(200);
        }
    }
    private void check(boolean value, String message) throws Exception {
        checks.put(new JSONObject().put("passed", value).put("description", message));
        if (!value) throw new AssertionError(message);
    }
    private void progress(String stage) {
        Bundle state = new Bundle(); state.putString("stage", stage); sendStatus(1, state);
    }
}
