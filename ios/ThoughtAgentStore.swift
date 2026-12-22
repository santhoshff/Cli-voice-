import Observation
import SwiftUI

/// High-level conversational & execution phase for the assistant.
public enum AgentPhase: String, Sendable {
    case idle = "Ready"
    case listening = "Listening"
    case thinking = "Thinking"
    case searching = "Searching the web"
    case reading = "Reading files"
    case writing = "Drafting output"
    case speaking = "Speaking"

    public var palette: ThoughtOrb.Palette {
        switch self {
        case .idle: .graphite
        case .listening: .siri
        case .thinking: .red
        case .searching: .searching
        case .reading: .reading
        case .writing: .writing
        case .speaking: .siri
        }
    }
}

public struct AgentCanvasItem: Identifiable, Sendable {
    public let id: UUID
    public let title: String
    public let detail: String
    public let timestamp: Date

    public init(id: UUID = UUID(), title: String, detail: String, timestamp: Date = .now) {
        self.id = id
        self.title = title
        self.detail = detail
        self.timestamp = timestamp
    }
}

public protocol ThoughtWorkerProtocol: Sendable {
    func run(
        goal: String,
        progress: @Sendable (AgentPhase, String) async -> Void
    ) async throws -> (spokenSummary: String, card: AgentCanvasItem?)
}

public struct DefaultThoughtWorker: ThoughtWorkerProtocol {
    public init() {}

    public func run(
        goal: String,
        progress: @Sendable (AgentPhase, String) async -> Void
    ) async throws -> (spokenSummary: String, card: AgentCanvasItem?) {
        await progress(.searching, "Searching references for \(goal)")
        try await Task.sleep(for: .milliseconds(900))
        try Task.checkCancellation()

        await progress(.reading, "Inspecting workspace files")
        try await Task.sleep(for: .milliseconds(900))
        try Task.checkCancellation()

        await progress(.writing, "Applying findings")
        try await Task.sleep(for: .milliseconds(900))
        try Task.checkCancellation()

        return (
            spokenSummary: "Done. I placed the summary on your screen.",
            card: AgentCanvasItem(title: "Completed: \(goal)", detail: "Executed multi-step background tools without stalling voice.")
        )
    }
}

/// Reactive state controller binding real-time voice intents and async background tasks to `ThoughtOrb`.
@MainActor
@Observable
public final class ThoughtAgentStore {
    public private(set) var phase: AgentPhase = .idle
    public private(set) var stepLabel: String = "Ready"
    public private(set) var isBusy: Bool = false
    public private(set) var activeTaskDetail: String?
    public private(set) var canvasItems: [AgentCanvasItem] = []

    public var palette: ThoughtOrb.Palette { phase.palette }
    public var showsDots: Bool { phase == .thinking || phase == .searching || phase == .reading || phase == .writing }

    private let worker: any ThoughtWorkerProtocol
    private var workerTask: Task<Void, Never>?
    private var speechTask: Task<Void, Never>?

    public init(worker: any ThoughtWorkerProtocol = DefaultThoughtWorker()) {
        self.worker = worker
    }

    public func submit(utterance: String) {
        let trimmed = utterance.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }

        let lower = trimmed.lowercased()
        if lower == "stop" || lower == "cancel" {
            interrupt()
            return
        }

        if requiresTools(lower) {
            runBackgroundTask(goal: trimmed)
        } else {
            speak(summary: "Got it — \(trimmed)")
        }
    }

    public func interrupt() {
        speechTask?.cancel()
        workerTask?.cancel()
        isBusy = false
        activeTaskDetail = nil
        phase = .idle
        stepLabel = "Stopped"
    }

    private func runBackgroundTask(goal: String) {
        workerTask?.cancel()
        speechTask?.cancel()
        isBusy = true
        phase = .thinking
        stepLabel = phase.rawValue

        workerTask = Task {
            do {
                let result = try await worker.run(goal: goal) { [weak self] nextPhase, detail in
                    await MainActor.run {
                        guard let self, !Task.isCancelled else { return }
                        self.phase = nextPhase
                        self.stepLabel = nextPhase.rawValue
                        self.activeTaskDetail = detail
                    }
                }
                guard !Task.isCancelled else { return }
                if let card = result.card {
                    canvasItems.insert(card, at: 0)
                }
                isBusy = false
                activeTaskDetail = nil
                speak(summary: result.spokenSummary)
            } catch is CancellationError {
                // Cooperative barge-in cancellation
            } catch {
                isBusy = false
                phase = .idle
                stepLabel = "Error"
                activeTaskDetail = error.localizedDescription
            }
        }
    }

    private func speak(summary: String) {
        speechTask?.cancel()
        phase = .speaking
        stepLabel = summary
        speechTask = Task {
            try? await Task.sleep(for: .seconds(2.0))
            guard !Task.isCancelled else { return }
            if !isBusy {
                phase = .idle
                stepLabel = "Ready"
            }
        }
    }

    private func requiresTools(_ lower: String) -> Bool {
        ["search", "research", "read", "file", "write", "edit", "analyze", "build"]
            .contains { lower.contains($0) }
    }
}

/// Ready-to-drop-in SwiftUI screen pairing `ThoughtOrb` + `ThoughtOrb.Pill` with live canvas cards.
public struct ThoughtAgentView: View {
    @State private var store = ThoughtAgentStore()
    @State private var draft = ""

    public init() {}

    public var body: some View {
        VStack(spacing: 16) {
            ThoughtOrb(size: 96, palette: store.palette)

            ThoughtOrb.Pill(
                store.stepLabel,
                palette: store.palette,
                showsDots: store.showsDots
            ) {
                if store.isBusy || store.phase == .speaking {
                    store.interrupt()
                }
            }

            if let detail = store.activeTaskDetail {
                Text(detail)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            List(store.canvasItems) { item in
                VStack(alignment: .leading, spacing: 4) {
                    Text(item.title).font(.headline)
                    Text(item.detail).font(.subheadline).foregroundStyle(.secondary)
                }
            }
            .listStyle(.plain)

            HStack {
                TextField("Ask or run a task…", text: $draft)
                    .textFieldStyle(.roundedBorder)
                Button("Send") {
                    store.submit(utterance: draft)
                    draft = ""
                }
                .buttonStyle(.borderedProminent)
            }
            .padding(.horizontal)
        }
        .padding(.vertical)
    }
}
