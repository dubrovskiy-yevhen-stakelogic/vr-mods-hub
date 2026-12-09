package org.vrmods.hub.build;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Builds the output APK set of a schema-2 game-build pack from an input set (stock, or the installed one):
 * base = manifest (section 4) + kept stock entries + payload entries (after the gamecode fill) + the Hub's save imports
 * (flow c1 only, section 14, {@link Options#saveImports}) + revision.json;
 * each split = its kept entries. Every APK is signed by {@link ApkSigning}, verified, and only then gets its
 * {@code <apk>.sha256} file, so a resumed build redoes only APKs without a valid one (GAME-BUILD-PACK.md 3, 9.1, 9.3).
 * <p>The manifest is the parsed schema-2 object (validated by {@code RecipePack}); this class re-checks the fields it uses.
 * Pure Java + apksig.
 */
public final class SetBuilder {
    public static final long MAX_ENTRY = 256L * 1024 * 1024;
    private static final Pattern SOURCE = Pattern.compile("files/[A-Za-z0-9._-]{1,64}");

    /** Access to the pack's {@code files/*} members (a signed .vrmod, or a kit recipe directory). */
    public interface PackFiles {
        InputStream open(String source) throws IOException;

        static PackFiles directory(File recipeDir) {
            return source -> {
                if (!SOURCE.matcher(source).matches()) throw GameContent.fail("game.invalidPack", "bad source " + source);
                File f = new File(recipeDir, source);
                if (!f.isFile()) throw GameContent.fail("game.invalidPack", "missing " + source);
                return new BufferedInputStream(new FileInputStream(f), 1 << 16);
            };
        }
        /** Opens members of a .vrmod ZIP; the caller closes the returned ZipFile through {@link Closeable}. */
        static PackFiles zip(ZipFile pack) {
            return source -> {
                if (!SOURCE.matcher(source).matches()) throw GameContent.fail("game.invalidPack", "bad source " + source);
                ZipEntry e = pack.getEntry(source);
                if (e == null || e.isDirectory()) throw GameContent.fail("game.invalidPack", "missing " + source);
                return pack.getInputStream(e);
            };
        }
    }

    /** Phase and byte progress, plus cancellation. */
    public interface Listener extends ApkRewriter.Progress {
        void phase(String split, String phase);
    }

    public static final class Options {
        /** Re-read every kept entry of each signed output and re-check its rawSha256 (slow; the PC harness enables it). */
        public boolean deepVerify;
        /** Directory for temporary files; default {@code <outDir>/tmp}. */
        public File tmpDir;
        public Listener listener;
        /**
         * Flow c1 (section 14): {@code assets/rdrvr/save-import/import.txt} and the saves it lists, deflated, added to the
         * base after the payload entries. Sorted by name (a copy is sorted when needed). A reused base must carry exactly
         * these entries.
         */
        public List<ApkRewriter.Added> saveImports = Collections.emptyList();
    }

    public static final class ApkResult {
        public final String split; public final File file; public final long size; public final String sha256; public final boolean reused;
        ApkResult(String split, File file, long size, String sha256, boolean reused) { this.split = split; this.file = file; this.size = size; this.sha256 = sha256; this.reused = reused; }
        public String fileName() { return file.getName(); }
    }

    private final Map<String, Object> manifest;
    private final PackFiles files;
    private final Map<String, File> inputs;
    private final File outDir, tmpDir;
    private final PrivateKey key;
    private final List<X509Certificate> chain;
    private final String keySha256;
    private final Options options;
    private final Listener listener;
    private final GameContent content;
    private final List<Map<String, Object>> entries = new ArrayList<>();
    private final List<ApkRewriter.Added> saveImports;

    /**
     * @param inputs split name ("base", "data0", …) → input APK file; must cover base and every manifest split
     */
    public SetBuilder(Map<String, Object> manifest, PackFiles files, Map<String, File> inputs, File outDir,
                      PrivateKey key, List<X509Certificate> chain, Options options) throws IOException {
        this.manifest = manifest; this.files = files; this.inputs = new HashMap<>(inputs); this.outDir = outDir;
        this.key = key; this.chain = new ArrayList<>(chain); this.keySha256 = ApkSigning.certSha256(chain.get(0));
        this.options = options == null ? new Options() : options;
        this.tmpDir = this.options.tmpDir != null ? this.options.tmpDir : new File(outDir, "tmp");
        this.listener = this.options.listener;
        if (GameContent.num(manifest, "schemaVersion") != 2 || !"game-build".equals(GameContent.str(manifest, "kind")))
            throw GameContent.fail("game.invalidPack", "not a schema-2 game-build manifest");
        Map<String, Object> gc = GameContent.obj(manifest.get("gameContent"), "gameContent");
        content = GameContent.parse(readVerified(gc, 4 << 20));
        content.checkAgainst(manifest);
        for (Object o : GameContent.arr(manifest, "entries")) entries.add(checkEntry(GameContent.obj(o, "entry")));
        if (entries.isEmpty()) throw GameContent.fail("game.invalidPack", "no entries");
        saveImports = checkSaveImports(this.options.saveImports, entries);
        List<String> needed = new ArrayList<>(content.splits()); needed.add(0, "base");
        for (String s : needed) {
            File f = this.inputs.get(s);
            if (f == null || !f.isFile()) throw GameContent.fail("game.unsupportedInstall", "input set lacks " + fileName(s));
        }
    }

    public GameContent content() { return content; }
    /** Bytes the rewrite streams for one APK (kept raw bytes, plus payload sizes for the base): a progress denominator. */
    public long streamBytes(String split) throws IOException {
        GameContent.Apk apk = content.apk(split);
        if (apk == null) throw new IllegalArgumentException("unknown split " + split);
        long total = 0;
        for (GameContent.Entry e : apk.entries) total += e.csize;
        if (apk.isBase()) for (Map<String, Object> e : entries) total += GameContent.num(e, "size");
        if (apk.isBase()) for (ApkRewriter.Added a : saveImports) total += a.size();
        return total;
    }
    public String keySha256() { return keySha256; }

    /** Input set from a folder holding {@code base.apk} and {@code split_<name>.apk}. */
    public static Map<String, File> inputSet(File dir, Collection<String> splits) {
        Map<String, File> m = new LinkedHashMap<>();
        m.put("base", new File(dir, "base.apk"));
        for (String s : splits) m.put(s, new File(dir, "split_" + s + ".apk"));
        return m;
    }
    public static String fileName(String split) { return "base".equals(split) ? "base.apk" : "split_" + split + ".apk"; }

    /** Builds base and every split (flows a, c1). Valid outputs from an earlier run are reused. */
    public List<ApkResult> buildAll() throws IOException {
        List<ApkResult> out = new ArrayList<>();
        out.add(buildBase());
        for (String s : content.splits()) out.add(buildSplit(s));
        return out;
    }

    /** Builds the base only (flow b, and the first step of a and c1). */
    public ApkResult buildBase() throws IOException {
        File target = new File(outDir, "base.apk");
        ApkResult reused = reuse("base", target);
        if (reused != null) return reused;
        mkdirs();
        phase("base", "prepare");
        File unsigned = new File(tmpDir, "base.unsigned.apk"), signed = new File(tmpDir, "base.signed.apk");
        List<File> temp = new ArrayList<>(Arrays.asList(unsigned, signed));
        try {
            File inputBase = inputs.get("base");
            byte[] outManifest; byte[] revision = revisionJson();
            List<ApkRewriter.Added> added = new ArrayList<>();
            try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(inputBase)) {
                ApkRewriter.Zip.Entry m = zip.entry(GameContent.MANIFEST_PATH);
                if (m == null) throw GameContent.fail("game.unsupportedInstall", "input base has no AndroidManifest.xml");
                byte[] inManifest = zip.readSmall(m, 4 << 20);
                outManifest = ManifestDelta.select(inManifest, GameContent.obj(manifest.get("manifest"), "manifest"),
                        d -> readVerified(d, ManifestDelta.MAX_TO_SIZE + 1024 * 1024));
                ElfSegments engine = null;
                Map<String, Object> eng = GameContent.obj(manifest.get("engine"), "engine");
                for (int i = 0; i < entries.size(); i++) {
                    Map<String, Object> e = entries.get(i);
                    String path = GameContent.str(e, "path"), sha = GameContent.str(e, "sha256");
                    int method = "stored".equals(GameContent.str(e, "method")) ? 0 : 8;
                    if (e.containsKey("fill")) {
                        phase("base", "fill " + path);
                        GamecodeFill fill = GamecodeFill.parse(readVerified(GameContent.obj(e.get("fill"), "fill"), 4 << 20));
                        fill.checkAgainst(eng, e);
                        File holed = new File(tmpDir, "entry-" + i + ".bin"); temp.add(holed);
                        extract(GameContent.str(e, "source"), GameContent.num(e, "size"), GameContent.str(e, "sourceSha256"), holed);
                        if (engine == null) engine = GamecodeFill.openEngine(zip, GameContent.str(eng, "path"), GameContent.num(eng, "size"));
                        fill.apply(engine, holed);
                        added.add(ApkRewriter.file(path, method, holed, sha));
                    } else {
                        final String source = GameContent.str(e, "source"); final long size = GameContent.num(e, "size");
                        added.add(new ApkRewriter.Added() {
                            public String name() { return path; } public int method() { return method; } public long size() { return size; }
                            public InputStream open() throws IOException { return files.open(source); } public String sha256() { return sha; }
                        });
                    }
                }
            }
            added.addAll(saveImports);
            added.add(ApkRewriter.bytes(GameContent.REVISION_PATH, 8, revision));
            phase("base", "write");
            List<String> names = ApkRewriter.rewrite(inputBase, content.base(), outManifest, added, unsigned, listener);
            phase("base", "sign");
            ApkSigning.signAndVerify(unsigned, signed, key, chain);
            Files.deleteIfExists(unsigned.toPath());
            phase("base", "verify");
            verifyOutput(signed, content.base(), names, outManifest, revision);
            return commit("base", signed, target);
        } finally { for (File f : temp) Files.deleteIfExists(f.toPath()); }
    }

    /** Builds one split: its kept entries, re-signed. */
    public ApkResult buildSplit(String split) throws IOException {
        GameContent.Apk apk = content.apk(split);
        if (apk == null || apk.isBase()) throw new IllegalArgumentException("unknown split " + split);
        File target = new File(outDir, fileName(split));
        ApkResult reused = reuse(split, target);
        if (reused != null) return reused;
        mkdirs();
        File unsigned = new File(tmpDir, split + ".unsigned.apk"), signed = new File(tmpDir, split + ".signed.apk");
        try {
            phase(split, "write");
            List<String> names = ApkRewriter.rewrite(inputs.get(split), apk, null, Collections.emptyList(), unsigned, listener);
            phase(split, "sign");
            ApkSigning.signAndVerify(unsigned, signed, key, chain);
            Files.deleteIfExists(unsigned.toPath());
            phase(split, "verify");
            verifyOutput(signed, apk, names, null, null);
            return commit(split, signed, target);
        } finally { Files.deleteIfExists(unsigned.toPath()); Files.deleteIfExists(signed.toPath()); }
    }

    /** True when {@code apk} and {@code apk.sha256} exist and agree (a full hash of the APK). */
    public static boolean isValid(File apk) {
        File side = new File(apk.getPath() + ".sha256");
        if (!apk.isFile() || !side.isFile() || side.length() > 200) return false;
        try {
            String want = new String(Files.readAllBytes(side.toPath()), StandardCharsets.US_ASCII).trim();
            return GameContent.isHex64(want) && want.equals(GamecodeFill.fileSha256(apk));
        } catch (IOException e) { return false; }
    }

    /** The schema-1 revision contract with engineSha256 (section 3, output base item 4), canonical JSON. */
    public byte[] revisionJson() throws IOException {
        Map<String, Object> r = new TreeMap<>();
        r.put("schemaVersion", 1L);
        r.put("modId", GameContent.str(manifest, "modId"));
        r.put("packageName", GameContent.str(manifest, "packageName"));
        r.put("baseVersionCode", GameContent.num(manifest, "baseVersionCode"));
        r.put("modVersion", GameContent.str(manifest, "version"));
        r.put("buildId", GameContent.str(manifest, "buildId"));
        r.put("sequence", GameContent.num(manifest, "sequence"));
        r.put("authority", GameContent.str(manifest, "keyId"));
        r.put("engineSha256", GameContent.str(GameContent.obj(manifest.get("engine"), "engine"), "sha256"));
        return GameContent.canonicalJson(r);
    }

    // ------------------------------------------------------------------------------------------------

    private Map<String, Object> checkEntry(Map<String, Object> e) throws IOException {
        GameContent.keys(e, "fill", "method", "path", "sha256", "size", "source", "sourceSha256");
        String path = GameContent.str(e, "path"), method = GameContent.str(e, "method");
        long size = GameContent.num(e, "size");
        if (!GameContent.ownedPath(path) || RecipePack.hubReserved(path)) throw GameContent.fail("game.invalidPack", "entry path not owned " + path);
        if (path.endsWith(".so") ? !"stored".equals(method) : !"deflated".equals(method)) throw GameContent.fail("game.invalidPack", "entry method " + path);
        if (size < 1 || size > MAX_ENTRY || !GameContent.isHex64(GameContent.str(e, "sha256"))) throw GameContent.fail("game.invalidPack", "entry size/hash " + path);
        if (!SOURCE.matcher(GameContent.str(e, "source")).matches()) throw GameContent.fail("game.invalidPack", "entry source " + path);
        if (e.containsKey("fill") != e.containsKey("sourceSha256")) throw GameContent.fail("game.invalidPack", "fill and sourceSha256 go together " + path);
        if (e.containsKey("sourceSha256") && !GameContent.isHex64(GameContent.str(e, "sourceSha256"))) throw GameContent.fail("game.invalidPack", "sourceSha256 " + path);
        return e;
    }

    /** Reads a small {@code {source, sha256, size}} file and checks both. */
    private byte[] readVerified(Map<String, Object> ref, int max) throws IOException {
        String source = GameContent.str(ref, "source"), sha = GameContent.str(ref, "sha256");
        long size = GameContent.num(ref, "size");
        if (size > max) throw GameContent.fail("game.invalidPack", "too large " + source);
        byte[] data;
        try (InputStream in = files.open(source)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) size); byte[] buf = new byte[8192]; int r;
            while ((r = in.read(buf)) > 0) { if (out.size() + r > size) throw GameContent.fail("game.invalidPack", "size differs " + source); out.write(buf, 0, r); }
            data = out.toByteArray();
        }
        if (data.length != size || !GameContent.sha256(data).equals(sha)) throw GameContent.fail("game.invalidPack", "hash differs " + source);
        return data;
    }

    private void extract(String source, long size, String sha, File dest) throws IOException {
        MessageDigest md = GameContent.sha256(); long n = 0;
        try (InputStream in = files.open(source); OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[1 << 16]; int r;
            while ((r = in.read(buf)) > 0) {
                if (listener != null && listener.canceled()) throw GameContent.fail("game.cancelled", null);
                if ((n += r) > size) throw GameContent.fail("game.invalidPack", "size differs " + source);
                md.update(buf, 0, r); out.write(buf, 0, r);
            }
        }
        if (n != size || !GameContent.hex(md.digest()).equals(sha)) throw GameContent.fail("game.invalidPack", "hash differs " + source);
    }

    /** Post-signing check of one output APK: entry order, metadata, payload/manifest/revision bytes, optional deep raw check. */
    private void verifyOutput(File apk, GameContent.Apk expect, List<String> names, byte[] outManifest, byte[] revision) throws IOException {
        try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(apk, GameContent.MAX_ENTRIES_PER_APK + 128)) {
            List<String> actual = new ArrayList<>();
            for (ApkRewriter.Zip.Entry e : zip.entries) actual.add(e.name);
            if (zip.hasDuplicates() || !actual.equals(names)) throw GameContent.fail("game.signingFailed", "output entry list changed by signing");
            for (GameContent.Entry k : expect.entries) {
                ApkRewriter.Zip.Entry e = zip.entry(k.name);
                if (e.method != k.method || e.crc32 != k.crc32 || e.csize != k.csize || e.size != k.size)
                    throw GameContent.fail("game.contentMismatch", "output metadata differs for " + k.name);
                if (options.deepVerify) {
                    try (InputStream in = zip.rawStream(e)) {
                        if (!GameContent.sha256(in, Long.MAX_VALUE).equals(k.rawSha256)) throw GameContent.fail("game.contentMismatch", "output raw bytes differ for " + k.name);
                    }
                }
            }
            if (!expect.isBase()) return;
            if (!Arrays.equals(zip.readSmall(zip.entry(GameContent.MANIFEST_PATH), 4 << 20), outManifest)) throw GameContent.fail("game.contentMismatch", "output manifest differs");
            if (!Arrays.equals(zip.readSmall(zip.entry(GameContent.REVISION_PATH), 64 * 1024), revision)) throw GameContent.fail("game.contentMismatch", "output revision.json differs");
            for (Map<String, Object> want : entries) {
                String path = GameContent.str(want, "path");
                ApkRewriter.Zip.Entry e = zip.entry(path);
                int method = "stored".equals(GameContent.str(want, "method")) ? 0 : 8;
                if (e == null || e.method != method || e.size != GameContent.num(want, "size")) throw GameContent.fail("game.contentMismatch", "output payload entry " + path);
                if (method == 0 && path.endsWith(".so") && zip.dataStart(e) % ApkSigning.LIBRARY_PAGE_ALIGNMENT != 0)
                    throw GameContent.fail("game.signingFailed", "library not page-aligned " + path);
                try (InputStream in = zip.open(e)) {
                    if (!GameContent.sha256(in, MAX_ENTRY).equals(GameContent.str(want, "sha256"))) throw GameContent.fail("game.contentMismatch", "output payload bytes " + path);
                }
            }
            if (!saveImportsIn(zip)) throw GameContent.fail("game.contentMismatch", "output save imports");
        }
    }

    /**
     * Flow c1 save imports (section 14): names {@link PickedSaves#IMPORT_TXT} or {@code save-import/<valid save name>},
     * deflated, with size and sha256, distinct, not a payload path, at most 33, import.txt present. Returns them sorted.
     */
    private static List<ApkRewriter.Added> checkSaveImports(List<ApkRewriter.Added> in, List<Map<String, Object>> entries) throws IOException {
        if (in == null || in.isEmpty()) return Collections.emptyList();
        if (in.size() > PickedSaves.MAX_SAVES + 1) throw GameContent.fail("game.invalidPack", "too many save imports");
        Set<String> payload = new HashSet<>();
        for (Map<String, Object> e : entries) payload.add(GameContent.str(e, "path"));
        Set<String> names = new HashSet<>();
        long total = 0;
        for (ApkRewriter.Added a : in) {
            String name = a.name();
            boolean index = PickedSaves.IMPORT_TXT.equals(name);
            if (name == null || !RecipePack.hubReserved(name) || !index && !PickedSaves.validName(name.substring(RecipePack.HUB_RESERVED.length())))
                throw GameContent.fail("game.invalidPack", "save import name " + name);
            if (a.method() != 8 || a.size() < 1 || a.size() > (index ? PickedSaves.MAX_LIST : PickedSaves.MAX_SAVE) || !GameContent.isHex64(a.sha256()))
                throw GameContent.fail("game.invalidPack", "save import " + name);
            if (!names.add(name) || payload.contains(name)) throw GameContent.fail("game.invalidPack", "save import clash " + name);
            if ((total += a.size()) > PickedSaves.MAX_TOTAL + PickedSaves.MAX_LIST) throw GameContent.fail("game.invalidPack", "save imports too large");
        }
        if (!names.contains(PickedSaves.IMPORT_TXT)) throw GameContent.fail("game.invalidPack", "save imports without import.txt");
        List<ApkRewriter.Added> sorted = new ArrayList<>(in);
        sorted.sort(Comparator.comparing(ApkRewriter.Added::name));
        return Collections.unmodifiableList(sorted);
    }

    /**
     * True when the base's {@code assets/rdrvr/save-import/*} entries are exactly {@link #saveImports}: same names,
     * deflated, same sizes and sha256 of the inflated bytes. With no save imports the base must have none.
     */
    private boolean saveImportsIn(ApkRewriter.Zip zip) throws IOException {
        Map<String, ApkRewriter.Added> want = new HashMap<>();
        for (ApkRewriter.Added a : saveImports) want.put(a.name(), a);
        int found = 0;
        for (ApkRewriter.Zip.Entry e : zip.entries) {
            if (!RecipePack.hubReserved(e.name)) continue;
            ApkRewriter.Added a = want.get(e.name);
            if (a == null || e.method != 8 || e.size != a.size()) return false;
            try (InputStream in = zip.open(e)) { if (!GameContent.sha256(in, PickedSaves.MAX_SAVE).equals(a.sha256())) return false; }
            found++;
        }
        return found == want.size();
    }

    private ApkResult commit(String split, File signed, File target) throws IOException {
        String sha = GamecodeFill.fileSha256(signed);
        move(signed, target);
        File side = new File(target.getPath() + ".sha256"), sideTmp = new File(tmpDir, target.getName() + ".sha256.tmp");
        try (FileOutputStream out = new FileOutputStream(sideTmp)) { out.write((sha + "\n").getBytes(StandardCharsets.US_ASCII)); out.getFD().sync(); }
        move(sideTmp, side);
        phase(split, "done");
        return new ApkResult(split, target, target.length(), sha, false);
    }

    private ApkResult reuse(String split, File target) throws IOException {
        if (!isValid(target)) {
            Files.deleteIfExists(new File(target.getPath() + ".sha256").toPath());
            return null;
        }
        if (!ApkSigning.verify(target).equals(keySha256)) { // another key (e.g. a cancelled run with a different job key)
            Files.deleteIfExists(new File(target.getPath() + ".sha256").toPath());
            return null;
        }
        if ("base".equals(split)) {
            // a base packed with other (or no) saves is never reused (flow c1, section 14)
            boolean match;
            try (ApkRewriter.Zip zip = ApkRewriter.Zip.open(target, GameContent.MAX_ENTRIES_PER_APK + 128)) { match = saveImportsIn(zip); }
            catch (IOException e) { match = false; }
            if (!match) {
                Files.deleteIfExists(new File(target.getPath() + ".sha256").toPath());
                return null;
            }
        }
        phase(split, "reused");
        String sha = new String(Files.readAllBytes(new File(target.getPath() + ".sha256").toPath()), StandardCharsets.US_ASCII).trim();
        return new ApkResult(split, target, target.length(), sha, true);
    }

    private static void move(File from, File to) throws IOException {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (java.nio.file.AtomicMoveNotSupportedException e) { Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }
    private void mkdirs() throws IOException {
        Files.createDirectories(outDir.toPath()); Files.createDirectories(tmpDir.toPath());
    }
    private void phase(String split, String phase) { if (listener != null) listener.phase(split, phase); }
}
