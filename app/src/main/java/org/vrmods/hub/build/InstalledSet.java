package org.vrmods.hub.build;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Classification of the installed game (GAME-BUILD-PACK.md section 8). Pure: {@code game/InstalledProbe} fills
 * {@link Input} from PackageManager and the installed base APK ({@link #readBase} helps with the APK part).
 */
public final class InstalledSet {
    public enum Kind { NOT_INSTALLED, NETFLIX, UNSUPPORTED, STOCK, HUB_KEY, FOREIGN_MOD }

    /** Variant-2 (Netflix) engine size; its CRC is not recorded, so the size alone marks it. */
    public static final long VARIANT2_ENGINE_SIZE = 49_868_760L;
    public static final String BUILD_JSON = "assets/rdrvr/build.json";

    /** A catalog {@code gameBuild.targets[]} item (section 7). */
    public static final class Target {
        public final String packageName, engineVariant, enginePath, engineSha256; public final long baseVersionCode, engineSize, engineCrc32;
        public final List<String> stockSignerSha256, splits;
        public Target(String packageName, String engineVariant, long baseVersionCode, String enginePath, long engineSize, long engineCrc32,
                      String engineSha256, List<String> stockSignerSha256, List<String> splits) {
            this.packageName = packageName; this.engineVariant = engineVariant; this.baseVersionCode = baseVersionCode;
            this.enginePath = enginePath; this.engineSize = engineSize; this.engineCrc32 = engineCrc32; this.engineSha256 = engineSha256;
            this.stockSignerSha256 = Collections.unmodifiableList(new ArrayList<>(stockSignerSha256));
            List<String> s = new ArrayList<>(splits); Collections.sort(s); this.splits = Collections.unmodifiableList(s);
        }
        /** From the parsed catalog object (any JSON tree of Map/List/Number/String). */
        public static Target fromCatalog(Map<String, Object> t) throws IOException {
            List<String> signers = new ArrayList<>(), splits = new ArrayList<>();
            for (Object o : GameContent.arr(t, "stockSignerSha256")) signers.add(String.valueOf(o).toLowerCase(Locale.ROOT));
            for (Object o : GameContent.arr(t, "splits")) splits.add(String.valueOf(o));
            String crc = GameContent.str(t, "engineCrc32");
            if (!crc.matches("[0-9a-fA-F]{8}")) throw GameContent.fail("game.invalidPack", "catalog engineCrc32");
            return new Target(GameContent.str(t, "packageName"), GameContent.str(t, "engineVariant"), GameContent.num(t, "baseVersionCode"),
                    GameContent.str(t, "enginePath"), GameContent.num(t, "engineSize"), Long.parseLong(crc, 16),
                    GameContent.str(t, "engineSha256").toLowerCase(Locale.ROOT), signers, splits);
        }
    }

    /** What the probe saw. Entries maps a base central-directory name to {crc32, size}. */
    public static final class Input {
        public boolean installed;
        public String packageName;
        public long versionCode;
        public List<String> signerSha256 = new ArrayList<>();
        public List<String> splitNames = new ArrayList<>();
        public Map<String, long[]> entries = new HashMap<>();
        public byte[] buildJson;      // null when absent
        public byte[] revisionJson;   // null when absent
        public String manifestSha256; // informational; checked against the payload later
        public boolean signerHeld;    // the signer's key is in the vault (Hub key or imported kit key)
    }

    public static final class Result {
        public final Kind kind; public final Target target; public final String reason;
        Result(Kind kind, Target target, String reason) { this.kind = kind; this.target = target; this.reason = reason; }
        @Override public String toString() { return kind + (reason.isEmpty() ? "" : " (" + reason + ")"); }
    }

    private InstalledSet() { }

    /** Section 8 rules, first match wins. {@code refusedPackages} = catalog {@code gameBuild.refused[].packageName}. */
    public static Result classify(Input in, List<Target> targets, Collection<String> refusedPackages) {
        if (in == null || !in.installed) return new Result(Kind.NOT_INSTALLED, null, "");
        if (refusedPackages.contains(in.packageName)) return new Result(Kind.NETFLIX, null, "refused package");
        Target target = null;
        for (Target t : targets) if (t.packageName.equals(in.packageName)) { target = t; break; }
        String enginePath = target != null ? target.enginePath : "lib/arm64-v8a/librdr.so";
        long[] engine = in.entries.get(enginePath);
        if (engine != null && engine[1] == VARIANT2_ENGINE_SIZE) return new Result(Kind.NETFLIX, target, "variant-2 engine");
        if (target == null) return new Result(Kind.UNSUPPORTED, null, "no target for package");
        if (in.versionCode != target.baseVersionCode) return new Result(Kind.UNSUPPORTED, target, "versionCode " + in.versionCode);
        if (engine == null || engine[0] != target.engineCrc32 || engine[1] != target.engineSize) return new Result(Kind.UNSUPPORTED, target, "engine CRC/size");
        List<String> splits = new ArrayList<>(in.splitNames); Collections.sort(splits);
        if (!splits.equals(target.splits)) return new Result(Kind.UNSUPPORTED, target, "split set " + splits);
        boolean stockSigner = !in.signerSha256.isEmpty();
        for (String s : in.signerSha256) if (!target.stockSignerSha256.contains(s.toLowerCase(Locale.ROOT))) stockSigner = false;
        if (stockSigner && in.buildJson == null && in.revisionJson == null) return new Result(Kind.STOCK, target, "");
        if (in.signerHeld) return new Result(Kind.HUB_KEY, target, "");
        if (in.buildJson != null) return new Result(Kind.FOREIGN_MOD, target, "");
        return new Result(Kind.UNSUPPORTED, target, stockSigner ? "stock signer with mod metadata" : "unknown signer without build.json");
    }

    /** Fills the APK-derived fields of {@code in} (entries, build.json, revision.json, manifest sha) from a base APK. */
    public static void readBase(File baseApk, Input in) throws IOException {
        try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(baseApk)) {
            in.entries = new HashMap<>();
            for (ApkRewriter.Zip.Entry e : zip.entries) in.entries.put(e.name, new long[]{e.crc32, e.size});
            ApkRewriter.Zip.Entry b = zip.entry(BUILD_JSON), r = zip.entry(GameContent.REVISION_PATH), m = zip.entry(GameContent.MANIFEST_PATH);
            in.buildJson = b == null ? null : zip.readSmall(b, 64 * 1024);
            in.revisionJson = r == null ? null : zip.readSmall(r, 64 * 1024);
            in.manifestSha256 = m == null ? null : GameContent.sha256(zip.readSmall(m, 4 << 20));
        }
    }
}
