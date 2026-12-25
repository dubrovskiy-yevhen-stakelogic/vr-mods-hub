import org.vrmods.hub.core.UpdatePolicy;

public final class UpdatePolicyTest {
    static int checks;
    static void ok(boolean value) { checks++; if (!value) throw new AssertionError("Check " + checks); }
    public static void main(String[] args) {
        ok(UpdatePolicy.validRepo("owner/mod-quest"));
        ok(UpdatePolicy.archiveAsset("VRMods-gta4-quest-0.1.0.vrmod") && UpdatePolicy.archiveAsset("GT2.ZIP"));
        ok(!UpdatePolicy.archiveAsset("gta4-quest-0.1.0.apk") && !UpdatePolicy.archiveAsset("a.vrmod.apk") && !UpdatePolicy.archiveAsset(null));
        ok(UpdatePolicy.matchesAsset("HPVR-0.9.0.zip", "HPVR-*.zip"));
        ok(UpdatePolicy.matchesAsset("HPVR-Quest.apk", "HPVR-Quest*.apk"));
        ok(UpdatePolicy.matchesAsset("VRMods-gta4-quest-0.1.0.vrmod", "VRMods-gta4-quest-*.vrmod") && !UpdatePolicy.matchesAsset("gta4-quest-0.1.0.apk", "VRMods-gta4-quest-*.vrmod"));
        ok(!UpdatePolicy.validRepo("owner/../../outside"));
        ok(UpdatePolicy.allowedUrl("https://github.com/owner/repo/releases/download/v1/app.apk"));
        ok(UpdatePolicy.allowedUrl("https://release-assets.githubusercontent.com/path?sig=abc"));
        ok(!UpdatePolicy.allowedUrl("http://github.com/app.apk"));
        ok(!UpdatePolicy.allowedUrl("https://github.com.evil.test/app.apk"));
        ok(!UpdatePolicy.allowedUrl("https://github.com@evil.test/app.apk"));
        ok(!UpdatePolicy.allowedUrl("https://github.com:444/app.apk"));
        ok(!UpdatePolicy.allowedUrl("file:///tmp/app.apk"));
        ok(UpdatePolicy.compareVersions("v0.9.0", "0.8.11") == 1);
        ok(UpdatePolicy.compareVersions("0.10.0", "0.9.9") == 1);
        ok(UpdatePolicy.compareVersions("1.0", "1.0.0") == 0);
        ok(UpdatePolicy.compareVersions("1.0.0", "1.1") == -1);
        ok(UpdatePolicy.compareVersions("release-2026", "0.9") == null);
        ok(UpdatePolicy.compareVersions("1.0-beta", "1.0") == null);
        ok(UpdatePolicy.compareVersions("999999999999999999999.0", "1.0") == null);
        ok(!UpdatePolicy.acceptableVersion(30, 29, true));
        ok(UpdatePolicy.acceptableVersion(30, 30, true));
        ok(UpdatePolicy.acceptableVersion(0, 1, false));
        // Harry Potter on the Quest 3S: local debug build 0.1.5.2 (code 89) vs release v0.1.4.1 (code 86).
        ok(UpdatePolicy.compareVersions("v0.1.4.1", "0.1.5.2") == -1);
        ok(!UpdatePolicy.readyInstallable(89, 86, false));
        ok(!UpdatePolicy.readyInstallable(89, 86, true));
        ok(!UpdatePolicy.readyInstallable(86, 86, true));
        ok(UpdatePolicy.readyInstallable(86, 86, false));
        ok(UpdatePolicy.readyInstallable(85, 86, false));
        ok(!UpdatePolicy.readyInstallable(85, -1, false));
        ok(UpdatePolicy.matchesAsset("GT2-0.9.0.apk", "GT2-*.apk"));
        ok(!UpdatePolicy.matchesAsset("GT2-0.9.0.zip", "GT2-*.apk"));
        ok(UpdatePolicy.matchesAsset("literal[1].apk", "literal[1].apk"));
        ok(!UpdatePolicy.matchesAsset("literal1.apk", "literal[1].apk"));
        ok(UpdatePolicy.validDigest("a".repeat(64)));
        ok(!UpdatePolicy.validDigest("a".repeat(63)));
        ok(UpdatePolicy.verifiedReleaseMatches("v1", "A".repeat(64), "v1", "a".repeat(64)));
        ok(!UpdatePolicy.verifiedReleaseMatches("v1", "b".repeat(64), "v1", "a".repeat(64)));
        ok(!UpdatePolicy.verifiedReleaseMatches("v2", "a".repeat(64), "v1", "a".repeat(64)));
        ok(!UpdatePolicy.verifiedReleaseMatches("v1", "", "v1", ""));
        ok(UpdatePolicy.currentSession(10, 10));
        ok(!UpdatePolicy.currentSession(10, 9));
        ok(!UpdatePolicy.currentSession(-1, -1));
        String asset = "https://github.com/author/mod/releases/download/v1/file.zip";
        ok(UpdatePolicy.resumeIdentity(asset, 100, "a".repeat(64), asset, 100, "A".repeat(64)));
        ok(!UpdatePolicy.resumeIdentity(asset, 100, "a".repeat(64), asset, 101, "a".repeat(64)));
        ok(!UpdatePolicy.resumeIdentity(asset, 100, "a".repeat(64), asset, 100, "b".repeat(64)));
        ok(!UpdatePolicy.resumeIdentity(asset, 100, "", asset, 100, ""));
        ok(!UpdatePolicy.resumeIdentity(asset, 100, "a".repeat(64), asset + "?changed", 100, "a".repeat(64)));
        ok(UpdatePolicy.validContentRange("bytes 25-99/100", 25, 100));
        ok(!UpdatePolicy.validContentRange("bytes 0-99/100", 25, 100));
        ok(!UpdatePolicy.validContentRange("bytes 25-99/200", 25, 100));
        ok(!UpdatePolicy.validContentRange("bytes 25-100/100", 25, 100));
        ok(!UpdatePolicy.validContentRange("bytes 25-99/*", 25, 100));
        ok(!UpdatePolicy.validContentRange("bytes 999999999999999999999-99/100", 25, 100));
        ok(!UpdatePolicy.validContentRange(null, 25, 100));
        // Hub self-update versions (docs/GAME-BUILD-PACK.md section 6).
        ok(UpdatePolicy.selfVersionCode("0.3.0") == 300);
        ok(UpdatePolicy.selfVersionCode("1.2.3") == 10203);
        ok(UpdatePolicy.selfVersionCode("0.99.99") == 9999);
        ok(UpdatePolicy.selfVersionCode("12.0.1") == 120001);
        ok(UpdatePolicy.selfVersionCode("0.0.0") == -1);
        ok(UpdatePolicy.selfVersionCode("0.100.0") == -1);
        ok(UpdatePolicy.selfVersionCode("0.3.100") == -1);
        ok(UpdatePolicy.selfVersionCode("0.03.0") == -1);
        ok(UpdatePolicy.selfVersionCode("00.3.0") == -1);
        ok(UpdatePolicy.selfVersionCode("0.3") == -1);
        ok(UpdatePolicy.selfVersionCode("0.3.0-beta") == -1);
        ok(UpdatePolicy.selfVersionCode("0.3.0+1") == -1);
        ok(UpdatePolicy.selfVersionCode("v0.3.0") == -1);
        ok(UpdatePolicy.selfVersionCode(null) == -1);
        ok("0.3.0".equals(UpdatePolicy.selfAssetVersion("VR-Mods-Hub-0.3.0.apk")));
        ok(UpdatePolicy.selfAssetVersion("VR-Mods-Hub-0.3.0-dev.apk") == null);
        ok(UpdatePolicy.selfAssetVersion("VR-Mods-Hub-0.3.apk") == null);
        ok(UpdatePolicy.selfAssetVersion("vr-mods-hub-0.3.0.apk") == null);
        ok(UpdatePolicy.selfAssetVersion("VR-Mods-Hub-0.3.0.apk.zip") == null);
        ok(UpdatePolicy.selfAssetVersion("x/VR-Mods-Hub-0.3.0.apk") == null);
        ok("0.3.0".equals(UpdatePolicy.selfReleaseVersion("v0.3.0", "VR-Mods-Hub-0.3.0.apk")));
        ok(UpdatePolicy.selfReleaseVersion("v0.3.1", "VR-Mods-Hub-0.3.0.apk") == null);
        ok(UpdatePolicy.selfReleaseVersion("0.3.0", "VR-Mods-Hub-0.3.0.apk") == null);
        ok(UpdatePolicy.selfReleaseVersion(null, "VR-Mods-Hub-0.3.0.apk") == null);
        ok(UpdatePolicy.matchesAsset("VR-Mods-Hub-0.3.0.apk", "VR-Mods-Hub-*.apk"));
        // Game-job identifiers and package-op.json (docs/GAME-BUILD-PACK.md 9.1 and 9.4).
        ok(UpdatePolicy.validRunId("20261117-031500-0a1b2c3d"));
        ok(!UpdatePolicy.validRunId("20261117-031500-0A1B2C3D"));
        ok(!UpdatePolicy.validRunId("20261117-031500-0a1b2c3"));
        ok(!UpdatePolicy.validRunId("../20261117-031500-0a1b2c3d"));
        ok(!UpdatePolicy.validRunId(null));
        ok(UpdatePolicy.validSplitName("data0") && UpdatePolicy.validSplitName("game_3"));
        ok(!UpdatePolicy.validSplitName("base.apk") && !UpdatePolicy.validSplitName("../x") && !UpdatePolicy.validSplitName(""));
        ok(UpdatePolicy.packageOpJson("install", "OK", 77, 0, 1700000000000L)
                .equals("{\"kind\":\"install\",\"message\":\"OK\",\"sessionId\":77,\"status\":0,\"ts\":1700000000000}\n"));
        ok(UpdatePolicy.packageOpJson("uninstall", "a\"b\\c\ndé", 0, -1, 5)
                .equals("{\"kind\":\"uninstall\",\"message\":\"a\\\"b\\\\c?d?\",\"sessionId\":0,\"status\":-1,\"ts\":5}\n"));
        ok(UpdatePolicy.packageOpJson("install", null, 1, 3, 1).contains("\"message\":\"\""));
        ok(UpdatePolicy.packageOpJson("install", "x".repeat(2000), 1, 1, 1).length() < 600);
        ok(UpdatePolicy.selfPendingJson(123, 300).equals("{\"ts\":123,\"versionCode\":300}\n"));
        // Web redirect of releases/latest (not counted by the API limit)
        ok("v0.3.0".equals(UpdatePolicy.latestTagFromLocation("o/rdr1-quest", "https://github.com/o/rdr1-quest/releases/tag/v0.3.0")));
        ok("v0.3.0".equals(UpdatePolicy.latestTagFromLocation("O/RDR1-Quest", "https://github.com/o/rdr1-quest/releases/tag/v0.3.0")));
        ok("v1.0+b".equals(UpdatePolicy.latestTagFromLocation("o/r", "/o/r/releases/tag/v1.0%2Bb")));
        ok("".equals(UpdatePolicy.latestTagFromLocation("o/r", "https://github.com/o/r/releases")));
        ok(UpdatePolicy.latestTagFromLocation("o/r", "https://github.com/other/r/releases/tag/v1") == null);
        ok(UpdatePolicy.latestTagFromLocation("o/r", "https://github.com/o/r/releases/tag/") == null);
        ok(UpdatePolicy.latestTagFromLocation("o/r", "https://github.com/o/r/releases/tag/a%2Fb") == null);
        ok(UpdatePolicy.latestTagFromLocation("o/r", "https://evil.test/o/r/releases/tag/v1") == null);
        ok(UpdatePolicy.latestTagFromLocation("o/r", null) == null);
        long now = 1_000_000_000_000L;
        ok(UpdatePolicy.rateLimitRetryAt("0", String.valueOf(now / 1000 + 1800), null, now) == now + 1_800_000L);
        ok(UpdatePolicy.rateLimitRetryAt("0", String.valueOf(now / 1000 + 99999), null, now) == now + 65L * 60_000L);
        ok(UpdatePolicy.rateLimitRetryAt("0", String.valueOf(now / 1000 - 5), null, now) == now + 60_000L);
        ok(UpdatePolicy.rateLimitRetryAt("12", "x", null, now) == now + 60_000L);
        ok(UpdatePolicy.rateLimitRetryAt(null, null, "120", now) == now + 120_000L);
        ok(UpdatePolicy.rateLimitRetryAt("0", String.valueOf(now / 1000 + 1800), "90", now) == now + 90_000L);
        System.out.println("Passed " + checks + " update policy checks");
    }
}
