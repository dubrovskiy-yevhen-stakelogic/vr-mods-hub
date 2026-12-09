package org.vrmods.hub.build;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.IOException;
import java.security.PrivateKey;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;

/**
 * apksig signing of rebuilt APKs: v2 + v3, no v1, no v4, one signer, 16 KiB page alignment for stored {@code .so}
 * (the same parameters as {@code personal/ModPack}, which keeps its own copy for now). Pure Java + apksig.
 */
public final class ApkSigning {
    public static final int MIN_SDK = 26;
    public static final int LIBRARY_PAGE_ALIGNMENT = 16384;
    private ApkSigning() { }

    /** Signs {@code unsigned} into {@code output}, then verifies it; returns the signer certificate SHA-256 (lowercase hex). */
    @SuppressWarnings("deprecation") // the same SignerConfig.Builder as ModPack
    public static String signAndVerify(File unsigned, File output, PrivateKey key, List<X509Certificate> chain) throws IOException {
        if (chain == null || chain.isEmpty()) throw GameContent.fail("game.signingFailed", "no certificate");
        String expected = certSha256(chain.get(0));
        try {
            ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder("rdrvr", key, chain).build();
            new ApkSigner.Builder(Collections.singletonList(signer)).setInputApk(unsigned).setOutputApk(output).setMinSdkVersion(MIN_SDK)
                    .setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(true).setV4SigningEnabled(false)
                    .setOtherSignersSignaturesPreserved(false).setAlignmentPreserved(false)
                    .setLibraryPageAlignmentBytes(LIBRARY_PAGE_ALIGNMENT).build().sign();
        } catch (IOException e) {
            throw e; // disk errors stay IOExceptions (GameJob maps them to game.storage)
        } catch (Exception e) {
            throw GameContent.fail("game.signingFailed", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        String actual = verify(output);
        if (!actual.equals(expected)) throw GameContent.fail("game.signingFailed", "signer " + actual + " != key " + expected);
        return actual;
    }

    /**
     * Verifies v2/v3 signatures (min platform 26) and returns the single signer's certificate SHA-256.
     * More than one signer, or a failed verification → {@code game.signingFailed}.
     */
    public static String verify(File apk) throws IOException {
        ApkVerifier.Result result;
        try {
            result = new ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(MIN_SDK).build().verify();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw GameContent.fail("game.signingFailed", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        if (!result.isVerified()) throw GameContent.fail("game.signingFailed", "verification failed: " + result.getErrors());
        if (result.getSignerCertificates().size() != 1) throw GameContent.fail("game.signingFailed", "signer count " + result.getSignerCertificates().size());
        if (!result.isVerifiedUsingV2Scheme() || !result.isVerifiedUsingV3Scheme()) throw GameContent.fail("game.signingFailed", "v2+v3 expected");
        return certSha256(result.getSignerCertificates().get(0));
    }

    public static String certSha256(X509Certificate cert) throws IOException {
        try { return GameContent.sha256(cert.getEncoded()); }
        catch (CertificateEncodingException e) { throw GameContent.fail("game.signingFailed", "certificate encoding"); }
    }
}
