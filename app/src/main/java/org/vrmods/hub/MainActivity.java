package org.vrmods.hub;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.boost.BoostController;
import org.vrmods.hub.boost.BoostUi;
import org.vrmods.hub.personal.PersonalUpdates;
import org.vrmods.hub.personal.PersonalUpdateUi;
import org.vrmods.hub.core.HubEngine;
import org.vrmods.hub.background.BackgroundChecks;
import org.vrmods.hub.game.GameJobs;
import org.vrmods.hub.game.GameUi;
import java.io.ByteArrayInputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Offline UI: no remote document ever receives the native bridge. */
public final class MainActivity extends Activity {
    private WebView web;
    private HubEngine engine;
    private BoostController booster;
    private BoostUi boostUi;
    private PersonalUpdates personal;
    private PersonalUpdateUi personalUi;
    private GameUi gameUi;
    private volatile JSONObject boostState = new JSONObject();
    private volatile boolean destroyed;
    private boolean pageReady;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        engine = HubEngine.get(getApplicationContext());
        BackgroundChecks.schedule(getApplicationContext());
        booster = new BoostController(getApplicationContext());
        personal=PersonalUpdates.get(this);
        personalUi=new PersonalUpdateUi(this,personal,this::message);
        personal.setListener(()->{publish(engine.snapshot());GameJobs.get(this).refreshProbe();});
        gameUi=new GameUi(this,personalUi,this::message);
        GameJobs.get(this).setListener(()->publish(engine.snapshot()));
        // a new local ADB connection (pairing in the RDR1 update dialog or on the Performance page) changes the saves source
        boostUi=new BoostUi(this,booster,next->{boolean was=boostState.optBoolean("connected");boostState=next;if(next.optBoolean("connected")!=was)GameJobs.get(this).refreshProbe();publish(engine.snapshot());},this::message);
        engine.setListener(this::publish);
        web = new WebView(this);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setSupportMultipleWindows(false);
        settings.setMediaPlaybackRequiresUserGesture(true);
        web.setBackgroundColor(0xff10151b);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String path = uri.getPath();
                if ("https".equals(uri.getScheme()) && "appassets.androidplatform.net".equals(uri.getHost())
                        && path != null && path.startsWith("/assets/") && !path.contains("..") && "GET".equals(request.getMethod())) {
                    try {
                        String file = path.substring(8);
                        String type = file.endsWith(".js") ? "text/javascript" : file.endsWith(".css") ? "text/css"
                                : file.endsWith(".json") ? "application/json" : file.endsWith(".svg") ? "image/svg+xml" : "text/html";
                        return new WebResourceResponse(type, "UTF-8", getAssets().open(file));
                    } catch (Exception ignored) { }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", null, new ByteArrayInputStream(new byte[0]));
            }
            @Override public void onPageFinished(WebView view, String url) { pageReady = true; publish(engine.snapshot()); openRequestedTab(); }
        });
        web.addJavascriptInterface(new Bridge(), "NativeHub");
        setContentView(web);
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
        boostUi.handle("boostStatus","");
    }

    @Override protected void onResume() {
        super.onResume();
        if(boostUi!=null&&!boostUi.busy())boostUi.handle("boostStatus","");
        GameJobs.get(this).refreshProbe();
        GameJobs.get(this).resumeAfterRateLimit();
        if (engine != null) {
            engine.onPackageChanged();
            JSONObject current = engine.snapshot();
            publish(current);
            if (!current.optBoolean("busy") && (personal==null||!personal.busy()) && System.currentTimeMillis() - current.optLong("lastChecked") > 15 * 60 * 1000) engine.refresh();
        }
    }
    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);openRequestedTab();}
    private void openRequestedTab(){
        if(!pageReady)return;
        if("updates".equals(getIntent().getStringExtra("openTab"))){web.evaluateJavascript("window.Hub && window.Hub.navigate('updates');",null);getIntent().removeExtra("openTab");}
        String confirmation=getIntent().getStringExtra("confirmModId");
        if(confirmation!=null){getIntent().removeExtra("confirmModId");if(confirmation.matches("[a-z0-9_-]{1,50}"))engine.confirmInstall(confirmation,this);}
    }

    private JSONObject decorate(JSONObject input) {
        try {
            JSONObject copy = new JSONObject(input.toString());
            copy.put("boost", boostState);
            copy.put("boostBusy", boostUi!=null&&boostUi.busy());
            copy.put("personalBusy", personal!=null&&personal.busy());
            JSONArray mods=copy.getJSONArray("mods");
            for(int i=0;i<mods.length();i++){JSONObject mod=mods.getJSONObject(i);String id=mod.getString("id");if(personal!=null)mod.put("personal",personal.state(id));if(boostUi!=null)mod.put("gameProfile",boostUi.profile(id));if("game-build".equals(mod.optString("updatePolicy")))mod.put("game",GameJobs.get(this).state(mod));}
            copy.put("device", Build.MODEL);
            copy.put("appVersion", HubEngine.ownVersionName(MainActivity.this));
            copy.put("appVersionCode", HubEngine.ownVersionCode(MainActivity.this));
            copy.put("language", LocaleText.language(this));
            copy.put("backgroundChecks", BackgroundChecks.enabled(this));
            copy.put("canRequestInstalls", getPackageManager().canRequestPackageInstalls());
            copy.put("notificationsAllowed", Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
            copy.put("preview", false);
            return copy;
        } catch (Exception ignored) { return input; }
    }

    private void publish(JSONObject state) {
        String json = decorate(state).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        runOnUiThread(() -> {
            if (!destroyed && pageReady) web.evaluateJavascript("window.Hub && window.Hub.receive(" + json + ");", null);
        });
    }

    private void message(String key) {
        runOnUiThread(() -> { if (!destroyed && pageReady) web.evaluateJavascript("window.Hub.toastKey(" + JSONObject.quote(key) + ");", null); });
    }

    private void openSource(String id) {
        try {
            JSONArray mods = engine.snapshot().getJSONArray("mods");
            for (int i = 0; i < mods.length(); i++) {
                JSONObject mod = mods.getJSONObject(i);
                if (!id.equals(mod.optString("id"))) continue;
                String repo = mod.optString("repo");
                if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) { message("native.noSource"); return; }
                String suffix = "apk".equals(mod.optString("updatePolicy")) ? "/releases" : "";
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/" + repo + suffix)));
                return;
            }
        } catch (Exception e) { message("native.sourceFailed"); }
    }

    private final class Bridge {
        @JavascriptInterface public String getState() { return decorate(engine.snapshot()).toString(); }
        @JavascriptInterface public void command(String action, String argument) {
            if (destroyed || action == null || argument == null || argument.length() > 128) return;
            runOnUiThread(() -> {
                try {
                    // Reinstall with saves and no saves source yet: the guided connection window first, then the same start
                    if("game.start".equals(action)&&argument.startsWith("migrate|")&&!GameJobs.get(MainActivity.this).saveSourceReady()){
                        boostUi.openWizard(()->{GameJobs.get(MainActivity.this).refreshProbe();gameUi.handle(action,argument);});
                        return;
                    }
                    if(gameUi.handle(action,argument))return;
                    if(personalUi.handle(action,argument))return;
                    if("boost.gameProfile".equals(action)){
                        JSONArray mods=engine.snapshot().getJSONArray("mods");
                        for(int i=0;i<mods.length();i++){JSONObject mod=mods.getJSONObject(i);if(argument.equals(mod.optString("id"))&&mod.optBoolean("canLaunch"))boostUi.handle(action,argument+"|"+mod.optString("installedPackageName",mod.optString("packageName")));}return;
                    }
                    if(boostUi.handle(action,argument))return;
                    switch (action) {
                        case "refresh": if(!personal.busy())engine.refresh(); break;
                        case "download": if(!personal.busy())engine.download(argument); break;
                        case "install": if(!personal.busy())engine.install(argument); break;
                        case "confirm": engine.confirmInstall(argument,MainActivity.this); break;
                        case "launch":
                            JSONArray mods=engine.snapshot().getJSONArray("mods");
                            for(int i=0;i<mods.length();i++){JSONObject mod=mods.getJSONObject(i);if(argument.equals(mod.optString("id"))&&mod.optBoolean("canLaunch"))boostUi.launchProfile(argument,mod.optString("installedPackageName",mod.optString("packageName")),()->engine.launch(argument));}break;
                        case "cancel": engine.cancel(); break;
                        case "discard": engine.discard(argument); break;
                        case "source": openSource(argument); break;
                        case "language": LocaleText.setLanguage(MainActivity.this, argument); publish(engine.snapshot()); break;
                        case "backgroundChecks":
                            if (!BackgroundChecks.configure(MainActivity.this, "true".equals(argument))) message("native.actionFailed");
                            publish(engine.snapshot()); break;
                        case "installPermission":
                            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); break;
                        case "notifications":
                            if (Build.VERSION.SDK_INT >= 33) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11); break;
                        case "systemSettings": startActivity(new Intent(Settings.ACTION_SETTINGS)); break;
                        default: message("native.unknownAction");
                    }
                } catch (Exception e) { message("native.actionFailed"); }
            });
        }
    }

    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(personalUi!=null)personalUi.result(request,result,data);if(gameUi!=null)gameUi.result(request,result,data);}

    @Override public void onBackPressed() {
        if (pageReady) web.evaluateJavascript("window.Hub.back();", null);
        else super.onBackPressed();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        engine.setListener(null);
        personal.setListener(null);
        GameJobs.get(this).setListener(null);
        boostUi.close();
        if (web != null) { web.removeJavascriptInterface("NativeHub"); web.destroy(); }
        super.onDestroy();
    }
}
