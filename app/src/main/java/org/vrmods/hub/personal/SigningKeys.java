package org.vrmods.hub.personal;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.*;
import javax.crypto.EncryptedPrivateKeyInfo;

/**
 * Import of the user's own PKCS12 or JKS key, plus generation and PKCS12 export of the Hub personal key.
 * The only password ever tried without the user typing it is the RDR1 VR kit's published constant (KIT_*).
 */
public final class SigningKeys {
    public static final int MAX_STORE = 4 * 1024 * 1024;
    /** Alias of the RDR1 VR kit keystore (kit tools/build.py KEY_ALIAS, unchanged since kit 0.1.0). */
    public static final String KIT_KEY_ALIAS = "rdrvr";
    /**
     * The RDR1 VR kit's public constant keystore password (kit tools/build.py KEY_PASSWORD, unchanged since 0.1.0).
     * Not a secret: it is published in the kit sources and only fixes the file format. The kit keeps the key file
     * private instead. The Hub uses it to open kit keys and to export its own key for the PC kit.
     */
    private static final String KIT_KEY_PASSWORD = "rdrvrrdrvr";
    /** Fresh copy of the kit's constant password; the caller should clear it after use. */
    public static char[] kitPassword() { return KIT_KEY_PASSWORD.toCharArray(); }
    public static final class KeyMaterial {
        public final PrivateKey privateKey;
        public final List<X509Certificate> certificates;
        public KeyMaterial(PrivateKey key,List<X509Certificate> chain) { privateKey=key;certificates=Collections.unmodifiableList(new ArrayList<>(chain)); }
        public String fingerprint() throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(certificates.get(0).getEncoded())); }
    }
    private SigningKeys() { }
    public static KeyMaterial read(byte[] bytes,char[] storePassword,char[] keyPassword,String expectedSigner) throws Exception {
        if(bytes.length<20||bytes.length>MAX_STORE||expectedSigner==null||!expectedSigner.matches("[a-fA-F0-9]{64}"))throw new IOException("personal.invalidKeyFile");
        List<KeyMaterial> keys;
        if(((bytes[0]&255)<<24|(bytes[1]&255)<<16|(bytes[2]&255)<<8|(bytes[3]&255))==0xfeedfeed) keys=readJks(bytes,storePassword,keyPassword,expectedSigner);
        else {
            KeyStore store=KeyStore.getInstance("PKCS12");
            try(InputStream in=new ByteArrayInputStream(bytes)){store.load(in,storePassword);}
            keys=new ArrayList<>();Enumeration<String> aliases=store.aliases();int count=0;
            while(aliases.hasMoreElements()) {
                if(++count>32)throw new IOException("personal.invalidKeyFile");
                String alias=aliases.nextElement();if(!store.isKeyEntry(alias))continue;
                java.security.cert.Certificate[] chain=store.getCertificateChain(alias);
                if(chain==null||chain.length==0||chain.length>8||!(chain[0] instanceof X509Certificate))continue;
                if(!hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())).equalsIgnoreCase(expectedSigner))continue;
                Key key=store.getKey(alias,keyPassword);
                if(!(key instanceof PrivateKey))continue;
                List<X509Certificate> certs=new ArrayList<>();for(java.security.cert.Certificate cert:chain)certs.add((X509Certificate)cert);
                keys.add(new KeyMaterial((PrivateKey)key,certs));
            }
        }
        for(KeyMaterial key:keys)if(key.fingerprint().equalsIgnoreCase(expectedSigner)){verify(key);return key;}
        throw new GeneralSecurityException("personal.keyMismatch");
    }
    /**
     * Opens a key file with the known public constant passwords only (today: the kit's), store and key password equal.
     * Returns the key whose certificate SHA-256 equals {@code expectedSigner}.
     * Throws {@code personal.keyMismatch} when a known password opens the file but no key matches the signer, and
     * {@code personal.keyPassword} when no known password opens it (the caller then asks the user for the password).
     */
    public static KeyMaterial loadWithKnownPasswords(byte[] bytes,String expectedSigner) throws Exception {
        if(bytes==null||bytes.length<20||bytes.length>MAX_STORE||expectedSigner==null||!expectedSigner.matches("[a-fA-F0-9]{64}"))throw new IOException("personal.invalidKeyFile");
        char[] password=kitPassword(),keyPassword=kitPassword();
        try{return read(bytes,password,keyPassword,expectedSigner);}
        catch(GeneralSecurityException error){if("personal.keyMismatch".equals(error.getMessage()))throw error;throw new GeneralSecurityException("personal.keyPassword");}
        catch(Exception error){throw new GeneralSecurityException("personal.keyPassword");}
        finally{Arrays.fill(password,'\0');Arrays.fill(keyPassword,'\0');}
    }
    /** Generates an RSA key pair with a self-signed certificate (no extensions), valid from now minus one day. */
    public static KeyMaterial generateRsa(String subjectDn,int bits,int years) throws Exception {
        if(bits<2048||bits>8192||subjectDn==null||subjectDn.isEmpty())throw new IllegalArgumentException("invalid key parameters");
        KeyPairGenerator generator=KeyPairGenerator.getInstance("RSA");
        generator.initialize(new java.security.spec.RSAKeyGenParameterSpec(bits,java.security.spec.RSAKeyGenParameterSpec.F4),new SecureRandom());
        KeyPair pair=generator.generateKeyPair();
        X509Certificate certificate=org.vrmods.hub.build.X509Builder.selfSigned(pair).subject(subjectDn)
            .validityYears(java.time.Instant.now().minus(1,java.time.temporal.ChronoUnit.DAYS),years).build();
        KeyMaterial material=new KeyMaterial(pair.getPrivate(),Collections.singletonList(certificate));
        verify(material);return material;
    }
    /** PKCS12 bytes with one key entry {@code alias}; store and key password are both {@code password}. */
    public static byte[] toPkcs12(KeyMaterial material,String alias,char[] password) throws Exception {
        if(alias==null||!alias.matches("[a-z0-9._-]{1,64}"))throw new IllegalArgumentException("invalid alias");
        verify(material);
        KeyStore store=KeyStore.getInstance("PKCS12");store.load(null,null);
        store.setKeyEntry(alias,material.privateKey,password,material.certificates.toArray(new X509Certificate[0]));
        ByteArrayOutputStream out=new ByteArrayOutputStream();store.store(out,password);byte[] bytes=out.toByteArray();
        KeyMaterial check=read(bytes,password,password,material.fingerprint());
        if(!check.fingerprint().equals(material.fingerprint()))throw new GeneralSecurityException("personal.keyStoreFailed");
        return bytes;
    }
    static List<KeyMaterial> readJks(byte[] bytes,char[] password,char[] keyPassword,String expectedSigner) throws Exception {
        byte[] pass=passwordBytes(password);MessageDigest sha=MessageDigest.getInstance("SHA-1");
        sha.update(pass);sha.update("Mighty Aphrodite".getBytes(StandardCharsets.UTF_8));sha.update(bytes,0,bytes.length-20);
        byte[] expected=Arrays.copyOfRange(bytes,bytes.length-20,bytes.length);
        Arrays.fill(pass,(byte)0);
        if(!MessageDigest.isEqual(expected,sha.digest()))throw new GeneralSecurityException("personal.keyPassword");
        List<KeyMaterial> result=new ArrayList<>();
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes,0,bytes.length-20))){
            if(in.readInt()!=0xfeedfeed)throw new IOException("personal.invalidKeyFile");
            int version=in.readInt();if(version!=1&&version!=2)throw new IOException("personal.invalidKeyFile");
            int count=bounded(in.readInt(),32);
            for(int i=0;i<count;i++) {
                int tag=in.readInt();in.readUTF();in.readLong();
                if(tag==1){
                    byte[] encrypted=readBytes(in,MAX_STORE);byte[] clear=null;
                    try {
                        int n=bounded(in.readInt(),8);if(n==0)throw new IOException("personal.invalidKeyFile");
                        List<X509Certificate> chain=new ArrayList<>();for(int j=0;j<n;j++)chain.add(readCertificate(in,version));
                        if(!hex(MessageDigest.getInstance("SHA-256").digest(chain.get(0).getEncoded())).equalsIgnoreCase(expectedSigner))continue;
                        clear=unlockJks(encrypted,keyPassword);
                        result.add(new KeyMaterial(decodePrivate(clear,chain.get(0).getPublicKey().getAlgorithm()),chain));
                    }finally{Arrays.fill(encrypted,(byte)0);if(clear!=null)Arrays.fill(clear,(byte)0);}
                }else if(tag==2)readCertificate(in,version);
                else throw new IOException("personal.invalidKeyFile");
            }
            if(in.available()!=0)throw new IOException("personal.invalidKeyFile");
        }
        return result;
    }
    private static X509Certificate readCertificate(DataInputStream in,int version)throws Exception{
        if(version==2&&!"X.509".equals(in.readUTF()))throw new IOException("personal.invalidKeyFile");
        byte[] data=readBytes(in,65536);
        return (X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(data));
    }
    private static byte[] unlockJks(byte[] encrypted,char[] password)throws Exception{
        EncryptedPrivateKeyInfo info=new EncryptedPrivateKeyInfo(encrypted);
        if(!"1.3.6.1.4.1.42.2.17.1.1".equals(info.getAlgName())&&!"JAVASOFT_JDKKeyProtector".equals(info.getAlgName()))throw new GeneralSecurityException("personal.invalidKeyFile");
        byte[] protectedKey=info.getEncryptedData();if(protectedKey.length<41)throw new IOException("personal.invalidKeyFile");
        byte[] pass=passwordBytes(password),digest=Arrays.copyOf(protectedKey,20),clear=new byte[protectedKey.length-40];
        boolean valid=false;
        try {
            MessageDigest sha=MessageDigest.getInstance("SHA-1");
            for(int offset=0;offset<clear.length;offset+=20){sha.update(pass);digest=sha.digest(digest);for(int j=0;j<20&&offset+j<clear.length;j++)clear[offset+j]=(byte)(protectedKey[20+offset+j]^digest[j]);}
            sha.update(pass);sha.update(clear);
            if(!MessageDigest.isEqual(sha.digest(),Arrays.copyOfRange(protectedKey,protectedKey.length-20,protectedKey.length)))throw new GeneralSecurityException("personal.keyPassword");
            valid=true;return clear;
        }finally{Arrays.fill(pass,(byte)0);Arrays.fill(digest,(byte)0);Arrays.fill(protectedKey,(byte)0);if(!valid)Arrays.fill(clear,(byte)0);}
    }
    public static PrivateKey decodePrivate(byte[] bytes,String algorithm)throws Exception{
        if(!algorithm.equals("RSA")&&!algorithm.equals("EC"))throw new GeneralSecurityException("personal.unsupportedKey");
        return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(bytes));
    }
    public static void verify(KeyMaterial material)throws Exception{
        byte[] probe=new byte[32];new SecureRandom().nextBytes(probe);
        String algorithm="RSA".equals(material.privateKey.getAlgorithm())?"SHA256withRSA":"EC".equals(material.privateKey.getAlgorithm())?"SHA256withECDSA":"";
        if(algorithm.isEmpty())throw new GeneralSecurityException("personal.unsupportedKey");
        Signature signature=Signature.getInstance(algorithm);signature.initSign(material.privateKey);signature.update(probe);byte[] signed=signature.sign();
        signature.initVerify(material.certificates.get(0));signature.update(probe);if(!signature.verify(signed))throw new GeneralSecurityException("personal.keyMismatch");
    }
    static int bounded(int value,int max)throws IOException{if(value<0||value>max)throw new IOException("personal.invalidKeyFile");return value;}
    static byte[] readBytes(DataInputStream in,int max)throws IOException{byte[] data=new byte[bounded(in.readInt(),max)];in.readFully(data);return data;}
    private static byte[] passwordBytes(char[] password){byte[] result=new byte[password.length*2];for(int i=0;i<password.length;i++){result[2*i]=(byte)(password[i]>>8);result[2*i+1]=(byte)password[i];}return result;}
    public static String hex(byte[] data){StringBuilder s=new StringBuilder(data.length*2);for(byte b:data)s.append(String.format(java.util.Locale.ROOT,"%02x",b&255));return s.toString();}
}
