import os

/// Unified-logging channels for link timing on device (`log stream
/// --predicate 'subsystem == "com.beprajwal.entercom"'`, or a sysdiagnose).
/// Every entry is timestamped by the system. Node and link IDs are logged
/// public: they are random per install and say nothing about the rider.
public enum EntercomLog {
    public static let subsystem = "com.beprajwal.entercom"
    public static let messenger = Logger(subsystem: subsystem, category: "messenger")
    public static let ble = Logger(subsystem: subsystem, category: "ble")
    public static let mpc = Logger(subsystem: subsystem, category: "mpc")
    /// App lifecycle while locked (M4): foreground / background transitions,
    /// BLE state restoration, headless relaunches, radios paused / resumed.
    public static let lifecycle = Logger(subsystem: subsystem, category: "lifecycle")
    /// The standby mic (M4): start, stop, clips cut, interruptions.
    public static let standby = Logger(subsystem: subsystem, category: "standby")
    /// The audio session (M4): the duck cycle around received clips in mix
    /// mode (mics paused, category to `.duckOthers`, restored after).
    public static let audio = Logger(subsystem: subsystem, category: "audio")
}
