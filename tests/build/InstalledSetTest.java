import java.io.File;
import java.util.*;
import org.vrmods.hub.build.*;
import org.vrmods.hub.build.InstalledSet.Kind;

/** Section 8 classification rules, first match wins. */
public final class InstalledSetTest {
    static final String STOCK = "a54b28d5675941c1d39d6937b4f8e4c69966dede417aca2785bd8dc840c8d1d8";
    static final String HUB = "117bfbe93153f9ac5504534764dee440a3080b5930bc80f02ad9f6e44928f802";
    public static void main(String[] args) throws Exception {
        Map<String, Object> catalogTarget = new TreeMap<>();
        catalogTarget.put("packageName", "com.rockstargames.rdr"); catalogTarget.put("engineVariant", "variant-1"); catalogTarget.put("baseVersionCode", 63226194L);
        catalogTarget.put("enginePath", "lib/arm64-v8a/librdr.so"); catalogTarget.put("engineSize", 1323108640L); catalogTarget.put("engineCrc32", "806ae375");
        catalogTarget.put("engineSha256", "3f80845edec32a663c42a8570e3131446813e695076c4bc96e2142c190bc22f3");
        catalogTarget.put("stockSignerSha256", Collections.singletonList(STOCK));
        catalogTarget.put("splits", Arrays.asList("data0", "data1", "game0", "game1", "game2", "game3"));
        List<InstalledSet.Target> targets = Collections.singletonList(InstalledSet.Target.fromCatalog(catalogTarget));
        List<String> refused = Collections.singletonList("com.netflix.NGP.Kamo");

        BuildTestSupport.eq(InstalledSet.classify(null, targets, refused).kind, Kind.NOT_INSTALLED, "null input");
        InstalledSet.Input none = new InstalledSet.Input();
        BuildTestSupport.eq(InstalledSet.classify(none, targets, refused).kind, Kind.NOT_INSTALLED, "not installed");

        BuildTestSupport.eq(classify(stock(), targets, refused), Kind.STOCK, "stock");
        InstalledSet.Input netflix = stock(); netflix.packageName = "com.netflix.NGP.Kamo";
        BuildTestSupport.eq(classify(netflix, targets, refused), Kind.NETFLIX, "refused package");
        InstalledSet.Input v2 = stock(); v2.entries.put("lib/arm64-v8a/librdr.so", new long[]{0x12345678L, InstalledSet.VARIANT2_ENGINE_SIZE});
        BuildTestSupport.eq(classify(v2, targets, refused), Kind.NETFLIX, "variant-2 engine size");
        InstalledSet.Input code = stock(); code.versionCode = 63226195;
        BuildTestSupport.eq(classify(code, targets, refused), Kind.UNSUPPORTED, "versionCode");
        InstalledSet.Input crc = stock(); crc.entries.put("lib/arm64-v8a/librdr.so", new long[]{0x806ae376L, 1323108640L});
        BuildTestSupport.eq(classify(crc, targets, refused), Kind.UNSUPPORTED, "engine CRC");
        InstalledSet.Input noEngine = stock(); noEngine.entries.clear();
        BuildTestSupport.eq(classify(noEngine, targets, refused), Kind.UNSUPPORTED, "engine missing (split engine)");
        InstalledSet.Input splits = stock(); splits.splitNames = new ArrayList<>(Arrays.asList("data0", "data1", "game0", "game1", "game2"));
        BuildTestSupport.eq(classify(splits, targets, refused), Kind.UNSUPPORTED, "split set");
        InstalledSet.Input order = stock(); Collections.reverse(order.splitNames);
        BuildTestSupport.eq(classify(order, targets, refused), Kind.STOCK, "split order does not matter");
        InstalledSet.Input other = stock(); other.packageName = "com.example.other";
        BuildTestSupport.eq(classify(other, targets, refused), Kind.UNSUPPORTED, "package without target");

        InstalledSet.Input stockWithBuild = stock(); stockWithBuild.buildJson = "{}".getBytes();
        BuildTestSupport.eq(classify(stockWithBuild, targets, refused), Kind.FOREIGN_MOD, "stock signer + build.json, not held → FOREIGN_MOD");
        InstalledSet.Input stockWithRevision = stock(); stockWithRevision.revisionJson = "{}".getBytes();
        BuildTestSupport.eq(classify(stockWithRevision, targets, refused), Kind.UNSUPPORTED, "stock signer + revision.json only → UNSUPPORTED");

        InstalledSet.Input hub = stock(); hub.signerSha256 = Collections.singletonList(HUB); hub.buildJson = "{}".getBytes(); hub.revisionJson = "{}".getBytes(); hub.signerHeld = true;
        BuildTestSupport.eq(classify(hub, targets, refused), Kind.HUB_KEY, "held signer");
        InstalledSet.Input kit = stock(); kit.signerSha256 = Collections.singletonList("63e6ec22" + STOCK.substring(8)); kit.buildJson = "{}".getBytes();
        BuildTestSupport.eq(classify(kit, targets, refused), Kind.FOREIGN_MOD, "kit build, key not held");
        InstalledSet.Input unknown = stock(); unknown.signerSha256 = Collections.singletonList(HUB);
        BuildTestSupport.eq(classify(unknown, targets, refused), Kind.UNSUPPORTED, "unknown signer, no build.json");
        InstalledSet.Input heldNoMeta = stock(); heldNoMeta.signerSha256 = Collections.singletonList(HUB); heldNoMeta.signerHeld = true;
        BuildTestSupport.eq(classify(heldNoMeta, targets, refused), Kind.HUB_KEY, "held signer without metadata");
        InstalledSet.Input two = stock(); two.signerSha256 = Arrays.asList(STOCK, HUB);
        BuildTestSupport.eq(classify(two, targets, refused), Kind.UNSUPPORTED, "every signer must be a stock signer");

        // readBase fills the APK-derived fields
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-installed");
        RebuildFixture fx = new RebuildFixture(new File(work, "fx"));
        InstalledSet.Input probe = new InstalledSet.Input();
        InstalledSet.readBase(new File(fx.stockDir, "base.apk"), probe);
        BuildTestSupport.eq(probe.entries.get(RebuildFixture.ENGINE)[1], (long) fx.engine.length, "engine size from the central directory");
        BuildTestSupport.eq(probe.manifestSha256, BuildTestSupport.sha(fx.stockManifest), "manifest sha");
        BuildTestSupport.check(probe.buildJson == null && probe.revisionJson == null, "stock has no mod metadata");
        System.out.println("InstalledSetTest OK (" + BuildTestSupport.passed + " checks)");
    }
    static Kind classify(InstalledSet.Input in, List<InstalledSet.Target> t, List<String> r) { return InstalledSet.classify(in, t, r).kind; }
    static InstalledSet.Input stock() {
        InstalledSet.Input in = new InstalledSet.Input();
        in.installed = true; in.packageName = "com.rockstargames.rdr"; in.versionCode = 63226194;
        in.signerSha256 = Collections.singletonList(STOCK);
        in.splitNames = new ArrayList<>(Arrays.asList("data0", "data1", "game0", "game1", "game2", "game3"));
        in.entries.put("lib/arm64-v8a/librdr.so", new long[]{0x806ae375L, 1323108640L});
        return in;
    }
}
