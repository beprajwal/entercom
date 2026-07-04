import WiFiAware
import Network

// Compile-only smoke test of the WiFiAware API surface (Task 1 Step 4).
// Verified against iPhoneOS26.5.sdk swiftinterface:
//  - WAPublishableService.allServices / WASubscribableService.allServices (from Info.plist)
//  - WAPublisherListener / WASubscriberBrowser : Network.ListenerProvider / BrowserProvider
//  - WAEndpoint : Network.Connectable
//  - WAPerformanceReport / TransmitLatencyMetrics available for link metrics
//
// CORRECTIONS vs the plan's draft (confirmed by reading the swiftinterface at
// System/Library/Frameworks/WiFiAware.framework/Modules/WiFiAware.swiftmodule/arm64e-apple-ios.swiftinterface):
//  1. WAPublisherListener and WASubscriberBrowser have NO public initializer.
//     They are constructed via a static `wifiAware(_:active:)` factory declared
//     in a constrained protocol extension:
//       extension Network.ListenerProvider where Self == WAPublisherListener {
//         static func wifiAware(_ action: WAPublisherListener.Action, active: Duration? = nil) -> Self
//       }
//     (mirrored for WASubscriberBrowser / Network.BrowserProvider). So the call
//     is `WAPublisherListener.wifiAware(action)`, not `WAPublisherListener(action)`.
//  2. WAPublisherListener.Action.connecting has an additional optional
//     `datapath:` parameter after `from:` (defaults to nil) — not required here.
@available(iOS 26.0, *)
func _apiSmoke() {
    _ = WAPairedDevice.allDevices
    let pub: WAPublishableService? = WAPublishableService.allServices["_awareprobe._udp"]
    let sub: WASubscribableService? = WASubscribableService.allServices["_awareprobe._udp"]
    _ = pub.map { WAPublisherListener.wifiAware(.connecting(to: $0, from: .allPairedDevices)) }
    _ = sub.map { WASubscriberBrowser.wifiAware(.connecting(to: .allPairedDevices, from: $0)) }
}
