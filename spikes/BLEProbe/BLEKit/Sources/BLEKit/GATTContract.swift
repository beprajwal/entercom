import Foundation

/// SPIKE-01 GATT contract. Peripheral hosts the service; central writes TX, subscribes RX.
public enum GATT {
    public static let service = UUID(uuidString: "E5C0DE01-0001-4B45-9E10-EA75C0DE0001")!
    public static let tx      = UUID(uuidString: "E5C0DE01-0002-4B45-9E10-EA75C0DE0001")!
    public static let rx      = UUID(uuidString: "E5C0DE01-0003-4B45-9E10-EA75C0DE0001")!
    public static let ctrl    = UUID(uuidString: "E5C0DE01-0004-4B45-9E10-EA75C0DE0001")!
}
