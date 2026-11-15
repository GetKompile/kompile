/* Independent, fixed-protocol MCP fixture. Not linked into the native Java host.
 * This is intentionally NOT a general JSON parser: only the smoke's fixed frames
 * and numeric request IDs are accepted. stdout is exclusively JSON-RPC lines. */
#define _POSIX_C_SOURCE 200809L
#include <ctype.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char *skip_space(const char *p) {
    while (*p && isspace((unsigned char)*p)) ++p;
    return p;
}

static const char *field(const char *line, const char *quoted_key) {
    const char *p = strstr(line, quoted_key);
    if (!p) return NULL;
    p = skip_space(p + strlen(quoted_key));
    if (*p != ':') return NULL;
    return skip_space(p + 1);
}

static int string_is(const char *line, const char *quoted_key, const char *expected) {
    const char *p = field(line, quoted_key);
    size_t size = strlen(expected);
    if (!p || *p++ != '"') return 0;
    return strncmp(p, expected, size) == 0 && p[size] == '"';
}

static int request_id(const char *line, long long *id) {
    const char *p = field(line, "\"id\"");
    char *end;
    if (!p || !isdigit((unsigned char)*p)) return 0;
    errno = 0;
    *id = strtoll(p, &end, 10);
    if (errno || *id < 1) return 0;
    end = (char *)skip_space(end);
    return *end == ',' || *end == '}';
}

static int respond(long long id, const char *result) {
    if (printf("{\"jsonrpc\":\"2.0\",\"id\":%lld,\"result\":%s}\n", id, result) < 0) return 0;
    return fflush(stdout) == 0;
}

int main(int argc, char **argv) {
    const char *extension = getenv("KOMPILE_EXTENSION_ID");
    const char *version = getenv("KOMPILE_EXTENSION_VERSION");
    const char *root = getenv("KOMPILE_EXTENSION_ROOT");
    const char *depth = getenv("KOMPILE_CUSTOM_MCP_DEPTH");
    char cwd[4096];
    char line[16384];
    int stage = 0;
    FILE *marker;
    FILE *journal;
    /* Bound even an orphaned worker if the host is killed before the test observes it. */
    alarm(15);
    if (argc < 2) return 20;
    /* Record launch BEFORE checking environment/protocol: a denied call must not
     * hide an unauthorized launch behind a later worker validation failure. */
    marker = fopen(argv[1], "w");
    if (!marker) return 21;
    if (!getcwd(cwd, sizeof(cwd))) cwd[0] = '\0';
    if (fprintf(marker, "%ld\n%s\n%s\n%s\n%s\n%s\n", (long)getpid(),
            extension ? extension : "", version ? version : "", root ? root : "",
            cwd, depth ? depth : "") < 0) return 22;
    if (fclose(marker) != 0) return 23;
    if (argc != 4 || strcmp(argv[3], "literal arg ;not-a-shell") != 0
            || !extension || strcmp(extension, "native-mcp") != 0
            || !version || strcmp(version, "1.0") != 0 || !root
            || !depth || strcmp(depth, "1") != 0 || !cwd[0]) return 20;
    journal = fopen(argv[2], "w");
    if (!journal) return 24;

    while (fgets(line, sizeof(line), stdin)) {
        long long id;
        if (!strchr(line, '\n')) return 25;
        if (fputs(line, journal) == EOF || fflush(journal) != 0) return 26;
        if (string_is(line, "\"method\"", "notifications/initialized")) {
            if (stage != 1 || field(line, "\"id\"")) return 27;
            stage = 2;
            continue;
        }
        if (!request_id(line, &id)) return 28;
        if (string_is(line, "\"method\"", "initialize")) {
            if (stage != 0) return 29;
            stage = 1;
            if (!respond(id, "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{\"tools\":{}},"
                    "\"serverInfo\":{\"name\":\"independent-native-worker\",\"version\":\"1.0\"}}")) return 30;
        } else if (string_is(line, "\"method\"", "tools/list")) {
            if (stage != 2) return 31;
            stage = 3;
            if (!respond(id, "{\"tools\":[{\"name\":\"echo\",\"description\":\"Independent native MCP echo\","
                    "\"inputSchema\":{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\"}},"
                    "\"required\":[\"value\"],\"additionalProperties\":false}}]}")) return 32;
        } else if (string_is(line, "\"method\"", "tools/call")) {
            if (stage != 3 || !string_is(line, "\"name\"", "echo")) return 33;
            stage = 4;
            if (string_is(line, "\"value\"", "native-mcp-block")) {
                for (;;) pause(); /* Owner cancellation must terminate this process. */
            }
            if (string_is(line, "\"value\"", "native-mcp-malformed")) {
                if (!respond(id, "null")) return 34;
                continue;
            }
            if (!string_is(line, "\"value\"", "native-mcp-input")) return 33;
            if (!respond(id, "{\"content\":[{\"type\":\"text\",\"text\":\"NATIVE_MCP_PLUGIN_RESULT\"}],"
                    "\"structuredContent\":{\"source\":\"independent-native-worker\",\"value\":\"native-mcp-input\"},"
                    "\"isError\":false}")) return 34;
            /* Remain alive until the real client closes stdin/disposes its owned child. */
        } else {
            return 35;
        }
    }
    if (fclose(journal) != 0) return 36;
    return stage == 4 ? 0 : 37;
}
