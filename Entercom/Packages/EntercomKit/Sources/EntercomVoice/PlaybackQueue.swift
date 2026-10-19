import Foundation

/// The sound device, abstracted so the queue's ordering rules are testable.
@MainActor
public protocol AudioOutput: AnyObject {
    /// Plays mono 16 kHz `samples` starting at frame `from`; calls `onFinish`
    /// when playback ends (naturally or because `pauseClip` stopped it).
    func playClip(_ samples: [Float], from frame: Int, onFinish: @escaping @MainActor () -> Void)
    /// Stops the current clip; returns the absolute frame index reached.
    func pauseClip() -> Int
    /// Speaks `text`; calls `onFinish` when done.
    func speak(_ text: String, onFinish: @escaping @MainActor () -> Void)
    /// Stops the utterance in progress (its `onFinish` may still fire; the
    /// queue ignores it).
    func stopSpeaking()
    /// Called once each time the queue runs dry after playing, so the
    /// output can release what it holds only while sounding (iOS: ducking).
    func playbackDidBecomeIdle()
}

/// Arrival-order playback. Clips never interrupt each other; an urgent
/// utterance (hazard) pauses the current clip, plays, then the clip resumes
/// where it stopped.
@MainActor
public final class PlaybackQueue {
    private enum Item {
        case clip(samples: [Float], from: Int)
        case speech(String)
    }

    private let output: AudioOutput
    private var pending: [Item] = []
    private var current: Item?
    /// Bumped on every start; a finish callback from an older start (e.g.
    /// a clip we paused) is ignored.
    private var generation = 0
    /// How many urgent utterances sit at the head of `pending`. A new urgent
    /// item goes in after them, so hazards keep arrival order among
    /// themselves while still jumping ahead of everything else.
    private var urgentAhead = 0

    public init(output: AudioOutput) {
        self.output = output
    }

    public var isIdle: Bool { current == nil && pending.isEmpty }

    /// Drops everything queued and stops what is sounding: the loop ended or
    /// another went on air (nothing from the old loop plays on), or the
    /// session category is about to change. The output hears
    /// `playbackDidBecomeIdle()` once if anything was playing.
    public func flush() {
        let wasBusy = !isIdle
        pending.removeAll()
        urgentAhead = 0
        // Retire the token first: stopping fires a completion we must ignore.
        generation += 1
        if let item = current {
            current = nil
            switch item {
            case .clip: _ = output.pauseClip()
            case .speech: output.stopSpeaking()
            }
        }
        if wasBusy { output.playbackDidBecomeIdle() }
    }

    public func enqueueClip(_ samples: [Float]) {
        pending.append(.clip(samples: samples, from: 0))
        playNextIfIdle()
    }

    public func enqueueSpeech(_ text: String, urgent: Bool) {
        guard urgent else {
            pending.append(.speech(text))
            return playNextIfIdle()
        }
        switch current {
        case .clip(let samples, _):
            // Retire the clip's token first: stopping a player fires its
            // completion (now or later via a main-actor hop); either way the
            // stale token makes it a no-op rather than a finish.
            current = nil
            generation += 1
            let reached = output.pauseClip()
            pending.insert(contentsOf: [.speech(text), .clip(samples: samples, from: reached)], at: urgentAhead)
        case .speech, nil:
            // Right after the utterance in progress and any earlier hazards.
            pending.insert(.speech(text), at: urgentAhead)
        }
        urgentAhead += 1
        playNextIfIdle()
    }

    private func playNextIfIdle() {
        guard current == nil, !pending.isEmpty else { return }
        let item = pending.removeFirst()
        if urgentAhead > 0 { urgentAhead -= 1 }
        current = item
        generation += 1
        let token = generation
        let done: @MainActor () -> Void = { [weak self] in self?.finished(token) }
        switch item {
        case .clip(let samples, let from): output.playClip(samples, from: from, onFinish: done)
        case .speech(let text): output.speak(text, onFinish: done)
        }
    }

    private func finished(_ token: Int) {
        guard token == generation, current != nil else { return }
        current = nil
        playNextIfIdle()
        if isIdle { output.playbackDidBecomeIdle() }
    }
}
