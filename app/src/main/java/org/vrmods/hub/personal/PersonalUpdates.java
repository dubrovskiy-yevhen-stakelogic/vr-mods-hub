package org.vrmods.hub.personal;

import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.Build;
import org.json.*;
import org.vrmods.hub.core.HubEngine;
import java.io.*;
import java.security.MessageDigest;
import java.net.HttpURLConnection;
import java.net.URL;
import org.vrmods.hub.core.UpdatePolicy;
import java.util.Arrays;
import java.util.concurrent.*;

/** Private, bounded personal-build pipeline. No filesystem paths arrive from JavaScript. */
public final class PersonalUpdates {
    private static PersonalUpdates instance;
    public static synchronized PersonalUpdates get(Context context) { if(instance==null)instance=new PersonalUpdates(context.getApplicationContext());return instance; }
    private final Context context;
    private final SigningKeyVault vault;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private volatile Runnable listener;
    private volatile boolean busy,canceled,foreground;
    private volatile String activeId="",message="";
    private PersonalUpdates(Context context){this.context=context;vault=new SigningKeyVault(context);cleanup();}
    public void setListener(Runnable listener){this.listener=listener;}
    public boolean busy(){return busy;}
    public void cancel(){canceled=true;}
    /** Schema-1 personal packs (source-only), or only the key import for a game-build mod (RDR1 flow C0). */
    private static boolean gameBuild(JSONObject mod){return "game-build".equals(mod.optString("updatePolicy"));}
    public JSONObject state(String id){JSONObject state=new JSONObject();try{JSONObject mod=mod(id);boolean eligible=("source-only".equals(mod.optString("updatePolicy"))||gameBuild(mod))&&!"development".equals(mod.optString("channel"))&&mod.optBoolean("installed");state.put("eligible",eligible).put("keyOnly",gameBuild(mod)).put("busy",busy).put("active",id.equals(activeId)).put("messageKey",id.equals(activeId)?message:"");if(eligible){PackageInfo installed=installed(mod);state.put("hasKey",vault.contains(signer(installed)));}}catch(Exception ignored){}return state;}
    public synchronized void importKey(String id,Uri uri,char[] password,char[] keyPassword){
        if(busy){Arrays.fill(password,'\0');Arrays.fill(keyPassword,'\0');return;}busy=true;canceled=false;foreground=false;activeId=id;update("personal.importingKey");
        worker.execute(()->{byte[] bytes=null;try{PackageInfo installed=eligible(id,true);try(InputStream input=context.getContentResolver().openInputStream(uri)){if(input==null)throw new IOException("personal.invalidKeyFile");bytes=ModPack.readBounded(input,SigningKeys.MAX_STORE);}SigningKeys.KeyMaterial material=SigningKeys.read(bytes,password,keyPassword,signer(installed));stored(material);update("personal.keyImported");}catch(Exception error){update(errorKey(error));}finally{if(bytes!=null)Arrays.fill(bytes,(byte)0);Arrays.fill(password,'\0');Arrays.fill(keyPassword,'\0');busy=false;emit();}});
    }
    /**
     * Key import without a password prompt first: the RDR1 kit keystore (and a Hub key export) opens with the kit's
     * public constant password. Only when that fails does {@code askPassword} run (after the worker finished).
     */
    public synchronized void importKeyAuto(String id,Uri uri,Runnable askPassword){
        if(busy)return;busy=true;canceled=false;foreground=false;activeId=id;update("personal.importingKey");
        worker.execute(()->{byte[] bytes=null;boolean ask=false;try{PackageInfo installed=eligible(id,true);try(InputStream input=context.getContentResolver().openInputStream(uri)){if(input==null)throw new IOException("personal.invalidKeyFile");bytes=ModPack.readBounded(input,SigningKeys.MAX_STORE);}
            try{SigningKeys.KeyMaterial material=SigningKeys.loadWithKnownPasswords(bytes,signer(installed));stored(material);update("personal.keyImported");}
            catch(java.security.GeneralSecurityException error){if("personal.keyPassword".equals(error.getMessage())){ask=true;update("personal.passwordNeeded");}else throw error;}}
            catch(Exception error){update(errorKey(error));}finally{if(bytes!=null)Arrays.fill(bytes,(byte)0);busy=false;emit();if(ask)askPassword.run();}});
    }
    /** Stores an imported key; a Hub key export gets its Hub-key role back on a headset without one. */
    private void stored(SigningKeys.KeyMaterial material)throws Exception{vault.store(material);try{new org.vrmods.hub.game.HubKeys(context).adoptIfHubKey(material);}catch(Exception ignored){}}
    public synchronized boolean startPack(String id,Uri uri){
        return start(id,uri,null);
    }
    public synchronized boolean startRemote(String id,int index){
        try{JSONArray candidates=mod(id).getJSONArray("personalCandidates");if(index<0||index>=candidates.length())return false;JSONObject candidate=candidates.getJSONObject(index);if(!UpdatePolicy.allowedUrl(candidate.getString("url"))||!UpdatePolicy.validDigest(candidate.getString("sha256"))||candidate.getLong("size")<=0||candidate.getLong("size")>ModPack.MAX_PACK)return false;return start(id,Uri.parse(candidate.getString("url")),candidate);}catch(Exception error){activeId=id;update("personal.failed");return false;}
    }
    private boolean start(String id,Uri uri,JSONObject remote){
        if(busy||HubEngine.get(context).snapshot().optBoolean("busy"))return false;
        try{eligible(id,false);}catch(Exception error){activeId=id;update(errorKey(error));return false;}
        busy=true;canceled=false;foreground=false;activeId=id;update("personal.readingPack");
        try{Intent intent=new Intent(context,PersonalUpdateService.class).setData(uri).putExtra("id",id);if(remote!=null)intent.putExtra("remote",remote.toString());context.startForegroundService(intent);return true;}
        catch(Exception error){busy=false;update("personal.storage");return false;}
    }
    void begin(String id,Uri uri,String remoteJson){worker.execute(()->{
        foreground=true;
        File directory=new File(context.getFilesDir(),"personal-work"),pack=new File(directory,"update.vrmod"),prepared=new File(directory,"prepared.apk");
        HttpURLConnection connection=null;
        try{
            PackageInfo installed=eligible(id,false);SigningKeys.KeyMaterial key=vault.load(signer(installed));
            if(!directory.exists()&&!directory.mkdirs())throw new IOException("personal.storage");
            long baseSize=ModPack.expandedSize(new File(installed.applicationInfo.sourceDir));if(directory.getUsableSpace()<baseSize*4+ModPack.MAX_PACK+64L*1024*1024)throw new IOException("personal.storage");
            JSONObject remote=remoteJson==null?null:new JSONObject(remoteJson);long limit=remote==null?ModPack.MAX_PACK:remote.getLong("size");
            if(remote!=null){update("personal.downloading");connection=connect(uri.toString());long length=connection.getContentLengthLong();if(length>0&&length!=limit)throw new IOException("personal.badPayload");}
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(InputStream input=connection==null?context.getContentResolver().openInputStream(uri):connection.getInputStream();FileOutputStream out=new FileOutputStream(pack)){if(input==null)throw new IOException("personal.invalidPack");byte[] buffer=new byte[65536];long count=0;int n;while((n=input.read(buffer))!=-1){if(canceled)throw new IOException("personal.canceled");if((count+=n)>limit)throw new IOException("personal.invalidPack");out.write(buffer,0,n);digest.update(buffer,0,n);}out.getFD().sync();if(remote!=null&&(count!=limit||!SigningKeys.hex(digest.digest()).equalsIgnoreCase(remote.getString("sha256"))))throw new IOException("personal.badPayload");}
            update("personal.verifying");
            JSONObject revision=ModPack.prepare(context,pack,id,installed,key,prepared,new ModPack.Progress(){public void update(String key){PersonalUpdates.this.update(key);}public boolean canceled(){return canceled;}});
            if(canceled)throw new IOException("personal.canceled");
            revision.put("baselineLastUpdateTime",installed.lastUpdateTime).put("baselineSourceDir",installed.applicationInfo.sourceDir);
            if(!HubEngine.get(context).stagePreparedUpdate(id,prepared,revision))throw new IOException("personal.stageFailed");
            // Keep the foreground service and source alive until asynchronous verification finishes.
            while(HubEngine.get(context).snapshot().optBoolean("busy"))Thread.sleep(200);
            JSONObject staged=mod(id);if(!staged.optBoolean("canInstall")||!revision.getString("buildId").equals(staged.optJSONObject("candidateRevision")==null?"":staged.getJSONObject("candidateRevision").optString("buildId")))throw new IOException("personal.stageFailed");
            update("personal.prepared");
        }catch(Exception error){update(errorKey(error));}
        finally{if(connection!=null)connection.disconnect();cleanup();busy=false;foreground=false;context.stopService(new Intent(context,PersonalUpdateService.class));emit();}
    });}
    private void cleanup(){File directory=new File(context.getFilesDir(),"personal-work");for(String name:new String[]{"update.vrmod","prepared.apk","personal-unsigned.apk"})new File(directory,name).delete();File payload=new File(directory,"payload");File[] files=payload.listFiles();if(files!=null)for(File file:files)if(file.isFile()&&file.getName().matches("entry-[0-9]+"))file.delete();payload.delete();}
    private static HttpURLConnection connect(String address)throws IOException{
        String current=address;
        for(int redirects=0;redirects<=5;redirects++){
            if(!UpdatePolicy.allowedUrl(current))throw new IOException("personal.untrustedPack");HttpURLConnection connection=(HttpURLConnection)new URL(current).openConnection();connection.setInstanceFollowRedirects(false);connection.setConnectTimeout(20000);connection.setReadTimeout(30000);connection.setRequestProperty("User-Agent","VR-Mods-Hub/0.2 Android");connection.setRequestProperty("Accept-Encoding","identity");int status;try{status=connection.getResponseCode();}catch(IOException error){connection.disconnect();throw error;}
            if(status==301||status==302||status==303||status==307||status==308){String next=connection.getHeaderField("Location");connection.disconnect();if(next==null)throw new IOException("personal.failed");current=new URL(new URL(current),next).toString();continue;}
            if(status!=200){connection.disconnect();throw new IOException("personal.failed");}return connection;
        }throw new IOException("personal.failed");
    }
    private PackageInfo eligible(String id,boolean keyOnly)throws Exception{JSONObject mod=mod(id);boolean policy="source-only".equals(mod.optString("updatePolicy"))||keyOnly&&gameBuild(mod);if(!policy||"development".equals(mod.optString("channel"))||!mod.optBoolean("installed"))throw new IOException("personal.installFirst");return installed(mod);}
    private JSONObject mod(String id)throws Exception{JSONArray mods=HubEngine.get(context).snapshot().getJSONArray("mods");for(int i=0;i<mods.length();i++)if(id.equals(mods.getJSONObject(i).optString("id")))return mods.getJSONObject(i);throw new IOException("personal.installFirst");}
    private PackageInfo installed(JSONObject mod)throws Exception{String pkg=mod.optString("installedPackageName",mod.optString("packageName"));return context.getPackageManager().getPackageInfo(pkg,PackageManager.GET_SIGNING_CERTIFICATES);}
    public static String signer(PackageInfo info)throws Exception{android.content.pm.Signature[] signatures=info.signingInfo==null?info.signatures:info.signingInfo.getApkContentsSigners();if(signatures==null||signatures.length!=1)throw new IOException("personal.keyMismatch");return SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(signatures[0].toByteArray()));}
    private static String errorKey(Exception error){String value=error.getMessage();return value!=null&&value.matches("personal\\.[A-Za-z]+")?value:"personal.failed";}
    private void update(String key){message=key;if(busy&&foreground)PersonalUpdateService.progress(context,key);emit();}
    private void emit(){Runnable callback=listener;if(callback!=null)callback.run();}
}
