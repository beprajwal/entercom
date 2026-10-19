import Foundation

public enum CSVLog {
    public static let header = "run,role,expected,received,loss_pct,kbps,mean_latency_ms"

    public static func line(run: String, role: String, stats: RunStats) -> String {
        String(format: "%@,%@,%d,%d,%.2f,%.1f,%.2f",
               run, role, stats.expected, stats.received,
               stats.lossPercent, stats.kbps, stats.meanLatencyMillis)
    }
}
