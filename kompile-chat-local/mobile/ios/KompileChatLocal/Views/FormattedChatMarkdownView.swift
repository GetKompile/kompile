import SwiftUI
#if canImport(MarkdownUI)
import MarkdownUI
#endif

private struct InjectedContextSection: Identifiable {
    let id = UUID()
    let tag: String
    let content: String
}

private enum InjectedContextExtractor {
    private static let injectedTags = [
        "memory_context",
        "kompile_reminders",
        "system-reminder",
        "context_summary",
    ]

    static func extract(_ raw: String) -> (blocks: [InjectedContextSection], visibleText: String) {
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
}

/// Renders chat bubbles and peer transcripts through MarkdownUI (cmark-gfm CommonMark/GFM renderer),
/// while collapsing harness-injected XML context envelopes into a DisclosureGroup.
struct FormattedChatMarkdownView: View {
    let text: String
    var font: Font = .subheadline
    var foregroundColor: Color? = nil

    var body: some View {
        let parsed = InjectedContextExtractor.extract(text)

        VStack(alignment: .leading, spacing: 6) {
            if !parsed.blocks.isEmpty {
                let tags = Array(NSOrderedSet(array: parsed.blocks.map(\.tag)))
                    .compactMap { $0 as? String }
                    .joined(separator: ", ")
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

            if !parsed.visibleText.isEmpty {
                #if canImport(MarkdownUI)
                Markdown(parsed.visibleText)
                    .markdownTheme(.gitHub)
                    .markdownTextStyle {
                        if let foregroundColor {
                            ForegroundColor(foregroundColor)
                        }
                        FontSize(14)
                    }
                    .textSelection(.enabled)
                #else
                Text(parsed.visibleText)
                    .font(font)
                    .textSelection(.enabled)
                #endif
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}
