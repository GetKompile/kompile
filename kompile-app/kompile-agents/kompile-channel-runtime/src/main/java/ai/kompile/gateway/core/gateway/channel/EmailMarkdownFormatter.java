/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.gateway.core.gateway.channel;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JDK, email-client-safe Markdown-to-HTML renderer for outbound Kompile and Kourier emails.
 *
 * <p>Produces inline-CSS HTML that renders cleanly across Gmail (web, iOS, Android), Apple Mail,
 * and Outlook: headings, bullet/numbered lists, GFM tables, blockquotes, fenced code blocks,
 * inline code, bold/italic emphasis, clickable Markdown links, and auto-linked HTTP(S) URLs.</p>
 */
public final class EmailMarkdownFormatter {

    private static final Pattern HEADING = Pattern.compile("^(#{1,4})\\s+(.+)$");
    private static final Pattern UNORDERED_ITEM = Pattern.compile("^\\s*[-*+]\\s+(.+)$");
    private static final Pattern ORDERED_ITEM = Pattern.compile("^\\s*\\d+[.)]\\s+(.+)$");
    private static final Pattern HORIZONTAL_RULE = Pattern.compile("^\\s*(?:[-*_]\\s*){3,}$");
    private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?(?:\\s*:?-{3,}:?\\s*\\|)+\\s*:?-{3,}:?\\s*\\|?\\s*$");
    private static final Pattern INLINE_CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern MARKDOWN_LINK = Pattern.compile("\\[([^\\]]+)\\]\\((https?://[^\\s)]+)\\)");
    private static final Pattern BARE_URL = Pattern.compile("(?<![\"'=])(https?://[^\\s<>\"'\\)]+)");
    private static final Pattern BOLD = Pattern.compile("\\*\\*([^*]+)\\*\\*");
    private static final Pattern ITALIC = Pattern.compile("(?<!\\*)\\*([^*\\n]+)\\*(?!\\*)");

    private EmailMarkdownFormatter() {}

    /** Renders a Markdown email body into an inline-styled HTML document. */
    public static String toHtml(String markdown, String title) {
        String source = markdown == null ? "" : markdown.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = source.split("\n", -1);
        StringBuilder body = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            if (trimmed.isEmpty()) {
                i++;
                continue;
            }

            // Fenced code block
            if (trimmed.startsWith("```")) {
                StringBuilder code = new StringBuilder();
                i++;
                while (i < lines.length && !lines[i].trim().startsWith("```")) {
                    if (code.length() > 0) code.append('\n');
                    code.append(lines[i]);
                    i++;
                }
                if (i < lines.length) i++;
                body.append("<pre style=\"background:#0f172a;color:#e2e8f0;padding:12px 14px;border-radius:6px;")
                        .append("font-family:ui-monospace,SFMono-Regular,Menlo,Monaco,Consolas,monospace;font-size:12px;")
                        .append("line-height:1.5;overflow-x:auto;margin:12px 0;\"><code>")
                        .append(escapeHtml(code.toString()))
                        .append("</code></pre>\n");
                continue;
            }

            // Horizontal rule
            if (HORIZONTAL_RULE.matcher(trimmed).matches()) {
                body.append("<hr style=\"border:none;border-top:1px solid #e2e8f0;margin:18px 0;\"/>\n");
                i++;
                continue;
            }

            // Heading
            Matcher heading = HEADING.matcher(trimmed);
            if (heading.matches()) {
                int level = heading.group(1).length();
                String text = heading.group(2).trim();
                String tag = "h" + level;
                String style = switch (level) {
                    case 1 -> "font-size:20px;line-height:1.3;font-weight:700;color:#0f172a;margin:0 0 12px 0;padding-bottom:8px;border-bottom:2px solid #e2e8f0;";
                    case 2 -> "font-size:16px;line-height:1.35;font-weight:700;color:#0f172a;margin:20px 0 8px 0;padding-bottom:4px;border-bottom:1px solid #e2e8f0;";
                    case 3 -> "font-size:14px;line-height:1.4;font-weight:700;color:#1e293b;margin:14px 0 6px 0;";
                    default -> "font-size:13px;line-height:1.4;font-weight:700;color:#334155;margin:12px 0 4px 0;";
                };
                body.append('<').append(tag).append(" style=\"").append(style).append("\">")
                        .append(formatInline(text))
                        .append("</").append(tag).append(">\n");
                i++;
                continue;
            }

            // GFM Table
            if (trimmed.contains("|") && i + 1 < lines.length && TABLE_SEPARATOR.matcher(lines[i + 1].trim()).matches()) {
                List<String> headers = splitTableRow(trimmed);
                i += 2;
                List<List<String>> rows = new ArrayList<>();
                while (i < lines.length) {
                    String rowLine = lines[i].trim();
                    if (rowLine.isEmpty() || !rowLine.contains("|")) {
                        break;
                    }
                    rows.add(splitTableRow(rowLine));
                    i++;
                }
                renderTable(body, headers, rows);
                continue;
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                List<String> quoteLines = new ArrayList<>();
                while (i < lines.length && lines[i].trim().startsWith(">")) {
                    quoteLines.add(lines[i].trim().replaceFirst("^>\\s?", ""));
                    i++;
                }
                body.append("<blockquote style=\"margin:12px 0;padding:10px 14px;border-left:3px solid #2563eb;")
                        .append("background:#f8fafc;color:#334155;border-radius:0 6px 6px 0;\">");
                for (int q = 0; q < quoteLines.size(); q++) {
                    if (q > 0) body.append("<br/>");
                    body.append(formatInline(quoteLines.get(q)));
                }
                body.append("</blockquote>\n");
                continue;
            }

            // Unordered list
            if (UNORDERED_ITEM.matcher(line).matches()) {
                body.append("<ul style=\"margin:8px 0 12px 0;padding-left:20px;\">\n");
                while (i < lines.length) {
                    Matcher m = UNORDERED_ITEM.matcher(lines[i]);
                    if (!m.matches()) break;
                    body.append("<li style=\"margin:5px 0;line-height:1.55;\">")
                            .append(formatInline(m.group(1).trim()))
                            .append("</li>\n");
                    i++;
                }
                body.append("</ul>\n");
                continue;
            }

            // Ordered list
            if (ORDERED_ITEM.matcher(line).matches()) {
                body.append("<ol style=\"margin:8px 0 12px 0;padding-left:22px;\">\n");
                while (i < lines.length) {
                    Matcher m = ORDERED_ITEM.matcher(lines[i]);
                    if (!m.matches()) break;
                    body.append("<li style=\"margin:5px 0;line-height:1.55;\">")
                            .append(formatInline(m.group(1).trim()))
                            .append("</li>\n");
                    i++;
                }
                body.append("</ol>\n");
                continue;
            }

            // Paragraph (stop at next blank line or block starter)
            List<String> para = new ArrayList<>();
            while (i < lines.length) {
                String cur = lines[i];
                String curTrim = cur.trim();
                if (curTrim.isEmpty()
                        || curTrim.startsWith("```")
                        || curTrim.startsWith(">")
                        || HEADING.matcher(curTrim).matches()
                        || HORIZONTAL_RULE.matcher(curTrim).matches()
                        || UNORDERED_ITEM.matcher(cur).matches()
                        || ORDERED_ITEM.matcher(cur).matches()
                        || (curTrim.contains("|") && i + 1 < lines.length
                                && TABLE_SEPARATOR.matcher(lines[i + 1].trim()).matches())) {
                    break;
                }
                para.add(curTrim);
                i++;
            }
            body.append("<p style=\"margin:0 0 10px 0;line-height:1.6;\">");
            for (int p = 0; p < para.size(); p++) {
                if (p > 0) body.append("<br/>");
                body.append(formatInline(para.get(p)));
            }
            body.append("</p>\n");
        }

        String safeTitle = escapeHtml(title == null ? "Kompile" : title);
        return "<!DOCTYPE html>\n"
                + "<html><head><meta charset=\"UTF-8\"><title>" + safeTitle + "</title></head>\n"
                + "<body style=\"margin:0;padding:16px;background:#f8fafc;"
                + "font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;"
                + "font-size:14px;color:#1e293b;\">\n"
                + "<div style=\"max-width:740px;margin:0 auto;background:#ffffff;border:1px solid #e2e8f0;"
                + "border-radius:10px;padding:22px 24px;\">\n"
                + body
                + "</div>\n"
                + "</body></html>";
    }

    private static void renderTable(StringBuilder out, List<String> headers, List<List<String>> rows) {
        out.append("<div style=\"overflow-x:auto;margin:12px 0;\">\n");
        out.append("<table style=\"border-collapse:collapse;width:100%;font-size:13px;line-height:1.45;\">\n");
        out.append("<thead><tr>");
        for (String h : headers) {
            out.append("<th style=\"text-align:left;padding:8px 10px;background:#f1f5f9;")
                    .append("border:1px solid #e2e8f0;font-weight:600;color:#0f172a;\">")
                    .append(formatInline(h))
                    .append("</th>");
        }
        out.append("</tr></thead>\n<tbody>\n");
        for (int r = 0; r < rows.size(); r++) {
            String bg = (r % 2 == 1) ? "#f8fafc" : "#ffffff";
            out.append("<tr style=\"background:").append(bg).append(";\">");
            List<String> cells = rows.get(r);
            int cols = Math.max(headers.size(), cells.size());
            for (int c = 0; c < cols; c++) {
                String cell = c < cells.size() ? cells.get(c) : "";
                out.append("<td style=\"padding:8px 10px;border:1px solid #e2e8f0;vertical-align:top;\">")
                        .append(formatInline(cell))
                        .append("</td>");
            }
            out.append("</tr>\n");
        }
        out.append("</tbody></table></div>\n");
    }

    private static List<String> splitTableRow(String line) {
        String trimmed = line.trim();
        if (trimmed.startsWith("|")) trimmed = trimmed.substring(1);
        if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        String[] parts = trimmed.split("\\|", -1);
        List<String> cells = new ArrayList<>(parts.length);
        for (String part : parts) {
            cells.add(part.trim());
        }
        return cells;
    }

    static String formatInline(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        // Stash inline code spans and markdown links using collision-free placeholders so later
        // emphasis/URL passes never corrupt code or URLs.
        List<String> placeholders = new ArrayList<>();
        String working = raw;

        working = replaceWithPlaceholders(working, INLINE_CODE, placeholders, m ->
                "<code style=\"background:#f1f5f9;color:#0f172a;padding:1px 5px;border-radius:4px;"
                        + "font-family:ui-monospace,SFMono-Regular,Menlo,Monaco,Consolas,monospace;font-size:12.5px;\">"
                        + escapeHtml(m.group(1)) + "</code>");

        working = replaceWithPlaceholders(working, MARKDOWN_LINK, placeholders, m -> {
            String label = m.group(1);
            String url = m.group(2);
            return "<a href=\"" + escapeAttr(url)
                    + "\" style=\"color:#2563eb;text-decoration:underline;font-weight:500;\">"
                    + formatInlineSimple(label) + "</a>";
        });

        working = replaceWithPlaceholders(working, BARE_URL, placeholders, m -> {
            String url = m.group(1);
            String trailing = "";
            while (!url.isEmpty()) {
                char last = url.charAt(url.length() - 1);
                if (last == '.' || last == ',' || last == ';' || last == ':' || last == '!' || last == '?') {
                    trailing = last + trailing;
                    url = url.substring(0, url.length() - 1);
                } else {
                    break;
                }
            }
            return "<a href=\"" + escapeAttr(url)
                    + "\" style=\"color:#2563eb;text-decoration:underline;word-break:break-all;\">"
                    + escapeHtml(url) + "</a>" + escapeHtml(trailing);
        });

        String escaped = escapeHtml(working);
        escaped = BOLD.matcher(escaped).replaceAll("<strong>$1</strong>");
        escaped = ITALIC.matcher(escaped).replaceAll("<em>$1</em>");

        for (int idx = 0; idx < placeholders.size(); idx++) {
            escaped = escaped.replace("\u0000PH" + idx + "\u0000", placeholders.get(idx));
        }
        return escaped;
    }

    private static String formatInlineSimple(String raw) {
        String escaped = escapeHtml(raw);
        escaped = BOLD.matcher(escaped).replaceAll("<strong>$1</strong>");
        escaped = ITALIC.matcher(escaped).replaceAll("<em>$1</em>");
        return escaped;
    }

    private static String replaceWithPlaceholders(
            String input,
            Pattern pattern,
            List<String> placeholders,
            java.util.function.Function<Matcher, String> renderer) {
        Matcher matcher = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            int idx = placeholders.size();
            placeholders.add(renderer.apply(matcher));
            matcher.appendReplacement(sb, Matcher.quoteReplacement("\u0000PH" + idx + "\u0000"));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeAttr(String s) {
        return escapeHtml(s);
    }
}
