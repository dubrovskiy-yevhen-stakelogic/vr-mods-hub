import java.io.*;
import java.nio.file.Files;
import java.security.KeyPair;
import java.util.*;
import org.vrmods.hub.build.*;

/**
 * GameJob against fake PackagePort / ShellBackend / device: flows (a), (b), (c1), kill-and-resume at every fake call,
 * and the failure-safety guards of GAME-BUILD-PACK.md 9.3 (each guard has its own section below).
 */
public final class GameJobTest {
    static File work, fxRoot;
    static RebuildFixture fx;
    static KeyPair authority;
    static GameJob.Key hubKey;
    static File pack5, pack6, pack4, packF;
    static RebuildFixture fxF;
    static int worlds;
    static final List<String> SPLITS = Arrays.asList("data0", "game0");
    static final String STOCK_SIGNER = BuildTestSupport.sha("stock".getBytes());
    static final byte[] SAVE0 = BuildTestSupport.random(70, 3000), SAVE1 = BuildTestSupport.random(71, 2500), VRCFG = "ipd=63\n".getBytes(), PROFILE = "{\"p\":1}".getBytes();

    public static void main(String[] args) throws Exception {
        work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-gamejob");
        File keys = new File(args.length > 0 ? args[0] : "work");
        fx = new RebuildFixture(new File(work, "fx"));
        authority = GameFakes.authority();
        hubKey = GameFakes.key(BuildTestSupport.testKey(keys, "hubkey"));
        pack5 = GameFakes.signedPack(fx, new File(work, "packs/p5.vrmod"), authority, 5);
        pack6 = GameFakes.signedPack(fx, new File(work, "packs/p6.vrmod"), authority, 6);
        pack4 = GameFakes.signedPack(fx, new File(work, "packs/p4.vrmod"), authority, 4);
        fxF = new RebuildFixture(new File(work, "fxf"), Arrays.asList(RecipePack.FEATURE_APK_SAVE_IMPORT, RecipePack.FEATURE_DOCUMENTS_SAVES));
        packF = GameFakes.signedPack(fxF, new File(work, "packs/pf.vrmod"), authority, 5);

        flowA();
        killAndResume(Journal.FLOW_FIRST_INSTALL);
        flowB();
        flowC1();
        killAndResume(Journal.FLOW_MIGRATE);
        guard1CorruptSet();
        guard1Space();
        guard2SavesChanged();
        guard4SelfUpdate();
        guard5Cancel();
        userConfirmPause();
        refusals();
        shellWaits();
        // review fixes (2026-11-17)
        lostInstallConfirmation();
        lostUninstallConfirmation();
        importConfirmedAfterMorePlay();
        staleExportLeftOut();
        listedSaveWithoutExportWaits();
        backupCopyGoneBeforeUninstall();
        restoreAfterKillKeepsNewerProgress();
        cancelRefusedWhenGameGone();
        cancelWhileRunningIsBusy();
        stopKeepsFiles();
        selfUpdateIdle();
        // folder ownership after the uninstall (Quest 3S, 2026-11-17)
        firstStartWaitBeforeRestore();
        continueStartsTheGame();
        continueCannotFindTheFolder();
        foreignOwnedFolderIsRetryable();
        // saves without ADB (section 14)
        oldPayloadNoPack();
        packedShell();
        packedShellGuards();
        olderHubJournalPacks();
        folderFlow();
        folderRefusals();
        folderGuard2();
        folderImportSkipped();
        waivedNoPack();
        killAndResume("packed shell", () -> worldF("foreign"), false);
        killAndResume("folder", () -> { GameFakes.Env e = worldF("foreign"); e.shellConfigured = false; e.folderChosen = true; return e; }, true);
        System.out.println("PASS " + BuildTestSupport.passed + " GameJob checks");
    }

    // ===================================================================================== worlds

    static GameFakes.Env world(String kind) throws Exception { return world(kind, fx, pack5); }

    /** A world whose payload and foreign kit carry the section-14 features (APK save import, Documents saves). */
    static GameFakes.Env worldF(String kind) throws Exception { return world(kind, fxF, packF); }

    static GameFakes.Env world(String kind, RebuildFixture f, File pack) throws Exception {
        File dir = new File(work, "w" + (++worlds) + "-" + kind);
        GameFakes.Device device = new GameFakes.Device(dir);
        GameFakes.Env env = new GameFakes.Env(dir, f, device, hubKey, authority.getPublic());
        env.servedPack = pack;
        if ("stock".equals(kind)) device.installFrom(f.stockDir, SPLITS, STOCK_SIGNER, "com.android.vending");
        if ("foreign".equals(kind)) {
            device.installFrom(f.referenceDir, SPLITS, GameFakes.FOREIGN_SIGNER, "adb");
            device.putPrivateSave("files/RDR2SAVE0.SAV", SAVE0);
            device.putPrivateSave("files/RDR2SAVE1.SAV", SAVE1);
            device.putRdrFile("vr.cfg", VRCFG);
            device.putRdrFile("graphics.cfg", "msaa=2\n".getBytes());
            device.putRdrFile("profiles/p1.json", PROFILE);
            device.startGame(env.clock - 3_600_000L); // an old export
        }
        return env;
    }

    static String create(GameFakes.Env env, String flow, String typed) throws IOException {
        String runId = GameJob.newRunId(env.clock, new Random(worlds));
        env.currentRun = runId;
        GameJob.create(env, runId, flow, RebuildFixture.PKG, typed, false, "", env.clock);
        return runId;
    }

    /** Runs like the service and the user would: Continue after a game start, confirm a pending dialog. */
    static GameJob.Outcome drive(GameFakes.Env env, String runId) throws IOException {
        boolean user = false;
        GameJob.Outcome o = GameJob.Outcome.WAITING;
        for (int i = 0; i < 40; i++) {
            o = new GameJob(env, runId).run(user);
            if (o != GameJob.Outcome.WAITING) return o;
            Journal j = env.journal(runId);
            if (Journal.W_GAME_START_EXPORT.equals(j.waiting()) || Journal.W_GAME_START_IMPORT.equals(j.waiting()) || Journal.W_GAME_FIRST_START.equals(j.waiting())) {
                play(env); user = true;
            } else if (Journal.W_USER_CONFIRM.equals(j.waiting())) { env.port.confirm(); user = false; }
            else return o;
        }
        return o;
    }

    /** The user starts the game a minute later (SaveTransfer exports at start; mtimes have 1 s resolution). */
    static void play(GameFakes.Env env) throws IOException { env.clock += 60_000L; env.device.startGame(env.clock); }

    /** (c1) after the reinstall: the job waits GAME_FIRST_START; one start creates files/rdrvr, Continue stages the saves. */
    static void firstStart(GameFakes.Env env, String runId, String what) throws IOException {
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "VERIFIED/GAME_FIRST_START", what + ": waits for the first start of the new install");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, what + ": Continue after the first start");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "SAVES_RESTORED/GAME_START_IMPORT", what + ": staged after the first start");
    }

    /** No shell command may create the game's files/ or files/rdrvr: mkdir only strictly below rdrvr (or in the Hub's own folders). */
    static void checkNoGameFolderCreated(GameFakes.Env env, String what) {
        for (String c : env.shell.commands) {
            if (!c.startsWith("mkdir ")) continue;
            for (String path : GameFakes.Shell.args(c.substring(c.indexOf('\'')))) {
                boolean below = path.startsWith(ShellQuote.RDR_DATA + "/") || path.startsWith(ShellQuote.HUB_SAVES) || path.startsWith(ShellQuote.DOCS_SAVES);
                BuildTestSupport.check(below && !path.equals(ShellQuote.RDR_DATA) && !path.equals(ShellQuote.GAME_FILES), what + ": mkdir only below rdrvr: " + c);
            }
        }
    }

    static void checkDoneA(GameFakes.Env env, String runId, String what) throws Exception {
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state(), Journal.DONE, what + ": DONE");
        BuildTestSupport.eq(env.device.signers, Collections.singletonList(hubKey.sha256), what + ": installed signer is the Hub key");
        BuildTestSupport.eq(env.device.installer, GameFakes.HUB, what + ": installer of record is the Hub");
        BuildTestSupport.eq(new TreeSet<>(env.device.splitNames()), new TreeSet<>(SPLITS), what + ": split set");
        BuildTestSupport.check(!env.setDir(runId).exists(), what + ": set deleted at DONE");
        BuildTestSupport.check(!new File(env.jobs, "active").exists(), what + ": lock removed");
        BuildTestSupport.check(!new File(env.runDir(runId), GameJob.PAYLOAD_FILE).exists(), what + ": payload deleted");
        BuildTestSupport.check(env.violations.isEmpty(), what + ": no guard violation " + env.violations);
        Json.parseCanonical(Files.readAllBytes(new File(env.runDir(runId), Journal.FILE).toPath()));
        BuildTestSupport.check(true, what + ": journal is canonical JSON");
        InstalledSet.Input in = new InstalledSet.Input();
        InstalledSet.readBase(env.device.apks.get("base"), in);
        BuildTestSupport.check(in.revisionJson != null && new String(in.revisionJson).contains("\"sequence\":"), what + ": revision.json in the installed base");
    }

    static String log(GameFakes.Env env, String runId) {
        try { return new String(Files.readAllBytes(new File(env.runDir(runId), GameJob.LOG_FILE).toPath())); } catch (IOException e) { return ""; }
    }

    static List<String> historyStates(Journal j) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> h : j.history()) out.add(Journal.str(h, "state"));
        return out;
    }

    // ===================================================================================== flows

    static void flowA() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(GameJob.activeRunId(new File(env.jobs, "active")), runId, "a: active lock written at create");
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "a: outcome");
        checkDoneA(env, runId, "a");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(historyStates(j), Journal.STATES_A, "a: linear state order");
        BuildTestSupport.eq(j.installedClass(), "STOCK", "a: class recorded");
        BuildTestSupport.eq(j.keySha256(), hubKey.sha256, "a: keySha256");
        BuildTestSupport.eq(Journal.num(j.payload(), "sequence"), 5L, "a: payload sequence");
        BuildTestSupport.eq(j.setApks().size(), 3, "a: set of base + 2 splits recorded");
        File stock = env.stockManifestFile(RebuildFixture.PKG, RebuildFixture.CODE);
        BuildTestSupport.check(stock.isFile() && Arrays.equals(Files.readAllBytes(stock.toPath()), fx.stockManifest), "a: stock AndroidManifest.xml kept in rdr-stock");
        BuildTestSupport.eq(env.device.uninstalls + "/" + env.device.installs, "1/1", "a: one uninstall, one install");
        BuildTestSupport.check(new String(Files.readAllBytes(new File(env.runDir(runId), GameJob.LOG_FILE).toPath())).contains("state VERIFIED"), "a: log.txt written");
    }

    /** Kill (process death) at every fake call in turn, then resume; every run must still reach DONE with no guard violation. */
    static void killAndResume(String flow) throws Exception {
        int kills = 0;
        Set<String> points = new TreeSet<>();
        for (int k = 1; k < 400; k++) {
            GameFakes.Env env = world(Journal.FLOW_MIGRATE.equals(flow) ? "foreign" : "stock");
            String runId = create(env, flow, GameJob.CONFIRM_REINSTALL);
            env.killAt = k;
            String killedAt = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try { drive(env, runId); break; }
                catch (GameFakes.Killed killed) { killedAt = killed.getMessage(); }
            }
            if (killedAt == null) break; // k is past the last fake call of a full run
            kills++; points.add(killedAt.replace("killed at ", ""));
            Journal j = env.journal(runId);
            BuildTestSupport.eq(j.state(), Journal.DONE, flow + " kill " + k + " (" + killedAt + "): resumed to DONE");
            BuildTestSupport.check(env.violations.isEmpty(), flow + " kill " + k + ": no guard violation " + env.violations);
            BuildTestSupport.eq(env.device.signers, Collections.singletonList(hubKey.sha256), flow + " kill " + k + ": Hub key installed");
            BuildTestSupport.check(!env.setDir(runId).exists() && !new File(env.jobs, "active").exists(), flow + " kill " + k + ": cleaned up");
            if (Journal.FLOW_MIGRATE.equals(flow)) checkSavesRoundTrip(env, flow + " kill " + k);
            GameFakes.deleteTree(env.root);
        }
        BuildTestSupport.check(kills >= 20, flow + ": killed at " + kills + " points " + points);
        for (String p : new String[]{"probe", "install", "install-after", "progress", "download", "allocatable"})
            BuildTestSupport.check(points.contains(p), flow + ": a kill hit " + p);
        if (Journal.FLOW_FIRST_INSTALL.equals(flow)) BuildTestSupport.check(points.contains("uninstall-after"), flow + ": a kill hit uninstall-after");
        if (Journal.FLOW_MIGRATE.equals(flow)) BuildTestSupport.check(points.contains("shell"), flow + ": a kill hit the shell");
    }

    static void flowB() throws Exception {
        GameFakes.Env env = world("stock");
        String a = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(env, a), GameJob.Outcome.DONE, "b: setup by flow a");
        Map<String, byte[]> splitsBefore = new TreeMap<>();
        for (String s : SPLITS) splitsBefore.put(s, Files.readAllBytes(env.device.apks.get(s).toPath()));
        byte[] baseBefore = Files.readAllBytes(env.device.apks.get("base").toPath());

        // same sequence + buildId → already installed; an older sequence → rollback (both FAILED before any change)
        env.servedPack = pack5;
        String same = create(env, Journal.FLOW_KEY_UPDATE, "");
        BuildTestSupport.eq(drive(env, same), GameJob.Outcome.FAILED, "b: same pack");
        BuildTestSupport.eq(env.journal(same).errorCode(), "game.alreadyInstalled", "b: same pack is already installed");
        env.servedPack = pack4;
        String old = create(env, Journal.FLOW_KEY_UPDATE, "");
        BuildTestSupport.eq(drive(env, old), GameJob.Outcome.FAILED, "b: older pack");
        BuildTestSupport.eq(env.journal(old).errorCode(), "game.rollback", "b: older pack is a rollback");
        BuildTestSupport.check(!new File(env.jobs, "active").exists(), "b: FAILED releases the lock");

        env.servedPack = pack6;
        String b = create(env, Journal.FLOW_KEY_UPDATE, "");
        BuildTestSupport.eq(drive(env, b), GameJob.Outcome.DONE, "b: outcome");
        Journal j = env.journal(b);
        BuildTestSupport.eq(historyStates(j), Journal.STATES_B, "b: linear state order");
        BuildTestSupport.eq(j.setApks().size(), 1, "b: base only");
        BuildTestSupport.eq(j.installedClass(), "HUB_KEY", "b: class");
        BuildTestSupport.eq(env.device.uninstalls + "/" + env.device.installs, "1/2", "b: no uninstall");
        for (String s : SPLITS) BuildTestSupport.check(Arrays.equals(Files.readAllBytes(env.device.apks.get(s).toPath()), splitsBefore.get(s)), "b: split inherited " + s);
        BuildTestSupport.check(!Arrays.equals(Files.readAllBytes(env.device.apks.get("base").toPath()), baseBefore), "b: base replaced");
        InstalledSet.Input in = new InstalledSet.Input();
        InstalledSet.readBase(env.device.apks.get("base"), in);
        BuildTestSupport.check(new String(in.revisionJson).contains("\"sequence\":6"), "b: new revision sequence");
        BuildTestSupport.check(env.violations.isEmpty(), "b: no violations");
    }

    static void checkSavesRoundTrip(GameFakes.Env env, String what) throws Exception {
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), SAVE0) && Arrays.equals(env.device.privateSave("files/RDR2SAVE1.SAV"), SAVE1),
                what + ": private saves imported byte-identically");
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(env.device.rdrData, "vr.cfg").toPath()), VRCFG), what + ": vr.cfg restored");
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(env.device.rdrData, "profiles/p1.json").toPath()), PROFILE), what + ": profile restored");
        File[] docs = new File(env.root, "documents/rdr1-saves").listFiles();
        BuildTestSupport.check(docs != null && docs.length >= 1 && new File(docs[docs.length - 1], "save-export/files__RDR2SAVE0.SAV").isFile(), what + ": Documents copy kept");
    }

    static void flowC1() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        GameJob.Outcome o = new GameJob(env, runId).run(false);
        Journal j = env.journal(runId);
        BuildTestSupport.eq(o + "/" + j.state() + "/" + j.waiting(), "WAITING/SET_BUILT/GAME_START_EXPORT", "c1: waits for a fresh export after the set is built");
        BuildTestSupport.eq(env.device.uninstalls, 0, "c1: nothing removed while waiting");
        play(env);
        o = new GameJob(env, runId).run(true);
        j = env.journal(runId);
        BuildTestSupport.eq(o + "/" + j.state() + "/" + j.waiting(), "WAITING/VERIFIED/GAME_FIRST_START", "c1: installed, waiting for the first start " + j.error() + " " + log(env, runId));
        BuildTestSupport.check(!env.device.filesDir().exists(), "c1: the Hub did not create the game's files/ folder");
        play(env); // the first start of the new install creates files/rdrvr as the game
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "c1: a resume nudge re-checks the folder");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "SAVES_RESTORED/GAME_START_IMPORT", "c1: staged, waiting for the import start " + j.error() + " " + log(env, runId));
        BuildTestSupport.eq(env.device.owner(env.device.rdrData), env.device.gameUid, "c1: rdrvr belongs to the game");
        File own = env.savesDir(runId);
        String hashes = new String(Files.readAllBytes(new File(own, "hashes.txt").toPath()));
        BuildTestSupport.check(hashes.contains(BuildTestSupport.sha(SAVE0) + "  save-export/files__RDR2SAVE0.SAV"), "c1: hashes.txt lists the backup");
        BuildTestSupport.check(new File(env.device.rdrData, "save-import/files__RDR2SAVE1.SAV").isFile(), "c1: imports staged in save-import");
        BuildTestSupport.check(env.device.privateSave("files/RDR2SAVE0.SAV") == null, "c1: the new install has no saves before its first start");
        BuildTestSupport.eq(j.saveFiles().size(), 6, "c1: 2 saves + save-files.txt + vr.cfg + graphics.cfg + profile backed up");
        // a non-user resume before the game start keeps waiting
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "c1: still waiting without a game start");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "c1: DONE after the first start");
        j = env.journal(runId);
        BuildTestSupport.eq(historyStates(j), Journal.STATES_C1, "c1: linear state order");
        checkSavesRoundTrip(env, "c1");
        BuildTestSupport.check(!own.exists(), "c1: Hub save backup deleted at DONE");
        BuildTestSupport.check(!env.setDir(runId).exists(), "c1: set deleted at DONE");
        BuildTestSupport.eq(env.device.signers, Collections.singletonList(hubKey.sha256), "c1: Hub key installed");
        BuildTestSupport.check(env.violations.isEmpty(), "c1: no violations " + env.violations);
        for (String c : env.shell.commands)
            BuildTestSupport.check(c.matches("(ls -la|stat -c '%n\\|%s\\|%Y'|stat -c '%n\\|%u'|sha256sum|cat|mkdir -p|mkdir|cp -p|rm -rf) '.*")
                    || c.equals("pidof com.rockstargames.rdr") || c.equals("am force-stop com.rockstargames.rdr")
                    || c.equals("am broadcast -n com.rockstargames.rdr/androidx.profileinstaller.ProfileInstallReceiver -a androidx.profileinstaller.action.BENCHMARK_OPERATION --include-stopped-packages"), "c1: allowed command " + c);
        for (String c : env.shell.commands) if (c.startsWith("mkdir"))
            BuildTestSupport.check(c.startsWith("mkdir -p ") ? !c.contains(ShellQuote.GAME_FILES)
                    : c.matches("mkdir '" + java.util.regex.Pattern.quote(ShellQuote.RDR_DATA) + "/(save-import|profiles)'"), "c1: mkdir -p never in the game folder, plain mkdir only of save-import/profiles: " + c);
        for (String c : env.shell.commands) if (c.startsWith("stat -c '%n|%u' "))
            BuildTestSupport.eq(c, "stat -c '%n|%u' '" + ShellQuote.GAME_FILES + "' '" + ShellQuote.RDR_DATA + "'", "c1: the owner check names only files/ and rdrvr");
        checkNoGameFolderCreated(env, "c1");
    }

    // ===================================================================================== guards

    /** Guard 1: a set APK that no longer matches its .sha256 stops the job before the uninstall. */
    static void guard1CorruptSet() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.killInState = "SET_BUILT"; // dies at the guard's space check, after SET_BUILT was recorded
        try { drive(env, runId); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        File split = new File(env.setDir(runId), "split_data0.apk");
        byte[] bytes = Files.readAllBytes(split.toPath()); bytes[bytes.length / 2] ^= 1; Files.write(split.toPath(), bytes);
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.FAILED, "guard 1: corrupt set → FAILED");
        BuildTestSupport.eq(env.journal(runId).errorCode(), "game.contentMismatch", "guard 1: contentMismatch");
        BuildTestSupport.eq(env.device.uninstalls, 0, "guard 1: no uninstall with a corrupt set");
        BuildTestSupport.eq(env.device.signers, Collections.singletonList(STOCK_SIGNER), "guard 1: stock game untouched");
        BuildTestSupport.check(!new File(env.jobs, "active").exists(), "guard 1: lock released");
    }

    /** Guard 1: setBytes + 1.5 GiB must be allocatable right before the uninstall; the job waits for space instead. */
    static void guard1Space() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.killInState = "SET_BUILT";
        try { drive(env, runId); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        env.allocatable = GameJob.GIB; // less than set + 1.5 GiB
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.WAITING, "guard 1: waits for space");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "SET_BUILT/SPACE/game.storage", "guard 1: SPACE wait in SET_BUILT");
        BuildTestSupport.eq(env.device.uninstalls, 0, "guard 1: no uninstall without space");
        env.allocatable = 64L << 30;
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "guard 1: a non-user resume keeps the SPACE wait");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "guard 1: Retry after freeing space");
        checkDoneA(env, runId, "guard 1 space");
        BuildTestSupport.eq(env.journal(runId).attempt(), 1L, "guard 1: attempt counted");
    }

    /** Guard 2: the game was started again after the backup; the job re-backs-up the new export before the uninstall. */
    static void guard2SavesChanged() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        byte[] newer = BuildTestSupport.random(99, 3100);
        boolean[] played = {false};
        env.shell.beforeCommand = command -> {
            if (!played[0] && command.startsWith("sha256sum '" + ShellQuote.RDR_DATA) && "SAVES_PACKED".equals(env.diskState(runId))) {
                played[0] = true;
                try { env.device.putPrivateSave("files/RDR2SAVE0.SAV", newer); play(env); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "guard 2: DONE");
        BuildTestSupport.check(played[0], "guard 2: the game was started after the backup");
        List<String> h = historyStates(env.journal(runId));
        int first = h.indexOf("SAVES_BACKED_UP");
        BuildTestSupport.check(first >= 0 && h.subList(first, h.size()).contains("SAVES_EXPORTED") && h.lastIndexOf("SAVES_BACKED_UP") > first, "guard 2: back to SAVES_EXPORTED, backed up again: " + h);
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), newer), "guard 2: the newer save reached the new install");
        BuildTestSupport.eq(env.device.uninstalls, 1, "guard 2: one uninstall");
        File[] docs = new File(env.root, "documents/rdr1-saves").listFiles();
        BuildTestSupport.check(docs != null && docs.length >= 1, "guard 2: Documents copies kept");
    }

    /** Guard 4: no job starts while a Hub self-update commit is pending. */
    static void guard4SelfUpdate() throws Exception {
        GameFakes.Env env = world("stock");
        env.selfUpdatePending = true;
        String runId = GameJob.newRunId(env.clock, new Random(1));
        BuildTestSupport.fails("game.busySelfUpdate", () -> GameJob.create(env, runId, Journal.FLOW_FIRST_INSTALL, RebuildFixture.PKG, GameJob.CONFIRM_REINSTALL, false, "", 0), "guard 4: create refused");
        env.selfUpdatePending = false;
        String seeded = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.selfUpdatePending = true; // a self-update started after the journal was written
        BuildTestSupport.eq(drive(env, seeded), GameJob.Outcome.WAITING, "guard 4: a job does not step while a self-update is pending");
        BuildTestSupport.eq(env.journal(seeded).state() + "|" + env.journal(seeded).errorCode(), "CREATED|", "guard 4: nothing done, no error");
        env.selfUpdatePending = false;
        BuildTestSupport.eq(drive(env, seeded), GameJob.Outcome.DONE, "guard 4: the job continues after the self-update");
        // another job holds the lock
        env.selfUpdatePending = false;
        create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.fails("game.busyJob", () -> create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL), "one job at a time");
    }

    /** Guard 5: cancel only before UNINSTALLED. */
    static void guard5Cancel() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.killInState = "SET_BUILT";
        try { drive(env, runId); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        BuildTestSupport.check(GameJob.cancelIdle(env, runId), "guard 5: cancel allowed in SET_BUILT");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state(), Journal.CANCELLED, "guard 5: CANCELLED");
        BuildTestSupport.check(!env.setDir(runId).exists() && !new File(env.jobs, "active").exists(), "guard 5: set and lock removed");
        BuildTestSupport.check(env.port.abandoned.contains(runId), "guard 5: sessions abandoned");
        BuildTestSupport.eq(env.device.signers, Collections.singletonList(STOCK_SIGNER), "guard 5: game untouched");

        // an uninstall dialog is still open: cancel is refused (the dialog could still remove the game)
        GameFakes.Env env3 = world("stock");
        String run3 = create(env3, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env3.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(env3, run3).run(false), GameJob.Outcome.WAITING, "uninstall dialog open: waits");
        Journal j3 = env3.journal(run3);
        BuildTestSupport.eq(j3.state() + "/" + j3.waiting(), "SET_BUILT/USER_CONFIRM", "uninstall dialog open: USER_CONFIRM in SET_BUILT");
        BuildTestSupport.check(!GameJob.cancellable(j3) && !GameJob.cancelIdle(env3, run3), "guard 5: cancel refused while the uninstall dialog is open");
        BuildTestSupport.check(env3.setDir(run3).isDirectory(), "guard 5: the set stays while the dialog is open");
        env3.device.uninstall(); env3.port.writeOp(run3, "uninstall", 0, 0); // the player confirms the dialog later
        BuildTestSupport.eq(new GameJob(env3, run3).run(false), GameJob.Outcome.DONE, "the late uninstall result resumes the job");
        checkDoneA(env3, run3, "late uninstall result");

        // after UNINSTALLED: an install failure waits for Retry; cancel is refused
        GameFakes.Env env2 = world("stock");
        String run2 = create(env2, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env2.port.installResults.add(1);
        BuildTestSupport.eq(drive(env2, run2), GameJob.Outcome.WAITING, "after uninstall: install failure waits");
        Journal j2 = env2.journal(run2);
        BuildTestSupport.eq(j2.state() + "/" + j2.waiting() + "/" + j2.errorCode(), "UNINSTALLED/RETRY/game.installFailed", "after uninstall: error kept, state kept");
        BuildTestSupport.check(!GameJob.cancelIdle(env2, run2), "guard 5: cancel refused after UNINSTALLED");
        env2.cancel = true;
        BuildTestSupport.eq(new GameJob(env2, run2).run(true), GameJob.Outcome.DONE, "a running cancel request is ignored after UNINSTALLED; Retry finishes");
        checkDoneA(env2, run2, "retry after install failure");
    }

    static void userConfirmPause() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.port.promptInstall = true;
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "prompt: pauses");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "UNINSTALLED/USER_CONFIRM", "prompt: USER_CONFIRM after the timeout");
        env.port.confirm();
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.DONE, "prompt: the result resumes the job");
        checkDoneA(env, runId, "prompt");
    }

    // ===================================================================================== review fixes

    /** Finding 1: PENDING_USER_ACTION, then the Hub dies; the dialog intent is gone. Retry must request the install again. */
    static void lostInstallConfirmation() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.port.promptInstall = true;
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "lost install dialog: pauses");
        BuildTestSupport.eq(env.journal(runId).state() + "/" + env.journal(runId).waiting(), "UNINSTALLED/USER_CONFIRM", "lost install dialog: USER_CONFIRM");
        env.processRestart();
        long before = env.clock;
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "lost install dialog: an automatic resume waits");
        BuildTestSupport.check(env.clock - before < 10_000L, "lost install dialog: no 20-minute wait for a dialog that cannot come");
        BuildTestSupport.check(log(env, runId).contains("install confirmation lost"), "lost install dialog: logged");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "lost install dialog: Retry asks again");
        BuildTestSupport.check(env.port.abandonedCommitted.contains(runId), "lost install dialog: the dead committed session is abandoned");
        BuildTestSupport.check(env.confirmationPending(runId), "lost install dialog: a new dialog is pending");
        env.port.confirm();
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.DONE, "lost install dialog: DONE after the new dialog");
        checkDoneA(env, runId, "lost install dialog");
        BuildTestSupport.eq(env.device.installs, 1, "lost install dialog: one install");
    }

    /** Finding 1 before the uninstall: the op stayed SENT with -1 and could never be cancelled or finished. */
    static void lostUninstallConfirmation() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "lost uninstall dialog: pauses");
        env.processRestart();
        BuildTestSupport.check(!GameJob.cancellable(env.journal(runId)), "lost uninstall dialog: no cancel while the op is out");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "lost uninstall dialog: Retry requests the uninstall again");
        checkDoneA(env, runId, "lost uninstall dialog");
        BuildTestSupport.eq(env.device.uninstalls, 1, "lost uninstall dialog: one uninstall");

        // (c1) the old dialog was confirmed after the Hub died: the game is gone, no result was recorded
        GameFakes.Env env2 = world("foreign");
        String run2 = create(env2, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env2, run2).run(false);
        play(env2);
        env2.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(env2, run2).run(true), GameJob.Outcome.WAITING, "lost c1 uninstall dialog: pauses");
        BuildTestSupport.eq(env2.journal(run2).state(), "SAVES_PACKED", "lost c1 uninstall dialog: in SAVES_PACKED");
        env2.device.uninstall();
        env2.processRestart();
        BuildTestSupport.eq(drive(env2, run2), GameJob.Outcome.DONE, "lost c1 uninstall dialog: Retry continues with the gone game (no export wait)");
        checkSavesRoundTrip(env2, "lost c1 uninstall dialog");
    }

    /** Finding 2 / kit 1: the player imports, plays and saves, and starts again before the Hub checks. */
    static void importConfirmedAfterMorePlay() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "more play: installed");
        firstStart(env, runId, "more play");
        play(env); // imports
        byte[] newer = BuildTestSupport.random(123, 3300);
        env.device.putPrivateSave("files/RDR2SAVE0.SAV", newer);
        play(env); // exports the newer save
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "more play: the import is confirmed by .done");
        BuildTestSupport.check(log(env, runId).contains("save-export differs from the backup"), "more play: the export difference is only logged");
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), newer), "more play: newer progress kept");
        BuildTestSupport.check(!new File(env.jobs, "active").exists(), "more play: lock released");
    }

    /** Kit finding 2: an old kit keeps the export of a deleted slot. It must neither block nor be restored. */
    static void staleExportLeftOut() throws Exception {
        GameFakes.Env env = world("foreign");
        File stale = new File(env.device.rdrData, "save-export/files__RDR2SAVE3.SAV");
        Files.write(stale.toPath(), "deleted slot".getBytes());
        stale.setLastModified(env.clock - 7_200_000L);
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "stale export: DONE " + log(env, runId));
        BuildTestSupport.check(log(env, runId).contains("stale export left out: files__RDR2SAVE3.SAV"), "stale export: logged");
        BuildTestSupport.check(env.device.privateSave("files/RDR2SAVE3.SAV") == null, "stale export: the deleted slot is not restored");
        checkSavesRoundTrip(env, "stale export");
        BuildTestSupport.check(!new File(env.device.rdrData, "save-export/files__RDR2SAVE3.SAV").exists(), "stale export: the new kit removed it");
    }

    /** Finding 6: a save that save-files.txt lists but whose export copy failed must not be lost silently. */
    static void listedSaveWithoutExportWaits() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        env.device.failExport.add("files/RDR2SAVE1.SAV");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "export failed: waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "SET_BUILT/GAME_START_EXPORT", "export failed: still waiting for a good start");
        BuildTestSupport.check(log(env, runId).contains("export of files__RDR2SAVE1.SAV is not from the last start"), "export failed: logged");
        env.device.failExport.clear();
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "export failed: DONE after a good start");
        checkSavesRoundTrip(env, "export failed");
    }

    /** Finding 7: the Documents copy is deleted while the job waits; the uninstall must not run without it. */
    static void backupCopyGoneBeforeUninstall() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        boolean[] deleted = {false};
        env.shell.beforeCommand = command -> {
            if (!deleted[0] && command.startsWith("sha256sum '" + ShellQuote.RDR_DATA) && "SAVES_PACKED".equals(env.diskState(runId))) {
                deleted[0] = true;
                GameFakes.deleteTree(new File(env.root, "documents/rdr1-saves"));
            }
        };
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "copy gone: DONE");
        BuildTestSupport.check(deleted[0], "copy gone: the Documents copy was deleted before the uninstall");
        List<String> h = historyStates(env.journal(runId));
        BuildTestSupport.check(h.indexOf("SAVES_EXPORTED") < h.lastIndexOf("SAVES_EXPORTED"), "copy gone: backed up again " + h);
        checkSavesRoundTrip(env, "copy gone");
        BuildTestSupport.check(log(env, runId).contains("a save copy changed or is gone"), "copy gone: logged");
    }

    /** Finding 8: the Hub dies after the restore but before SAVES_RESTORED; the game imported and the player saved since. */
    static void restoreAfterKillKeepsNewerProgress() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "restore kill: installed");
        firstStart(env, runId, "restore kill");
        Journal j = env.journal(runId);
        j.setState("VERIFIED", env.now()); j.setWaiting(Journal.W_NONE); j.save(env.now()); // SAVES_RESTORED was never written
        play(env); // the game imports
        byte[] newer = BuildTestSupport.random(124, 2900);
        env.device.putPrivateSave("files/RDR2SAVE1.SAV", newer);
        File vr = new File(env.device.rdrData, "vr.cfg");
        Files.write(vr.toPath(), "ipd=65\n".getBytes());
        // the import is checked right after the restore: the earlier .done files already confirm it
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.DONE, "restore kill: the resumed restore is confirmed at once");
        BuildTestSupport.check(!new File(env.device.rdrData, "save-import/files__RDR2SAVE1.SAV").exists(), "restore kill: an applied import is not staged again");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "restore kill: the earlier .done files confirm the import");
        play(env);
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE1.SAV"), newer), "restore kill: newer progress not overwritten");
        BuildTestSupport.eq(new String(Files.readAllBytes(vr.toPath())), "ipd=65\n", "restore kill: newer settings not overwritten");
    }

    /** Finding 4: the game is gone (journal from .bak, or a "failed" uninstall that removed it): cancel must keep the set. */
    static void cancelRefusedWhenGameGone() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.killInState = "SET_BUILT";
        try { drive(env, runId); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        env.device.uninstall(); // the system removed it; the journal does not know
        BuildTestSupport.check(GameJob.cancellable(env.journal(runId)), "game gone: the journal alone would allow cancel");
        BuildTestSupport.check(!GameJob.cancelIdle(env, runId), "game gone: cancel refused");
        BuildTestSupport.check(env.setDir(runId).isDirectory(), "game gone: the set stays");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "game gone: Retry installs the set");
        checkDoneA(env, runId, "game gone");

        // the uninstall reports a failure although the package is gone: no FAILED, the job continues
        GameFakes.Env env2 = world("stock");
        String run2 = create(env2, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env2.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(env2, run2).run(false), GameJob.Outcome.WAITING, "failed-but-gone: dialog pending");
        env2.device.uninstall(); env2.port.writeOp(run2, "uninstall", 0, 1);
        BuildTestSupport.eq(new GameJob(env2, run2).run(false), GameJob.Outcome.DONE, "failed-but-gone: treated as removed");
        checkDoneA(env2, run2, "failed-but-gone");
    }

    /** Finding 4 race: cancel while the run executes is handed to the running job instead of deleting under it. */
    static void cancelWhileRunningIsBusy() throws Exception {
        GameFakes.Env env = world("stock");
        String runId = create(env, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env.port.promptInstall = true;
        String[] seen = {null};
        env.onSleep.add(() -> {
            if (seen[0] != null) return;
            try { GameJob.cancelIdle(env, runId); seen[0] = "allowed"; }
            catch (IOException e) { seen[0] = e.getMessage(); }
        });
        new GameJob(env, runId).run(false);
        BuildTestSupport.eq(seen[0], "game.busyJob", "cancel during a run: busy");
        BuildTestSupport.check(GameJob.isRunning(runId) == false, "the run slot is released after the run");
        env.port.confirm();
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.DONE, "cancel during a run: the job finishes");
    }

    /** Finding 3: "Stop setup, keep files" ends any job, keeps the set and the save copies, releases the lock. */
    static void stopKeepsFiles() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        env.port.installResults.add(1);
        env.port.installResults.add(1);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "stop: install failure after the uninstall");
        BuildTestSupport.eq(env.journal(runId).state(), "UNINSTALLED", "stop: past the uninstall");
        GameJob.stopKeepFiles(env, runId);
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.errorCode(), "FAILED/game.stopped", "stop: FAILED game.stopped");
        BuildTestSupport.check(env.setDir(runId).isDirectory() && new File(env.setDir(runId), "base.apk").isFile(), "stop: the set stays");
        BuildTestSupport.check(env.savesDir(runId).isDirectory(), "stop: the Hub save backup stays");
        BuildTestSupport.check(new File(env.root, "documents/rdr1-saves").isDirectory(), "stop: the Documents copy stays");
        BuildTestSupport.check(!new File(env.jobs, "active").exists(), "stop: lock released");
        String next = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.check(Journal.validRunId(next), "stop: a new job can start");

        // an unreadable journal: only the lock goes
        GameFakes.Env bad = world("stock");
        String broken = create(bad, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        Files.write(new File(bad.runDir(broken), Journal.FILE).toPath(), "{".getBytes());
        new File(bad.runDir(broken), Journal.FILE + ".bak").delete();
        GameJob.stopKeepFiles(bad, broken);
        BuildTestSupport.check(!new File(bad.jobs, "active").exists() && bad.runDir(broken).isDirectory(), "stop: unreadable journal releases the lock, keeps the folder");
    }

    /** Finding 3/5: a job idling in a journaled wait does not block a Hub self-update; one with an op out does. */
    static void selfUpdateIdle() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        BuildTestSupport.check(GameJob.idleForSelfUpdate(env.journal(runId)), "self-update: allowed while waiting for a game start");
        GameFakes.Env env2 = world("stock");
        String run2 = create(env2, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        env2.port.uninstallResults.add(-1);
        new GameJob(env2, run2).run(false);
        BuildTestSupport.check(!GameJob.idleForSelfUpdate(env2.journal(run2)), "self-update: refused while an uninstall dialog is pending");
    }


    // ===================================================================================== folder ownership (c1)

    /**
     * Quest 3S 2026-11-17: after the uninstall the Hub must not create files/ or files/rdrvr (they would stay uid 2000 and
     * the game could never write there). The job waits GAME_FIRST_START; nudges re-check; nothing is restored before.
     */
    static void firstStartWaitBeforeRestore() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "first start: waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "VERIFIED/GAME_FIRST_START/", "first start: VERIFIED waits GAME_FIRST_START, no error");
        BuildTestSupport.check(!env.device.filesDir().exists() && !env.device.rdrData.exists(), "first start: files/ and rdrvr not created by the Hub");
        BuildTestSupport.check(env.shell.commands.stream().noneMatch(c -> c.contains(ShellQuote.RDR_DATA + "/" + SaveBridge.IMPORT)), "first start: no restore command before the folder exists");
        checkNoGameFolderCreated(env, "first start");
        BuildTestSupport.check(log(env, runId).contains("waiting for the first game start"), "first start: logged");
        BuildTestSupport.check(GameJob.idleForSelfUpdate(j), "first start: a self-update may replace the Hub in this wait");
        BuildTestSupport.check(!GameJob.cancellable(j), "first start: no cancel after the uninstall");
        BuildTestSupport.check(env.savesDir(runId).isDirectory() && new File(env.root, "documents/rdr1-saves").isDirectory(), "first start: both save copies kept");
        // a nudge (service restart, package-op receiver) re-checks: still missing, still waiting, no error
        int before = env.shell.commands.size();
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "first start: a nudge keeps waiting");
        BuildTestSupport.check(env.shell.commands.size() > before && env.shell.commands.get(before).startsWith("stat -c '%n|%u' "), "first start: the nudge ran the owner check again");
        BuildTestSupport.eq(env.journal(runId).waiting(), Journal.W_GAME_FIRST_START, "first start: still GAME_FIRST_START");
        // a nudge without the shell (boot, lost wireless ADB) keeps the first-start wait and its text; Continue shows the
        // shell error; with the shell back, Continue goes back to the first-start wait
        env.shell.available = false;
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "first start: a nudge without the shell waits");
        j = env.journal(runId);
        BuildTestSupport.eq(j.waiting() + "/" + j.errorCode(), "GAME_FIRST_START/", "first start: a nudge without the shell keeps GAME_FIRST_START, no error");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "first start: Continue without the shell");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "VERIFIED/SHELL/game.shellUnavailable", "first start: Continue without the shell shows the shell error");
        env.shell.available = true;
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "first start: Continue with the shell back");
        j = env.journal(runId);
        BuildTestSupport.eq(j.waiting() + "/" + j.errorCode(), "GAME_FIRST_START/", "first start: shell back, GAME_FIRST_START again");
        checkNoGameFolderCreated(env, "first start without the shell");
        // files/ exists (made by the game) but rdrvr not yet: still the first-start wait
        GameFakes.Shell.mkdirsAs(env.device.owners, env.device.filesDir(), env.device.gameUid);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "first start: files/ without rdrvr still waits");
        BuildTestSupport.eq(env.journal(runId).waiting(), Journal.W_GAME_FIRST_START, "first start: files/ without rdrvr is GAME_FIRST_START");
        BuildTestSupport.check(!env.device.rdrData.exists(), "first start: rdrvr not created by the Hub");
        // the player starts the game once: rdrvr is the game's, the restore runs (mkdir only below rdrvr)
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "first start: a nudge after the start restores");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "SAVES_RESTORED/GAME_START_IMPORT", "first start: staged");
        BuildTestSupport.eq(env.device.owner(env.device.rdrData) + "/" + env.device.owner(env.device.filesDir()), env.device.gameUid + "/" + env.device.gameUid, "first start: files/ and rdrvr belong to the game");
        BuildTestSupport.eq(env.device.owner(new File(env.device.rdrData, SaveBridge.IMPORT)), GameFakes.Shell.SHELL_UID, "first start: save-import made by the shell inside the game's rdrvr");
        checkNoGameFolderCreated(env, "first start");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "first start: DONE after the import start");
        checkSavesRoundTrip(env, "first start");
        BuildTestSupport.eq(env.device.startFailures, 0, "first start: every game start worked");
    }

    /** A (c1) job after the reinstall: VERIFIED, waiting for the first game start, nothing started yet. */
    static String installedWaiting(GameFakes.Env env, String what) throws Exception {
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, what + ": installed");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.folderMissing(), "VERIFIED/GAME_FIRST_START/false", what + ": waits for the first start");
        return runId;
    }

    static long wakes(GameFakes.Env env) { return env.shell.commands.stream().filter(c -> c.startsWith("am broadcast ")).count(); }

    /** Continue without files/rdrvr: the Hub starts the game's process itself; the game creates the folder and one Continue ends in DONE. */
    static void continueStartsTheGame() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = installedWaiting(env, "window-less first start");
        env.shell.wake = () -> { try { env.device.startGame(env.now()); } catch (IOException e) { throw new java.io.UncheckedIOException(e); } };
        long before = wakes(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "window-less first start: a nudge only checks");
        BuildTestSupport.eq(wakes(env), before, "window-less first start: a nudge never starts the game");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "window-less first start: one Continue finishes " + log(env, runId));
        BuildTestSupport.eq(wakes(env), before + 2, "window-less first start: one start for the folder, one for the import");
        BuildTestSupport.eq(env.device.owner(env.device.rdrData) + "/" + env.device.owner(env.device.filesDir()), env.device.gameUid + "/" + env.device.gameUid, "window-less first start: the folders belong to the game");
        BuildTestSupport.eq(env.device.startFailures, 0, "window-less first start: every start worked");
        checkSavesRoundTrip(env, "window-less first start");
        checkNoGameFolderCreated(env, "window-less first start");
    }

    /**
     * The window-less start does not create the folder either: the job keeps waiting without an error, says so
     * (folderMissing) and keeps both copies. A running game is never started or stopped. After a real start Continue
     * finishes, also when the player made a new save meanwhile.
     */
    static void continueCannotFindTheFolder() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = installedWaiting(env, "no folder");
        env.shell.gameRunning = true;
        int from = env.shell.commands.size();
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "no folder: Continue while the game runs");
        BuildTestSupport.check(env.shell.commands.subList(from, env.shell.commands.size()).stream().noneMatch(c -> c.startsWith("am ")), "no folder: a running game is not touched");
        BuildTestSupport.check(env.journal(runId).folderMissing(), "no folder: said while the game runs");
        env.shell.gameRunning = false;
        long before = wakes(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "no folder: Continue");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode() + "/" + j.folderMissing(), "VERIFIED/GAME_FIRST_START//true", "no folder: waits and says so");
        BuildTestSupport.eq(wakes(env), before + 1, "no folder: one window-less start");
        BuildTestSupport.check(env.savesDir(runId).isDirectory() && new File(env.root, "documents/rdr1-saves").isDirectory(), "no folder: both save copies kept");
        checkNoGameFolderCreated(env, "no folder");
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "no folder: a nudge");
        BuildTestSupport.check(env.journal(runId).folderMissing(), "no folder: a nudge keeps the text");
        // the shell gets lost: its own error, not the folder text
        env.shell.available = false;
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "no folder: Continue without the shell");
        j = env.journal(runId);
        BuildTestSupport.eq(j.waiting() + "/" + j.errorCode() + "/" + j.folderMissing(), "SHELL/game.shellUnavailable/false", "no folder: the shell error is shown");
        env.shell.available = true;
        // the player starts a new game (a save in slot 0) before Continue: the old saves still come back
        play(env);
        env.device.putPrivateSave("files/RDR2SAVE0.SAV", "a new game".getBytes());
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "no folder: Continue after a real start");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.folderMissing(), "SAVES_RESTORED/GAME_START_IMPORT/false", "no folder: staged");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "no folder: DONE");
        checkSavesRoundTrip(env, "no folder, new save in between");
    }

    /**
     * files/rdrvr left by Hub 0.3.0 or adb (uid 2000): the game cannot start, the Hub deletes nothing and raises the
     * retryable game.dataFolderNotGame; the save copies stay. After the player removes files/ and starts the game, Retry
     * finishes the job.
     */
    static void foreignOwnedFolderIsRetryable() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "foreign folder: installed");
        env.device.shellMade(SaveBridge.IMPORT); // e.g. adb mkdir -p .../files/rdrvr/save-import
        play(env);
        BuildTestSupport.eq(env.device.startFailures, 1, "foreign folder: the game cannot start (EACCES in rdrvr)");
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "foreign folder: the nudge waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "VERIFIED/RETRY/game.dataFolderNotGame", "foreign folder: retryable error, state kept");
        BuildTestSupport.check(env.device.rdrData.isDirectory() && new File(env.device.rdrData, SaveBridge.IMPORT).isDirectory(), "foreign folder: nothing deleted");
        BuildTestSupport.check(new File(env.savesDir(runId), "hashes.txt").isFile() && new File(env.root, "documents/rdr1-saves").isDirectory(), "foreign folder: both save copies kept");
        BuildTestSupport.check(!new File(env.device.rdrData, SaveBridge.IMPORT + "/files__RDR2SAVE0.SAV").exists(), "foreign folder: nothing staged");
        int before = env.shell.commands.size();
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "foreign folder: an automatic resume keeps the error");
        BuildTestSupport.eq(env.shell.commands.size(), before, "foreign folder: no command without Retry");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "foreign folder: Retry without a fix");
        BuildTestSupport.eq(env.journal(runId).errorCode() + "/" + env.journal(runId).state(), "game.dataFolderNotGame/VERIFIED", "foreign folder: same error, never FAILED");
        // files/ made by the game, rdrvr by the shell: also foreign
        env.device.removeFilesFolder();
        GameFakes.Shell.mkdirsAs(env.device.owners, env.device.filesDir(), env.device.gameUid);
        GameFakes.Shell.mkdirsAs(env.device.owners, env.device.rdrData, GameFakes.Shell.SHELL_UID);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "foreign rdrvr: Retry");
        BuildTestSupport.eq(env.journal(runId).errorCode(), "game.dataFolderNotGame", "foreign rdrvr: dataFolderNotGame");
        // the fix the message describes: remove files/ (file manager or adb), start the game once, Retry
        env.device.removeFilesFolder();
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "foreign folder fixed: Retry restores");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "SAVES_RESTORED/GAME_START_IMPORT/", "foreign folder fixed: staged");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "foreign folder fixed: DONE");
        checkSavesRoundTrip(env, "foreign folder fixed");
    }

    static void refusals() throws Exception {
        GameFakes.Env env = world("stock");
        String k = create(env, Journal.FLOW_KEY_UPDATE, "");
        BuildTestSupport.eq(drive(env, k), GameJob.Outcome.FAILED, "key-update on stock");
        BuildTestSupport.eq(env.journal(k).errorCode(), "game.unsupportedInstall", "key-update on stock: unsupportedInstall");
        String typed = create(env, Journal.FLOW_FIRST_INSTALL, "reinstall");
        BuildTestSupport.eq(drive(env, typed), GameJob.Outcome.CANCELLED, "first install without the exact typed phrase");
        String m = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(env, m), GameJob.Outcome.FAILED, "migrate on stock");
        BuildTestSupport.eq(env.device.uninstalls, 0, "refusals: nothing removed");
        // flow (c1) from another Android user: the shell's /sdcard is user 0's storage, refused before any change
        GameFakes.Env secondUser = world("foreign");
        secondUser.device.gameUid = 10 * SaveBridge.PER_USER_RANGE + secondUser.device.gameUid;
        String su = create(secondUser, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(secondUser, su), GameJob.Outcome.FAILED, "migrate as another Android user");
        BuildTestSupport.eq(secondUser.journal(su).errorCode() + "/" + secondUser.device.uninstalls, "game.unsupportedInstall/0", "another Android user: unsupportedInstall, nothing removed");

        GameFakes.Env none = world("nothing");
        String n = create(none, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(none, n), GameJob.Outcome.FAILED, "not installed");

        GameFakes.Env small = world("stock");
        small.allocatable = GameJob.GIB;
        String s = create(small, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(small, s), GameJob.Outcome.FAILED, "preflight space");
        BuildTestSupport.eq(small.journal(s).errorCode(), "game.storage", "preflight space: game.storage");

        GameFakes.Env untrusted = world("stock");
        KeyPair other = GameFakes.authority();
        untrusted.servedPack = GameFakes.signedPack(fx, new File(work, "packs/other.vrmod"), other, 5);
        String u = create(untrusted, Journal.FLOW_FIRST_INSTALL, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(untrusted, u), GameJob.Outcome.FAILED, "untrusted pack");
        BuildTestSupport.eq(untrusted.journal(u).errorCode(), "game.untrustedPack", "untrusted pack: untrustedPack");
        BuildTestSupport.eq(untrusted.device.uninstalls, 0, "untrusted pack: nothing removed");
    }

    static void shellWaits() throws Exception {
        GameFakes.Env env = world("foreign");
        env.shellConfigured = false;
        String noShell = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(env, noShell), GameJob.Outcome.FAILED, "c1 without a shell or a saves folder");
        BuildTestSupport.eq(env.journal(noShell).errorCode(), "game.savesSourceMissing", "c1 without a shell or a saves folder: savesSourceMissing");

        GameFakes.Env w = world("foreign");
        w.shellConfigured = false;
        String waived = GameJob.newRunId(w.clock, new Random(7));
        GameJob.create(w, waived, Journal.FLOW_MIGRATE, RebuildFixture.PKG, GameJob.CONFIRM_REINSTALL, true, GameJob.WAIVER_NO_SAVES, 0);
        BuildTestSupport.eq(drive(w, waived), GameJob.Outcome.DONE, "c1 with the typed waiver, no shell");
        BuildTestSupport.check(w.device.privateSave("files/RDR2SAVE0.SAV") == null, "waiver: no saves carried over");
        BuildTestSupport.check(!historyStates(w.journal(waived)).contains("SAVES_RESTORED"), "waiver: no restore step");

        GameFakes.Env lost = world("foreign");
        String run = create(lost, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(new GameJob(lost, run).run(false), GameJob.Outcome.WAITING, "waits for the export");
        play(lost);
        lost.shell.available = false;
        BuildTestSupport.eq(new GameJob(lost, run).run(true), GameJob.Outcome.WAITING, "shell lost");
        Journal j = lost.journal(run);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "SET_BUILT/SHELL/game.shellUnavailable", "shell lost: SHELL wait");
        lost.shell.available = true;
        BuildTestSupport.eq(drive(lost, run), GameJob.Outcome.DONE, "shell back: a resume continues");
        checkSavesRoundTrip(lost, "shell back");
    }

    // ===================================================================================== saves without ADB (section 14)

    interface WorldMaker { GameFakes.Env make() throws Exception; }

    /** Kill at every fake call of a section-14 flow, then resume: DONE, no violation, saves imported byte-identically. */
    static void killAndResume(String what, WorldMaker maker, boolean folder) throws Exception {
        int kills = 0;
        Set<String> points = new TreeSet<>();
        for (int k = 1; k < 600; k++) {
            GameFakes.Env env = maker.make();
            String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
            env.killAt = k;
            String killedAt = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try { drive(env, runId); break; }
                catch (GameFakes.Killed killed) { killedAt = killed.getMessage(); }
            }
            if (killedAt == null) break;
            kills++; points.add(killedAt.replace("killed at ", ""));
            Journal j = env.journal(runId);
            BuildTestSupport.eq(j.state(), Journal.DONE, what + " kill " + k + " (" + killedAt + "): resumed to DONE " + j.error() + " " + log(env, runId));
            BuildTestSupport.check(env.violations.isEmpty(), what + " kill " + k + ": no guard violation " + env.violations);
            BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), SAVE0) && Arrays.equals(env.device.privateSave("files/RDR2SAVE1.SAV"), SAVE1), what + " kill " + k + ": saves imported");
            BuildTestSupport.check(!env.setDir(runId).exists() && !new File(env.jobs, "active").exists(), what + " kill " + k + ": cleaned up");
            if (folder) BuildTestSupport.check(env.shell.commands.isEmpty(), what + " kill " + k + ": no shell command");
            GameFakes.deleteTree(env.root);
        }
        BuildTestSupport.check(kills >= 20, what + ": killed at " + kills + " points " + points);
        if (folder) BuildTestSupport.check(points.contains("picker") && points.contains("docs"), what + ": kills hit the picker and the Documents copy " + points);
    }

    /** The base APK's save imports: name → bytes (empty when it has none). */
    static Map<String, byte[]> baseImports(File base) throws IOException {
        Map<String, byte[]> out = new TreeMap<>();
        try (ApkRewriter.Zip z = ApkRewriter.Zip.open(base)) {
            for (ApkRewriter.Zip.Entry e : z.entries) if (RecipePack.hubReserved(e.name)) out.put(e.name.substring(RecipePack.HUB_RESERVED.length()), z.readSmall(e, 64 << 20));
        }
        return out;
    }

    /** Kills the job inside guard 1 (its space check) while the journal is in SAVES_PACKED: nothing was uninstalled yet. */
    static void runToPacked(GameFakes.Env env, String runId, String what) throws Exception {
        env.killInState = "SAVES_PACKED";
        try { drive(env, runId); throw new AssertionError(what + ": expected a kill in SAVES_PACKED"); } catch (GameFakes.Killed expected) { }
        BuildTestSupport.eq(env.journal(runId).state() + "/" + env.device.uninstalls, "SAVES_PACKED/0", what + ": stopped in SAVES_PACKED before the uninstall");
    }

    /** (2) An older payload (no apk-save-import-1): SAVES_PACKED is a no-op and the two-start shell flow is unchanged. */
    static void oldPayloadNoPack() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        runToPacked(env, runId, "old payload");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(Journal.str(j.saves(), "source") + "|" + j.payloadSaveImport() + "|" + Journal.str(j.saves(), "packed"), "shell|false|", "old payload: shell source, no saveImport, nothing packed");
        BuildTestSupport.check(baseImports(new File(env.setDir(runId), "base.apk")).isEmpty(), "old payload: the base carries no saves");
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "old payload: DONE");
        checkSavesRoundTrip(env, "old payload");
        BuildTestSupport.check(!new File(env.device.rdrData, "apk-import").exists(), "old payload: no APK import");
    }

    /** (1) Shell + a payload with apk-save-import-1: the base carries the saves; one game start after the reinstall finishes. */
    static void packedShell() throws Exception {
        GameFakes.Env env = worldF("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        runToPacked(env, runId, "packed shell");
        Journal j = env.journal(runId);
        String packed = Journal.str(j.saves(), "packed");
        BuildTestSupport.check(j.payloadSaveImport() && GameContent.sha256(new byte[0]).length() == packed.length(), "packed shell: saveImport recorded, import.txt sha recorded");
        File base = new File(env.setDir(runId), "base.apk");
        Map<String, byte[]> imports = baseImports(base);
        BuildTestSupport.eq(imports.keySet(), new TreeSet<>(Arrays.asList("files__RDR2SAVE0.SAV", "files__RDR2SAVE1.SAV", "import.txt")), "packed shell: the base carries import.txt and both saves");
        BuildTestSupport.check(Arrays.equals(imports.get("files__RDR2SAVE0.SAV"), SAVE0) && GameContent.sha256(imports.get("import.txt")).equals(packed), "packed shell: save bytes and import.txt sha");
        BuildTestSupport.eq(new String(imports.get("import.txt")), new String(PickedSaves.importTxt(runId, Arrays.asList(
                new SaveBridge.FileInfo("save-export/files__RDR2SAVE0.SAV", SAVE0.length, 0, BuildTestSupport.sha(SAVE0)),
                new SaveBridge.FileInfo("save-export/files__RDR2SAVE1.SAV", SAVE1.length, 0, BuildTestSupport.sha(SAVE1))))), "packed shell: canonical import.txt");
        for (Map<String, Object> apk : j.setApks()) if ("base".equals(Journal.str(apk, "split")))
            BuildTestSupport.eq(Journal.str(apk, "sha256"), BuildTestSupport.sha(Files.readAllBytes(base.toPath())), "packed shell: the set entry names the packed base");
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "packed shell: installed");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "VERIFIED/GAME_FIRST_START", "packed shell: the shell restore still waits for the first start");
        BuildTestSupport.check(Journal.num(j.saves(), "installedAt") > 0, "packed shell: installedAt recorded");
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "packed shell: DONE after ONE game start " + log(env, runId));
        checkSavesRoundTrip(env, "packed shell");
        File[] staged = new File(env.device.rdrData, SaveBridge.IMPORT).listFiles();
        BuildTestSupport.check(staged == null || Arrays.stream(staged).noneMatch(f -> f.getName().endsWith(".SAV")), "packed shell: no save staged by the shell");
        BuildTestSupport.check(new String(Files.readAllBytes(new File(env.device.rdrData, "apk-import/applied").toPath())).startsWith(runId + "\t" + packed + "\timported"), "packed shell: the mod reports the APK import");
        BuildTestSupport.eq(historyStates(env.journal(runId)), Journal.STATES_C1, "packed shell: linear state order");
        BuildTestSupport.eq(env.device.installs + "/" + env.device.uninstalls, "1/1", "packed shell: one uninstall, one install");
        checkNoGameFolderCreated(env, "packed shell");
    }

    /** (1) Guard 1 refuses a base without the recorded import.txt; guard 2 in SAVES_PACKED re-packs the newer saves. */
    static void packedShellGuards() throws Exception {
        // the journal's packed sha does not match the base: FAILED before any change
        GameFakes.Env env = worldF("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        runToPacked(env, runId, "guard 1 sha");
        Journal j = env.journal(runId);
        j.setSaves("packed", BuildTestSupport.sha("other".getBytes())); j.save(env.now());
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.FAILED, "guard 1: another import.txt sha");
        BuildTestSupport.eq(env.journal(runId).errorCode() + "/" + env.device.uninstalls, "game.contentMismatch/0", "guard 1: contentMismatch, nothing removed");
        BuildTestSupport.eq(env.device.signers, Collections.singletonList(GameFakes.FOREIGN_SIGNER), "guard 1: the old game is untouched");
        // the payload says saveImport but the base carries no import.txt
        GameFakes.Env env2 = world("foreign");
        String run2 = create(env2, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        runToPacked(env2, run2, "guard 1 no import");
        Journal j2 = env2.journal(run2);
        j2.payload().put("saveImport", true); j2.setSaves("packed", BuildTestSupport.sha("x".getBytes())); j2.save(env2.now());
        BuildTestSupport.eq(drive(env2, run2), GameJob.Outcome.FAILED, "guard 1: no import.txt in the base");
        BuildTestSupport.eq(env2.journal(run2).errorCode() + "/" + env2.device.uninstalls, "game.contentMismatch/0", "guard 1: no import.txt → contentMismatch, nothing removed");

        // guard 2: the game was started (and saved) after the pack; the job backs up and packs again
        GameFakes.Env env3 = worldF("foreign");
        String run3 = create(env3, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        byte[] newer = BuildTestSupport.random(98, 3200);
        boolean[] played = {false};
        env3.shell.beforeCommand = command -> {
            if (!played[0] && command.startsWith("sha256sum '" + ShellQuote.RDR_DATA) && "SAVES_PACKED".equals(env3.diskState(run3))) {
                played[0] = true;
                try { env3.device.putPrivateSave("files/RDR2SAVE0.SAV", newer); play(env3); } catch (IOException e) { throw new UncheckedIOException(e); }
            }
        };
        env3.port.uninstallResults.add(-1); // pause at the uninstall dialog to look at the set
        BuildTestSupport.eq(drive(env3, run3), GameJob.Outcome.WAITING, "guard 2: paused at the uninstall dialog");
        BuildTestSupport.check(played[0], "guard 2: the game was started after the pack");
        List<String> h = historyStates(env3.journal(run3));
        int first = h.indexOf("SAVES_PACKED");
        BuildTestSupport.check(first >= 0 && h.subList(first, h.size()).contains("SAVES_EXPORTED") && h.lastIndexOf("SAVES_PACKED") > first, "guard 2: back to SAVES_EXPORTED, packed again: " + h);
        BuildTestSupport.check(Arrays.equals(baseImports(new File(env3.setDir(run3), "base.apk")).get("files__RDR2SAVE0.SAV"), newer), "guard 2: the base now carries the newer save");
        env3.port.confirm();
        env3.device.uninstall(); env3.port.writeOp(run3, "uninstall", 0, 0);
        BuildTestSupport.eq(drive(env3, run3), GameJob.Outcome.DONE, "guard 2: DONE");
        BuildTestSupport.check(Arrays.equals(env3.device.privateSave("files/RDR2SAVE0.SAV"), newer), "guard 2: the newer save reached the new install");
    }

    /** A journal of an older Hub in SAVES_BACKED_UP (no SAVES_PACKED state yet) resumes into the pack step. */
    static void olderHubJournalPacks() throws Exception {
        GameFakes.Env env = world("foreign");
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        runToPacked(env, runId, "older journal");
        Journal j = env.journal(runId);
        j.setState("SAVES_BACKED_UP", env.now()); j.payload().remove("saveImport"); j.saves().remove("source"); j.saves().remove("packed"); j.save(env.now());
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "older journal: DONE");
        List<String> h = historyStates(env.journal(runId));
        BuildTestSupport.check(h.lastIndexOf("SAVES_PACKED") > h.lastIndexOf("SAVES_BACKED_UP"), "older journal: SAVES_BACKED_UP → SAVES_PACKED " + h);
        checkSavesRoundTrip(env, "older journal");
    }

    static void checkFolderDone(GameFakes.Env env, String runId, String what) throws Exception {
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state(), Journal.DONE, what + ": DONE " + j.error() + " " + log(env, runId));
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), SAVE0) && Arrays.equals(env.device.privateSave("files/RDR2SAVE1.SAV"), SAVE1), what + ": saves imported byte-identically");
        String docs = Journal.str(j.saves(), "docsDir");
        BuildTestSupport.check(!docs.isEmpty() && Arrays.equals(Files.readAllBytes(new File(env.hubDocs(), docs + "/save-export/files__RDR2SAVE0.SAV").toPath()), SAVE0), what + ": the Hub's Documents copy is kept");
        BuildTestSupport.check(!env.savesDir(runId).exists() && !env.setDir(runId).exists() && !new File(env.jobs, "active").exists(), what + ": backup, set and lock removed");
        BuildTestSupport.eq(env.folderReleases, 1, what + ": the folder permission released at DONE");
        BuildTestSupport.check(env.shell.commands.isEmpty(), what + ": no shell command at all");
        BuildTestSupport.check(env.violations.isEmpty(), what + ": no violations " + env.violations);
    }

    /** (3) No shell, the player chose Documents/RDR1VR/saves: backup, Documents copy, pack, reinstall, import confirmed by the list. */
    static void folderFlow() throws Exception {
        GameFakes.Env env = worldF("foreign");
        env.shellConfigured = false;
        env.folderChosen = true;
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "folder: waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.savesSource(), "SET_BUILT/GAME_START_EXPORT/folder", "folder: the Documents list is older than the job: wait for a game start");
        BuildTestSupport.check(log(env, runId).contains("older than the job"), "folder: logged");
        // the permission is lost before the start: SAVES_FOLDER, which a self-update may interrupt
        env.folderChosen = false;
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder: no folder");
        BuildTestSupport.eq(env.journal(runId).state() + "/" + env.journal(runId).waiting(), "SET_BUILT/SAVES_FOLDER", "folder: waits SAVES_FOLDER");
        BuildTestSupport.check(GameJob.idleForSelfUpdate(env.journal(runId)), "folder: SAVES_FOLDER is an idle wait");
        env.folderChosen = true;
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder: after the start");
        j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting(), "SAVES_RESTORED/GAME_START_IMPORT", "folder: installed, waits for the import start " + j.error() + " " + log(env, runId));
        BuildTestSupport.check(Journal.num(j.saves(), "folderWritten") * 1000 > j.exportAfter(), "folder: folderWritten recorded");
        BuildTestSupport.eq(j.saveFiles().size(), 2, "folder: two saves backed up (no configs in the folder)");
        BuildTestSupport.eq(baseImports(env.device.apks.get("base")).keySet().size(), 3, "folder: the installed base carries import.txt and both saves");
        BuildTestSupport.check(env.device.privateSave("files/RDR2SAVE0.SAV") == null, "folder: nothing imported before the first start");
        // a nudge without a start keeps waiting (the newest list is the old install's)
        BuildTestSupport.eq(new GameJob(env, runId).run(false), GameJob.Outcome.WAITING, "folder: a nudge before the start");
        play(env);
        BuildTestSupport.check(new File(env.device.docsRoot, "set-2/" + PickedSaves.LIST).isFile(), "folder: the reinstalled game wrote set-2 (the old install's files are not its own)");
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.DONE, "folder: DONE after the first start");
        checkFolderDone(env, runId, "folder");
        BuildTestSupport.eq(historyStates(env.journal(runId)), Arrays.asList("CREATED", "PREFLIGHT_OK", "KEY_READY", "PAYLOAD_OK", "SET_BUILT", "SAVES_EXPORTED",
                "SAVES_BACKED_UP", "SAVES_PACKED", "UNINSTALLED", "INSTALLED", "VERIFIED", "SAVES_RESTORED", "DONE"), "folder: linear state order");
        BuildTestSupport.check(log(env, runId).contains("import confirmed by the Documents save list"), "folder: confirmed by the list");
    }

    /** (3) Preflight sources, a changed file in the folder, and an older payload without the APK import. */
    static void folderRefusals() throws Exception {
        // preflight: no shell, folder chosen → folder source (no uid check: SAF works per user)
        GameFakes.Env env = worldF("foreign");
        env.shellConfigured = false; env.folderChosen = true;
        env.device.gameUid = 10 * SaveBridge.PER_USER_RANGE + env.device.gameUid;
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        BuildTestSupport.eq(env.journal(runId).savesSource() + "/" + env.journal(runId).state(), "folder/SET_BUILT", "preflight: folder source on another Android user");
        // a save that does not match the list (same size): savesFolderInvalid, retryable, nothing removed
        play(env);
        File doc0 = new File(env.device.docsRoot, "files__RDR2SAVE0.SAV");
        byte[] bytes = Files.readAllBytes(doc0.toPath()); bytes[5] ^= 1; Files.write(doc0.toPath(), bytes);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder invalid: waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "SET_BUILT/RETRY/game.savesFolderInvalid", "folder invalid: retryable error in SET_BUILT");
        BuildTestSupport.eq(env.device.uninstalls, 0, "folder invalid: nothing removed");
        play(env); // the next start rewrites the folder
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder invalid: Retry after a new start");
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "folder invalid: Retry after a new start finishes");
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), SAVE0), "folder invalid: the good save arrived");

        // an older payload cannot import from its APK: without a shell the job waits for one
        GameFakes.Env old = world("foreign");
        old.shellConfigured = false; old.folderChosen = true;
        String run2 = create(old, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(new GameJob(old, run2).run(false), GameJob.Outcome.WAITING, "old payload, folder: waits");
        Journal j2 = old.journal(run2);
        BuildTestSupport.eq(j2.state() + "/" + j2.waiting() + "/" + j2.errorCode(), "SET_BUILT/SHELL/game.savesNeedShell", "old payload, folder: savesNeedShell, waits SHELL");
        BuildTestSupport.eq(old.device.uninstalls, 0, "old payload, folder: nothing removed");
        // the shell comes back: the job switches to the shell source and finishes the old way
        old.shellConfigured = true;
        BuildTestSupport.eq(drive(old, run2), GameJob.Outcome.DONE, "old payload: the shell finishes it");
        BuildTestSupport.eq(old.journal(run2).savesSource(), "shell", "old payload: source switched to shell");
        checkSavesRoundTrip(old, "old payload, shell later");

        // neither a shell nor a folder at preflight
        GameFakes.Env none = worldF("foreign");
        none.shellConfigured = false;
        String run3 = create(none, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        BuildTestSupport.eq(drive(none, run3), GameJob.Outcome.FAILED, "no source");
        BuildTestSupport.eq(none.journal(run3).errorCode(), "game.savesSourceMissing", "no source: savesSourceMissing");

        // folder source on another Android user, then a shell is paired: the shell (user 0's storage) is never used for the saves
        GameFakes.Env other = worldF("foreign");
        other.shellConfigured = false; other.folderChosen = true;
        other.device.gameUid = 10 * SaveBridge.PER_USER_RANGE + other.device.gameUid;
        String run4 = create(other, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(other, run4).run(false);
        other.shellConfigured = true;
        other.folderChosen = false;
        BuildTestSupport.eq(new GameJob(other, run4).run(true), GameJob.Outcome.WAITING, "other user, shell, no folder: waits");
        Journal j4 = other.journal(run4);
        BuildTestSupport.eq(j4.state() + "/" + j4.waiting() + "/" + j4.savesSource(), "SET_BUILT/SAVES_FOLDER/folder", "other user, shell, no folder: the shell is not used");
        other.folderChosen = true;
        play(other);
        BuildTestSupport.eq(new GameJob(other, run4).run(true), GameJob.Outcome.WAITING, "other user, shell and folder: proceeds");
        BuildTestSupport.eq(other.journal(run4).savesSource(), "folder", "other user: the folder source is kept");
        BuildTestSupport.check(log(other, run4).contains("not used for the saves"), "other user: logged");
    }

    /** (3) Guard 2 for the folder: a newer list re-copies and packs again; a lost permission waits SAVES_FOLDER before the uninstall. */
    static void folderGuard2() throws Exception {
        GameFakes.Env env = worldF("foreign");
        env.shellConfigured = false; env.folderChosen = true;
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        env.killInState = "SAVES_PACKED";
        try { new GameJob(env, runId).run(true); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        long firstWritten = Journal.num(env.journal(runId).saves(), "folderWritten");
        // the permission is gone: fail closed before the uninstall
        env.folderChosen = false;
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder guard 2: no folder");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + env.device.uninstalls, "SAVES_PACKED/SAVES_FOLDER/0", "folder guard 2: SAVES_FOLDER before the uninstall");
        env.folderChosen = true;
        // the player played again and saved: a newer list
        byte[] newer = BuildTestSupport.random(97, 2800);
        env.device.putPrivateSave("files/RDR2SAVE1.SAV", newer);
        play(env);
        env.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "folder guard 2: paused at the uninstall dialog");
        j = env.journal(runId);
        List<String> h = historyStates(j);
        BuildTestSupport.check(h.lastIndexOf("SAVES_EXPORTED") > h.indexOf("SAVES_PACKED") && Journal.num(j.saves(), "folderWritten") > firstWritten, "folder guard 2: re-copied and packed again " + h);
        BuildTestSupport.check(Arrays.equals(baseImports(new File(env.setDir(runId), "base.apk")).get("files__RDR2SAVE1.SAV"), newer), "folder guard 2: the base carries the newer save");
        env.port.confirm();
        env.device.uninstall(); env.port.writeOp(runId, "uninstall", 0, 0);
        BuildTestSupport.eq(drive(env, runId), GameJob.Outcome.DONE, "folder guard 2: DONE");
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE1.SAV"), newer), "folder guard 2: the newer save reached the new install");
        // the Hub's own copy was removed while waiting: guard 2 backs up again (a new Documents folder)
        GameFakes.Env env2 = worldF("foreign");
        env2.shellConfigured = false; env2.folderChosen = true;
        String run2 = create(env2, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env2, run2).run(false);
        play(env2);
        env2.killInState = "SAVES_PACKED";
        try { new GameJob(env2, run2).run(true); throw new AssertionError("expected a kill"); } catch (GameFakes.Killed expected) { }
        GameFakes.deleteTree(env2.hubDocs());
        BuildTestSupport.eq(drive(env2, run2), GameJob.Outcome.DONE, "copy gone (folder): DONE");
        List<String> h2 = historyStates(env2.journal(run2));
        BuildTestSupport.check(h2.lastIndexOf("SAVES_BACKED_UP") > h2.indexOf("SAVES_PACKED"), "copy gone (folder): backed up again " + h2);
        checkFolderDone(env2, run2, "copy gone (folder)");
    }

    /** (3) The new install already had saves at its first start: the mod skips the APK import and the job reports it. */
    static void folderImportSkipped() throws Exception {
        GameFakes.Env env = worldF("foreign");
        env.shellConfigured = false; env.folderChosen = true;
        String runId = create(env, Journal.FLOW_MIGRATE, GameJob.CONFIRM_REINSTALL);
        new GameJob(env, runId).run(false);
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "skipped: installed");
        byte[] other = BuildTestSupport.random(96, 1000);
        env.device.putPrivateSave("files/RDR2SAVE0.SAV", other); // e.g. a cloud restore before the first start
        play(env);
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "skipped: waits");
        Journal j = env.journal(runId);
        BuildTestSupport.eq(j.state() + "/" + j.waiting() + "/" + j.errorCode(), "SAVES_RESTORED/RETRY/game.importNotConfirmed", "skipped: importNotConfirmed after the uninstall");
        BuildTestSupport.check(Arrays.equals(env.device.privateSave("files/RDR2SAVE0.SAV"), other), "skipped: the existing save is untouched");
        BuildTestSupport.check(env.savesDir(runId).isDirectory() && new File(env.hubDocs(), Journal.str(j.saves(), "docsDir")).isDirectory(), "skipped: both save copies kept");
        // the permission lost after the install: the check waits for the folder again
        env.folderChosen = false;
        BuildTestSupport.eq(new GameJob(env, runId).run(true), GameJob.Outcome.WAITING, "skipped: no folder");
        BuildTestSupport.eq(env.journal(runId).waiting(), Journal.W_SAVES_FOLDER, "after the install: a lost folder waits SAVES_FOLDER");
    }

    /** (4) The typed waiver: SAVES_PACKED is a no-op, the base carries no saves. */
    static void waivedNoPack() throws Exception {
        GameFakes.Env w = worldF("foreign");
        w.shellConfigured = false;
        String waived = GameJob.newRunId(w.clock, new Random(11));
        GameJob.create(w, waived, Journal.FLOW_MIGRATE, RebuildFixture.PKG, GameJob.CONFIRM_REINSTALL, true, GameJob.WAIVER_NO_SAVES, 0);
        w.port.uninstallResults.add(-1);
        BuildTestSupport.eq(new GameJob(w, waived).run(false), GameJob.Outcome.WAITING, "waiver: paused at the uninstall dialog");
        BuildTestSupport.check(baseImports(new File(w.setDir(waived), "base.apk")).isEmpty() && Journal.str(w.journal(waived).saves(), "packed").isEmpty(), "waiver: nothing packed");
        w.port.confirm();
        w.device.uninstall(); w.port.writeOp(waived, "uninstall", 0, 0);
        BuildTestSupport.eq(drive(w, waived), GameJob.Outcome.DONE, "waiver: DONE");
        BuildTestSupport.check(historyStates(w.journal(waived)).contains("SAVES_PACKED") && w.device.privateSave("files/RDR2SAVE0.SAV") == null, "waiver: SAVES_PACKED passed, no saves carried over");
    }
}
