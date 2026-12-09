package org.vrmods.hub;

import android.content.Context;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** Shares the UI dictionaries with native notifications. English is always the default. */
public final class LocaleText {
    private static final Set<String> SUPPORTED = new HashSet<>(Arrays.asList("en","uk","ru","de","es","fr","it","pl","pt","nl","cs","sv"));
    private static volatile JSONObject dictionaries;
    private LocaleText() { }
    public static String language(Context context) {
        String value=context.getSharedPreferences("ui",Context.MODE_PRIVATE).getString("language","en");
        return SUPPORTED.contains(value)?value:"en";
    }
    public static void setLanguage(Context context,String value) {
        if(SUPPORTED.contains(value))context.getSharedPreferences("ui",Context.MODE_PRIVATE).edit().putString("language",value).apply();
    }
    public static String text(Context context,String key,String fallback) {
        try {
            if(dictionaries==null) synchronized(LocaleText.class) {
                if(dictionaries==null) try(InputStream in=context.getAssets().open("locales.json");ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                    byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
                    dictionaries=new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
                }
            }
            JSONObject values=dictionaries.optJSONObject(language(context));
            if(values!=null && values.has(key))return values.getString(key);
            JSONObject english=dictionaries.optJSONObject("en");
            return english==null?fallback:english.optString(key,fallback);
        } catch(Exception ignored) { return fallback; }
    }
}
