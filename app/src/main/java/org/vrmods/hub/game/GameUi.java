package org.vrmods.hub.game;

import android.app.Activity;
import android.content.Intent;
import org.vrmods.hub.build.Journal;
import org.vrmods.hub.core.HubEngine;
import org.vrmods.hub.personal.PersonalUpdateUi;
import java.util.function.Consumer;

/**
 * Bridge actions of the RDR1 card. Arguments are a flow name plus the typed phrase ({@code game.start}), or a runId;
 * nothing else from the WebView reaches the job.
 */
public final class GameUi {
    private final Activity activity;
    private final PersonalUpdateUi personalUi;
    private final Consumer<String> message;

    public GameUi(Activity activity, PersonalUpdateUi personalUi, Consumer<String> message) {
        this.activity = activity; this.personalUi = personalUi; this.message = message;
    }

    public boolean handle(String action, String argument) {
        if (!action.startsWith("game.")) return false;
        GameJobs jobs = GameJobs.get(activity);
        switch (action) {
            case "game.start": {
                int bar = argument.indexOf('|');
                String flow = bar < 0 ? argument : argument.substring(0, bar), typed = bar < 0 ? "" : argument.substring(bar + 1);
                if (!flow.matches("first-install|key-update|migrate|migrate-nosaves") || typed.length() > 32) { message.accept("native.unknownAction"); return true; }
                jobs.start(flow, typed.trim(), message);
                return true;
            }
            case "game.importKey": personalUi.handle("personal.key", GameEnv.MOD_ID); return true;
            case "game.retry":
            case "game.continue": if (Journal.validRunId(argument)) jobs.resume(argument, true); return true;
            case "game.cancel": jobs.cancel(argument, message); return true;
            case "game.stop": {
                int bar = argument.indexOf('|');
                String run = bar < 0 ? argument : argument.substring(0, bar), typed = bar < 0 ? "" : argument.substring(bar + 1);
                if (!Journal.validRunId(run) || typed.length() > 32) { message.accept("native.unknownAction"); return true; }
                jobs.stop(run, typed.trim(), message);
                return true;
            }
            case "game.confirm":
                if (!Journal.validRunId(argument) || !HubEngine.get(activity).confirmGameOp(argument, activity)) message.accept("core.error.confirmationClosed");
                return true;
            case "game.refresh": jobs.refreshProbe(); return true;
            case "game.pickSaves": SavesFolder.launch(activity, message); return true; // no argument from JS
            default: message.accept("native.unknownAction"); return true;
        }
    }

    /** Activity results of the saves folder picker ({@link SavesFolder#REQUEST}). */
    public void result(int request, int result, Intent data) {
        if (request != SavesFolder.REQUEST || result != Activity.RESULT_OK || data == null) return;
        SavesFolder.onResult(activity, data, message);
    }
}
