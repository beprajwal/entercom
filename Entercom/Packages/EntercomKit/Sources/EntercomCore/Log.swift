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
}
