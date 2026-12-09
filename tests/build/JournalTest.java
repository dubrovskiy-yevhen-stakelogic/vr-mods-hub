import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import org.vrmods.hub.build.*;

/** Journal: canonical atomic writes with .bak, a seeded CREATED journal, history cap, state rules. */
public final class JournalTest {
    public static void main(String[] args) throws Exception {
        File work = BuildTestSupport.fresh(new File(args.length > 0 ? args[0] : "work"), "build-tests-journal");
        String runId = "20261117-012236-0a1b2c3d";
        File dir = new File(work, runId);

        Journal j = Journal.create(dir, runId, Journal.FLOW_MIGRATE, "com.rockstargames.rdr", 1000);
        j.save(1001);
        File file = new File(dir, Journal.FILE);
        byte[] first = Files.readAllBytes(file.toPath());
        Json.parseCanonical(first);
        BuildTestSupport.check(true, "written canonically");
        BuildTestSupport.check(!new File(dir, Journal.FILE + ".tmp").exists(), "no tmp left");
        Journal r = Journal.load(dir);
        BuildTestSupport.eq(r.state() + "|" + r.flow() + "|" + r.runId() + "|" + r.waiting(), "CREATED|migrate|" + runId + "|", "round trip");
        BuildTestSupport.eq(r.states(), Journal.STATES_C1, "c1 state list");

        r.setState("PREFLIGHT_OK", 2000); r.setWaiting(Journal.W_SHELL); r.setError("game.shellUnavailable", "IOExceptioné");
        r.setOp("uninstall", 0, Journal.OP_REQUESTED, 2001);
        r.save(2002);
        BuildTestSupport.check(new File(dir, Journal.FILE + ".bak").isFile(), ".bak kept");
        BuildTestSupport.check(Arrays.equals(Files.readAllBytes(new File(dir, Journal.FILE + ".bak").toPath()), first), ".bak holds the previous version");
        Journal r2 = Journal.load(dir);
        BuildTestSupport.eq(r2.errorCode(), "game.shellUnavailable", "error code");
        BuildTestSupport.eq(Journal.str(r2.error(), "detail"), "IOException?", "detail reduced to ASCII");
        BuildTestSupport.eq(Journal.str(r2.error(), "state"), "PREFLIGHT_OK", "error state");
        BuildTestSupport.eq(Journal.num(r2.op(), "status"), Journal.OP_REQUESTED, "op status");

        // a torn journal.json falls back to .bak
        Files.write(file.toPath(), "{\"formatVersion\":1,".getBytes(StandardCharsets.US_ASCII));
        BuildTestSupport.eq(Journal.load(dir).state(), "CREATED", "torn journal → .bak");

        // a seed as the device tests write it (empty objects, no confirmTyped)
        String seed = "{\"attempt\":0,\"createdAt\":5,\"error\":{},\"flow\":\"first-install\",\"formatVersion\":1,\"history\":[{\"state\":\"CREATED\",\"ts\":5}],"
                + "\"installedClass\":\"STOCK\",\"installedSignerSha256\":\"\",\"keySha256\":\"\",\"modId\":\"rdr1\",\"op\":{},\"packageName\":\"com.rockstargames.rdr\","
                + "\"payload\":{},\"runId\":\"" + runId + "\",\"saves\":{\"exportAfter\":0,\"files\":[],\"waived\":false,\"waiverTyped\":\"\"},\"set\":{\"apks\":[]},"
                + "\"state\":\"CREATED\",\"updatedAt\":5,\"waiting\":\"\"}\n";
        Files.write(file.toPath(), seed.getBytes(StandardCharsets.US_ASCII));
        Journal s = Journal.load(dir);
        BuildTestSupport.eq(s.flow() + "|" + s.confirmTyped() + "|" + s.setApks().size(), "first-install||0", "seeded journal loads");
        BuildTestSupport.check(!s.pastUninstall(), "CREATED is before UNINSTALLED");
        s.setState("UNINSTALLED", 6);
        BuildTestSupport.check(s.pastUninstall() && s.reached("SET_BUILT") && !s.reached("INSTALLED"), "UNINSTALLED order");
        for (int i = 0; i < 100; i++) s.setState("INSTALLED", 10 + i);
        BuildTestSupport.eq(s.history().size(), Journal.MAX_HISTORY, "history capped at 64");
        try { s.setState("SAVES_EXPORTED", 1); throw new AssertionError("flow a has no SAVES_EXPORTED"); } catch (IllegalArgumentException expected) { BuildTestSupport.check(true, "state outside the flow rejected"); }
        try { s.setWaiting("LATER"); throw new AssertionError("unknown waiting accepted"); } catch (IllegalArgumentException expected) { BuildTestSupport.check(true, "unknown waiting rejected"); }
        Journal kb = Journal.create(dir, runId, Journal.FLOW_KEY_UPDATE, "com.rockstargames.rdr", 1);
        kb.setState("INSTALLED", 2);
        BuildTestSupport.check(!kb.pastUninstall(), "flow b never passes an uninstall");

        // section 14: SAVES_PACKED between the backup and the uninstall, the SAVES_FOLDER wait, the new optional fields
        BuildTestSupport.eq(Journal.STATES_C1.subList(Journal.STATES_C1.indexOf("SAVES_BACKED_UP"), Journal.STATES_C1.indexOf("UNINSTALLED") + 1),
                Arrays.asList("SAVES_BACKED_UP", "SAVES_PACKED", "UNINSTALLED"), "c1: SAVES_PACKED after SAVES_BACKED_UP");
        Journal c1 = Journal.create(dir, runId, Journal.FLOW_MIGRATE, "com.rockstargames.rdr", 1);
        c1.setState("SAVES_PACKED", 2);
        BuildTestSupport.check(!c1.pastUninstall(), "SAVES_PACKED is before UNINSTALLED");
        c1.setWaiting(Journal.W_SAVES_FOLDER);
        BuildTestSupport.eq(c1.savesSource() + "|" + c1.folderSource() + "|" + c1.payloadSaveImport(), "|false|false", "no source and no saveImport by default");
        c1.setSaves("source", Journal.SOURCE_FOLDER); c1.payload().put("saveImport", true);
        c1.save(3);
        Journal c1r = Journal.load(dir);
        BuildTestSupport.eq(c1r.waiting() + "|" + c1r.folderSource() + "|" + c1r.payloadSaveImport(), "SAVES_FOLDER|true|true", "SAVES_FOLDER wait and folder source round trip");
        // a journal of an older Hub (no SAVES_PACKED yet, no source) loads in SAVES_BACKED_UP; GameJob packs next
        String old = "{\"attempt\":0,\"createdAt\":5,\"error\":{},\"flow\":\"migrate\",\"formatVersion\":1,\"history\":[{\"state\":\"SAVES_BACKED_UP\",\"ts\":5}],"
                + "\"installedClass\":\"FOREIGN_MOD\",\"installedSignerSha256\":\"\",\"keySha256\":\"\",\"modId\":\"rdr1\",\"op\":{},\"packageName\":\"com.rockstargames.rdr\","
                + "\"payload\":{\"version\":\"0.3.0\"},\"runId\":\"" + runId + "\",\"saves\":{\"docsDir\":\"20261117-012300\",\"exportAfter\":0,\"files\":[],\"waived\":false,\"waiverTyped\":\"\"},\"set\":{\"apks\":[]},"
                + "\"state\":\"SAVES_BACKED_UP\",\"updatedAt\":5,\"waiting\":\"\"}\n";
        Files.write(file.toPath(), old.getBytes(StandardCharsets.US_ASCII));
        Journal oldJ = Journal.load(dir);
        BuildTestSupport.eq(oldJ.state() + "|" + oldJ.savesSource() + "|" + oldJ.payloadSaveImport() + "|" + oldJ.index("SAVES_PACKED"), "SAVES_BACKED_UP||false|" + (oldJ.index("SAVES_BACKED_UP") + 1), "an older Hub's journal loads; SAVES_PACKED is its next state");

        // a journal of another run in this folder is refused
        File other = new File(work, "20261117-012236-ffffffff");
        other.mkdirs();
        Files.copy(new File(dir, Journal.FILE + ".bak").toPath(), new File(other, Journal.FILE).toPath());
        try { Journal.load(other); throw new AssertionError("foreign runId accepted"); } catch (IOException expected) { BuildTestSupport.check(true, "runId must match the folder"); }
        BuildTestSupport.check(Journal.validRunId(runId) && !Journal.validRunId("20261117-012236-0A1B2C3D") && !Journal.validRunId("../x"), "runId format");
        try { Journal.create(dir, "bad", Journal.FLOW_MIGRATE, "p", 1); throw new AssertionError(); } catch (IllegalArgumentException expected) { BuildTestSupport.check(true, "bad runId rejected"); }
        System.out.println("PASS " + BuildTestSupport.passed + " Journal checks");
    }
}
