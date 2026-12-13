package ai.kompile.cli.main.chat.config;

import java.util.Locale;

/**
 * The {@code /auto-compact} grammar over {@link ChatConfig}, shared by the terminal router and web
 * input so both accept and reject the same settings.
 */
public final class AutoCompactSettings {
    private AutoCompactSettings() { }

    public static final String USAGE = """
            Usage: /auto-compact status|on|off
                   /auto-compact threshold <50%-95%>
                   /auto-compact reserve|context|output <tokens|auto>
                   /auto-compact local-mode tiered|fast""";

    /** Whether {@code arguments} only reads the settings (blank or {@code status}). */
    public static boolean isStatus(String arguments) {
        String trimmed = arguments == null ? "" : arguments.strip();
        return trimmed.isEmpty() || "status".equalsIgnoreCase(trimmed);
    }

    /**
     * Applies one setting to {@code config} without saving it. Returns false for an unknown action;
     * throws {@link IllegalArgumentException} for a bad value.
     */
    public static boolean apply(ChatConfig config, String arguments) {
        String[] parts = (arguments == null ? "" : arguments.strip()).split("\\s+", 2);
        String value = parts.length > 1 ? parts[1].strip() : "";
        switch (parts[0].toLowerCase(Locale.ROOT)) {
            case "on" -> config.setAutoCompactEnabled(true);
            case "off" -> config.setAutoCompactEnabled(false);
            case "threshold" -> config.setAutoCompactThreshold(parseThreshold(value));
            case "reserve" -> config.setCompactionReserveTokens(parseTokens(value));
            case "context" -> config.setContextWindowTokens(parseTokens(value));
            case "output" -> config.setMaxOutputTokens(parseTokens(value));
            case "local-mode", "localmode", "mode" -> config.setLocalCompactionMode(parseLocalMode(value));
            default -> { return false; }
        }
        return true;
    }

    /** Parse {@code tiered} (default) or {@code fast} local compaction mode. */
    public static String parseLocalMode(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("local-mode must be 'tiered' or 'fast'");
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        if (ChatConfig.LOCAL_COMPACTION_MODE_TIERED.equals(normalized)
                || ChatConfig.LOCAL_COMPACTION_MODE_FAST.equals(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException("local-mode must be 'tiered' or 'fast'");
    }

    /** A threshold as a fraction: "80%", "80" and "0.8" are the same; 50%-95% only. */
    public static double parseThreshold(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("threshold value is required");
        String normalized = value.strip();
        boolean percent = normalized.endsWith("%");
        if (percent) normalized = normalized.substring(0, normalized.length() - 1).strip();
        double parsed;
        try {
            parsed = Double.parseDouble(normalized);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("threshold must be a number between 50% and 95%");
        }
        if (percent || parsed > 1.0d) parsed /= 100.0d;
        if (!Double.isFinite(parsed) || parsed < 0.50d || parsed > 0.95d) {
            throw new IllegalArgumentException("threshold must be between 50% and 95%");
        }
        return parsed;
    }

    /** A positive token count, or {@code auto} (0: the model's own limit). */
    public static int parseTokens(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("token value is required");
        if ("auto".equalsIgnoreCase(value.strip())) return 0;
        long parsed;
        try {
            parsed = Long.parseLong(value.strip().replace("_", ""));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("token value must be positive or 'auto'");
        }
        if (parsed <= 0L || parsed > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("token value must be positive or 'auto'");
        }
        return (int) parsed;
    }

    public static String tokens(int value) {
        return value > 0 ? String.format(Locale.ROOT, "%,d", value) : "auto";
    }
}
