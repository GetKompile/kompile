import Foundation

/// Drives structured graph tool-calling. Model protocol handling belongs to SDX.
final class ChatEngine {

    private let router: InferenceRouter
    private let graphService: GraphReasoningService
    private let maxToolRounds: Int

    func buildSystemPrompt() -> String {
        """
        You are a graph assistant. Use the available graph tools when the answer depends         on people, organizations, entities, or relationships in the graph. Inspect relevant         entities before drawing conclusions, do not invent missing facts, and give a concise         answer grounded in the returned graph data.
        """
    }

    init(router: InferenceRouter, graphService: GraphReasoningService, maxToolRounds: Int) {
        self.router = router
        self.graphService = graphService
        self.maxToolRounds = maxToolRounds
    }

    private static let defaultLocalContextTokens = 8_192

    func chat(
        history: [ChatMessage],
        userInput: String,
        options: GenOptions
    ) async throws -> TurnResult {
        var working = history
        if working.isEmpty || working[0].role != .system {
            working.insert(ChatMessage.system(buildSystemPrompt()), at: 0)
        }
        working.append(ChatMessage.user(userInput))
        working = trimWorkingHistory(working, options: options)

        var rounds: [ToolRound] = []
        let toolsJson = graphService.catalogJson()

        for _ in 0..<maxToolRounds {
            working = trimWorkingHistory(working, options: options)
            let response = try await generateWithProtocolRetry(
                messages: working,
                toolsJson: toolsJson,
                toolChoice: .auto,
                options: options
            )
            if response.toolCalls.isEmpty {
                return TurnResult(answer: try requireAnswer(response.content), rounds: rounds)
            }

            working.append(ChatMessage.assistant(
                response.rawText,
                toolCallsJson: try response.toolCallsJson()
            ))
            for call in response.toolCalls {
                let argsJson = try jsonString(from: call.args)
                let toolResult = await graphService.dispatch(
                    tool: call.tool,
                    argsJson: argsJson
                )
                rounds.append(ToolRound(
                    tool: call.tool,
                    argsJson: argsJson,
                    resultJson: toolResult
                ))
                working.append(ChatMessage.toolResult(
                    callId: call.id,
                    tool: call.tool,
                    json: toolResult
                ))
            }
        }

        working.append(ChatMessage.user(
            "Please synthesize an answer from the tool results above without calling more tools."
        ))
        let synthesised = try await generateWithProtocolRetry(
            messages: working,
            toolsJson: toolsJson,
            toolChoice: .none,
            options: options
        )
        guard synthesised.toolCalls.isEmpty else {
            throw InferenceError.localFailed(
                "Model returned tool calls when tool use was disabled."
            )
        }
        return TurnResult(
            answer: try requireAnswer(synthesised.content),
            rounds: rounds
        )
    }

    private func generateWithProtocolRetry(
        messages: [ChatMessage],
        toolsJson: String,
        toolChoice: ChatToolChoice,
        options: GenOptions
    ) async throws -> StructuredChatResponse {
        let first = try await router.generate(
            messages: messages,
            toolsJson: toolsJson,
            toolChoice: toolChoice,
            options: options
        )
        if first.isProtocolValid {
            return first
        }

        var retryMessages = messages
        retryMessages.append(ChatMessage.assistant(first.rawText))
        retryMessages.append(ChatMessage.user(
            "The previous assistant response failed the model's tool-call protocol validation: "
                + first.protocolErrors.joined(separator: "; ")
                + ". Retry the same turn using the model's declared response protocol."
        ))
        let retry = try await router.generate(
            messages: retryMessages,
            toolsJson: toolsJson,
            toolChoice: toolChoice,
            options: options
        )
        guard retry.isProtocolValid else {
            throw InferenceError.localFailed(
                "Model protocol failure after retry: "
                    + retry.protocolErrors.joined(separator: "; ")
            )
        }
        return retry
    }

    private func jsonString(from dict: [String: Any]) throws -> String {
        let data = try JSONSerialization.data(withJSONObject: dict)
        guard let value = String(data: data, encoding: .utf8) else {
            throw InferenceError.localFailed("Could not encode tool arguments.")
        }
        return value
    }

    private func trimWorkingHistory(_ messages: [ChatMessage], options: GenOptions) -> [ChatMessage] {
        guard messages.count > 2 else { return messages }
        let contextWindow = options.maxContextTokens > 0 ? options.maxContextTokens : Self.defaultLocalContextTokens
        let reserve = min(max(256, options.maxTokens), max(256, contextWindow / 2))
        let inputBudget = max(512, contextWindow - reserve - 128)

        let estimate: (ChatMessage) -> Int = { msg in
            max(8, (msg.content.count + (msg.toolCallsJson?.count ?? 0)) / 4 + 12)
        }
        var total = messages.reduce(0) { $0 + estimate($1) }
        guard total > inputBudget else { return messages }

        var result = messages
        let startIdx = result.first?.role == .system ? 1 : 0
        // Drop oldest non-system turns while preserving the latest user/tool turn.
        while total > inputBudget && result.count - startIdx > 2 {
            let removed = result.remove(at: startIdx)
            total -= estimate(removed)
            // Keep tool-result messages paired with the assistant call that produced them.
            while result.count - startIdx > 2 && result[startIdx].role == .tool {
                let orphan = result.remove(at: startIdx)
                total -= estimate(orphan)
            }
        }
        return result
    }

    private func requireAnswer(_ answer: String) throws -> String {
        let trimmed = answer.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw InferenceError.localFailed("The model returned no assistant text.")
        }
        return trimmed
    }
}
