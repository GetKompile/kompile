import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

private struct InjectedContextSection: Identifiable {
    let id = UUID()
    let tag: String
    let content: String
}

private enum FormattedMarkdownBlock: Identifiable {
    case heading(id: Int, level: Int, text: String)
    case paragraph(id: Int, text: String)
    case codeBlock(id: Int, language: String, code: String)
    case bulletItem(id: Int, marker: String, text: String)
    case quote(id: Int, text: String)
    case table(id: Int, headers: [String], rows: [[String]])
    case divider(id: Int)

    var id: Int {
        switch self {
        case .heading(let id, _, _),
             .paragraph(let id, _),
             .codeBlock(let id, _, _),
             .bulletItem(let id, _, _),
             .quote(let id, _),
             .table(let id, _, _),
             .divider(let id):
            return id
        }
    }
}

private enum ChatMarkdownBlockParser {
    private static let injectedTags = [
        "memory_context",
        "kompile_reminders",
        "system-reminder",
        "context_summary",
    ]

    static func extractInjectedContext(_ raw: String) -> (blocks: [InjectedContextSection], visibleText: String) {
        var remaining = raw
        var extracted: [InjectedContextSection] = []

        for tag in injectedTags {
            let pattern = "(?is)<\(tag)>([\\s\\S]*?)</\(tag)>"
            guard let regex = try? NSRegularExpression(pattern: pattern) else { continue }
            let ns = remaining as NSString
            let matches = regex.matches(in: remaining, range: NSRange(location: 0, length: ns.length))
            for match in matches {
                if match.numberOfRanges > 1 {
                    let body = ns.substring(with: match.range(at: 1)).trimmingCharacters(in: .whitespacesAndNewlines)
                    if !body.isEmpty {
                        extracted.append(InjectedContextSection(tag: tag, content: body))
                    }
                }
            }
            remaining = regex.stringByReplacingMatches(
                in: remaining,
                range: NSRange(location: 0, length: ns.length),
                withTemplate: ""
            )
        }

        if let metaRegex = try? NSRegularExpression(pattern: "(?is)<ADDITIONAL_METADATA>[\\s\\S]*?</ADDITIONAL_METADATA>") {
            let ns = remaining as NSString
            remaining = metaRegex.stringByReplacingMatches(in: remaining, range: NSRange(location: 0, length: ns.length), withTemplate: "")
        }
        if let userReqRegex = try? NSRegularExpression(pattern: "(?i)</?USER_REQUEST>") {
            let ns = remaining as NSString
            remaining = userReqRegex.stringByReplacingMatches(in: remaining, range: NSRange(location: 0, length: ns.length), withTemplate: "")
        }

        return (extracted, remaining.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    static func parseBlocks(_ markdown: String) -> [FormattedMarkdownBlock] {
        guard !markdown.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return [] }
        let normalized = markdown.replacingOccurrences(of: "\r\n", with: "\n").replacingOccurrences(of: "\r", with: "\n")
        let lines = normalized.components(separatedBy: "\n")
        var result: [FormattedMarkdownBlock] = []
        var paragraphBuffer: [String] = []
        var nextId = 0
        var i = 0

        func flushParagraph() {
            guard !paragraphBuffer.isEmpty else { return }
            let joined = paragraphBuffer.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
            if !joined.isEmpty {
                result.append(.paragraph(id: nextId, text: joined))
                nextId += 1
            }
            paragraphBuffer.removeAll()
        }

        while i < lines.count {
            let line = lines[i]
            let trimmed = line.trimmingCharacters(in: .whitespaces)

            if trimmed.isEmpty {
                flushParagraph()
                i += 1
                continue
            }

            if trimmed.hasPrefix("```") {
                flushParagraph()
                let language = String(trimmed.dropFirst(3)).trimmingCharacters(in: .whitespaces)
                var codeLines: [String] = []
                i += 1
                while i < lines.count && !lines[i].trimmingCharacters(in: .whitespaces).hasPrefix("```") {
                    codeLines.append(lines[i])
                    i += 1
                }
                if i < lines.count {
                    i += 1
                }
                result.append(.codeBlock(id: nextId, language: language, code: codeLines.joined(separator: "\n")))
                nextId += 1
                continue
            }

            if isHorizontalRule(trimmed) {
                flushParagraph()
                result.append(.divider(id: nextId))
                nextId += 1
                i += 1
                continue
            }

            if let heading = parseHeading(line) {
                flushParagraph()
                result.append(.heading(id: nextId, level: heading.level, text: heading.text))
                nextId += 1
                i += 1
                continue
            }

            if line.contains("|") && i + 1 < lines.count && isTableDivider(lines[i + 1]) {
                flushParagraph()
                let headers = splitTableRow(line)
                i += 2
                var rows: [[String]] = []
                while i < lines.count && !lines[i].trimmingCharacters(in: .whitespaces).isEmpty && lines[i].contains("|") {
                    rows.append(splitTableRow(lines[i]))
                    i += 1
                }
                result.append(.table(id: nextId, headers: headers, rows: rows))
                nextId += 1
                continue
            }

            if trimmed.hasPrefix(">") {
                flushParagraph()
                var quoteLines: [String] = []
                while i < lines.count && lines[i].trimmingCharacters(in: .whitespaces).hasPrefix(">") {
                    var q = lines[i].trimmingCharacters(in: .whitespaces)
                    q = String(q.dropFirst()).trimmingCharacters(in: .whitespaces)
                    quoteLines.append(q)
                    i += 1
                }
                result.append(.quote(id: nextId, text: quoteLines.joined(separator: "\n")))
                nextId += 1
                continue
            }

            if let bullet = parseBullet(line) {
                flushParagraph()
                result.append(.bulletItem(id: nextId, marker: bullet.marker, text: bullet.text))
                nextId += 1
                i += 1
                continue
            }

            paragraphBuffer.append(line)
            i += 1
        }
        flushParagraph()
        return result
    }

    private static func isHorizontalRule(_ trimmed: String) -> Bool {
        let stripped = trimmed.replacingOccurrences(of: " ", with: "")
        guard stripped.count >= 3, let first = stripped.first, (first == "-" || first == "*" || first == "_") else {
            return false
        }
        return stripped.allSatisfy { $0 == first }
    }

    private static func parseHeading(_ line: String) -> (level: Int, text: String)? {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        var hashes = 0
        for ch in trimmed {
            if ch == "#" { hashes += 1 } else { break }
        }
        guard hashes >= 1 && hashes <= 6 else { return nil }
        let rest = String(trimmed.dropFirst(hashes))
        guard rest.hasPrefix(" ") else { return nil }
        let title = rest.trimmingCharacters(in: .whitespaces)
        return title.isEmpty ? nil : (hashes, title)
    }

    private static func parseBullet(_ line: String) -> (marker: String, text: String)? {
        let trimmed = line.trimmingCharacters(in: .whitespaces)
        for prefix in ["- ", "* ", "• "] {
            if trimmed.hasPrefix(prefix) {
                return ("•", String(trimmed.dropFirst(prefix.count)).trimmingCharacters(in: .whitespaces))
            }
        }
        if let dotIdx = trimmed.firstIndex(of: "."), dotIdx != trimmed.startIndex {
            let numPart = trimmed[..<dotIdx]
            let afterDot = trimmed.index(after: dotIdx)
            if numPart.allSatisfy(\.isNumber), afterDot < trimmed.endIndex, trimmed[afterDot] == " " {
                let marker = "\(numPart)."
                let body = String(trimmed[trimmed.index(after: afterDot)...]).trimmingCharacters(in: .whitespaces)
                if !body.isEmpty { return (marker, body) }
            }
        }
        return nil
    }

    private static func isTableDivider(_ line: String) -> Bool {
        let cells = splitTableRow(line)
        guard cells.count >= 2 else { return false }
        return cells.allSatisfy { cell in
            let s = cell.trimmingCharacters(in: CharacterSet(charactersIn: ": "))
            return s.count >= 3 && s.allSatisfy { $0 == "-" }
        }
    }

    private static func splitTableRow(_ line: String) -> [String] {
        var s = line.trimmingCharacters(in: .whitespaces)
        if s.hasPrefix("|") { s.removeFirst() }
        if s.hasSuffix("|") { s.removeLast() }
        return s.components(separatedBy: "|").map { $0.trimmingCharacters(in: .whitespaces) }
    }
}

/// Renders formatted Markdown (headings, inline bold/italic/code/links, fenced code blocks with copy,
/// lists, blockquotes, tables, dividers) and collapses harness-injected XML context blocks.
struct FormattedChatMarkdownView: View {
    let text: String
    var font: Font = .subheadline
    var foregroundColor: Color? = nil

    var body: some View {
        let parsed = ChatMarkdownBlockParser.extractInjectedContext(text)
        let blocks = ChatMarkdownBlockParser.parseBlocks(parsed.visibleText)

        VStack(alignment: .leading, spacing: 6) {
            if !parsed.blocks.isEmpty {
                let tags = Array(NSOrderedSet(array: parsed.blocks.map(\.tag))).compactMap { $0 as? String }.joined(separator: ", ")
                DisclosureGroup("Injected context (\(tags))") {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(parsed.blocks) { item in
                            Text("<\(item.tag)>\n\(item.content)")
                                .font(.system(.caption2, design: .monospaced))
                                .foregroundStyle(.secondary)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .textSelection(.enabled)
                        }
                    }
                    .padding(.top, 4)
                }
                .font(.caption.weight(.medium))
            }

            if blocks.isEmpty && !parsed.visibleText.isEmpty {
                inlineText(parsed.visibleText)
                    .font(font)
            } else {
                ForEach(blocks) { block in
                    switch block {
                    case .heading(_, let level, let headingText):
                        inlineText(headingText)
                            .font(level <= 1 ? .headline : (level == 2 ? .subheadline.bold() : .subheadline.weight(.semibold)))
                            .padding(.top, 2)

                    case .paragraph(_, let bodyText):
                        inlineText(bodyText)
                            .font(font)

                    case .bulletItem(_, let marker, let itemText):
                        HStack(alignment: .top, spacing: 6) {
                            Text(marker)
                                .font(font.weight(.semibold))
                            inlineText(itemText)
                                .font(font)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .padding(.leading, 4)

                    case .quote(_, let quoteText):
                        HStack(spacing: 8) {
                            Rectangle()
                                .fill(Color.accentColor.opacity(0.65))
                                .frame(width: 3)
                            inlineText(quoteText)
                                .font(.caption)
                                .italic()
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        .padding(.vertical, 4)
                        .padding(.trailing, 8)
                        .background(Color(.tertiarySystemBackground).opacity(0.6))
                        .clipShape(RoundedRectangle(cornerRadius: 6))

                    case .codeBlock(_, let language, let code):
                        VStack(alignment: .leading, spacing: 0) {
                            HStack {
                                Text(language.isEmpty ? "code" : language)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Button {
                                    #if canImport(UIKit)
                                    UIPasteboard.general.string = code
                                    #endif
                                } label: {
                                    Image(systemName: "doc.on.doc")
                                        .font(.caption2)
                                }
                                .buttonStyle(.plain)
                                .foregroundStyle(.secondary)
                            }
                            .padding(.horizontal, 10)
                            .padding(.top, 6)
                            .padding(.bottom, 4)

                            ScrollView(.horizontal, showsIndicators: false) {
                                Text(code)
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundStyle(.primary)
                                    .textSelection(.enabled)
                                    .padding(.horizontal, 10)
                                    .padding(.bottom, 8)
                            }
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color(.tertiarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 8))

                    case .table(_, let headers, let rows):
                        ScrollView(.horizontal, showsIndicators: false) {
                            VStack(alignment: .leading, spacing: 4) {
                                HStack(spacing: 12) {
                                    ForEach(Array(headers.enumerated()), id: \.offset) { _, header in
                                        inlineText(header)
                                            .font(.caption.bold())
                                            .frame(width: 120, alignment: .leading)
                                    }
                                }
                                Divider()
                                ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                                    HStack(spacing: 12) {
                                        ForEach(0..<max(headers.count, row.count), id: \.self) { idx in
                                            inlineText(idx < row.count ? row[idx] : "")
                                                .font(.caption)
                                                .frame(width: 120, alignment: .leading)
                                        }
                                    }
                                }
                            }
                            .padding(8)
                        }
                        .background(Color(.tertiarySystemBackground))
                        .clipShape(RoundedRectangle(cornerRadius: 8))

                    case .divider:
                        Divider()
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .textSelection(.enabled)
    }

    @ViewBuilder
    private func inlineText(_ raw: String) -> some View {
        let base: Text = {
            if let attributed = try? AttributedString(
                markdown: raw,
                options: AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
            ) {
                return Text(attributed)
            }
            return Text(raw)
        }()
        if let foregroundColor {
            base.foregroundStyle(foregroundColor)
        } else {
            base
        }
    }
}
