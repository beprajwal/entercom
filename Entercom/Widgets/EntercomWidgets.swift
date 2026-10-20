import SwiftUI
import WidgetKit

/// The widget extension (iOS only): the loop on air as a Live Activity and,
/// from iOS 18, the TALK and SEND A KEY controls.
@main
struct EntercomWidgets: WidgetBundle {
    var body: some Widget {
        OnAirLiveActivity()
        if #available(iOS 18, *) {
            TalkControl()
            PresetControl()
        }
    }
}
