#if os(iOS) && canImport(ActivityKit)
import ActivityKit
import Foundation

/// The Live Activity for the loop on air (M4 locked spec §4.3): static
/// `OnAirInfo`, dynamic `OnAirContent` from `LockedTalkState`. Shared by the
/// app (which requests, updates and ends it) and the widget extension
/// (which renders it). Requested whenever a loop goes on air with LOCK
/// SCREEN CARD on (default), standby or not; ended on leave / end / switch.
public struct OnAirAttributes: ActivityAttributes {
    public typealias ContentState = OnAirContent

    public var info: OnAirInfo

    public init(info: OnAirInfo) { self.info = info }
}
#endif
