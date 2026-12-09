package org.vrmods.hub.personal;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.zip.*;

/** Authenticated code-only updates over a user's already-installed personal build. */
public final class ModPack {
    public static final long MAX_PACK=256L*1024*1024;
    private static final long MAX_APK=1536L*1024*1024;
    public interface Progress { void update(String key); boolean canceled(); }
    private ModPack() { }
    public static long expandedSize(File file)throws IOException{long total=0;int count=0;try(ZipFile zip=new ZipFile(file)){Enumeration<? extends ZipEntry> entries=zip.entries();while(entries.hasMoreElements()){ZipEntry entry=entries.nextElement();if(++count>50000||entry.getSize()<0||(total+=entry.getSize())>MAX_APK)throw new IOException("personal.unsupportedBase");}}return total;}
    public static JSONObject inspect(Context context,File file,String id,String packageName,long versionCode)throws Exception{
        try(ZipFile zip=new ZipFile(file)){return verifiedManifest(context,zip,id,packageName,versionCode);}
    }
    public static JSONObject prepare(Context context,File pack,String id,PackageInfo installed,SigningKeys.KeyMaterial key,File target,Progress progress)throws Exception{
        long installedCode=Build.VERSION.SDK_INT>=28?installed.getLongVersionCode():installed.versionCode;
        File source=new File(installed.applicationInfo.sourceDir);
        if(!source.isFile()||source.length()>MAX_APK)throw new IOException("personal.unsupportedBase");
        File unsigned=new File(target.getParentFile(),"personal-unsigned.apk");
        File payloadDir=new File(target.getParentFile(),"payload");
        if(!payloadDir.exists()&&!payloadDir.mkdirs())throw new IOException("personal.storage");
        List<File> temporary=new ArrayList<>();temporary.add(unsigned);
        try(ZipFile bundle=new ZipFile(pack);ZipFile base=new ZipFile(source)){
            JSONObject manifest=verifiedManifest(context,bundle,id,installed.packageName,installedCode);
            JSONArray checks=manifest.getJSONArray("checks");
            for(int i=0;i<checks.length();i++){check(progress);JSONObject condition=checks.getJSONObject(i);ZipEntry member=base.getEntry(condition.getString("path"));if(member==null||member.getSize()!=condition.getLong("size"))throw new IOException("personal.baseMismatch");try(InputStream input=base.getInputStream(member)){if(!digest(input,MAX_APK,progress).equals(condition.getString("sha256")))throw new IOException("personal.baseMismatch");}}
            JSONObject current=org.vrmods.hub.core.ModRevisionReader.read(installed);
            if(current!=null){if(current.optLong("sequence",0)>manifest.getLong("sequence"))throw new IOException("personal.revisionOlder");Integer comparison=org.vrmods.hub.core.UpdatePolicy.compareVersions(manifest.getString("version"),current.optString("modVersion"));if(comparison!=null&&comparison<0)throw new IOException("personal.revisionOlder");}
            LinkedHashMap<String,File> replacements=new LinkedHashMap<>();
            JSONArray entries=manifest.getJSONArray("entries");long total=0;
            for(int i=0;i<entries.length();i++){
                check(progress);JSONObject entry=entries.getJSONObject(i);String path=entry.getString("path");
                ZipEntry old=base.getEntry(path);String before=entry.getString("beforeSha256");
                if("absent".equals(before)){if(old!=null)throw new IOException("personal.baseMismatch");}
                else {if(old==null||old.isDirectory())throw new IOException("personal.baseMismatch");try(InputStream input=base.getInputStream(old)){if(!digest(input,MAX_APK,progress).equals(before))throw new IOException("personal.baseMismatch");}}
                File payload=new File(payloadDir,"entry-"+i);temporary.add(payload);
                long expected=entry.getLong("size");total+=expected;if(total>MAX_PACK)throw new IOException("personal.invalidPack");
                ZipEntry member=bundle.getEntry(entry.getString("source"));if(member==null||member.isDirectory()||member.getSize()!=expected)throw new IOException("personal.invalidPack");
                MessageDigest sha=MessageDigest.getInstance("SHA-256");
                try(InputStream input=bundle.getInputStream(member);FileOutputStream out=new FileOutputStream(payload)){copy(input,out,expected,sha,progress);out.getFD().sync();}
                if(!SigningKeys.hex(sha.digest()).equals(entry.getString("sha256")))throw new GeneralSecurityException("personal.badPayload");
                replacements.put(path,payload);
            }
            JSONObject revision=new JSONObject().put("schemaVersion",1).put("modId",id).put("packageName",installed.packageName).put("baseVersionCode",installedCode).put("modVersion",manifest.getString("version")).put("buildId",manifest.getString("buildId")).put("sequence",manifest.getLong("sequence")).put("authority",manifest.getString("keyId"));
            if(manifest.optString("engineSha256").matches("[a-f0-9]{64}"))revision.put("engineSha256",manifest.getString("engineSha256"));
            progress.update("personal.building");
            Set<String> written=new HashSet<>();long outputSize=0;
            try(FileOutputStream stream=new FileOutputStream(unsigned);ZipOutputStream out=new ZipOutputStream(stream)){
                Enumeration<? extends ZipEntry> existing=base.entries();int count=0;
                while(existing.hasMoreElements()){
                    check(progress);if(++count>50000)throw new IOException("personal.invalidPack");ZipEntry entry=existing.nextElement();String name=entry.getName();
                    if(!safePath(name)||!written.add(name))throw new IOException("personal.invalidPack");
                    if(name.matches("(?i)META-INF/(?:MANIFEST\\.MF|[^/]+\\.(?:SF|RSA|DSA|EC))")||name.equals("stamp-cert-sha256")||name.equals("assets/vrmods-hub/revision.json")||entry.isDirectory())continue;
                    File replacement=replacements.remove(name);
                    long size=replacement==null?entry.getSize():replacement.length();if(size<0||(outputSize+=size)>MAX_APK)throw new IOException("personal.storage");
                    int method=name.endsWith(".so")?ZipEntry.STORED:entry.getMethod();
                    if(replacement==null){try(InputStream input=base.getInputStream(entry)){writeEntry(out,name,input,size,method,entry.getCrc(),progress);}}
                    else writeFile(out,name,replacement,method,progress);
                }
                for(Map.Entry<String,File> entry:replacements.entrySet())writeFile(out,entry.getKey(),entry.getValue(),entry.getKey().endsWith(".so")?ZipEntry.STORED:ZipEntry.DEFLATED,progress);
                byte[] metadata=revision.toString().getBytes(StandardCharsets.UTF_8);
                writeEntry(out,"assets/vrmods-hub/revision.json",new ByteArrayInputStream(metadata),metadata.length,ZipEntry.DEFLATED,0,progress);
                out.finish();stream.getFD().sync();
            }
            check(progress);progress.update("personal.signing");
            ApkSigner.SignerConfig signer=new ApkSigner.SignerConfig.Builder("personal",key.privateKey,key.certificates).build();
            new ApkSigner.Builder(Collections.singletonList(signer)).setInputApk(unsigned).setOutputApk(target).setMinSdkVersion(26)
                .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).setV4SigningEnabled(false)
                .setOtherSignersSignaturesPreserved(false).setAlignmentPreserved(false).setLibraryPageAlignmentBytes(16384).build().sign();
            check(progress);ApkVerifier.Result verified=new ApkVerifier.Builder(target).setMinCheckedPlatformVersion(26).build().verify();
            if(!verified.isVerified()||verified.getSignerCertificates().size()!=1||!SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(verified.getSignerCertificates().get(0).getEncoded())).equals(key.fingerprint()))throw new GeneralSecurityException("personal.signingFailed");
            return revision;
        }finally{for(File temp:temporary)if(temp.isFile())temp.delete();if(payloadDir.isDirectory())payloadDir.delete();}
    }
    private static JSONObject verifiedManifest(Context context,ZipFile zip,String id,String packageName,long versionCode)throws Exception{
        Set<String> names=new HashSet<>();Enumeration<? extends ZipEntry> all=zip.entries();long total=0;int count=0;
        while(all.hasMoreElements()){ZipEntry e=all.nextElement();if(++count>128||!safePath(e.getName())||!names.add(e.getName())||e.getSize()<0||(total+=e.getSize())>MAX_PACK)throw new IOException("personal.invalidPack");}
        byte[] bytes=read(zip,"manifest.json",128*1024),signature=read(zip,"manifest.sig",8192);
        JSONObject manifest=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
        if(manifest.getInt("schemaVersion")!=1||!id.equals(manifest.getString("modId"))||!packageName.equals(manifest.getString("packageName"))||manifest.getLong("baseVersionCode")!=versionCode||!"arm64-v8a".equals(manifest.getString("abi")))throw new IOException("personal.baseMismatch");
        String keyId=manifest.getString("keyId");
        if(!ModAuthority.load(context.getAssets().open(ModAuthority.ASSET)).verify(keyId,bytes,signature))throw new GeneralSecurityException("personal.untrustedPack");
        if(!manifest.getString("version").matches("[0-9][A-Za-z0-9.+_-]{0,63}")||!manifest.getString("buildId").matches("[a-f0-9]{64}"))throw new IOException("personal.invalidPack");
        if(manifest.getLong("sequence")<=0)throw new IOException("personal.invalidPack");
        JSONArray checks=manifest.getJSONArray("checks");if(checks.length()<1||checks.length()>128)throw new IOException("personal.invalidPack");boolean hasManifest=false;Set<String> checkedPaths=new HashSet<>();
        for(int i=0;i<checks.length();i++){JSONObject condition=checks.getJSONObject(i);String path=condition.getString("path");if(!safePath(path)||!checkedPaths.add(path)||!condition.getString("sha256").matches("[a-f0-9]{64}")||condition.getLong("size")<0||condition.getLong("size")>MAX_APK)throw new IOException("personal.invalidPack");if("AndroidManifest.xml".equals(path))hasManifest=true;}
        if(!hasManifest)throw new IOException("personal.invalidPack");
        JSONArray entries=manifest.getJSONArray("entries");if(entries.length()<1||entries.length()>64)throw new IOException("personal.invalidPack");Set<String> paths=new HashSet<>(),sources=new HashSet<>();
        for(int i=0;i<entries.length();i++){
            JSONObject entry=entries.getJSONObject(i);String path=entry.getString("path"),source=entry.getString("source");
            if(!allowedTarget(path)||!paths.add(path)||!source.matches("files/[A-Za-z0-9._-]+")||!sources.add(source)||!entry.getString("sha256").matches("[a-f0-9]{64}")||!(entry.getString("beforeSha256").matches("[a-f0-9]{64}")||"absent".equals(entry.getString("beforeSha256")))||entry.getLong("size")<=0||entry.getLong("size")>MAX_PACK)throw new IOException("personal.invalidPack");
        }
        return manifest;
    }
    private static boolean allowedTarget(String path){return safePath(path)&&!path.equals("assets/vrmods-hub/revision.json")&&(path.matches("lib/arm64-v8a/[A-Za-z0-9._-]+\\.so")||path.matches("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")||path.startsWith("assets/"));}
    private static boolean safePath(String name){return name!=null&&!name.isEmpty()&&!name.startsWith("/")&&!name.contains("\\")&&!name.contains(":")&&!name.matches(".*(?:^|/)\\.\\.?(?:/|$).*")&&!name.matches(".*[\\x00-\\x1f].*");}
    private static byte[] read(ZipFile zip,String path,int max)throws Exception{ZipEntry entry=zip.getEntry(path);if(entry==null||entry.isDirectory()||entry.getSize()>max)throw new IOException("personal.invalidPack");try(InputStream input=zip.getInputStream(entry)){return readBounded(input,max);}}
    public static byte[] readBounded(InputStream in,int max)throws IOException{ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))!=-1){if(out.size()+n>max)throw new IOException("personal.invalidPack");out.write(buffer,0,n);}return out.toByteArray();}
    private static String digest(InputStream in,long max,Progress progress)throws Exception{MessageDigest sha=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[65536];long read=0;int n;while((n=in.read(buffer))!=-1){check(progress);if((read+=n)>max)throw new IOException("personal.invalidPack");sha.update(buffer,0,n);}return SigningKeys.hex(sha.digest());}
    private static void writeFile(ZipOutputStream out,String path,File file,int method,Progress progress)throws Exception{CRC32 crc=new CRC32();try(InputStream in=new FileInputStream(file)){byte[] buffer=new byte[65536];int n;while((n=in.read(buffer))!=-1){check(progress);crc.update(buffer,0,n);}}try(InputStream in=new FileInputStream(file)){writeEntry(out,path,in,file.length(),method,crc.getValue(),progress);}}
    private static void writeEntry(ZipOutputStream out,String path,InputStream in,long size,int method,long crc,Progress progress)throws Exception{ZipEntry entry=new ZipEntry(path);entry.setTime(0);entry.setMethod(method);if(method==ZipEntry.STORED){entry.setSize(size);entry.setCompressedSize(size);entry.setCrc(crc);}out.putNextEntry(entry);copy(in,out,size,null,progress);out.closeEntry();}
    private static void copy(InputStream in,OutputStream out,long expected,MessageDigest sha,Progress progress)throws Exception{long count=0;byte[] buffer=new byte[65536];int n;while((n=in.read(buffer))!=-1){check(progress);if((count+=n)>expected)throw new IOException("personal.invalidPack");out.write(buffer,0,n);if(sha!=null)sha.update(buffer,0,n);}if(count!=expected)throw new IOException("personal.invalidPack");}
    private static void check(Progress progress)throws IOException{if(progress.canceled())throw new IOException("personal.canceled");}
}
