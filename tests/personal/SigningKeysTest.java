import org.vrmods.hub.personal.SigningKeys;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;

/** Uses generated fixture keys only; never touches developer/user signing keys. */
public final class SigningKeysTest {
    private static int checks;
    private static final char[] STORE = "fixture-store-password".toCharArray();
    private static final char[] ENTRY = "fixture-entry-password".toCharArray();
    private interface Attempt { void run() throws Exception; }
    private static void check(boolean result, String message) { if (!result) throw new AssertionError(message); checks++; }
    private static void reject(Attempt action, String message) throws Exception {
        try { action.run(); } catch (Exception expected) { checks++; return; }
        throw new AssertionError(message);
    }
    private static Path generate(Path dir, String name, String type, String algorithm) throws Exception {
        Path path = dir.resolve(name), tool = Paths.get(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        List<String> command = new ArrayList<>(Arrays.asList(tool.toString(), "-genkeypair", "-keystore", path.toString(), "-storetype", type, "-alias", "fixture", "-storepass", new String(STORE), "-keypass", new String(type.equals("JKS") ? ENTRY : STORE), "-dname", "CN=Isolated SigningKeys Test", "-keyalg", algorithm, "-validity", "30"));
        if (algorithm.equals("RSA")) command.addAll(Arrays.asList("-keysize", "2048"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output = process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new IOException("Fixture keytool failed: " + new String(output, StandardCharsets.UTF_8));
        return path;
    }
    private static String fingerprint(Path store, String type) throws Exception {
        KeyStore reference = KeyStore.getInstance(type);
        try (InputStream in = Files.newInputStream(store)) { reference.load(in, STORE); }
        return SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(reference.getCertificate("fixture").getEncoded()));
    }
    private static void refreshJksIntegrity(byte[] bytes) throws Exception {
        byte[] password = new byte[STORE.length * 2];
        for (int i = 0; i < STORE.length; i++) { password[i*2] = (byte)(STORE[i] >> 8); password[i*2+1] = (byte)STORE[i]; }
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        sha.update(password); sha.update("Mighty Aphrodite".getBytes(StandardCharsets.UTF_8)); sha.update(bytes, 0, bytes.length-20);
        System.arraycopy(sha.digest(), 0, bytes, bytes.length-20, 20);
        Arrays.fill(password, (byte)0);
    }
    private static final String KIT_PASS_ENV = "VRMODS_TEST_KIT_STOREPASS";
    /** keytool with the kit's password passed through the environment, never on the command line. */
    private static int keytoolKit(Path dir, String... args) throws Exception {
        Path tool = Paths.get(System.getProperty("java.home"), "bin", System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool");
        List<String> command = new ArrayList<>(); command.add(tool.toString()); command.addAll(Arrays.asList(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).directory(dir.toFile());
        char[] kit = SigningKeys.kitPassword(); builder.environment().put(KIT_PASS_ENV, new String(kit)); Arrays.fill(kit, '\0');
        Process process = builder.start(); process.getInputStream().readAllBytes();
        return process.waitFor();
    }
    private static String messageOf(Attempt action) {
        try { action.run(); } catch (Exception error) { return error.getMessage(); }
        return null;
    }
    private static void hubKeyAndKitPasswordChecks(Path dir) throws Exception {
        // The kit's keystore exactly as kit tools/build.py ensure_keystore creates it (PKCS12, alias rdrvr, RSA-3072).
        Path kit = dir.resolve("kit-rdrvr.keystore");
        check(keytoolKit(dir, "-genkeypair", "-noprompt", "-keystore", kit.toString(), "-storetype", "PKCS12", "-alias", "rdrvr",
            "-keyalg", "RSA", "-keysize", "3072", "-validity", "10000", "-storepass:env", KIT_PASS_ENV, "-keypass:env", KIT_PASS_ENV,
            "-dname", "CN=Red Dead Redemption VR Personal Build") == 0, "kit-style fixture keystore created");
        byte[] kitBytes = Files.readAllBytes(kit);
        KeyStore kitStore = KeyStore.getInstance("PKCS12");
        char[] kitPass = SigningKeys.kitPassword();
        try (InputStream in = new ByteArrayInputStream(kitBytes)) { kitStore.load(in, kitPass); } finally { Arrays.fill(kitPass, '\0'); }
        String kitSigner = SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(kitStore.getCertificate("rdrvr").getEncoded()));
        check(SigningKeys.loadWithKnownPasswords(kitBytes, kitSigner).fingerprint().equals(kitSigner), "kit keystore opens with the known constant password");
        check(SigningKeys.loadWithKnownPasswords(kitBytes, kitSigner.toUpperCase(Locale.ROOT)).fingerprint().equals(kitSigner), "known-password load accepts an upper-case signer");
        String unrelated = "00".repeat(32);
        check("personal.keyMismatch".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(kitBytes, unrelated))), "kit key with another installed signer -> keyMismatch");
        byte[] p12Bytes = Files.readAllBytes(dir.resolve("fixture.p12")), jksBytes = Files.readAllBytes(dir.resolve("fixture.jks"));
        String p12Signer = fingerprint(dir.resolve("fixture.p12"), "PKCS12"), jksSigner = fingerprint(dir.resolve("fixture.jks"), "JKS");
        check("personal.keyPassword".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(p12Bytes, p12Signer))), "PKCS12 with a user password -> keyPassword (ask the user)");
        check("personal.keyPassword".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(jksBytes, jksSigner))), "JKS with a user password -> keyPassword (ask the user)");
        byte[] kitTampered = kitBytes.clone(); kitTampered[kitTampered.length / 2] ^= 1;
        check("personal.keyPassword".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(kitTampered, kitSigner))), "tampered kit keystore rejected");
        check("personal.invalidKeyFile".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(kitBytes, "not-a-digest"))), "invalid signer -> invalidKeyFile");
        check("personal.invalidKeyFile".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(new byte[10], kitSigner))), "short file -> invalidKeyFile");
        check("personal.invalidKeyFile".equals(messageOf(() -> SigningKeys.loadWithKnownPasswords(null, kitSigner))), "null bytes -> invalidKeyFile");
        // A kit-password JKS (older JDK keytool default) also opens.
        Path kitJks = dir.resolve("kit-rdrvr.jks");
        check(keytoolKit(dir, "-genkeypair", "-noprompt", "-keystore", kitJks.toString(), "-storetype", "JKS", "-alias", "rdrvr",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "30", "-storepass:env", KIT_PASS_ENV, "-keypass:env", KIT_PASS_ENV,
            "-dname", "CN=Kit JKS fixture") == 0, "kit-password JKS fixture created");
        KeyStore jksStore = KeyStore.getInstance("JKS");
        char[] jksPass = SigningKeys.kitPassword();
        try (InputStream in = Files.newInputStream(kitJks)) { jksStore.load(in, jksPass); } finally { Arrays.fill(jksPass, '\0'); }
        String kitJksSigner = SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(jksStore.getCertificate("rdrvr").getEncoded()));
        check(SigningKeys.loadWithKnownPasswords(Files.readAllBytes(kitJks), kitJksSigner).fingerprint().equals(kitJksSigner), "kit-password JKS opens");

        // Hub personal key (HubKeys parameters): RSA-3072, self-signed, 30 years.
        long started = System.nanoTime();
        SigningKeys.KeyMaterial hub = SigningKeys.generateRsa("CN=VR Mods Hub personal key", 3072, 30);
        long millis = (System.nanoTime() - started) / 1_000_000;
        X509Certificate cert = hub.certificates.get(0);
        check(hub.certificates.size() == 1 && "RSA".equals(hub.privateKey.getAlgorithm()), "Hub key is one RSA certificate");
        check(((java.security.interfaces.RSAPublicKey) cert.getPublicKey()).getModulus().bitLength() == 3072, "Hub key is RSA-3072");
        check(((java.security.interfaces.RSAPublicKey) cert.getPublicKey()).getPublicExponent().equals(java.math.BigInteger.valueOf(65537)), "Hub key exponent F4");
        check(cert.getSubjectX500Principal().getName().equals("CN=VR Mods Hub personal key") && cert.getIssuerX500Principal().equals(cert.getSubjectX500Principal()), "Hub key subject, self-signed");
        long days = (cert.getNotAfter().getTime() - cert.getNotBefore().getTime()) / 86_400_000L;
        check(days >= 365L * 30 && days <= 365L * 30 + 9, "Hub key valid 30 years");
        check(cert.getNotBefore().getTime() < System.currentTimeMillis() - 3_600_000L, "Hub key notBefore tolerates clock skew");
        cert.checkValidity(); cert.verify(cert.getPublicKey());
        SigningKeys.KeyMaterial second = SigningKeys.generateRsa("CN=VR Mods Hub personal key", 3072, 30);
        check(!second.fingerprint().equals(hub.fingerprint()), "two generations give two keys");
        reject(() -> SigningKeys.generateRsa("CN=x", 1024, 30), "weak RSA size accepted");
        reject(() -> SigningKeys.generateRsa("", 3072, 30), "empty subject accepted");

        // Export: PKCS12, alias rdrvr, kit password; opens with the known password and with the kit's keytool call.
        char[] exportPass = SigningKeys.kitPassword();
        byte[] export;
        try { export = SigningKeys.toPkcs12(hub, "rdrvr", exportPass); } finally { Arrays.fill(exportPass, '\0'); }
        check(SigningKeys.loadWithKnownPasswords(export, hub.fingerprint()).fingerprint().equals(hub.fingerprint()), "export opens with the known kit password");
        KeyStore exported = KeyStore.getInstance("PKCS12");
        char[] readPass = SigningKeys.kitPassword();
        try (InputStream in = new ByteArrayInputStream(export)) { exported.load(in, readPass); } finally { Arrays.fill(readPass, '\0'); }
        check(Collections.list(exported.aliases()).equals(Collections.singletonList("rdrvr")) && exported.isKeyEntry("rdrvr"), "export has exactly alias rdrvr");
        Path exportFile = dir.resolve("hub-key-" + hub.fingerprint().substring(0, 8) + ".p12");
        Files.write(exportFile, export);
        check(keytoolKit(dir, "-list", "-keystore", exportFile.toString(), "-storepass:env", KIT_PASS_ENV, "-alias", "rdrvr") == 0, "kit keytool-check (ensure_keystore) accepts the export");
        Path exportedCert = dir.resolve("hub-key.cer");
        check(keytoolKit(dir, "-exportcert", "-keystore", exportFile.toString(), "-storepass:env", KIT_PASS_ENV, "-alias", "rdrvr", "-file", exportedCert.toString()) == 0, "keytool exports the certificate");
        check(Arrays.equals(Files.readAllBytes(exportedCert), cert.getEncoded()), "keytool sees the Hub certificate");
        reject(() -> SigningKeys.toPkcs12(hub, "Bad Alias", "x".toCharArray()), "invalid alias accepted");
        reject(() -> SigningKeys.toPkcs12(new SigningKeys.KeyMaterial(second.privateKey, hub.certificates), "rdrvr", "x".toCharArray()), "mismatched export accepted");

        // The Hub key signs an APK that apksig verifies (v2 + v3), signer == Hub key.
        Path unsigned = dir.resolve("probe-unsigned.apk"), signed = dir.resolve("probe-signed.apk");
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(unsigned))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("AndroidManifest.xml")); zip.write(new byte[]{3, 0, 8, 0}); zip.closeEntry();
            zip.putNextEntry(new java.util.zip.ZipEntry("assets/probe.txt")); zip.write("probe".getBytes(StandardCharsets.US_ASCII)); zip.closeEntry();
        }
        com.android.apksig.ApkSigner.SignerConfig signer = new com.android.apksig.ApkSigner.SignerConfig.Builder("rdrvr", hub.privateKey, hub.certificates).build();
        new com.android.apksig.ApkSigner.Builder(Collections.singletonList(signer)).setInputApk(unsigned.toFile()).setOutputApk(signed.toFile())
            .setMinSdkVersion(26).setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).setV4SigningEnabled(false).build().sign();
        com.android.apksig.ApkVerifier.Result result = new com.android.apksig.ApkVerifier.Builder(signed.toFile()).setMinCheckedPlatformVersion(26).setMaxCheckedPlatformVersion(35).build().verify();
        check(result.isVerified() && result.isVerifiedUsingV2Scheme() && result.isVerifiedUsingV3Scheme(), "apksig verifies a v2+v3 APK signed by the Hub key: " + result.getErrors());
        check(result.getSignerCertificates().size() == 1 && SigningKeys.hex(MessageDigest.getInstance("SHA-256").digest(result.getSignerCertificates().get(0).getEncoded())).equals(hub.fingerprint()), "APK signer == Hub key");
        System.out.println("Hub key RSA-3072 generation took " + millis + " ms on this PC");
    }
    public static void main(String[] args) throws Exception {
        Path parent = Paths.get(args.length > 0 ? args[0] : "work"); Files.createDirectories(parent);
        Path dir = Files.createTempDirectory(parent, "signing-keys-test-");
        Path jks = generate(dir, "fixture.jks", "JKS", "RSA"), p12 = generate(dir, "fixture.p12", "PKCS12", "RSA"), ec = generate(dir, "fixture-ec.p12", "PKCS12", "EC");
        byte[] jksBytes = Files.readAllBytes(jks), p12Bytes = Files.readAllBytes(p12), ecBytes = Files.readAllBytes(ec);
        String jksFingerprint = fingerprint(jks, "JKS"), p12Fingerprint = fingerprint(p12, "PKCS12");
        SigningKeys.KeyMaterial jksKey = SigningKeys.read(jksBytes, STORE, ENTRY, jksFingerprint);
        check(jksKey.fingerprint().equals(jksFingerprint), "JKS independent store/key passwords and fingerprint");
        SigningKeys.KeyMaterial p12Key = SigningKeys.read(p12Bytes, STORE, STORE, p12Fingerprint);
        check(p12Key.fingerprint().equals(p12Fingerprint), "PKCS12 key import");
        SigningKeys.KeyMaterial ecKey = SigningKeys.read(ecBytes, STORE, STORE, fingerprint(ec, "PKCS12"));
        check(ecKey.privateKey.getAlgorithm().equals("EC"), "EC PKCS12 import/probe");
        for (String type : new String[]{"JKS", "PKCS12"}) {
            KeyStore multiple = KeyStore.getInstance(type);
            byte[] original = type.equals("JKS") ? jksBytes : p12Bytes;
            try (InputStream input = new ByteArrayInputStream(original)) { multiple.load(input, STORE); }
            SigningKeys.KeyMaterial unrelated = type.equals("JKS") ? p12Key : jksKey;
            multiple.setKeyEntry("unrelated-alias", unrelated.privateKey, "different-unrelated-password".toCharArray(), unrelated.certificates.toArray(new X509Certificate[0]));
            ByteArrayOutputStream encoded = new ByteArrayOutputStream(); multiple.store(encoded, STORE);
            String selectedFingerprint = type.equals("JKS") ? jksFingerprint : p12Fingerprint;
            char[] selectedPassword = type.equals("JKS") ? ENTRY : STORE;
            check(SigningKeys.read(encoded.toByteArray(), STORE, selectedPassword, selectedFingerprint).fingerprint().equals(selectedFingerprint), type + " ignores unrelated alias key password");
            reject(() -> SigningKeys.read(encoded.toByteArray(), STORE, "wrong-selected-password".toCharArray(), selectedFingerprint), type + " selected key still needs correct password");
        }
        reject(() -> SigningKeys.read(jksBytes, "wrong".toCharArray(), ENTRY, jksFingerprint), "Wrong JKS store password accepted");
        reject(() -> SigningKeys.read(jksBytes, STORE, "wrong".toCharArray(), jksFingerprint), "Wrong JKS entry password accepted");
        reject(() -> SigningKeys.read(p12Bytes, "wrong".toCharArray(), STORE, p12Fingerprint), "Wrong PKCS12 store password accepted");
        reject(() -> SigningKeys.read(p12Bytes, STORE, "wrong".toCharArray(), p12Fingerprint), "Wrong PKCS12 entry password accepted");
        reject(() -> SigningKeys.read(jksBytes, STORE, ENTRY, p12Fingerprint), "Unrelated installed signer accepted");
        check(SigningKeys.read(jksBytes, STORE, ENTRY, jksFingerprint.toUpperCase(Locale.ROOT)).fingerprint().equals(jksFingerprint), "Case-insensitive valid certificate digest");
        byte[] tampered = jksBytes.clone(); tampered[50] ^= 1;
        reject(() -> SigningKeys.read(tampered, STORE, ENTRY, jksFingerprint), "Tampered JKS integrity accepted");
        byte[] innerTampered = jksBytes.clone();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(innerTampered))) {
            in.readInt(); in.readInt(); in.readInt(); in.readInt(); in.readUTF(); in.readLong();
            int length = in.readInt(), start = innerTampered.length - in.available(); innerTampered[start + length / 2] ^= 1;
        }
        refreshJksIntegrity(innerTampered);
        reject(() -> SigningKeys.read(innerTampered, STORE, ENTRY, jksFingerprint), "Inner JKS key tamper with valid store MAC accepted");
        byte[] p12Tampered = p12Bytes.clone(); p12Tampered[p12Tampered.length/2] ^= 1;
        reject(() -> SigningKeys.read(p12Tampered, STORE, STORE, p12Fingerprint), "Tampered PKCS12 accepted");
        reject(() -> SigningKeys.verify(new SigningKeys.KeyMaterial(jksKey.privateKey, p12Key.certificates)), "Mismatched private key and certificate accepted");
        reject(() -> SigningKeys.read(new byte[19], STORE, ENTRY, jksFingerprint), "Short key file accepted");
        reject(() -> SigningKeys.read(new byte[SigningKeys.MAX_STORE+1], STORE, ENTRY, jksFingerprint), "Oversized key file accepted");
        reject(() -> SigningKeys.read(jksBytes, STORE, ENTRY, "not-a-digest"), "Invalid expected signer accepted");
        byte[] invalidCount = jksBytes.clone(); invalidCount[8] = 0x7f; refreshJksIntegrity(invalidCount);
        reject(() -> SigningKeys.read(invalidCount, STORE, ENTRY, jksFingerprint), "Unbounded JKS entry count accepted");
        hubKeyAndKitPasswordChecks(dir);
        System.out.println("PASS " + checks + " SigningKeys host checks; isolated fixtures: " + dir.toAbsolutePath());
    }
}
