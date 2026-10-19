import SwiftUI

/// The shared screen layout: header fixed at the top, content scrolling in the
/// middle, the main actions pinned to the bottom edge on a surface band
/// (iOS, respecting the home indicator; the keyboard lifts it). On macOS the
/// actions sit directly under the content inside the scroll area.
struct ScreenScaffold<Header: View, Content: View, Actions: View>: View {
    /// Centre the content vertically when it is shorter than the screen.
    var centered = false
    /// false: the content fills the height instead of scrolling (L3's QR plate).
    var scrolls = true
    @ViewBuilder var header: Header
    @ViewBuilder var content: Content
    @ViewBuilder var actions: Actions

    private static var maxWidth: CGFloat { 640 }

    var body: some View {
        Group {
            #if os(iOS)
            iosBody
            #else
            macBody
            #endif
        }
        .foregroundStyle(Theme.ink)
        .background(Theme.surface.ignoresSafeArea())
    }

    #if os(iOS)
    private var iosBody: some View {
        VStack(spacing: 0) {
            if Header.self != EmptyView.self {
                header
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .frame(maxWidth: Self.maxWidth)
                    .frame(maxWidth: .infinity)
            }
            if scrolls {
                GeometryReader { geo in
                    ScrollView {
                        VStack(spacing: 14) { content }
                            .padding(16)
                            .frame(maxWidth: Self.maxWidth)
                            .frame(maxWidth: .infinity, minHeight: centered ? geo.size.height : nil)
                    }
                    .scrollBounceBehavior(.basedOnSize)
                }
            } else {
                VStack(spacing: 12) { content }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 8)
                    .frame(maxWidth: Self.maxWidth, maxHeight: .infinity)
                    .frame(maxWidth: .infinity)
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            VStack(spacing: 12) { actions }
                .padding(.horizontal, 16)
                .padding(.top, 12)
                .padding(.bottom, 16)
                .frame(maxWidth: Self.maxWidth)
                .frame(maxWidth: .infinity)
                .background(Theme.surface.ignoresSafeArea(edges: .bottom))
        }
    }
    #else
    @ViewBuilder private var macBody: some View {
        if scrolls {
            GeometryReader { geo in
                ScrollView {
                    VStack(spacing: 14) {
                        header
                        content
                        actions
                    }
                    .padding(16)
                    .frame(maxWidth: Self.maxWidth)
                    .frame(maxWidth: .infinity, minHeight: centered ? geo.size.height : nil)
                }
            }
        } else {
            VStack(spacing: 12) {
                header
                content
                actions
            }
            .padding(16)
            .frame(maxWidth: Self.maxWidth, maxHeight: .infinity)
            .frame(maxWidth: .infinity)
        }
    }
    #endif
}

extension ScreenScaffold where Header == EmptyView {
    init(
        centered: Bool = false, scrolls: Bool = true,
        @ViewBuilder content: () -> Content, @ViewBuilder actions: () -> Actions
    ) {
        self.init(centered: centered, scrolls: scrolls, header: { EmptyView() }, content: content, actions: actions)
    }
}
