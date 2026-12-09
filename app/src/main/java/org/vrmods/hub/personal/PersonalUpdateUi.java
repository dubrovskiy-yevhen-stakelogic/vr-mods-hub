package org.vrmods.hub.personal;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.*;
import org.vrmods.hub.LocaleText;
import org.vrmods.hub.core.HubEngine;
import org.json.*;
import java.util.function.Consumer;

/** The system file picker and native password fields keep private keys away from the WebView. */
public final class PersonalUpdateUi {
    private static final int KEY=71,PACK=72;
    private final Activity activity;
    private final PersonalUpdates updates;
    private final Consumer<String> message;
    private String pendingId="";
    public PersonalUpdateUi(Activity activity,PersonalUpdates updates,Consumer<String> message){this.activity=activity;this.updates=updates;this.message=message;}
    public boolean handle(String action,String id){
        if("personal.cancel".equals(action)){updates.cancel();return true;}
        if("personal.download".equals(action)){
            if(updates.busy())return true;
            if(!updates.state(id).optBoolean("hasKey")){message.accept("personal.keyRequired");return true;}
            if(updates.state(id).optBoolean("keyOnly")){message.accept("personal.unsupportedBase");return true;}
            try{JSONArray mods=HubEngine.get(activity).snapshot().getJSONArray("mods");for(int i=0;i<mods.length();i++){JSONObject mod=mods.getJSONObject(i);if(!id.equals(mod.optString("id")))continue;JSONArray candidates=mod.getJSONArray("personalCandidates");String[] names=new String[candidates.length()];for(int n=0;n<names.length;n++)names[n]=candidates.getJSONObject(n).getString("name");if(names.length==1)updates.startRemote(id,0);else if(names.length>1)new AlertDialog.Builder(activity).setTitle(t("personal.chooseVariant")).setItems(names,(dialog,index)->updates.startRemote(id,index)).setNegativeButton(t("common.cancel"),null).show();}}catch(Exception error){message.accept("personal.failed");}return true;
        }
        if(!"personal.key".equals(action)&&!"personal.pack".equals(action))return false;
        if(updates.busy())return true;
        if(!updates.state(id).optBoolean("eligible")){message.accept("personal.installFirst");return true;}
        if("personal.pack".equals(action)&&!updates.state(id).optBoolean("hasKey")){message.accept("personal.keyRequired");return true;}
        if("personal.pack".equals(action)&&updates.state(id).optBoolean("keyOnly")){message.accept("personal.unsupportedBase");return true;}
        pendingId=id;
        Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try{activity.startActivityForResult(picker,"personal.key".equals(action)?KEY:PACK);}catch(Exception error){pendingId="";message.accept("personal.pickerUnavailable");}
        return true;
    }
    public void result(int request,int result,Intent data){
        if(request!=KEY&&request!=PACK)return;
        String id=pendingId;pendingId="";
        if(result!=Activity.RESULT_OK||data==null||data.getData()==null||id.isEmpty())return;
        Uri uri=data.getData();
        if(request==PACK){if(!updates.startPack(id,uri))message.accept("personal.failed");return;}
        // The kit's constant password is tried first; the password dialog appears only when it does not open the file.
        updates.importKeyAuto(id,uri,()->activity.runOnUiThread(()->{if(!activity.isFinishing()&&!activity.isDestroyed())askPassword(id,uri);}));
    }
    private void askPassword(String id,Uri uri){
        LinearLayout fields=new LinearLayout(activity);fields.setOrientation(LinearLayout.VERTICAL);fields.setPadding(32,12,32,0);
        TextView explanation=new TextView(activity);explanation.setText(t("personal.keyHelp"));fields.addView(explanation);
        EditText store=new EditText(activity),key=new EditText(activity);
        store.setHint(t("personal.password"));key.setHint(t("personal.keyPasswordHint"));
        for(EditText field:new EditText[]{store,key}){field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);field.setSingleLine(true);field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);fields.addView(field);}
        AlertDialog dialog=new AlertDialog.Builder(activity).setTitle(t("personal.importKey")).setView(fields).setNegativeButton(t("common.cancel"),null).setPositiveButton(t("personal.import"),(d,which)->{char[] password=store.getText().toString().toCharArray(),keyPassword=key.length()==0?password.clone():key.getText().toString().toCharArray();store.setText("");key.setText("");updates.importKey(id,uri,password,keyPassword);}).create();
        dialog.setOnDismissListener(d->{store.setText("");key.setText("");});dialog.show();dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }
    private String t(String key){return LocaleText.text(activity,key,key);}
}
