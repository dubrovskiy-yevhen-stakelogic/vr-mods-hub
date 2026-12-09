package org.vrmods.hub.personal;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.security.*;
import java.security.cert.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** Matching personal keys are encrypted by Android Keystore and excluded from backups. */
public final class SigningKeyVault {
    private static final String ALIAS="vrmods.personal.signing.v1";
    private static final String HUB_POINTER="hub-key.txt";
    private final File directory;
    public SigningKeyVault(Context context){directory=new File(context.getNoBackupFilesDir(),"signing-keys");}
    private File file(String signer)throws IOException{if(signer==null||!signer.matches("[a-f0-9]{64}"))throw new IOException("personal.invalidKeyFile");return new File(directory,signer+".sealed");}
    public boolean contains(String signer){try{return file(signer).isFile();}catch(IOException e){return false;}}
    /** Certificate SHA-256 of every stored key (lowercase hex, sorted). */
    public synchronized List<String> signers(){
        List<String> result=new ArrayList<>();String[] names=directory.list();
        if(names!=null)for(String name:names)if(name.matches("[a-f0-9]{64}[.]sealed"))result.add(name.substring(0,64));
        Collections.sort(result);return result;
    }
    /** The one Hub personal key of this headset, or null. Only a stored key can be the Hub key. */
    public synchronized String hubKeySigner(){
        File pointer=new File(directory,HUB_POINTER);
        if(!pointer.isFile()||pointer.length()>256)return null;
        try{String signer=new String(java.nio.file.Files.readAllBytes(pointer.toPath()),java.nio.charset.StandardCharsets.US_ASCII).trim();return signer.matches("[a-f0-9]{64}")&&contains(signer)?signer:null;}catch(IOException e){return null;}
    }
    /** Marks a stored key as the Hub key. Atomic (tmp + fsync + rename). */
    public synchronized void setHubKeySigner(String signer)throws IOException{
        if(!contains(signer))throw new IOException("personal.keyRequired");
        File temp=new File(directory,HUB_POINTER+".tmp"),target=new File(directory,HUB_POINTER);
        try(FileOutputStream out=new FileOutputStream(temp)){out.write((signer+"\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));out.getFD().sync();}
        if(!temp.renameTo(target)){temp.delete();throw new IOException("personal.keyStoreFailed");}
    }
    public synchronized void store(SigningKeys.KeyMaterial material)throws Exception {
        SigningKeys.verify(material);String signer=material.fingerprint();
        if(!directory.exists()&&!directory.mkdirs())throw new IOException("personal.keyStoreFailed");
        byte[] clear;
        try(ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream out=new DataOutputStream(bytes)){
            out.writeUTF(material.privateKey.getAlgorithm());byte[] pk=material.privateKey.getEncoded();try{out.writeInt(pk.length);out.write(pk);}finally{Arrays.fill(pk,(byte)0);}
            out.writeInt(material.certificates.size());for(X509Certificate cert:material.certificates){byte[] der=cert.getEncoded();out.writeInt(der.length);out.write(der);}out.flush();clear=bytes.toByteArray();
        }
        File target=file(signer),temp=new File(directory,signer+".tmp");
        try{
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.ENCRYPT_MODE,secret());cipher.updateAAD(signer.getBytes(java.nio.charset.StandardCharsets.UTF_8));byte[] encrypted=cipher.doFinal(clear);
            try(FileOutputStream stream=new FileOutputStream(temp);DataOutputStream out=new DataOutputStream(stream)){out.writeInt(0x56484b31);out.writeInt(cipher.getIV().length);out.write(cipher.getIV());out.writeInt(encrypted.length);out.write(encrypted);out.flush();stream.getFD().sync();}
            if(!temp.renameTo(target))throw new IOException("personal.keyStoreFailed");
        }finally{Arrays.fill(clear,(byte)0);if(temp.exists())temp.delete();}
    }
    public synchronized SigningKeys.KeyMaterial load(String signer)throws Exception{
        File source=file(signer);if(!source.isFile()||source.length()>SigningKeys.MAX_STORE)throw new IOException("personal.keyRequired");
        byte[] clear=null;
        try(DataInputStream in=new DataInputStream(new FileInputStream(source))){
            if(in.readInt()!=0x56484b31)throw new IOException("personal.invalidKeyFile");byte[] iv=SigningKeys.readBytes(in,16);if(iv.length!=12)throw new IOException("personal.invalidKeyFile");byte[] encoded=SigningKeys.readBytes(in,SigningKeys.MAX_STORE);if(in.read()!=-1)throw new IOException("personal.invalidKeyFile");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,secret(),new GCMParameterSpec(128,iv));cipher.updateAAD(signer.getBytes(java.nio.charset.StandardCharsets.UTF_8));clear=cipher.doFinal(encoded);
            try(DataInputStream data=new DataInputStream(new ByteArrayInputStream(clear))){String algorithm=data.readUTF();byte[] pk=SigningKeys.readBytes(data,65536);PrivateKey key;try{key=SigningKeys.decodePrivate(pk,algorithm);}finally{Arrays.fill(pk,(byte)0);}int count=SigningKeys.bounded(data.readInt(),8);List<X509Certificate> chain=new ArrayList<>();for(int i=0;i<count;i++)chain.add((X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(SigningKeys.readBytes(data,65536))));if(count==0||data.read()!=-1)throw new IOException("personal.invalidKeyFile");SigningKeys.KeyMaterial result=new SigningKeys.KeyMaterial(key,chain);if(!result.fingerprint().equals(signer))throw new GeneralSecurityException("personal.keyMismatch");SigningKeys.verify(result);return result;}
        }finally{if(clear!=null)Arrays.fill(clear,(byte)0);}
    }
    private SecretKey secret()throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        if(store.containsAlias(ALIAS))return (SecretKey)store.getKey(ALIAS,null);
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build());return generator.generateKey();
    }
}
