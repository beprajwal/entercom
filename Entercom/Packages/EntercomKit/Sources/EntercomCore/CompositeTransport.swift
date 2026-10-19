import Foundation

/// Several radios presented as one `Transport` with **one logical link per
/// neighbouring node** (the AUTO radio setting: MPC and BLE at once).
///
/// Why: with both radios up, a neighbour is usually reachable twice. If
/// Messenger saw both links it would hello, relay and replay over each, and
/// every Wi-Fi blip on one radio would show the rider as lost and rejoined.
/// Here a neighbour is up while *any* radio reaches it, so Messenger sees a
/// link drop only when the last radio to that node goes.
///
/// - Logical link IDs are `node-<hex node id>` (`link(to:)`); the node comes
///   from `LinkInfo.peer`. An underlying link that doesn't name its peer is
///   never surfaced (its frames are dropped): without the node we can't tell
///   which logical link it belongs to, and both real radios always name it.
/// - Sends go to the live underlying link of the highest `priority` (ties:
///   the one up longest). If that send throws, the frame is tried once on the
///   next live link before the error is rethrown — a radio that is dying but
///   hasn't reported `linkDown` yet shouldn't cost a frame another radio
///   could carry.
/// - Frames from every underlying link are forwarded as frames on the
///   logical link. Both radios may deliver the same envelope; Messenger's
///   dedup absorbs that.
/// - The logical `linkUp` carries the capabilities of the underlying link
///   that raised it.
///
/// Concurrency: one pump task per member consumes its events; all state is
/// read and written only under `lock`, and logical events are yielded under
/// it (yield never blocks), so the `Transport` ordering contract holds across
/// members. Member sends are awaited outside the lock. Hence
/// `@unchecked Sendable`.
public final class CompositeTransport: Transport, @unchecked Sendable {
    public let events: AsyncStream<TransportEvent>
    private let continuation: AsyncStream<TransportEvent>.Continuation
    private let members: [(transport: any Transport, priority: Int)]

    private let lock = NSLock()
    /// One underlying link: which member, and that member's link ID.
    private struct Key: Hashable {
        let member: Int
        let link: LinkID
    }
    private struct Route {
        let key: Key
        let priority: Int
        /// Order of coming up, for the priority tie-break.
        let since: UInt64
    }
    private var routes: [NodeID: [Route]] = [:]
    private var nodeOf: [Key: NodeID] = [:]
    /// The node behind each live logical link, for routing sends.
    private var logicalNodes: [LinkID: NodeID] = [:]
    private var upCount: UInt64 = 0
    private var started = false
    private var stopped = false
    private var pumps: [Task<Void, Never>] = []

    /// - Parameter members: the radios and their send priority (higher wins).
    public init(_ members: [(transport: any Transport, priority: Int)]) {
        self.members = members
        (events, continuation) = AsyncStream.makeStream(of: TransportEvent.self)
    }

    /// The logical link to `node`.
    public static func link(to node: NodeID) -> LinkID { LinkID("node-\(node.description)") }

    /// Live underlying links to `node` (0 when not a neighbour). Lets a radio
    /// tell whether dropping its own link would cut the node off.
    public func linkCount(to node: NodeID) -> Int {
        lock.withLock { routes[node]?.count ?? 0 }
    }

    /// Live underlying links to `node` through members other than the one
    /// at `index` (in `init` order): whether that radio's link is the only
    /// one this composite has to the node.
    public func linkCount(to node: NodeID, excludingMember index: Int) -> Int {
        lock.withLock { routes[node]?.count { $0.key.member != index } ?? 0 }
    }

    /// Starts every member. Runs entirely under `lock`, so a concurrent
    /// `stop()` happens either before (nothing starts) or after (everything
    /// started is stopped) — never in between, which would leave a radio
    /// running that nobody stops. Members' `start()` must not call back into
    /// the composite synchronously (none do: they report through `events`).
    public func start() {
        lock.withLock {
            guard !started, !stopped else { return }
            started = true
            for (index, member) in members.enumerated() {
                let stream = member.transport.events
                pumps.append(Task { [weak self] in
                    for await event in stream {
                        guard let self else { return }
                        self.handle(event, member: index)
                    }
                })
                member.transport.start()
            }
        }
    }

    public func stop() {
        let pumps: [Task<Void, Never>]? = lock.withLock {
            guard !stopped else { return nil }
            stopped = true
            routes.removeAll()
            nodeOf.removeAll()
            logicalNodes.removeAll()
            continuation.finish()
            defer { self.pumps.removeAll() }
            return self.pumps
        }
        guard let pumps else { return }
        for member in members { member.transport.stop() }
        for pump in pumps { pump.cancel() }
    }

    public func send(_ frame: Data, to link: LinkID) async throws {
        let first = try preferred(for: link, excluding: nil)
        do {
            try await members[first.member].transport.send(frame, to: first.link)
        } catch {
            // Once, on whatever else is live now (the failure may already
            // have taken the first link down).
            guard let next = try? preferred(for: link, excluding: first) else { throw error }
            try await members[next.member].transport.send(frame, to: next.link)
        }
    }

    /// The best live underlying link behind logical `link`, other than `excluded`.
    private func preferred(for link: LinkID, excluding excluded: Key?) throws -> Key {
        try lock.withLock {
            guard !stopped else { throw TransportError.stopped }
            guard let node = logicalNodes[link],
                  let best = routes[node]?
                      .filter({ $0.key != excluded })
                      .min(by: { ($0.priority, $1.since) > ($1.priority, $0.since) })
            else { throw TransportError.noSuchLink }
            return best.key
        }
    }

    private func handle(_ event: TransportEvent, member: Int) {
        lock.withLock {
            guard !stopped else { return }
            switch event {
            case .linkUp(let info):
                let key = Key(member: member, link: info.id)
                // A member re-raising a link it already had: replace the route,
                // without a logical flap if it still reaches the same node.
                let previous = removeRouteLocked(key)
                guard let node = info.peer else {
                    if let previous { downIfEmptyLocked(previous) }
                    return
                }
                let wasReachable = !(routes[node]?.isEmpty ?? true)
                upCount += 1
                routes[node, default: []].append(Route(key: key, priority: members[member].priority, since: upCount))
                nodeOf[key] = node
                if let previous, previous != node { downIfEmptyLocked(previous) }
                if !wasReachable {
                    logicalNodes[Self.link(to: node)] = node
                    continuation.yield(.linkUp(LinkInfo(id: Self.link(to: node), capabilities: info.capabilities, peer: node)))
                }
            case .linkDown(let id):
                if let node = removeRouteLocked(Key(member: member, link: id)) { downIfEmptyLocked(node) }
            case .frame(let id, let data):
                guard let node = nodeOf[Key(member: member, link: id)] else { return }
                continuation.yield(.frame(Self.link(to: node), data))
            }
        }
    }

    /// Forgets the underlying link `key`; returns the node it reached.
    private func removeRouteLocked(_ key: Key) -> NodeID? {
        guard let node = nodeOf.removeValue(forKey: key) else { return nil }
        routes[node]?.removeAll { $0.key == key }
        return node
    }

    /// Emits the logical `linkDown` once no radio reaches `node` any more.
    private func downIfEmptyLocked(_ node: NodeID) {
        guard routes[node]?.isEmpty ?? true else { return }
        routes[node] = nil
        logicalNodes[Self.link(to: node)] = nil
        continuation.yield(.linkDown(Self.link(to: node)))
    }
}
