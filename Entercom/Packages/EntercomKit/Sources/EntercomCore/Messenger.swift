import Foundation

/// A neighbour as the message layer sees it. `nodeId` comes from the link
/// itself when the transport names its peer (`LinkInfo.peer`), else from the
/// peer's hello; `name` always comes from hello. Both nil until known. In a
/// sealed loop a peer is listed only once its hello has verified the link
/// (see `Messenger`, "Verified links"), so both are always set there.
public struct Peer: Sendable, Equatable {
    public var link: LinkID
    public var nodeId: NodeID?
    public var name: String?

    public init(link: LinkID, nodeId: NodeID? = nil, name: String? = nil) {
        self.link = link
        self.nodeId = nodeId
        self.name = name
    }
}

public enum MessengerEvent: Sendable, Equatable {
    /// Full current peer list (direct links only; sealed: verified ones),
    /// in link-up order (sealed: verification order).
    case peersChanged([Peer])
    /// A voice clip, preset, loop config or loop end, deduplicated. `from`
    /// is the direct link it arrived on — for a relayed message that is the
    /// relay, not the originator; `envelope.senderId` names the originator.
    case received(Envelope, from: Peer)
    /// Everyone heard across the mesh, nearest first. Emitted when
    /// membership, a name, hops or a signal-age segment count changes — not
    /// on every refresh of `lastHeard`.
    case rosterChanged([RosterEntry])
    /// Delivery of one of our own reliable messages (`msgId` from its
    /// `BroadcastResult`): emitted once at send with `acked` 0, then on each
    /// rider's first ACK. `expected` is the riders heard within the last
    /// minute when it was sent, plus any other rider that has since acked —
    /// a rider who acks was a recipient, so `acked` never exceeds `expected`.
    case delivery(msgId: UInt64, acked: Int, expected: Int)
}

public struct BroadcastResult: Sendable, Equatable {
    /// The new envelope's ID: matches later `.delivery` events for it.
    public var msgId: UInt64
    /// Live links it was handed to.
    public var attempted: Int
    /// Links whose transport took it (not an end-to-end ACK).
    public var delivered: Int
}

/// Flood-relay message layer: sends to every live link, deduplicates
/// inbound, exchanges link-local hellos, relays everything else while `ttl`
/// lasts, floods presence, keeps the roster, and hands typed messages up.
///
/// **Relay rule.** A new message (not a hello) with `ttl > 1` is relayed at
/// most once, with `ttl − 1`, after a random wait in `relayDelayRange`:
/// - every copy that arrives is remembered with its link (duplicates too),
///   and no link a copy came in on is sent to — that neighbour has it. The
///   hold is what makes this prune: duplicates arriving during it mark more
///   links as served, and targets are chosen only when it ends;
/// - the link to the originator itself (a direct peer with that node ID) is
///   never sent to;
/// - **neighbour coverage**: if the first copy arrived from neighbour U (live,
///   not a replay), links to nodes U lists as its own neighbours are skipped.
///   U sent the message to every link of its own (minus ones it knew were
///   served or covered, which hold it anyway), so they have it. Each node
///   learns its direct neighbours' neighbour lists from their presence
///   (`Presence`), forgets a list when that neighbour's link drops, and
///   ignores one older than `Roster.maxAge`. A target whose node is unknown,
///   or an upstream whose list is unknown, is never skipped. A replayed first
///   copy went to one link only, so it covers nobody. Each node also floods
///   a presence shortly after losing a link, so neighbours stop counting on
///   a link that is gone.
///
/// There is deliberately no count-based cancellation ("stay quiet after N
/// duplicates"): a node with four or more neighbours can hear N duplicates
/// while one neighbour is reachable only through it, and cancelling would
/// strand that rider. Neighbour coverage is safe where counting was not: it
/// only skips nodes a specific upstream node is known to have sent to.
///
/// Why: plain "forward once to every other link" makes a fully connected
/// group of N send (N−1)² copies of every message (25 for six riders), all
/// on the same air. Served-link pruning trims that while every rider is
/// still reached.
///
/// **Forward compatibility.** Frames are decoded header-first, so a message
/// type from a newer build is still deduplicated, refreshes its sender in
/// the roster and is relayed by the same rule — it just isn't delivered.
///
/// **Ordering.** Relays wait independently random delays, and different
/// paths have different lengths, so two messages from the same sender may
/// arrive in a different order than they were sent. Nothing reorders them.
///
/// Sends to several links (broadcast or relay) go out concurrently; each
/// transport keeps its own per-link FIFO order.
///
/// **Reliable tier.** Reliable types (`MessageType.isReliable`: presets,
/// loop configs, loop ends) are
/// acknowledged: a node that delivers one for the first time sends an `ack`
/// naming its msgId — over the direct link with ttl 1 when the originator is
/// a direct peer, else flooded with ttl = hops the message travelled + 1 —
/// batching ACKs made within `ackWindow` into envelopes of up to
/// `Ack.maxIds`. The original sender — the only node holding that msgId in
/// its sent table — counts distinct ackers and reports them as `.delivery`
/// events. There are no retries: re-sending the same msgId
/// can't get past nodes that already have it (dedup), so it would never
/// reach a rider who missed it. Voice and control traffic stay best-effort.
///
/// **Store-and-forward.** Instead, every node keeps each reliable envelope
/// it originates or delivers for `reliableRetention` (at most
/// `reliableCapacity`), and when a new link's peer says hello it replays
/// them, newest first and `replayPacing` apart, to that link only — all but
/// those the peer is known to hold (each stored message keeps a holder set:
/// originator, sender, relay/replay targets, ackers overheard). A newly
/// formed link is exactly when a rider cut off by a partition becomes
/// reachable. A replay stops once its link drops or comes back up (a
/// per-link generation), so a flapping link never runs two at once. Replayed
/// frames are relays (`ttl − 1` from the stored ttl), so the receiver
/// handles them like any frame: dedup drops what it has, and anything new
/// is delivered, acked, stored and relayed on into its side of the mesh.
/// Replayed frames carry `Envelope.replayedFlag` (kept by later relays), and
/// neither they nor frames more than `liveMaxOriginAge` old by origin
/// timestamp refresh the roster: a carried message is no sign of life.
///
/// **Sealing (M3).** Given a `PayloadSealer` (the loop's `LoopCipher`), every
/// payload we originate — hello, presence, ACK, preset, clip, loop config —
/// is sealed against its final header, and every inbound frame is opened
/// before anything else looks at it (dedup, arrivals, roster, relay). A
/// frame that doesn't open (another loop, tampered, stale, unsealed) is
/// dropped and counted in `sealFailures`; it never reaches dedup, so a
/// forged copy can't suppress the genuine one. Relays and replays forward
/// the sealed bytes untouched (only ttl, CRC and the replayed flag change,
/// which the sealer leaves out of its authentication), so relays never need
/// to re-seal. Without a sealer everything is plaintext, as in M1/M2.
///
/// **Verified links (sealed).** The node a radio names for a link
/// (`LinkInfo.peer`: BLE CTRL, MPC display name) is a claim anyone with the
/// public loop tag can make. So a sealed messenger keeps a new link out of
/// `peers` — no `peersChanged`, sends, relays, ACK routing, holders, hops,
/// coverage or replays — until that node's hello opens on it, and reads
/// nothing but hellos from it meanwhile (other frames are ignored before
/// dedup, counted in `unverifiedFrames`). A sealed hello carries the
/// recipient's node ID (`Hello.payload(displayName:recipient:)`); it
/// verifies the link only if it is addressed to us and its authenticated
/// `senderId` is the node the radio claimed. Otherwise it is counted in
/// `rejectedHellos` and the link stays unverified — a later valid hello can
/// still verify it, so a stranger sharing a logical link (composite) can't
/// lock the real node out. A hello captured on X's link to Y can't verify a
/// stranger's link to anyone but Y, and Y's dedup and the freshness rule
/// stop it there. `isVerified` exposes the result to radios
/// (`BLETransport.setVerifiedCheck`). A link the radio doesn't name gets
/// our hello only after its node's hello has verified it.
///
/// **Hello retry.** A radio may drop the first frames of a link (MPC before
/// its own `.connected`; a composite link that hides the second radio's
/// linkUp), and a lost hello leaves the other side unverified for good. So
/// each link with a named peer (or, unnamed, once it verifies) runs one
/// retry task: first a round of `helloAttempts` hellos in all,
/// `helloRetryInterval` apart, then back-off resends (2 s, 4 s … capped at
/// `helloBackoffCap`) while the total stays within `helloGiveUp` of the
/// task's start. It resends while the link is unverified — and, on the
/// back-off resends only, while it is verified but its peer hasn't sent us
/// anything but hellos (it may still lack ours; a healthy peer's link-up
/// presence confirms it well within the first round). linkDown, a new
/// linkUp on the link, or the transport stopping cancels it. A hello
/// arriving on a link already verified for that node — the peer is still
/// waiting for ours — is answered with ours, at most once per
/// `helloAnswerInterval` per link. Each hello we send on a link we have
/// verified (answer or back-off resend) is followed by a ttl-1 presence on
/// that link alone, so a peer it verifies is confirmed at once. An answered
/// hello also proves the peer dropped whatever we replayed to it meanwhile
/// (unverified link), so the holder claims that replay made for it are
/// undone and the catch-up runs again behind our answer — or, if a
/// catch-up to that link is still running, once it ends (one running, at
/// most one queued). A back-off resend on a verified, unconfirmed link does
/// the same: the peer hasn't verified us, so it dropped what we sent. To
/// save airtime, while our retry task runs on a link its peer hasn't
/// confirmed, an answer only undoes claims and marks a catch-up due; it
/// starts at our next back-off resend, when the peer confirms, when the
/// task ends, or — answered in our 1 s round — once the peer's hellos go
/// quiet for `helloQuietInterval`. A one-way link thus costs about one
/// catch-up per back-off resend. Claims are kept only for stored messages,
/// at most as many as the store holds.
///
/// **Freshness.** A sealer rejects authentic frames older than its window
/// (`LoopCipher`: 14 min, or 2 min ahead), so dedup must remember a msgId at
/// least that long after first sight — window plus future skew — or a frame
/// captured and replayed after eviction would be delivered again. Hence
/// `dedupRetention` (17 min) and a `dedupCapacity` (16 384) no real loop
/// fills inside it: only frames that opened are inserted, so strangers can't
/// flush it. Store-and-forward replays stay younger than the window
/// (`reliableMaxOriginAge` + skew = 11 min). Non-reliable frames don't need
/// that window at all: sealed, they are dropped once older than
/// `liveMaxOriginAge` (2 min), and a presence counts only if it is newer than
/// the last one heard from its sender (a per-sender high-water mark for
/// roster and coverage). Every frame dropped for its age, here or by the
/// sealer, is counted in `staleFrames`: a steady climb means some rider's
/// clock (or ours) is off — the UI's "check your clock" hint.
public actor Messenger {
    /// TTL on our own broadcasts; also the radius of the mesh in hops.
    public static let defaultTTL: UInt8 = 8
    /// How often presence is flooded (and the roster swept) by `run()`.
    public static let presenceInterval: Duration = .seconds(10)
    /// Bounds of the random wait before relaying a new message.
    public static let relayDelayRange: ClosedRange<Duration> = .milliseconds(20) ... .milliseconds(150)
    /// Wait between a link coming up and the (single, coalesced) presence it triggers.
    public static let defaultLinkUpPresenceDelay: Duration = .milliseconds(1500)
    /// Gap between frames replayed to a newly linked neighbour.
    public static let defaultReplayPacing: Duration = .milliseconds(10)
    /// Gap between hello resends on an unverified link (see "Hello retry").
    public static let helloRetryInterval: Duration = .seconds(1)
    /// Hellos sent on an unverified link in all, the first included.
    public static let helloAttempts = 10
    /// Longest back-off between hello resends once the 1 s round is over.
    public static let helloBackoffCap: Duration = .seconds(30)
    /// No hello resends on a link this long after it came up.
    public static let helloGiveUp: Duration = .seconds(120)
    /// A peer silent this long after we answered its hello (in our 1 s
    /// round) has verified us: longer than its 1 s retry gap, and than its
    /// first back-off gap (2 s), so a still-waiting peer is never mistaken.
    public static let helloQuietInterval: Duration = .milliseconds(2500)
    /// Least time between answers to hellos on one verified link.
    public static let helloAnswerInterval: TimeInterval = 2
    /// How long ACKs are gathered (per destination: one direct peer, or the
    /// flood) before going out together in one envelope. A replay delivers
    /// many presets back to back; this turns their ACKs into one message.
    public static let defaultAckWindow: Duration = .milliseconds(300)
    /// Bounds of the random extra wait added to each ACK batch, so riders
    /// who received the same frame at once don't all transmit at once.
    public static let ackJitterRange: ClosedRange<Duration> = .zero ... .milliseconds(300)
    /// How long reliable messages are tracked for ACKs: long enough for a
    /// rider who rode out of range to come back, short enough that a stale
    /// "hazard" isn't news.
    public static let reliableRetention: TimeInterval = 10 * 60
    /// Most reliable messages tracked at once; the oldest is dropped first.
    public static let reliableCapacity = 200
    /// How far apart two riders' wall clocks may be before a reliable
    /// message's origin timestamp is held against it.
    public static let clockSkewAllowance: TimeInterval = 30
    /// A reliable message older than this by its origin timestamp is dead:
    /// not delivered, stored, acked, relayed or replayed. Ageing by origin
    /// (not by when a node got it) means carrying it node to node can't
    /// extend its life.
    public static let reliableMaxOriginAge: TimeInterval = reliableRetention + clockSkewAllowance
    /// The live window, by origin timestamp (default; injectable via `init`).
    /// A frame older than this is no sign of life from its sender, so it
    /// doesn't refresh the roster — a reliable one is still delivered (it
    /// was carried, not heard live). In a sealed loop a non-reliable frame
    /// (hello, presence, ACK, voice) older than this is dropped outright,
    /// before dedup: it is either a replay or from a clock far off, and the
    /// cipher's own 14-min window would otherwise let a captured clip or
    /// presence be played to a node that hasn't seen it. Two minutes covers
    /// a relay chain's delays plus clock skew between riders.
    public static let liveMaxOriginAge: TimeInterval = 2 * 60
    /// How long the shared dedup remembers a msgId: longer than a sealed
    /// frame stays openable (14 min + 2 min future skew, see the type doc).
    public static let dedupRetention: TimeInterval = 17 * 60
    /// Most msgIds the shared dedup holds: ~16 messages a second for all of
    /// `dedupRetention`, far beyond a loop of walkie-talkies.
    public static let dedupCapacity = 16_384
    /// The reliable-only dedup: outlives every reliable message
    /// (`reliableMaxOriginAge`) and, like the shared one, the sealing window.
    public static let reliableDedupRetention: TimeInterval = 17 * 60
    /// Riders whose roster entry shows at least this many signal-age bars
    /// (heard within the last minute) are expected to ACK. Riders gone
    /// silent longer are not counted against delivery.
    static let expectedMinSegments = 2
    /// Most msgIds the reliable-only dedup holds.
    static let reliableDedupCapacity = 2048
    /// Most ttl-1 first copies remembered (sealed), and for how long: a
    /// minute is plenty for the genuine copy to catch up.
    static let lowTTLCapacity = 256
    static let lowTTLMaxAge: TimeInterval = 60

    /// Real-time sleep, the default for `sleep`. Via `Task.sleep(nanoseconds:)`:
    /// with this toolchain (Xcode's Swift 6.2), `Task.sleep(for:)` reached
    /// through a stored async closure corrupts the task allocator ("freed
    /// pointer was not the last allocation", SIGBUS). The default is also
    /// called directly, never through a stored closure made from this
    /// function: that conversion crashed the same way (misaligned
    /// continuation, SIGBUS) once the actor's layout changed.
    public static func realSleep(_ duration: Duration) async {
        let (seconds, attoseconds) = duration.components
        let nanoseconds = max(0, seconds) * 1_000_000_000 + attoseconds / 1_000_000_000
        try? await Task.sleep(nanoseconds: UInt64(nanoseconds))
    }

    /// A uniformly random delay within `relayDelayRange`, at millisecond resolution.
    public static func randomRelayDelay() -> Duration { random(in: relayDelayRange) }

    /// A uniformly random delay within `ackJitterRange`, at millisecond resolution.
    public static func randomAckJitter() -> Duration { random(in: ackJitterRange) }

    private static func random(in range: ClosedRange<Duration>) -> Duration {
        let low = range.lowerBound.components, high = range.upperBound.components
        let lowMs = Int(low.seconds) * 1000 + Int(low.attoseconds / 1_000_000_000_000_000)
        let highMs = Int(high.seconds) * 1000 + Int(high.attoseconds / 1_000_000_000_000_000)
        return .milliseconds(Int.random(in: lowMs...highMs))
    }

    /// Hops an envelope has travelled, from its remaining `ttl`: 1 = direct
    /// neighbour. Clamped to 1…`defaultTTL` for out-of-range ttls from
    /// foreign or older builds.
    public static func hops(ttl: UInt8) -> Int {
        let ttl = Int(ttl), maxTTL = Int(defaultTTL)
        return min(max(maxTTL - ttl + 1, 1), maxTTL)
    }

    public nonisolated let nodeId: NodeID
    public nonisolated let events: AsyncStream<MessengerEvent>
    private let continuation: AsyncStream<MessengerEvent>.Continuation

    private let transport: Transport
    private let displayName: String
    private let monotonicSeconds: @Sendable () -> TimeInterval
    private let wallClockMillis: @Sendable () -> UInt64
    private let relayDelay: @Sendable () -> Duration
    private let presencePeriod: Duration
    private let linkUpPresenceDelay: Duration
    private let runsPresenceTimer: Bool
    private let replayPacing: Duration
    private let ackWindow: Duration
    private let ackJitter: @Sendable () -> Duration
    /// Every wait but the presence timer's: relay, link-up presence, ACK
    /// window, replay pacing. Tests drive it from a virtual clock; nil =
    /// `realSleep`, called directly (see there).
    private nonisolated let sleeper: (@Sendable (Duration) async -> Void)?

    /// Verified links only (every link, without a sealer): everything —
    /// `peersChanged`, sends, relays, ACK routing, holders, hops, coverage,
    /// replays — looks only here.
    private var peers: [LinkID: Peer] = [:]
    private var order: [LinkID] = []
    /// Sealed: links that are up but not yet verified, with the node their
    /// radio claims (nil if it named none). Only a hello is read from them.
    private var unverified: [LinkID: NodeID?] = [:]
    /// Bumped (from one counter, so never reused) each time a link comes
    /// up. A replay started for one incarnation of a link stops as soon as
    /// the link has dropped or come back as another: a flap must not leave
    /// two replays running to the same link.
    private var linkGenerations: [LinkID: UInt64] = [:]
    private var lastGeneration: UInt64 = 0
    private let helloRetry: Duration?
    /// When we last answered a hello on a verified link (rate limit).
    private var helloAnswers: [LinkID: TimeInterval] = [:]
    /// msgIds sent on each link (replayed, broadcast or relayed) and
    /// counted as held by its peer before the peer had shown it verified
    /// us; undone if it turns out it hadn't (it dropped them).
    private var replayClaims: [LinkID: Set<UInt64>] = [:]
    /// Links whose peer has sent us something other than a hello: it only
    /// sends on links it has verified, so it holds what we send there.
    private var peerConfirmed: Set<LinkID> = []
    /// `run()` ended (transport stopped): retries stop.
    private var stopped = false
    private var dedup = DedupCache(capacity: Messenger.dedupCapacity, maxAge: Messenger.dedupRetention)
    /// Reliable msgIds only, kept longer than any reliable message lives
    /// (`reliableMaxOriginAge`), so other traffic pushing one out of the
    /// shared `dedup` can't make it look new when a neighbour replays it.
    private var reliableDedup = DedupCache(
        capacity: Messenger.reliableDedupCapacity, maxAge: Messenger.reliableDedupRetention
    )
    /// Seals our payloads and opens everyone's; nil = plaintext.
    private let sealer: (any PayloadSealer)?
    /// Links each recent message arrived on, so relays skip them.
    private var arrivals = ArrivalLinks()
    /// Sealed: msgIds whose first copy arrived with ttl 1 from a relay
    /// (true until a copy with ttl to spare has been relayed). A minute is
    /// plenty for the genuine copy to catch up.
    private var lowTTLFirstCopies = ExpiringStore<Bool>(
        capacity: Messenger.lowTTLCapacity, maxAge: Messenger.lowTTLMaxAge
    )
    /// Each direct neighbour's own neighbours, from its latest presence, when
    /// that was heard, and the presence's origin timestamp (so an older one
    /// arriving late can't overwrite it): the nodes it sends every relay to.
    private var coverage: [NodeID: (nodes: Set<NodeID>, heardAt: TimeInterval, sentMillis: UInt64)] = [:]
    /// Lock-guarded copy of what `isSolePath` needs, readable off the actor.
    private let reachability: ReachabilityView
    /// A link-up presence is scheduled; further link-ups share it.
    private var linkUpPresencePending = false
    private var roster: Roster
    /// What the last `rosterChanged` showed, to suppress no-op events.
    private var publishedRoster: [RosterSignature] = []
    /// Reliable envelopes to replay, by msgId, with the ttl they arrived
    /// with (`defaultTTL` for our own) and who is known to hold them. Aged
    /// by origin timestamp.
    private var replayStore = ExpiringStore<StoredFrame>(
        capacity: Messenger.reliableCapacity, maxAge: Messenger.reliableMaxOriginAge
    )
    /// Each link's hello retry task (see "Hello retry"), cancelled on
    /// linkDown, a new linkUp, or stop.
    private var helloRetryTasks: [LinkID: Task<Void, Never>] = [:]
    /// Links whose hello retry task is running and whose peer hasn't
    /// confirmed them, by generation. Answers then only undo claims and
    /// mark a catch-up due (`catchUpDue`). It starts at our next back-off
    /// resend, when the peer confirms, when the task ends, or — for an
    /// answer during our 1 s round — once the peer's hellos go quiet for
    /// `helloQuietInterval` (it verified us; a one-way peer keeps saying
    /// hello every second). So a one-way link costs one catch-up per
    /// back-off resend, not one per answer as well.
    private var deferCatchUps: [LinkID: UInt64] = [:]
    /// Links whose retry task is still in its 1 s round, by generation.
    private var inHelloRound: [LinkID: UInt64] = [:]
    /// Authentic hellos heard on each link, so a quiet check can tell
    /// whether the peer said hello again.
    private var peerHellos: [LinkID: Int] = [:]
    /// A hello was answered (claims undone) while catch-ups were deferred:
    /// one is due when the deferral ends, by generation.
    private var catchUpDue: [LinkID: UInt64] = [:]
    /// The link generation each running catch-up replay serves.
    private var replaying: [LinkID: UInt64] = [:]
    /// A hello was answered during that link's running catch-up (claims
    /// undone): the catch-up runs again when it ends, for this generation.
    private var replayAgain: [LinkID: UInt64] = [:]
    /// Our hello on each link, so that link's replay can follow it.
    private var hellos: [LinkID: Task<Void, Never>] = [:]
    /// Our ACKs not yet sent, by destination (see `queueAck`).
    private var pendingAcks: [AckRoute: AckBatch] = [:]
    /// Our own reliable messages awaiting ACKs, by msgId.
    private var sentReliable = ExpiringStore<DeliveryTracking>(
        capacity: Messenger.reliableCapacity, maxAge: Messenger.reliableRetention
    )
    /// Set by the first `run()`: `transport.events` is single-consumer, so a
    /// second concurrent iteration would split events between two loops.
    private var running = false
    /// Wall-clock time of the last presence period (`tickPresence`), for
    /// `tickPresenceIfDue`. Wall clock, not `monotonicSeconds`: uptime stops
    /// while a locked phone sleeps between Bluetooth wakes, and the
    /// neighbours' 10 s cadence does not.
    private var lastPresenceTickMillis: UInt64?

    /// Frames dropped for failing envelope or payload decoding.
    public private(set) var droppedFrames = 0
    /// Sealed hellos that opened but didn't verify their link: addressed to
    /// another node, or from a node other than the one the radio named.
    /// The link stays unverified; a later valid hello can still verify it.
    public private(set) var rejectedHellos = 0
    /// Hellos resent by a link's retry task (see "Hello retry"): on an
    /// unverified link, or on back-off on a verified one its peer hasn't
    /// confirmed. Answers to the peer's hellos are counted in `helloAnswersSent`.
    public private(set) var helloRetries = 0
    /// msgIds currently claimed for `link`'s peer (see `replayClaims`).
    func replayClaimCount(on link: LinkID) -> Int { replayClaims[link]?.count ?? 0 }
    /// Catch-up replays started (each link's first, and re-runs).
    private(set) var catchUpsStarted = 0
    /// Hellos sent back for a hello on an already-verified link.
    public private(set) var helloAnswersSent = 0
    /// Frames other than hello that arrived on a not-yet-verified link and
    /// were ignored (before dedup, so they can't burn a msgId).
    public private(set) var unverifiedFrames = 0
    /// Authentic frames dropped for their origin timestamp: refused by the
    /// sealer as `.stale`, non-reliable ones older than the live window
    /// (sealed), and dead reliable ones. Grows steadily when a rider's clock
    /// (or ours) is minutes off: what a "check your clock" hint watches.
    public private(set) var staleFrames = 0
    /// Origin timestamp of the newest presence heard from each node: an
    /// older one (captured and replayed, or overtaken on another path)
    /// touches neither roster nor coverage.
    private var presenceMillis: [NodeID: UInt64] = [:]
    private let liveWindow: TimeInterval
    /// Frames whose payload didn't open, by reason (sealed messengers only).
    /// Not part of `droppedFrames`: another loop's traffic nearby is normal.
    public private(set) var sealFailures: [PayloadSealError: Int] = [:]
    /// Largest payload `broadcast` accepts: the envelope's limit less the
    /// sealer's overhead (a 10 s voice clip is ~13 KB, well inside).
    public nonisolated let maxPayload: Int
    /// Frames taken off the transport so far. Lets tests tell when a node has
    /// caught up with everything its radio delivered.
    private(set) var framesHandled = 0
    /// Transport events (link changes and frames) taken off so far.
    private(set) var eventsHandled = 0
    /// Relay, hello, presence, ACK and replay tasks spawned but not yet
    /// finished, plus broadcasts in progress. Lets tests wait for a node to
    /// go quiet without sleeping a fixed time, and lets a simulator tell
    /// that every unfinished task is parked in `sleep`.
    private(set) var pendingTasks = 0

    /// - Parameters:
    ///   - monotonicSeconds: clock for dedup ageing and the roster's signal age.
    ///   - relayDelay: wait before each relay; `randomRelayDelay()` by default.
    ///   - presenceInterval: period of the presence timer `run()` drives.
    ///   - linkUpPresenceDelay: how long after a link comes up the coalesced
    ///     presence goes out.
    ///   - runsPresenceTimer: whether `run()` floods presence every
    ///     `presenceInterval`. Tests turn it off and call `tickPresence()`.
    ///   - ackWindow: how long ACKs to one destination are gathered into one envelope.
    ///   - ackJitter: extra random wait per ACK batch; `randomAckJitter()` by default.
    ///   - sleep: how every wait except the presence timer's is slept
    ///     (`realSleep` when nil); a simulator can run them on virtual time.
    ///   - sealer: seals every payload we send and opens every one we get
    ///     (the loop's `LoopCipher`); nil sends and accepts plaintext.
    ///   - liveMaxOriginAge: the live window (see the static of that name).
    ///   - helloRetry: gap between hello resends on an unverified link
    ///     (see "Hello retry"); nil sends one hello only.
    public init(
        nodeId: NodeID,
        displayName: String,
        transport: Transport,
        monotonicSeconds: @escaping @Sendable () -> TimeInterval = { ProcessInfo.processInfo.systemUptime },
        wallClockMillis: @escaping @Sendable () -> UInt64 = { UInt64(Date().timeIntervalSince1970 * 1000) },
        relayDelay: @escaping @Sendable () -> Duration = { Messenger.randomRelayDelay() },
        presenceInterval: Duration = Messenger.presenceInterval,
        linkUpPresenceDelay: Duration = Messenger.defaultLinkUpPresenceDelay,
        runsPresenceTimer: Bool = true,
        replayPacing: Duration = Messenger.defaultReplayPacing,
        ackWindow: Duration = Messenger.defaultAckWindow,
        ackJitter: @escaping @Sendable () -> Duration = { Messenger.randomAckJitter() },
        sleep: (@Sendable (Duration) async -> Void)? = nil,
        sealer: (any PayloadSealer)? = nil,
        liveMaxOriginAge: TimeInterval = Messenger.liveMaxOriginAge,
        helloRetry: Duration? = Messenger.helloRetryInterval
    ) {
        self.helloRetry = helloRetry
        self.nodeId = nodeId
        self.displayName = displayName
        self.transport = transport
        self.monotonicSeconds = monotonicSeconds
        self.wallClockMillis = wallClockMillis
        self.relayDelay = relayDelay
        self.presencePeriod = presenceInterval
        self.linkUpPresenceDelay = linkUpPresenceDelay
        self.runsPresenceTimer = runsPresenceTimer
        self.replayPacing = replayPacing
        self.ackWindow = ackWindow
        self.ackJitter = ackJitter
        sleeper = sleep
        self.sealer = sealer
        liveWindow = liveMaxOriginAge
        maxPayload = Envelope.maxPayload - (sealer?.overhead ?? 0)
        roster = Roster(localNode: nodeId)
        reachability = ReachabilityView(now: monotonicSeconds)
        (events, continuation) = AsyncStream.makeStream(of: MessengerEvent.self)
    }

    /// Whether `node` would be cut off from us if our direct link to it (or
    /// the one we might open) were the one to go: true unless `node` is a
    /// direct neighbour or in the roster, *and* another direct neighbour's
    /// fresh presence lists it as its own neighbour.
    ///
    /// Nonisolated and lock-backed, so a radio's connection manager can ask
    /// synchronously on its own queue (`BLETransport.setSolePathCheck`)
    /// before dropping or skipping a link. It errs towards true: a node with
    /// no neighbour information is treated as reachable only through us.
    public nonisolated func isSolePath(_ node: NodeID) -> Bool { reachability.isSolePath(node) }

    /// Whether we hold a verified direct link to `node`: in a sealed loop,
    /// one on which `node`'s own hello, addressed to us, has opened (see
    /// "Verified links"); without a sealer, any link the radio or a hello
    /// named as `node`. Nonisolated and lock-backed like `isSolePath`, so a
    /// radio can ask on its own queue (`BLETransport.setVerifiedCheck`):
    /// BLE refuses a second central for a node only when this is true, so a
    /// stranger who claimed the node first can't lock the real one out.
    public nonisolated func isVerified(_ node: NodeID) -> Bool { reachability.isLinked(node) }

    /// Consumes transport events until the transport stops, then finishes
    /// `events`. Also drives the presence timer for exactly that long. Call
    /// once, from a long-lived Task.
    public func run() async {
        guard !running else { return }
        running = true
        // The timer's first period starts now: no presence on the very first event.
        if lastPresenceTickMillis == nil { lastPresenceTickMillis = wallClockMillis() }
        let timer: Task<Void, Never>? = runsPresenceTimer ? Task {
            while true {
                do { try await Task.sleep(for: self.presencePeriod) } catch { return } // cancelled
                // Skips a period only if a wake (`handle`) ran one in the
                // last half of it, so the gap stays under 1.5 periods.
                await self.tickPresenceIfDue(within: self.presencePeriod / 2)
            }
        } : nil
        for await event in transport.events {
            await handle(event)
        }
        stopped = true
        timer?.cancel()
        for task in helloRetryTasks.values { task.cancel() }
        helloRetryTasks = [:]
        continuation.finish()
    }

    public var currentPeers: [Peer] { order.compactMap { peers[$0] } }

    /// The roster as of now (same content `rosterChanged` would carry).
    public var currentRoster: [RosterEntry] { roster.entries(now: monotonicSeconds()) }

    /// One presence period: sweeps the roster (publishing ageing bars and
    /// losses), then floods our presence. `run()` calls it every
    /// `presenceInterval`; tests call it directly.
    public func tickPresence() async {
        lastPresenceTickMillis = wallClockMillis()
        roster.sweep(now: monotonicSeconds())
        publishRosterIfChanged()
        await broadcastPresence()
    }

    /// Runs a presence period (`tickPresence`) unless one ran within the
    /// last `presenceInterval`; returns whether it did. M4 locked phone:
    /// with the screen locked and no audio I/O the app is suspended between
    /// Bluetooth events, and the presence timer sleeps with it. Every
    /// transport event wakes us for ~10 s, so with the timer running
    /// `run()` calls this on each one, and our presence keeps the
    /// neighbours' cadence however the wakes fall — at most one per
    /// interval however many wakes. The app may call it on its own wakes too.
    @discardableResult
    public func tickPresenceIfDue() async -> Bool {
        await tickPresenceIfDue(within: presencePeriod)
    }

    @discardableResult
    private func tickPresenceIfDue(within period: Duration) async -> Bool {
        guard presenceDue(within: period) else { return false }
        await tickPresence()
        return true
    }

    /// No presence period ran in the last `period` (or the clock went back).
    private func presenceDue(within period: Duration) -> Bool {
        guard let last = lastPresenceTickMillis else { return true }
        let now = wallClockMillis()
        guard now >= last else { return true }
        let periodMillis = UInt64(period.components.seconds) * 1000
            + UInt64(period.components.attoseconds / 1_000_000_000_000_000)
        return now - last >= periodMillis
    }

    /// Sends one message, with `defaultTTL`, to every live link. A reliable
    /// type is tracked for ACKs (see `MessengerEvent.delivery`) before it
    /// goes out, so no ACK can arrive ahead of its tracking entry.
    @discardableResult
    public func broadcast(_ type: MessageType, payload: Data) async throws -> BroadcastResult {
        // Counted like a spawned task while it sends.
        pendingTasks += 1
        defer { pendingTasks -= 1 }
        guard payload.count <= maxPayload else { throw Envelope.EncodeError.payloadTooLarge(payload.count) }
        let envelope = try sealed(Envelope(
            type: type, ttl: Self.defaultTTL, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: payload
        ))
        let frame = try envelope.encoded()
        let now = monotonicSeconds()
        _ = dedup.insertIfNew(envelope.msgId, now: now)
        if type.isReliable {
            _ = reliableDedup.insertIfNew(envelope.msgId, now: now)
            track(envelope.msgId, now: now)
            // Stored sealed, exactly as sent: replays forward these bytes.
            store(envelope, holders: [nodeId], now: now, age: 0)
        }

        let targets = order
        // A failed link is reported via the count, never retried.
        let delivered = await send(frame, to: targets)
        if type.isReliable { addHolders(of: envelope.msgId, on: delivered, sent: true) }
        return BroadcastResult(msgId: envelope.msgId, attempted: targets.count, delivered: delivered.count)
    }

    /// `envelope` as it goes on the air: its payload sealed against its own
    /// final header (payloadLen = sealed length) when we have a sealer.
    private func sealed(_ envelope: Envelope) throws -> RawEnvelope {
        var raw = RawEnvelope(envelope)
        guard let sealer else { return raw }
        let header = try raw.header(payloadLength: envelope.payload.count + sealer.overhead)
        raw.payload = try sealer.seal(payload: envelope.payload, header32: header)
        return raw
    }

    /// Sends `frame` to every link in `links` at once, so one link's
    /// backpressure doesn't hold up the rest. Returns the links that took it.
    private func send(_ frame: Data, to links: [LinkID]) async -> [LinkID] {
        let transport = transport
        return await withTaskGroup(of: LinkID?.self) { group in
            for link in links {
                group.addTask { (try? await transport.send(frame, to: link)) != nil ? link : nil }
            }
            var delivered: [LinkID] = []
            for await link in group { if let link { delivered.append(link) } }
            return delivered
        }
    }

    // MARK: - Inbound

    private func handle(_ event: TransportEvent) async {
        eventsHandled += 1
        // A wake (see `tickPresenceIfDue`): off the event path, so a slow
        // send can't hold up the frames behind it.
        if runsPresenceTimer, !stopped, presenceDue(within: presencePeriod) {
            lastPresenceTickMillis = wallClockMillis()
            pendingTasks += 1
            Task {
                await self.tickPresence()
                self.taskFinished()
            }
        }
        switch event {
        case .linkUp(let info):
            lastGeneration += 1
            linkGenerations[info.id] = lastGeneration
            replayClaims[info.id] = nil
            peerConfirmed.remove(info.id)
            helloRetryTasks.removeValue(forKey: info.id)?.cancel()
            replayAgain[info.id] = nil
            deferCatchUps[info.id] = nil
            catchUpDue[info.id] = nil
            inHelloRound[info.id] = nil
            peerHellos[info.id] = nil
            if sealer != nil {
                // Sealed: the radio's name for the peer is only a claim. The
                // link joins `peers` when that node's hello opens on it.
                if peers.removeValue(forKey: info.id) != nil {
                    order.removeAll { $0 == info.id }
                    publishPeers()
                    syncReachability()
                }
                unverified[info.id] = .some(info.peer)
            } else {
                if peers[info.id] == nil { order.append(info.id) }
                // Known at link-up when the radio names its peer, so ACK routing,
                // originator skip and holder tracking work before any hello.
                peers[info.id] = Peer(link: info.id, nodeId: info.peer)
                publishPeers()
                syncReachability()
                scheduleTopologyPresence()
            }
            // Fire-and-forget: awaiting it inline would stall every inbound
            // frame (on all links) behind this link's BLE backpressure. The
            // catch-up replay waits for the peer's hello (see `startReplay`).
            // A sealed hello is addressed to the radio's peer; with none
            // named we can't address one yet (sent once theirs verifies).
            if sealer == nil || info.peer != nil {
                pendingTasks += 1
                hellos[info.id] = Task {
                    await self.sendHello(to: info.id, recipient: info.peer)
                    self.taskFinished()
                }
            }
            EntercomLog.messenger.notice(
                "linkUp \(info.id.raw, privacy: .public) peer \(info.peer?.description ?? "?", privacy: .public)"
            )
            if sealer != nil, let helloRetry, let peer = info.peer {
                startHelloRetry(on: info.id, recipient: peer, every: helloRetry)
            }
        case .linkDown(let id):
            EntercomLog.messenger.notice("linkDown \(id.raw, privacy: .public)")
            helloAnswers[id] = nil
            replayClaims[id] = nil
            peerConfirmed.remove(id)
            helloRetryTasks.removeValue(forKey: id)?.cancel()
            replayAgain[id] = nil
            replaying[id] = nil
            deferCatchUps[id] = nil
            catchUpDue[id] = nil
            inHelloRound[id] = nil
            peerHellos[id] = nil
            if unverified.removeValue(forKey: id) != nil {
                linkGenerations[id] = nil
                hellos[id] = nil
                return
            }
            guard let peer = peers.removeValue(forKey: id) else { return }
            linkGenerations[id] = nil
            hellos[id] = nil
            order.removeAll { $0 == id }
            // What that neighbour said about its links may be stale by the
            // time it is back; wait for its next presence.
            if let node = peer.nodeId, !peers.values.contains(where: { $0.nodeId == node }) {
                coverage[node] = nil
            }
            publishPeers()
            syncReachability()
            // Our neighbours may be skipping that node on our behalf: tell them.
            scheduleTopologyPresence()
        case .frame(let link, let data):
            framesHandled += 1
            receive(data, on: link)
        }
    }

    private func receive(_ data: Data, on link: LinkID) {
        // Header-only decode, so types added by newer builds still relay.
        guard let raw = try? Envelope.decodeHeader(data) else {
            droppedFrames += 1
            return
        }
        // A frame on a link that isn't up (e.g. one racing a linkDown) is
        // ignored before the dedup insert, so it can't suppress a later valid
        // copy, and isn't counted as a decode failure.
        let pending = unverified[link] != nil
        guard peers[link] != nil || pending else { return }
        guard raw.senderId != nodeId else { return }
        // An unverified link may only say hello: anything else on it is
        // ignored before it is opened or deduplicated.
        if pending, raw.rawType != MessageType.hello.rawValue {
            unverifiedFrames += 1
            return
        }
        // Opened before anything else sees it: a frame that fails touches
        // neither dedup nor arrivals nor the roster, and is never relayed.
        // `raw` keeps the sealed bytes for relaying and storing.
        let payload: Data
        if let sealer {
            do {
                let wallNow = Date(timeIntervalSince1970: TimeInterval(wallClockMillis()) / 1000)
                payload = try sealer.open(raw.payload, header32: Data(data.prefix(Envelope.headerSize)), now: wallNow)
            } catch {
                sealFailures[error, default: 0] += 1
                if error == .stale { staleFrames += 1 }
                return
            }
        } else {
            payload = raw.payload
        }
        // Authentic and not a hello: the peer has verified this link.
        if raw.rawType != MessageType.hello.rawValue, peerConfirmed.insert(link).inserted {
            stopDeferringCatchUps(on: link)
        }
        let now = monotonicSeconds()
        let reliable = MessageType(rawValue: raw.rawType)?.isReliable == true
        let originAge = originAge(of: raw)
        // A dead reliable message is dropped outright: delivering, acking,
        // storing or relaying it would only spread stale news.
        // Sealed, a non-reliable frame past the live window is a replay (or
        // from a clock far off): dropped before dedup, like a dead reliable
        // one. Unsealed, timestamps prove nothing, so M2 behaviour stays.
        if reliable ? originAge > Self.reliableMaxOriginAge : sealer != nil && originAge > liveWindow {
            staleFrames += 1
            return
        }
        // Replayed or long-carried copies say nothing about where (or
        // whether) their sender is now: the roster ignores them. The live
        // window is generous enough to absorb clock skew between riders.
        let live = !raw.isReplayed && originAge <= liveWindow
        let hops = hops(of: raw)
        // Every copy, duplicates included, marks its link as already served.
        arrivals.record(raw.msgId, on: link, now: now)
        // Dedup is also what stops relay loops: each node relays a msgId once.
        guard isNew(raw, reliable: reliable, now: now) else {
            // A duplicate may have come a shorter way; the roster keeps the minimum.
            if live { heard(raw.senderId, name: nil, hops: hops, now: now) }
            // Whoever sent us a copy holds it.
            if reliable { addHolders(of: raw.msgId, on: [link]) }
            // Our first copy came with ttl 1 from someone other than its
            // originator — possibly lowered on purpose to stop us relaying:
            // the first copy with ttl to spare is relayed after all (once).
            if raw.ttl > 1, lowTTLFirstCopies.modify(raw.msgId, now: now, { waiting -> Bool in
                defer { waiting = false }
                return waiting
            }) == true {
                replayStore.modify(raw.msgId, now: now) { $0.envelope.ttl = max($0.envelope.ttl, raw.ttl) }
                relay(raw, arrivedOn: link)
            }
            return
        }
        // Sealed: ttl isn't authenticated (relays change it), so anyone
        // holding a copy could hand it to us with ttl 1 before the genuine
        // one arrives. Remember such a first copy, unless its originator is
        // the verified peer on this link (direct ACKs go out with ttl 1).
        // (Hellos are never relayed, so they are left out.)
        if sealer != nil, raw.ttl <= 1, peers[link]?.nodeId != raw.senderId,
           raw.rawType != MessageType.hello.rawValue {
            lowTTLFirstCopies.insert(raw.msgId, true, now: now)
        }

        var opened = raw
        opened.payload = payload
        guard let envelope = Envelope(opened) else {
            // A type from a newer build: heard and relayed, never delivered,
            // and not a decode failure.
            if live { heard(raw.senderId, name: nil, hops: hops, now: now) }
            relay(raw, arrivedOn: link)
            return
        }

        switch envelope.type {
        case .hello:
            let node: NodeID, name: String
            var answered = false // a hello on a link already verified for its node
            if sealer != nil {
                guard let hello = try? Hello.decode(bound: envelope.payload) else {
                    droppedFrames += 1
                    return
                }
                // Authentic (it opened) and fresh (freshness, dedup) — and
                // it must be addressed to us, from the node the link claims.
                let claimed = unverified[link] ?? peers[link]?.nodeId
                guard hello.recipient == nodeId, claimed == nil || claimed == envelope.senderId else {
                    rejectedHellos += 1
                    return
                }
                (node, name) = (envelope.senderId, hello.name)
                peerHellos[link, default: 0] += 1
                answered = peers[link]?.nodeId == node && unverified[link] == nil
                if answered { answerHello(on: link, from: node, now: now) }
                if let radioNamed = unverified.removeValue(forKey: link) {
                    EntercomLog.messenger.notice(
                        "verified \(link.raw, privacy: .public) node \(node.description, privacy: .public)"
                    )
                    order.append(link)
                    if radioNamed == nil {
                        // We couldn't address our hello at link-up; now we can.
                        pendingTasks += 1
                        hellos[link] = Task {
                            await self.sendHello(to: link, recipient: node)
                            self.taskFinished()
                        }
                        // And resend it (back-off) until the peer confirms.
                        if let helloRetry { startHelloRetry(on: link, recipient: node, every: helloRetry) }
                    }
                    scheduleTopologyPresence()
                }
                peers[link] = Peer(link: link, nodeId: node, name: name)
            } else {
                guard let decoded = try? Hello.decode(envelope.payload), var peer = peers[link] else {
                    droppedFrames += 1
                    return
                }
                // The radio's own handshake outranks a claim inside a frame: a
                // link the transport identified keeps that identity.
                (node, name) = (peer.nodeId ?? envelope.senderId, decoded)
                peer.nodeId = node
                peer.name = name
                peers[link] = peer
            }
            publishPeers()
            syncReachability()
            // Link-local by definition (sent with ttl 1), so always one hop.
            roster.heard(node: envelope.senderId, name: name, hops: 1, at: now)
            publishRosterIfChanged()
            // Answered while deferring: `answerHello` marked the catch-up due.
            let deferring = deferCatchUps[link].map { $0 == linkGenerations[link] } ?? false
            if !(answered && deferring) {
                startReplay(to: link, peer: node, now: now)
            }
            return // never forwarded
        case .presence:
            guard let presence = try? Presence.decode(envelope.payload) else {
                droppedFrames += 1
                return
            }
            // Presences can arrive out of order (other paths, relay waits),
            // or be authentic ones replayed later: only one at least as new
            // as the newest heard from its sender says anything. It is still
            // relayed — the next node applies the same rule.
            let sender = envelope.senderId
            if envelope.timestampMillis >= presenceMillis[sender] ?? 0 {
                notePresence(from: sender, at: envelope.timestampMillis)
                if live { heard(sender, name: presence.name, hops: hops, now: now) }
                // Only a direct neighbour's list matters: copies arrive from
                // neighbours.
                if peers.values.contains(where: { $0.nodeId == sender }),
                   envelope.timestampMillis >= coverage[sender]?.sentMillis ?? 0 {
                    coverage[sender] = presence.neighbours.map { (Set($0), now, envelope.timestampMillis) }
                    syncReachability()
                }
            }
        case .voiceClip, .preset, .loopConfig, .loopEnd:
            if live { heard(envelope.senderId, name: nil, hops: hops, now: now) }
            let from = peers[link] ?? Peer(link: link, nodeId: envelope.senderId)
            continuation.yield(.received(envelope, from: from))
            if envelope.type.isReliable {
                var holders: Set<NodeID> = [raw.senderId]
                if let neighbour = peers[link]?.nodeId { holders.insert(neighbour) }
                store(raw, holders: holders, now: now, age: originAge)
                queueAck(for: raw)
            }
        case .ack:
            guard let acked = try? Ack.decode(envelope.payload) else {
                droppedFrames += 1
                return
            }
            if live { heard(envelope.senderId, name: nil, hops: hops, now: now) }
            for msgId in acked {
                // A no-op for msgIds that aren't ours.
                recordAck(of: msgId, by: envelope.senderId, now: now)
                // Whoever acks a message has it: no need to replay it there.
                replayStore.modify(msgId, now: now) { $0.holders.insert(envelope.senderId) }
            }
        }
        relay(raw, arrivedOn: link)
    }

    /// Raises `node`'s presence high-water mark. Bounded: past a few times
    /// the roster's size, marks of nodes no longer in the roster go (one
    /// that comes back is past `Roster.maxAge` silent, so a 2-min-window
    /// replay of its old presence is dropped for age anyway).
    private func notePresence(from node: NodeID, at millis: UInt64) {
        presenceMillis[node] = millis
        guard presenceMillis.count > 4 * Roster.maxEntries else { return }
        let current = Set(roster.entries(now: monotonicSeconds()).map(\.nodeId))
        presenceMillis = presenceMillis.filter { current.contains($0.key) || $0.key == node }
    }

    private func heard(_ node: NodeID, name: String?, hops: Int, now: TimeInterval) {
        roster.heard(node: node, name: name, hops: hops, at: now)
        publishRosterIfChanged()
    }

    /// First sighting of `raw`'s msgId? Reliable messages must also be new
    /// to `reliableDedup` and not already in the replay store: the shared
    /// dedup can forget a msgId while we still hold it (more than 500 other
    /// messages since), and a replay of it must not deliver, ACK and flood
    /// it all over again.
    private func isNew(_ raw: RawEnvelope, reliable: Bool, now: TimeInterval) -> Bool {
        let shared = dedup.insertIfNew(raw.msgId, now: now)
        guard reliable else { return shared }
        let longLived = reliableDedup.insertIfNew(raw.msgId, now: now)
        return shared && longLived && !replayStore.contains(raw.msgId, now: now)
    }

    /// Seconds since `raw` was sent, by its origin timestamp and our wall
    /// clock; 0 for a timestamp ahead of ours.
    private func originAge(of raw: RawEnvelope) -> TimeInterval {
        let wallNow = wallClockMillis()
        guard wallNow > raw.timestampMillis else { return 0 }
        return TimeInterval(wallNow - raw.timestampMillis) / 1000
    }

    /// Hops `raw` travelled: 1 if its sender is one of our direct peers
    /// (whatever way this copy came), else from its remaining ttl.
    private func hops(of raw: RawEnvelope) -> Int {
        if peers.values.contains(where: { $0.nodeId == raw.senderId }) { return 1 }
        return Self.hops(ttl: raw.ttl)
    }

    // MARK: - Relay

    /// Schedules the relay of a new `envelope`, whose first copy came in on
    /// `link`, unchanged but for `ttl − 1`, by the rule in the type's doc
    /// comment. A ttl above `defaultTTL` (never sent by us) is capped so a
    /// stray value can't widen the flood.
    private func relay(_ envelope: RawEnvelope, arrivedOn link: LinkID) {
        guard envelope.ttl > 1 else { return }
        var copy = envelope
        copy.ttl = min(envelope.ttl, Self.defaultTTL) - 1
        guard let frame = try? copy.encoded() else { return }
        let msgId = envelope.msgId, sender = envelope.senderId
        // A replay was sent to us alone: its sender covered no one else.
        let upstream = envelope.isReplayed ? nil : peers[link]?.nodeId
        let delay = relayDelay()
        // Fire-and-forget for the same reason as hello: inbound handling must
        // not wait on any link's backpressure.
        pendingTasks += 1
        Task {
            if delay > .zero { await self.pause(delay) }
            await self.finishRelay(msgId: msgId, sender: sender, upstream: upstream, frame: frame)
            self.taskFinished()
        }
    }

    /// After the relay wait: sends to the live links that still lack the
    /// message. Targets (and `upstream`'s coverage) are read now, so links
    /// that dropped or delivered a copy meanwhile are skipped.
    private func finishRelay(msgId: UInt64, sender: NodeID, upstream: NodeID?, frame: Data) async {
        let served = arrivals.links(for: msgId)
        // Symmetric: a node counts as covered by the upstream only if its own
        // fresh list names the upstream too. A link one end reports and the
        // other doesn't may be half up or already gone.
        let covered = upstream.map { up in coverage(of: up).filter { coverage(of: $0).contains(up) } } ?? []
        let targets = order.filter { link in
            guard !served.contains(link) else { return false }
            guard let node = peers[link]?.nodeId else { return true } // unknown: never skipped
            return node != sender && !covered.contains(node)
        }
        // Best-effort: a failed hop is neither retried nor reported.
        let delivered = await send(frame, to: targets)
        addHolders(of: msgId, on: delivered, sent: true)
    }

    /// The nodes `neighbour` is known to relay to, if its list is fresh.
    private func coverage(of neighbour: NodeID) -> Set<NodeID> {
        guard let entry = coverage[neighbour], monotonicSeconds() - entry.heardAt <= Roster.maxAge else { return [] }
        return entry.nodes
    }

    private func taskFinished() { pendingTasks -= 1 }

    /// Waits `duration` by the injected sleeper, off the actor.
    private nonisolated func pause(_ duration: Duration) async {
        if let sleeper { await sleeper(duration) } else { await Self.realSleep(duration) }
    }

    // MARK: - Reliable delivery

    /// Who should and who did confirm one of our reliable messages.
    private struct DeliveryTracking: Sendable {
        var expected: Set<NodeID>
        var acked: Set<NodeID> = []
    }

    /// Starts tracking our reliable message `msgId`, expecting every rider
    /// heard within the last minute, and announces it with nothing acked.
    private func track(_ msgId: UInt64, now: TimeInterval) {
        let expected = Set(roster.entries(now: now)
            .filter { $0.segments(now: now) >= Self.expectedMinSegments }
            .map(\.nodeId))
        sentReliable.insert(msgId, DeliveryTracking(expected: expected), now: now)
        continuation.yield(.delivery(msgId: msgId, acked: 0, expected: expected.count))
    }

    /// Counts `acker`'s ACK of `msgId` if that is our tracked message and
    /// this rider hasn't acked it before. A rider who acks but wasn't
    /// expected (silent at send time, or caught up later) joins `expected`.
    private func recordAck(of msgId: UInt64, by acker: NodeID, now: TimeInterval) {
        let counts = sentReliable.modify(msgId, now: now) { tracking -> (acked: Int, expected: Int)? in
            guard tracking.acked.insert(acker).inserted else { return nil }
            tracking.expected.insert(acker)
            return (tracking.acked.count, tracking.expected.count)
        }
        guard let counts = counts ?? nil else { return }
        continuation.yield(.delivery(msgId: msgId, acked: counts.acked, expected: counts.expected))
    }

    /// A stored reliable envelope and the nodes known to hold it: its
    /// originator, the neighbour it came from, neighbours it was relayed or
    /// replayed to or a copy came from, and anyone overheard acking it.
    private struct StoredFrame: Sendable {
        var envelope: RawEnvelope
        var holders: Set<NodeID>
    }

    /// Keeps a reliable envelope for replay, as it arrived (first copy
    /// wins), `age` seconds old already by its origin timestamp.
    private func store(_ envelope: RawEnvelope, holders: Set<NodeID>, now: TimeInterval, age: TimeInterval) {
        replayStore.insert(envelope.msgId, StoredFrame(envelope: envelope, holders: holders), now: now, age: age)
    }

    /// Records that the peers on `links` (those whose hello named them)
    /// hold stored message `msgId`; a no-op for anything not stored.
    /// `sent`: we sent it there (rather than a copy arriving from it). A
    /// peer that hasn't shown it verified us may have dropped it, so the
    /// claim is remembered in `replayClaims` for `answerHello` to undo.
    private func addHolders(of msgId: UInt64, on links: [LinkID], sent: Bool = false) {
        let nodes = links.compactMap { peers[$0]?.nodeId }
        guard !nodes.isEmpty else { return }
        let stored = replayStore.modify(msgId, now: monotonicSeconds()) { $0.holders.formUnion(nodes) } != nil
        if sent, stored {
            for link in links where !peerConfirmed.contains(link) && peers[link] != nil {
                claim(msgId, on: link)
            }
        }
    }

    /// `peer`'s hello arrived on `link`: replays to it every stored message
    /// it isn't known to hold. Started at hello rather than link-up because
    /// only then do we know who the peer is, and so what it already has.
    private func startReplay(to link: LinkID, peer: NodeID, now: TimeInterval) {
        guard let generation = linkGenerations[link], !isReplaying(to: link) else { return }
        // Snapshot now, newest first: the catch-up is what we held when the peer said hello.
        let msgIds = replayStore.newestFirst(now: now)
            .filter { !$0.holders.contains(peer) }
            .map(\.envelope.msgId)
        guard !msgIds.isEmpty else { return }
        let hello = hellos[link]
        replaying[link] = generation
        replayAgain[link] = nil // this catch-up covers any queued or due one
        catchUpDue[link] = nil
        catchUpsStarted += 1
        pendingTasks += 1
        Task {
            await hello?.value // our hello goes first: the peer learns who we are before the catch-up
            await self.replay(msgIds, to: link, peer: peer, generation: generation)
            self.catchUpEnded(on: link, peer: peer, generation: generation)
            self.taskFinished()
        }
    }

    /// A catch-up to `link` ended: if a hello was answered meanwhile (its
    /// claims undone), run it again for what the peer still lacks.
    private func catchUpEnded(on link: LinkID, peer: NodeID, generation: UInt64) {
        if replaying[link] == generation { replaying[link] = nil }
        guard replayAgain.removeValue(forKey: link) == generation,
              linkGenerations[link] == generation, peers[link]?.nodeId == peer else { return }
        startReplay(to: link, peer: peer, now: monotonicSeconds())
    }

    /// A catch-up replay to this incarnation of `link` is still running.
    private func isReplaying(to link: LinkID) -> Bool {
        guard let generation = replaying[link] else { return false }
        return generation == linkGenerations[link]
    }

    /// Sends the stored messages `msgIds` to `link` alone, `replayPacing`
    /// apart so a fresh BLE link isn't hit with a burst, as relays: `ttl − 1`
    /// from the stored ttl (capped like any relay), flagged as replayed,
    /// skipping those whose ttl would reach 0, that have expired (by the
    /// store's clock or, in case the wall clock moved differently, by origin
    /// timestamp) or that `peer` has since been found to hold. Stops once
    /// this incarnation of the link (`generation`) is gone.
    private func replay(_ msgIds: [UInt64], to link: LinkID, peer: NodeID, generation: UInt64) async {
        var sentAny = false
        for msgId in msgIds {
            guard linkGenerations[link] == generation else { return }
            // Claim it for `peer` before sending (the send suspends), so
            // nothing else replays it there meanwhile.
            let claimed = replayStore.modify(msgId, now: monotonicSeconds()) { stored -> RawEnvelope? in
                guard stored.envelope.ttl > 1, stored.holders.insert(peer).inserted else { return nil }
                return stored.envelope
            }
            guard let envelope = claimed ?? nil, originAge(of: envelope) <= Self.reliableMaxOriginAge else { continue }
            claim(msgId, on: link)
            var copy = envelope
            copy.ttl = min(envelope.ttl, Self.defaultTTL) - 1
            copy.flags |= Envelope.replayedFlag
            guard let frame = try? copy.encoded() else { continue }
            if sentAny, replayPacing > .zero {
                await pause(replayPacing)
                guard linkGenerations[link] == generation else {
                    replayStore.modify(msgId, now: monotonicSeconds()) { _ = $0.holders.remove(peer) }
                    replayClaims[link]?.remove(msgId)
                    return
                }
            }
            sentAny = true
            do {
                try await transport.send(frame, to: link)
            } catch {
                // Not delivered: let a later hello from this peer try again.
                replayStore.modify(msgId, now: monotonicSeconds()) { _ = $0.holders.remove(peer) }
                replayClaims[link]?.remove(msgId)
            }
        }
    }

    /// Where one of our ACKs goes: straight to the acked message's
    /// originator when it is a direct peer, else into the flood.
    private enum AckRoute: Hashable {
        case direct(LinkID)
        case flood
    }

    private struct AckBatch {
        var msgIds: [UInt64]
        /// Flood ttl: the largest any member needs (for a direct batch,
        /// used only if the link is gone by the time it is sent).
        var ttl: UInt8
    }

    /// Queues our ACK of the reliable message `raw` (implicitly to its
    /// originator). A direct peer gets it over its own link with ttl 1;
    /// otherwise it floods with ttl = hops the message travelled + 1 (capped
    /// at `defaultTTL`) — enough to retrace its path, not the whole mesh.
    /// ACKs to one destination within `ackWindow` (+ jitter) of the first
    /// share envelopes of up to `Ack.maxIds`.
    private func queueAck(for raw: RawEnvelope) {
        let route: AckRoute = order.first { peers[$0]?.nodeId == raw.senderId }.map { .direct($0) } ?? .flood
        let ttl = UInt8(min(Self.hops(ttl: raw.ttl) + 1, Int(Self.defaultTTL)))
        if var batch = pendingAcks[route] {
            batch.msgIds.append(raw.msgId)
            batch.ttl = max(batch.ttl, ttl)
            pendingAcks[route] = batch
            return
        }
        pendingAcks[route] = AckBatch(msgIds: [raw.msgId], ttl: ttl)
        let wait = ackWindow + ackJitter()
        // Fire-and-forget, like relays: inbound handling must not wait on
        // any link's backpressure.
        pendingTasks += 1
        Task {
            if wait > .zero { await self.pause(wait) }
            await self.flushAcks(route)
            self.taskFinished()
        }
    }

    private func flushAcks(_ route: AckRoute) async {
        guard let batch = pendingAcks.removeValue(forKey: route) else { return }
        var targets = order, ttl = batch.ttl
        if case .direct(let link) = route, peers[link] != nil {
            (targets, ttl) = ([link], 1)
        }
        for start in stride(from: 0, to: batch.msgIds.count, by: Ack.maxIds) {
            let chunk = Array(batch.msgIds[start ..< min(start + Ack.maxIds, batch.msgIds.count)])
            guard let envelope = try? sealed(Envelope(
                type: .ack, ttl: ttl, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
                timestampMillis: wallClockMillis(), payload: Ack.payload(acking: chunk)
            )), let frame = try? envelope.encoded() else { continue }
            _ = dedup.insertIfNew(envelope.msgId, now: monotonicSeconds())
            _ = await send(frame, to: targets)
        }
    }

    // MARK: - Hello, presence, roster

    /// The waits between hello resends on one link: `helloAttempts − 1` of
    /// `interval`, then back-off from twice `interval`, doubling up to
    /// `helloBackoffCap`, while the total stays within `helloGiveUp`.
    static func helloRetryWaits(interval: Duration) -> [Duration] {
        var waits = Array(repeating: interval, count: helloAttempts - 1)
        var elapsed = interval * (helloAttempts - 1), wait = interval * 2
        while wait > .zero, elapsed + wait <= helloGiveUp {
            waits.append(wait)
            elapsed += wait
            wait = min(wait * 2, max(helloBackoffCap, interval))
        }
        return waits
    }

    /// Resends our hello on `link` (this incarnation) by `helloRetryWaits`
    /// while it is unverified, or verified but not confirmed by its peer
    /// (back-off waits only: a healthy peer's link-up presence confirms it
    /// well within the 1 s round). The waits hold the messenger only weakly,
    /// and the loop ends once the messenger is gone, stopped, or the task
    /// cancelled.
    private func startHelloRetry(on link: LinkID, recipient: NodeID, every interval: Duration) {
        guard let generation = linkGenerations[link] else { return }
        let sleeper = self.sleeper
        let waits = Self.helloRetryWaits(interval: interval)
        helloRetryTasks[link]?.cancel()
        deferCatchUps[link] = generation
        inHelloRound[link] = generation
        pendingTasks += 1
        helloRetryTasks[link] = Task { [weak self] in
            var elapsed = Duration.zero
            for (index, wait) in waits.enumerated() {
                if let sleeper { await sleeper(wait) } else { await Messenger.realSleep(wait) }
                elapsed += wait
                guard !Task.isCancelled, let self,
                      await self.resendHello(
                          on: link, recipient: recipient, generation: generation,
                          backoff: index >= Self.helloAttempts - 1
                      )
                else {
                    await self?.taskFinished()
                    return
                }
            }
            await self?.helloRetriesEnded(on: link, after: elapsed, generation: generation)
        }
    }

    /// `link`'s retry task sent its last resend, `elapsed` after it started.
    private func helloRetriesEnded(on link: LinkID, after elapsed: Duration, generation: UInt64) {
        EntercomLog.messenger.notice("hello gave up \(link.raw, privacy: .public) after \(elapsed, privacy: .public)")
        if linkGenerations[link] == generation {
            helloRetryTasks[link] = nil
            stopDeferringCatchUps(on: link)
        }
        taskFinished()
    }

    /// One retry: false once the link is gone, we stopped, or it is
    /// verified and its peer has shown it verified us. A verified but
    /// unconfirmed link gets our hello only on back-off waits.
    private func resendHello(on link: LinkID, recipient: NodeID, generation: UInt64, backoff: Bool) async -> Bool {
        guard !stopped, linkGenerations[link] == generation else { return false }
        if backoff { inHelloRound[link] = nil }
        let verified = unverified[link] == nil
        if verified {
            guard peers[link] != nil, !peerConfirmed.contains(link) else {
                helloRetryTasks[link] = nil // confirmed: this task is done
                stopDeferringCatchUps(on: link)
                return false
            }
            guard backoff else { return true }
        }
        helloRetries += 1
        guard verified, let node = peers[link]?.nodeId else {
            await sendHello(to: link, recipient: recipient)
            return true
        }
        // Verified but unconfirmed this long: the peer hasn't verified us, so
        // it dropped what we sent. As for an answer: undo its claims, and
        // the catch-up follows this hello (or re-runs after the current one).
        let now = monotonicSeconds()
        peerDroppedOurFrames(on: link, node: node, now: now)
        let previous = hellos[link]
        // Not counted in `pendingTasks`: safe only because the retry task
        // running this (counted) awaits it below before it can finish.
        let hello = Task {
            await previous?.value
            await self.sendHello(to: link, recipient: recipient)
            if self.linkGenerations[link] == generation { await self.sendLinkPresence(to: link) }
        }
        hellos[link] = hello
        startReplay(to: link, peer: node, now: now)
        await hello.value
        return true
    }

    /// `link`'s peer confirmed it, or its retry task ended: a catch-up
    /// deferred meanwhile (see `deferCatchUps`) starts now, unless one is
    /// running (that one re-runs when it ends).
    private func stopDeferringCatchUps(on link: LinkID) {
        guard deferCatchUps.removeValue(forKey: link) != nil,
              let generation = linkGenerations[link], catchUpDue.removeValue(forKey: link) == generation,
              let node = peers[link]?.nodeId else { return }
        if isReplaying(to: link) {
            replayAgain[link] = generation
        } else {
            startReplay(to: link, peer: node, now: monotonicSeconds())
        }
    }

    /// Records that `msgId`, sent on `link`, is claimed as held by its
    /// unconfirmed peer. Only stored messages are claimed, so once the set
    /// outgrows the store it is pruned to those still stored.
    private func claim(_ msgId: UInt64, on link: LinkID) {
        replayClaims[link, default: []].insert(msgId)
        guard let claims = replayClaims[link], claims.count > Self.reliableCapacity else { return }
        let now = monotonicSeconds()
        replayClaims[link] = claims.filter { replayStore.contains($0, now: now) }
    }

    /// The peer on verified `link` said hello again: it hasn't verified us
    /// (our hello was lost). Answer, at most once per `helloAnswerInterval`.
    /// It also dropped what we replayed to it: those claims are undone, and
    /// the `startReplay` that follows this hello sends them again — after
    /// our answer (`hellos[link]`), so they arrive on a verified link; if a
    /// catch-up is still running there, it runs again when it ends.
    private func answerHello(on link: LinkID, from node: NodeID, now: TimeInterval) {
        if let last = helloAnswers[link], now - last < Self.helloAnswerInterval { return }
        helloAnswers[link] = now
        helloAnswersSent += 1
        let generation = linkGenerations[link]
        if let generation, deferCatchUps[link] == generation {
            // Our retry task's next back-off resend, the peer confirming or
            // the task ending starts the catch-up (see `deferCatchUps`).
            peerDroppedOurFrames(on: link, node: node, now: now, rerun: false)
            catchUpDue[link] = generation
            if inHelloRound[link] == generation { checkPeerGoesQuiet(on: link, generation: generation) }
        } else {
            peerDroppedOurFrames(on: link, node: node, now: now)
        }
        let previous = hellos[link]
        pendingTasks += 1
        hellos[link] = Task {
            await previous?.value
            await self.sendHello(to: link, recipient: node)
            if self.linkGenerations[link] == generation { await self.sendLinkPresence(to: link) }
            self.taskFinished()
        }
    }

    /// After `helloQuietInterval`: if `link`'s peer has said no hello since
    /// now, it has verified us (see `deferCatchUps`), so a due catch-up starts.
    private func checkPeerGoesQuiet(on link: LinkID, generation: UInt64) {
        let heard = peerHellos[link] ?? 0
        pendingTasks += 1
        Task {
            await self.pause(Self.helloQuietInterval)
            self.peerWentQuiet(on: link, generation: generation, heard: heard)
            self.taskFinished()
        }
    }

    private func peerWentQuiet(on link: LinkID, generation: UInt64, heard: Int) {
        guard linkGenerations[link] == generation, (peerHellos[link] ?? 0) == heard,
              catchUpDue[link] == generation, let node = peers[link]?.nodeId else { return }
        catchUpDue[link] = nil
        if isReplaying(to: link) {
            replayAgain[link] = generation
        } else {
            startReplay(to: link, peer: node, now: monotonicSeconds())
        }
    }

    /// `node`, on verified `link`, hasn't verified us: it dropped what we
    /// sent there. Its claims are undone; a catch-up still running carries
    /// on (no second one starts) and runs again once it ends.
    private func peerDroppedOurFrames(on link: LinkID, node: NodeID, now: TimeInterval, rerun: Bool = true) {
        for msgId in replayClaims.removeValue(forKey: link) ?? [] {
            replayStore.modify(msgId, now: now) { _ = $0.holders.remove(node) }
        }
        if rerun, isReplaying(to: link) { replayAgain[link] = linkGenerations[link] }
    }

    /// Our presence with ttl 1 on `link` alone: right after a hello there,
    /// it lets a peer that hello verifies confirm the link at once.
    private func sendLinkPresence(to link: LinkID) async {
        let neighbours = neighbourList()
        guard let envelope = try? sealed(Envelope(
            type: .presence, ttl: 1, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(),
            payload: Presence.payload(displayName: displayName, neighbours: neighbours)
        )), let frame = try? envelope.encoded() else { return }
        _ = dedup.insertIfNew(envelope.msgId, now: monotonicSeconds())
        try? await transport.send(frame, to: link)
    }

    /// Sealed, the hello is addressed to `recipient` (`Hello.payload(displayName:recipient:)`).
    private func sendHello(to link: LinkID, recipient: NodeID?) async {
        let payload = if sealer != nil, let recipient {
            Hello.payload(displayName: displayName, recipient: recipient)
        } else {
            Hello.payload(displayName: displayName)
        }
        guard let envelope = try? sealed(Envelope(
            type: .hello, ttl: 1, msgId: UInt64.random(in: 0...UInt64.max), senderId: nodeId,
            timestampMillis: wallClockMillis(), payload: payload
        )), let frame = try? envelope.encoded() else { return }
        do {
            try await transport.send(frame, to: link)
            EntercomLog.messenger.notice("hello sent \(link.raw, privacy: .public)")
        } catch {
            EntercomLog.messenger.notice("hello failed \(link.raw, privacy: .public): \(String(describing: error), privacy: .public)")
        }
    }

    /// Presence after a link comes up or goes down goes out once,
    /// `linkUpPresenceDelay` later, however many links changed meanwhile — a
    /// node joining a group of N raises N links at once, and each would
    /// otherwise flood its own presence. It carries our new neighbour list.
    private func scheduleTopologyPresence() {
        guard !linkUpPresencePending else { return }
        linkUpPresencePending = true
        let delay = linkUpPresenceDelay
        pendingTasks += 1
        Task {
            if delay > .zero { await self.pause(delay) }
            self.linkUpPresencePending = false
            await self.broadcastPresence()
            self.taskFinished()
        }
    }

    /// Our direct (verified) neighbours, once each, in link order.
    private func neighbourList() -> [NodeID] {
        var neighbours: [NodeID] = []
        for link in order {
            if let node = peers[link]?.nodeId, !neighbours.contains(node) { neighbours.append(node) }
        }
        return neighbours
    }

    private func broadcastPresence() async {
        let neighbours = neighbourList()
        _ = try? await broadcast(.presence, payload: Presence.payload(displayName: displayName, neighbours: neighbours))
    }

    private func publishPeers() {
        continuation.yield(.peersChanged(currentPeers))
    }

    /// The parts of an entry the UI shows. `lastHeard` alone changes on every
    /// presence, so comparing whole entries would emit every 10 s per node.
    private struct RosterSignature: Equatable {
        let nodeId: NodeID
        let name: String?
        let hops: Int
        let segments: Int
    }

    private func publishRosterIfChanged() {
        let now = monotonicSeconds()
        let entries = roster.entries(now: now)
        let signature = entries.map {
            RosterSignature(nodeId: $0.nodeId, name: $0.name, hops: $0.hops, segments: $0.segments(now: now))
        }
        guard signature != publishedRoster else { return }
        publishedRoster = signature
        continuation.yield(.rosterChanged(entries))
        syncReachability()
    }

    private func syncReachability() {
        let linked = Set(peers.values.compactMap(\.nodeId))
        reachability.update(
            known: Set(publishedRoster.map(\.nodeId)).union(linked),
            linked: linked,
            lists: coverage.mapValues { ($0.nodes, $0.heardAt) }
        )
    }
}

/// The part of a messenger's state that `Messenger.isSolePath` reads,
/// copied under a lock on every change so it can be read off the actor.
/// Mutable state only under `lock`, hence `@unchecked Sendable`.
final class ReachabilityView: @unchecked Sendable {
    private let lock = NSLock()
    private let now: @Sendable () -> TimeInterval
    private var known: Set<NodeID> = []
    private var linked: Set<NodeID> = []
    private var lists: [NodeID: (nodes: Set<NodeID>, heardAt: TimeInterval)] = [:]

    init(now: @escaping @Sendable () -> TimeInterval) { self.now = now }

    /// - Parameters:
    ///   - known: nodes in the roster or directly linked.
    ///   - lists: each direct neighbour's own neighbours, and when heard.
    ///   - linked: nodes behind our direct (in a sealed loop: verified) links.
    func update(known: Set<NodeID>, linked: Set<NodeID>, lists: [NodeID: (nodes: Set<NodeID>, heardAt: TimeInterval)]) {
        lock.withLock {
            self.known = known
            self.linked = linked
            self.lists = lists
        }
    }

    func isLinked(_ node: NodeID) -> Bool { lock.withLock { linked.contains(node) } }

    func isSolePath(_ node: NodeID) -> Bool {
        let now = now()
        return lock.withLock {
            guard known.contains(node) else { return true }
            return !lists.contains { neighbour, list in
                neighbour != node && now - list.heardAt <= Roster.maxAge && list.nodes.contains(node)
            }
        }
    }
}

/// The links each recent msgId arrived on, forgotten by age and count so it
/// can't grow without bound.
struct ArrivalLinks: Sendable {
    private let capacity: Int
    private let maxAge: TimeInterval
    private var byMessage: [UInt64: Set<LinkID>] = [:]
    private var order: [(msgId: UInt64, firstSeen: TimeInterval)] = [] // oldest first

    /// It only needs to outlast one relay wait, so it keeps M2's 500 / 15 min
    /// rather than the sealing-sized dedup.
    static let defaultCapacity = 500
    static let defaultMaxAge: TimeInterval = 15 * 60

    init(capacity: Int = ArrivalLinks.defaultCapacity, maxAge: TimeInterval = ArrivalLinks.defaultMaxAge) {
        self.capacity = capacity
        self.maxAge = maxAge
    }

    var count: Int { byMessage.count }

    mutating func record(_ msgId: UInt64, on link: LinkID, now: TimeInterval) {
        var drop = 0
        while drop < order.count, now - order[drop].firstSeen > maxAge {
            byMessage[order[drop].msgId] = nil
            drop += 1
        }
        if drop > 0 { order.removeFirst(drop) }
        if byMessage[msgId] == nil {
            order.append((msgId, now))
            if order.count > capacity { byMessage[order.removeFirst().msgId] = nil }
        }
        byMessage[msgId, default: []].insert(link)
    }

    func links(for msgId: UInt64) -> Set<LinkID> { byMessage[msgId] ?? [] }
}
