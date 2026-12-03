package ai.kompile.cli.main.chat.exec;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.DashboardTimelineCommands;
import ai.kompile.cli.main.chat.activity.ActivityIdentity;
import ai.kompile.cli.main.chat.activity.ActivityStorage;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolContext;

import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * Web {@code timelineFollow}: the terminal's {@code /timeline follow} for a browser. It follows
 * this chat's activity journal with the same view ({@link DashboardTimelineCommands}), which
 * re-renders when the journal changes, and prints each page as one JSON line:
 * {@code {"type":"timeline","text":...,"at":...}}, then {@code {"type":"timeline_end","reason":...}}.
 * A quiet journal gets a {@code {"type":"timeline_heartbeat"}} line every {@link #HEARTBEAT_MILLIS},
 * so a dead reader is noticed here and a closed browser at the server, which relays the lines and
 * ends the process when the browser stops listening.
 */
public final class WebTimelineFollow {
    private WebTimelineFollow() { }

    /** A follow ends by itself after this long; the browser starts a new one to keep following. */
    public static final long MAX_FOLLOW_MILLIS = 30 * 60 * 1000L;
    private static final String FOLLOW_HINT = "\nFollowing this view; /timeline stop closes follow mode.";

    public static int run(WebChatInput input, Path directory, WebCommandResolver.RunPermissions permissions, PrintStream out) {
        return run(input, directory, permissions, out, MAX_FOLLOW_MILLIS);
    }

    static int run(WebChatInput input, Path directory, WebCommandResolver.RunPermissions permissions,
                   PrintStream out, long maxMillis) {
        return run(input, directory, permissions, out, maxMillis, HEARTBEAT_MILLIS);
    }

    static int run(WebChatInput input, Path directory, WebCommandResolver.RunPermissions permissions,
                   PrintStream out, long maxMillis, long heartbeatMillis) {
        String sessionId = input.sessionId();
        if (directory == null || !BackgroundProcessManager.isSafeSessionId(sessionId)) {
            end(out, "Timeline follow needs this chat's session and workspace.");
            return 2;
        }
        ToolContext principal = WebCommandResolver.durablePrincipal(sessionId, directory, permissions,
                new ChatSessionStateStore(), null);
        if (principal == null) {
            end(out, "Timeline follow needs this chat's agent; nothing was read.");
            return 2;
        }
        ActivityIdentity identity = ActivityIdentity.conversation(sessionId, directory);
        Object lock = new Object();
        long[] lastWrite = {System.currentTimeMillis()};
        String reason;
        try (DashboardTimelineCommands view = new DashboardTimelineCommands(new ActivityStorage(), () -> identity,
                text -> { synchronized (lock) { page(out, text); lastWrite[0] = System.currentTimeMillis(); } }, List::of,
                () -> principal.checkPermission("read", "Read session timeline"))) {
            String first = view.command("follow");
            if (first.startsWith("Timeline unavailable:")) {
                end(out, first);
                return 1;
            }
            synchronized (lock) { page(out, first.endsWith(FOLLOW_HINT) ? first.substring(0, first.length() - FOLLOW_HINT.length()) : first); }
            long deadline = System.currentTimeMillis() + maxMillis;
            reason = "Follow ended after " + maxMillis / 60_000 + " minutes; follow again to continue.";
            while (System.currentTimeMillis() < deadline) {
                // A quiet journal writes nothing, so a periodic heartbeat is what reveals a reader that went away.
                synchronized (lock) {
                    if (System.currentTimeMillis() - lastWrite[0] >= heartbeatMillis) {
                        heartbeat(out);
                        lastWrite[0] = System.currentTimeMillis();
                    }
                }
                if (out.checkError()) return 0; // Nobody is listening any more.
                if (!view.isFollowing()) { reason = "Follow stopped."; break; }
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    reason = "Follow interrupted.";
                    break;
                }
            }
        }
        // The view is closed, so no page can follow the end line.
        end(out, reason);
        return 0;
    }

    /** How long a follow stays silent before it writes a heartbeat line, which the server relays as an SSE comment. */
    static final long HEARTBEAT_MILLIS = 15_000;

    private static void heartbeat(PrintStream out) {
        out.println(JsonUtils.standardMapper().createObjectNode().put("type", "timeline_heartbeat")
                .put("at", Instant.now().toString()).toString());
        out.flush();
    }

    private static void page(PrintStream out, String text) {
        out.println(JsonUtils.standardMapper().createObjectNode().put("type", "timeline").put("text", text)
                .put("at", Instant.now().toString()).toString());
        out.flush();
    }

    private static void end(PrintStream out, String reason) {
        out.println(JsonUtils.standardMapper().createObjectNode().put("type", "timeline_end").put("reason", reason)
                .put("at", Instant.now().toString()).toString());
        out.flush();
    }
}
