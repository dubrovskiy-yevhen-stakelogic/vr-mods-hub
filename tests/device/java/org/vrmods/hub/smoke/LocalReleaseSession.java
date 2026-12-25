package org.vrmods.hub.smoke;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Intent;
import android.os.Bundle;
import java.io.InputStream;

/**
 * Opens the real Hub with GitHub replaced by tests/fake-github.mjs, so an unpublished release can be downloaded,
 * verified and installed by hand through the normal screens. It presses nothing itself.
 *
 *   am instrument -w -e port 18443 -e minutes 30 org.vrmods.hub.smoke/.LocalReleaseSession
 */
public final class LocalReleaseSession extends Instrumentation {
    private int port, minutes;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        port = Integer.parseInt(arguments.getString("port", "18443"));
        minutes = Integer.parseInt(arguments.getString("minutes", "30"));
        start();
    }

    @Override public void onStart() {
        super.onStart();
        Bundle result = new Bundle();
        try (InputStream certificate = getContext().getAssets().open("fake-github-cert.pem")) {
            FakeGithubTransport transport = new FakeGithubTransport(port, certificate);
            GameSeams.installTransport(transport);
            Intent launch = getTargetContext().getPackageManager().getLaunchIntentForPackage("org.vrmods.hub");
            getTargetContext().startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            Thread.sleep(minutes * 60_000L);
            result.putString("requests", transport.requests().toString());
            finish(Activity.RESULT_OK, result);
        } catch (Throwable error) {
            result.putString("error", String.valueOf(error));
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
