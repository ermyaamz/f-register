import Perception
import SwiftUI
import TetherCore

struct RootView: View {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router

    private enum PendingAlert: Identifiable {
        case dial(Router.DialRequest)
        case pair(Router.PairRequest)
        var id: UUID {
            switch self {
            case .dial(let r): r.id
            case .pair(let r): r.id
            }
        }
    }

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        @Perception.Bindable var router = router
        @Perception.Bindable var model = model
        let hasCall = model.callScreen != nil
        let showCall = model.showCallScreen && hasCall
        let showUssd = model.showUssd   // read here, like showCall: the sheet follows it
        let pairReq = router.pairRequest
        let dialReq = router.dialRequest
        let pendingAlert: PendingAlert? = pairReq.map(PendingAlert.pair) ?? dialReq.map(PendingAlert.dial)
        VStack(spacing: 0) {
            ReturnToCallBanner()
            RemoteCallBanner()
            if model.isPaired || router.tab != .link { StatusStrip() }
            // Six tabs in one row, no "More" (owner 2026-12-13). A system TabView with six pages still wraps the
            // fifth and sixth in its hidden "More" navigation (an empty black "More" page, a stray back button, and
            // pages that ignore the bar's inset), so the pages live in our own container and LinkDotsTabBar draws all six.
            TabHost()
                .safeAreaInset(edge: .bottom, spacing: 0) { LinkDotsTabBar() }
        }
        // On Search nothing moves for the keyboard: it pushed the status strip, the field and its X up under the
        // status bar (owner, 2026-12-13). Search makes room at the end of its list itself.
        .ignoresSafeArea(router.tab == .search ? .keyboard : [])
        .onChangeCompat(of: router.tab) { t in if t != .link { router.lastTab = t } }
        .background(EdgeBackInstaller())
        .overlay(alignment: .bottom) {
            if let err = model.lastError {
                Text(err)
                    .font(.footnote)
                    .padding(.horizontal, 14).padding(.vertical, 10)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.bottom, 64)
                    .onTapGesture { model.lastError = nil }
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .overlay(alignment: .bottom) {
            if let n = model.notice {
                Label(n, systemImage: "checkmark.circle.fill")
                    .font(.footnote.weight(.semibold))
                    .padding(.horizontal, 14).padding(.vertical, 10)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.bottom, 64)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .alert(item: Binding(
            get: { pendingAlert },
            set: { if $0 == nil { router.pairRequest = nil; router.dialRequest = nil } }
        )) { item in
            switch item {
            case .dial(let req):
                let linked = model.linkState.isConnected
                let who = model.name(for: req.number)
                return Alert(
                    title: Text("Call \(who ?? model.formatted(req.number))?"),
                    message: Text(linked
                        ? (who == nil ? "The call goes through your Android phone." : "\(model.formatted(req.number)) · through your Android phone.")
                        : "The Android phone is not connected. Keep it nearby and open the Link tab, then call from the Keypad."),
                    primaryButton: .default(Text(linked ? "Call" : "Show in Keypad")) {
                        if linked { model.call(req.number) } else { router.keypadNumber = req.number }
                    },
                    secondaryButton: .cancel { router.keypadNumber = req.number })
            case .pair(let req):
                let name = req.code.deviceName.isEmpty ? String(localized: "the Android phone") : req.code.deviceName
                return Alert(
                    title: Text("Pair with \(name)?"),
                    message: Text(model.isPaired
                        ? "This replaces the current pairing and removes the synced data from this iPhone."
                        : "Calls, texts, contacts and call history of that phone will come to this iPhone over Bluetooth."),
                    primaryButton: .default(Text("Pair")) { model.pair(req.code) },
                    secondaryButton: .cancel())
            }
        }
        // First launch: nothing to show until paired, so start on the Link tab with the setup steps.
        .onAppear {
            if !model.isPaired && router.pairRequest == nil && router.dialRequest == nil { router.tab = .link }
            #if DEBUG
            // -TetherOpenURL <url>: open a link as if from outside (screenshots of the pairing question).
            let args = ProcessInfo.processInfo.arguments
            if let i = args.firstIndex(of: "-TetherOpenURL"), i + 1 < args.count, let u = URL(string: args[i + 1]) { router.open(url: u) }
            #endif
        }
        .animation(.default, value: model.lastError)
        .animation(.default, value: model.notice)
        .fullScreenCover(isPresented: Binding(get: { showCall },
                                              set: { model.showCallScreen = $0 })) {
            // Presented content does not always inherit environment objects: pass them explicitly.
            InCallView().environment(\.appModel, AppModel.shared).environment(\.router, Router.shared)
        }
        .sheet(isPresented: Binding(get: { showUssd }, set: { if !$0 { model.closeUssd() } })) {
            UssdSheet().environment(\.appModel, AppModel.shared)
        }
        .modifier(CallSimQuestion())
        .preferredColorScheme(.dark)
        .tint(Color("AccentColor"))
        .task {
            if !model.isPaired { router.tab = .link }
        }
    }
}

/// The bottom bar: all six tabs visible at once. Hidden in a conversation and while the keyboard is up, like the
/// system bar.
struct LinkDotsTabBar: View {
    @Environment(\.appModel) private var model
    @Environment(\.router) private var router
    @State private var keyboard = false

    private struct Item: Identifiable {
        let tab: Router.Tab, title: LocalizedStringKey, icon: String
        var id: Router.Tab { tab }
    }
    private static let items: [Item] = [
        Item(tab: .recents, title: "Calls", icon: "clock.fill"),
        Item(tab: .contacts, title: "Contacts", icon: "person.crop.circle.fill"),
        Item(tab: .keypad, title: "Keypad", icon: "circle.grid.3x3.fill"),
        Item(tab: .messages, title: "Messages", icon: "message.fill"),
        Item(tab: .link, title: "Link", icon: "link"),
        Item(tab: .search, title: "Search", icon: "magnifyingglass"),
    ]

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let hidden = keyboard || model.openThread != nil || (router.selectingIn != nil && router.selectingIn == router.tab)
        let current = router.tab
        let missed = model.missedCount, unread = model.unreadTotal
        VStack(spacing: 0) {
            if !hidden {
                HStack(spacing: 0) {
                    ForEach(Self.items) { item in
                        button(item, selected: item.tab == current,
                               badge: item.tab == .recents ? missed : item.tab == .messages ? unread : 0)
                    }
                }
                .padding(4)
                .modifier(BarBackground())
                .padding(.horizontal, 10)
                .padding(.bottom, 2)
                // v17: slides back instead of popping in (the tick when leaving a conversation).
                .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
        .animation(.spring(response: 0.3, dampingFraction: 0.9), value: hidden)
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillShowNotification)) { _ in keyboard = true }
        .onReceive(NotificationCenter.default.publisher(for: UIResponder.keyboardWillHideNotification)) { _ in keyboard = false }
    }

    private func button(_ item: Item, selected: Bool, badge: Int) -> some View {
        Button {
            // Tapping the tab you are on (or tapping any tab twice) starts it over, as in Apple's apps.
            if router.tab != item.tab { router.tab = item.tab } else { TabReset.run() }
        } label: {
            VStack(spacing: 2) {
                Image(systemName: item.icon)
                    .font(.system(size: 19, weight: .medium))
                    .frame(height: 24)
                    .overlay(alignment: .topTrailing) {
                        if badge > 0 {
                            Text(badge > 99 ? "99+" : "\(badge)")
                                .font(.system(size: 11, weight: .bold)).foregroundStyle(.white)
                                .padding(.horizontal, 5).frame(minWidth: 18, minHeight: 18)
                                .background(Color.red, in: Capsule())
                                .offset(x: 12, y: -6)
                        }
                    }
                Text(item.title)
                    .font(.system(size: 10, weight: .semibold))
                    .lineLimit(1).minimumScaleFactor(0.75)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 6)
            .foregroundStyle(selected ? Color("AccentColor") : Color.primary)
            .background { if selected { Capsule().fill(Color.primary.opacity(0.10)) } }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityIdentifier("tab.\(item.tab)")
    }

    private struct BarBackground: ViewModifier {
        func body(content: Content) -> some View {
            if #available(iOS 26, *) {
                content.glassEffect(.regular, in: Capsule())
            } else {
                content.background(.ultraThinMaterial, in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.white.opacity(0.08)))
            }
        }
    }
}

/// A call whose audio is on the other device (answered or dialed there): one tap moves it here.
/// A swipe in from the left edge goes back to the tab before, like Safari's back swipe (owner, 2026-12-13: after
/// Search there was no way back). The screen follows the finger and the tab before shows underneath, slightly
/// parallaxed and dimmed (owner: with no animation it felt like a bug). It stays out of the way of a pushed screen's
/// own back swipe and of sheets.
struct EdgeBackInstaller: UIViewRepresentable {
    func makeUIView(context: Context) -> Host { Host() }
    func updateUIView(_ uiView: Host, context: Context) {}

    final class Host: UIView, UIGestureRecognizerDelegate {
        private weak var pan: UIScreenEdgePanGestureRecognizer?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard let window, pan == nil else { return }
            if window.gestureRecognizers?.contains(where: { $0.name == "fregister.edgeBack" }) == true { return }
            let g = UIScreenEdgePanGestureRecognizer(target: self, action: #selector(swiped(_:)))
            g.edges = .left
            g.name = "fregister.edgeBack"
            g.delegate = self
            g.cancelsTouchesInView = false
            window.addGestureRecognizer(g)
            pan = g
            let nc = NotificationCenter.default
            observers = [
                nc.addObserver(forName: UIResponder.keyboardDidShowNotification, object: nil, queue: .main) { [weak self] _ in self?.keyboardUp = true },
                nc.addObserver(forName: UIResponder.keyboardWillHideNotification, object: nil, queue: .main) { [weak self] _ in self?.keyboardUp = false },
            ]
        }

        private var observers: [NSObjectProtocol] = []
        /// The keyboard is on screen: it lives in its own window, so the page's picture is taken of the whole screen
        /// and the keyboard hidden at once, and it slides away with the page (v17: it stayed put and glitched).
        private var keyboardUp = false
        /// What had the keyboard, given it back when the swipe is cancelled.
        private weak var responder: UIResponder?

        private var stage: UIView?, top: UIView?, under: UIView?, dim: UIView?

        @objc private func swiped(_ g: UIScreenEdgePanGestureRecognizer) {
            guard let w = window else { return }
            let width = w.bounds.width
            let x = min(width, max(0, g.translation(in: w).x))
            switch g.state {
            case .began:
                begin(in: w)
                layout(x, width)
            case .changed:
                layout(x, width)
            case .ended, .cancelled, .failed:
                guard stage != nil else { return }
                let speed = g.velocity(in: w).x
                let commit = g.state == .ended && ((x > width * 0.4 && speed > -100) || speed > 700)
                let rest = commit ? width - x : x
                let springSpeed = rest > 1 ? abs(speed) / rest : 0
                UIView.animate(withDuration: 0.38, delay: 0, usingSpringWithDamping: 1, initialSpringVelocity: springSpeed,
                               options: [.allowUserInteraction, .beginFromCurrentState]) {
                    self.layout(commit ? width : 0, width)
                } completion: { _ in
                    if commit {
                        Router.shared.back()
                        // Let SwiftUI draw the tab before taking the picture away.
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.06) { self.finish(fade: true) }
                    } else if let r = self.responder {
                        self.responder = nil
                        _ = r.becomeFirstResponder()
                        // The real keyboard slides up over its own picture; the picture goes once it is there.
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.35) { self.finish(fade: false) }
                    } else {
                        self.finish(fade: false)
                    }
                }
            default: break
            }
        }

        private func begin(in w: UIWindow) {
            finish(fade: false)
            responder = nil
            let withKeyboard = keyboardUp
            let shot = withKeyboard ? w.screen.snapshotView(afterScreenUpdates: false) : w.snapshotView(afterScreenUpdates: false)
            guard let prev = Router.shared.previousTab, let current = shot else { return }
            if withKeyboard {
                responder = UIResponder.edgeBackFirstResponder()
                UIView.performWithoutAnimation { w.endEditing(true) }
            }
            let stage = UIView(frame: w.bounds)
            stage.backgroundColor = .black
            let under: UIView
            if let snap = TabSnapshots.views[prev] {
                under = snap
            } else {
                under = UIView()
                under.backgroundColor = .systemBackground
            }
            under.transform = .identity
            under.frame = w.bounds
            let dim = UIView(frame: w.bounds)
            dim.backgroundColor = UIColor.black.withAlphaComponent(0.35)
            current.frame = w.bounds
            current.layer.shadowColor = UIColor.black.cgColor
            current.layer.shadowOpacity = 0.35
            current.layer.shadowRadius = 10
            current.layer.shadowOffset = CGSize(width: -3, height: 0)
            current.layer.shadowPath = UIBezierPath(rect: w.bounds).cgPath
            stage.addSubview(under)
            stage.addSubview(dim)
            stage.addSubview(current)
            w.addSubview(stage)
            self.stage = stage; self.under = under; self.dim = dim; self.top = current
        }

        private func layout(_ x: CGFloat, _ width: CGFloat) {
            top?.transform = CGAffineTransform(translationX: x, y: 0)
            under?.transform = CGAffineTransform(translationX: -(width - x) * 0.3, y: 0)
            dim?.alpha = 1 - x / max(width, 1)
        }

        private func finish(fade: Bool) {
            guard let s = stage else { return }
            stage = nil; top = nil; under = nil; dim = nil
            if fade {
                UIView.animate(withDuration: 0.12, animations: { s.alpha = 0 }) { _ in s.removeFromSuperview() }
            } else {
                s.removeFromSuperview()
            }
        }

        // UIView already has this selector; overriding it answers as the edge pan delegate too.
        override func gestureRecognizerShouldBegin(_ g: UIGestureRecognizer) -> Bool {
            guard Router.shared.canGoBack, let root = window?.rootViewController else { return false }
            if root.presentedViewController != nil { return false }
            return !Self.hasPushedScreen(root)
        }

        // Like the system back swipe: the lists' own swipes and scrolling wait until a touch is known not to be an edge
        // swipe, so a swipe from the edge never also opens a row's Call button.
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith other: UIGestureRecognizer) -> Bool { false }
        func gestureRecognizer(_ g: UIGestureRecognizer, shouldBeRequiredToFailBy other: UIGestureRecognizer) -> Bool {
            other is UIPanGestureRecognizer && !(other is UIScreenEdgePanGestureRecognizer)
        }

        /// A visible navigation stack with a screen pushed: its own back swipe wins.
        private static func hasPushedScreen(_ vc: UIViewController) -> Bool {
            if let nav = vc as? UINavigationController, nav.viewIfLoaded?.window != nil, nav.viewControllers.count > 1 { return true }
            if let tabs = vc as? UITabBarController, let sel = tabs.selectedViewController { return hasPushedScreen(sel) }
            return vc.children.contains { $0.viewIfLoaded?.window != nil && hasPushedScreen($0) }
        }
    }
}

/// A picture of each tab as it was left, shown under the screen during the back swipe.
@MainActor enum TabSnapshots {
    static var views: [Router.Tab: UIView] = [:]

    static func take(for tab: Router.Tab) {
        guard let w = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).flatMap(\.windows)
            .first(where: \.isKeyWindow), let v = w.snapshotView(afterScreenUpdates: false) else { return }
        views[tab]?.removeFromSuperview()
        views[tab] = v
    }
}

/// Takes the page on screen back to its start: the first screen of its stack, scrolled to the very top (owner,
/// 2026-12-23: two taps on Calls, Contacts, Messages or Link). Done in UIKit, so every tab gets it without each page
/// having to keep a path and a scroll anchor.
@MainActor enum TabReset {
    static func run() {
        guard let window = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).flatMap(\.windows)
            .first(where: \.isKeyWindow), let nav = visibleStack(in: window) else { return }
        window.endEditing(true)
        let popped = nav.viewControllers.count > 1
        if popped { nav.popToRootViewController(animated: true) }
        guard let root = nav.viewControllers.first else { return }
        if let search = root.navigationItem.searchController, search.isActive { search.isActive = false }
        // After a pop the list is back in the window only once the slide has begun.
        DispatchQueue.main.async { scrollToTop(root, in: nav, animated: !popped) }
    }

    /// The navigation stack of the tab in front. The tabs opened before stay in the window, invisible and behind it.
    private static func visibleStack(in window: UIWindow) -> UINavigationController? {
        let shown = stacks(window.rootViewController).filter { isShown($0.view) }
        if shown.count <= 1 { return shown.first }
        for y in [0.5, 0.35, 0.65] {
            let point = CGPoint(x: window.bounds.midX, y: window.bounds.height * y)
            var next: UIResponder? = window.hitTest(point, with: nil)
            while let r = next {
                if let nav = r as? UINavigationController { return nav }
                next = r.next
            }
        }
        return nil
    }

    private static func stacks(_ vc: UIViewController?) -> [UINavigationController] {
        guard let vc else { return [] }
        if let nav = vc as? UINavigationController { return nav.viewIfLoaded?.window == nil ? [] : [nav] }
        return vc.children.flatMap { stacks($0) }
    }

    private static func isShown(_ view: UIView) -> Bool {
        var v: UIView? = view
        while let x = v {
            if x.isHidden || x.alpha < 0.05 || x.layer.opacity < 0.05 { return false }
            v = x.superview
        }
        return true
    }

    private static func scrollToTop(_ root: UIViewController, in nav: UINavigationController, animated: Bool) {
        guard let list = mainScroll(in: root.view) else { return }
        list.layer.removeAllAnimations()
        // A collapsed large title opens only when the list goes past its present top: go that much further.
        let title: CGFloat = nav.navigationBar.prefersLargeTitles && root.navigationItem.largeTitleDisplayMode != .never ? 52 : 0
        let top = -list.adjustedContentInset.top
        guard list.contentOffset.y > top + 1 else { return }   // already there
        list.setContentOffset(CGPoint(x: list.contentOffset.x, y: top - title), animated: animated)
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.45) {
            guard !list.isDragging, !list.isTracking else { return }   // the user already took over
            list.setContentOffset(CGPoint(x: list.contentOffset.x, y: -list.adjustedContentInset.top), animated: true)
        }
    }

    /// The page's list: the largest scroll view that scrolls down (not a row of chips or a text field).
    private static func mainScroll(in view: UIView) -> UIScrollView? {
        var best: UIScrollView?, queue: [UIView] = [view]
        while !queue.isEmpty {
            let v = queue.removeFirst()
            if let s = v as? UIScrollView, !(s is UITextView), s.bounds.height > view.bounds.height * 0.4 {
                if best == nil || s.bounds.height > best!.bounds.height { best = s }
                continue   // nothing inside a list can be the page's list
            }
            queue.append(contentsOf: v.subviews)
        }
        return best
    }
}

/// Closes a list row left swiped open (a quick round of edit mode, out of sight).
@MainActor enum SwipeReset {
    static func run(_ mode: Binding<EditMode>) {
        mode.wrappedValue = .active
        DispatchQueue.main.async { mode.wrappedValue = .inactive }
    }
}

struct RemoteCallBanner: View {
    @Environment(\.appModel) private var model

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        ForEach(model.remoteCalls, id: \.cid) { c in
            HStack(spacing: 8) {
                Image(systemName: "arrow.left.arrow.right")
                VStack(alignment: .leading, spacing: 1) {
                    Text(model.displayName(c.num)).font(.footnote.weight(.semibold)).lineLimit(1)
                    Text("On \(c.at ?? String(localized: "another device"))").font(.caption2).opacity(0.85)
                }
                Spacer()
                Button {
                    model.calls.take(c.cid)
                } label: {
                    Text("Move here").font(.footnote.weight(.semibold))
                        .padding(.horizontal, 12).padding(.vertical, 5)
                        .background(.white.opacity(0.22), in: Capsule())
                }
                .buttonStyle(.plain)
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 14).padding(.vertical, 7)
            .background(Color.indigo)
        }
    }
}

/// Thin strip at the top: link state, battery and carrier of the Android phone.
struct StatusStrip: View {
    @Environment(\.appModel) private var model

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        HStack(spacing: 10) {
            Circle().fill(dotColor).frame(width: 8, height: 8)
            Text(stateText).font(.caption.weight(.semibold)).accessibilityIdentifier("status.state")
            Spacer(minLength: 4)
            if let s = model.status, model.linkState.isConnected || AppModel.demoMode {
                ForEach(s.sims) { sim in
                    SimStatus(sim: sim, showName: s.sims.count > 1, title: model.simTitle(sim), digits: model.simDigits(sim), color: model.carrier(sim).color,
                              showNet: showNet(sim))
                }
                HStack(spacing: 3) {
                    // Battery icon green (red when low), the percentage white (owner, 2026-12-12).
                    Image(systemName: s.charging ? "battery.100.bolt" : batteryIcon(s.battery))
                        .foregroundStyle(s.battery <= 15 && !s.charging ? Color.red : Color.green)
                    Text("\(s.battery)%").font(.caption2.weight(.semibold).monospacedDigit()).foregroundStyle(.white)
                }
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 6)
        .background(stripBackground)
        .contentShape(Rectangle())
        // Link lives behind the strip (iOS 18+): a tap opens it.
        .onTapGesture { Router.shared.tab = .link }
        .accessibilityAddTraits(.isButton)
        .accessibilityHint(Text("Opens Link"))
        .onAppear { if model.linkState.isConnected && model.net == nil { model.refreshNet() } }
        .onChangeCompat(of: model.linkState.isConnected) { up in if up { model.refreshNet() } }
    }

    /// The network type (LTE, 5G…) only next to the SIM whose mobile data is on; none when data is off.
    private func showNet(_ sim: SimInfo) -> Bool {
        guard let n = model.net else { return true }
        guard n.data == true else { return false }
        guard let d = n.dataSub else { return true }
        return d == sim.sub
    }

    private var dotColor: Color {
        switch model.linkState {
        case .connected: .green
        case .connecting, .handshaking: .orange
        case .searching: model.isPaired ? .orange : .gray
        default: model.isPaired ? .red : .gray
        }
    }

    private var stripBackground: Color {
        if model.isPaired, !model.linkState.isConnected, model.linkState != .searching {
            return Color.red.opacity(0.12)
        }
        return Color(.secondarySystemBackground)
    }

    private var stateText: LocalizedStringKey {
        switch model.linkState {
        case .connected: "Connected"
        case .connecting, .handshaking: "Connecting…"
        case .poweredOff: "Bluetooth is off"
        case .unauthorized: "Bluetooth not allowed"
        case .unpaired: "Not paired"
        case .searching: model.isPaired ? "Searching…" : "Not paired"
        }
    }

    private func batteryIcon(_ p: Int) -> String {
        switch p {
        case ..<13: "battery.0"
        case ..<38: "battery.25"
        case ..<63: "battery.50"
        case ..<88: "battery.75"
        default: "battery.100"
        }
    }
}

/// One SIM in the status strip: bars, network type (5G / LTE+ / H+ …), roaming, or "No service".
struct SimStatus: View {
    let sim: SimInfo
    var showName = true
    var title: String? = nil
    /// Last four digits, under the name, when two SIMs share a carrier.
    var digits: String? = nil
    var color: Color = .secondary
    var showNet = true

    var body: some View {
        HStack(spacing: 3) {
            if showName {
                VStack(alignment: .trailing, spacing: -1) {
                    Text(verbatim: title ?? sim.name).font(.caption2.weight(.semibold)).foregroundStyle(color).lineLimit(1)
                    if let digits { Text(verbatim: digits).font(.system(size: 9, weight: .medium).monospacedDigit()).foregroundStyle(color.opacity(0.8)) }
                }
            }
            if sim.hasService {
                SignalBars(level: sim.signal)
                if showNet, let n = sim.net { Text(n).font(.caption2.weight(.semibold)) }
                if sim.roaming == true { Text("R").font(.caption2.weight(.bold)).foregroundStyle(.orange) }
            } else {
                Text(sim.service == "emergency" ? "SOS" : String(localized: "No service")).font(.caption2).foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

struct SignalBars: View {
    let level: Int
    var body: some View {
        HStack(alignment: .bottom, spacing: 1) {
            ForEach(0..<4, id: \.self) { i in
                RoundedRectangle(cornerRadius: 1)
                    .fill(i < level ? Color.primary : Color.secondary.opacity(0.3))
                    .frame(width: 3, height: CGFloat(4 + i * 2))
            }
        }
        .accessibilityLabel(Text("Signal \(level) of 4"))
    }
}

/// Contact photos decoded once: rows used to decode the base64 photo on every redraw.
enum PhotoCache {
    private static let cache: NSCache<NSString, UIImage> = { let c = NSCache<NSString, UIImage>(); c.countLimit = 400; return c }()
    static func image(_ base64: String) -> UIImage? {
        let key = base64 as NSString
        if let i = cache.object(forKey: key) { return i }
        guard let d = Data(base64Encoded: base64), let i = UIImage(data: d) else { return nil }
        cache.setObject(i, forKey: key)
        return i
    }
}

struct Avatar: View {
    let name: String
    var photo: String? = nil
    var size: CGFloat = 40

    var body: some View {
        Group {
            if let photo, let img = PhotoCache.image(photo) {
                Image(uiImage: img).resizable().scaledToFill()
            } else {
                ZStack {
                    LinearGradient(colors: [Color(red: 0.36, green: 0.34, blue: 0.43), Color(red: 0.22, green: 0.18, blue: 0.33)],   // theme: ok, iOS 26 Phone avatar
                                   startPoint: .top, endPoint: .bottom)
                    if let text = AvatarImage.initials(name) {
                        Text(text).font(.system(size: size * 0.42, weight: .medium)).foregroundStyle(.white)
                    } else {
                        Image(systemName: "person.fill").font(.system(size: size * 0.5)).foregroundStyle(.white)
                    }
                }
            }
        }
        .frame(width: size, height: size)
        .clipShape(Circle())
    }
}

/// A compact SIM switch for the message composer: the chosen SIM's card in its carrier colour; a tap switches to the
/// other SIM (the text field says which one sends).
struct SimToggle: View {
    @Environment(\.appModel) private var model
    @Binding var sub: Int?

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let sims = model.sims
        if sims.count > 1 {
            let cur = sims.first { $0.sub == sub } ?? sims[0]
            Button {
                UISelectionFeedbackGenerator().selectionChanged()
                sub = (sims.first { $0.sub != cur.sub } ?? cur).sub
            } label: {
                Image(systemName: "simcard.fill").font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(model.carrier(cur).color)
                    .frame(width: 34, height: 34)
                    .background(Color(white: 0.17), in: Circle())   // theme: ok, Messages' grey button
            }
            .accessibilityLabel(Text(verbatim: model.simLine(cur)))
            .accessibilityHint(Text("Switches the SIM"))
            .accessibilityIdentifier("thread.sim")
        }
    }
}

/// SIM choice for a call or a conversation.
struct SimPicker: View {
    @Environment(\.appModel) private var model
    @Binding var sub: Int?

    var body: some View { WithPerceptionTracking { bodyContent } }

    /// Twin: both SIMs side by side (carrier name and colour); the one not chosen is dimmed. No menu.
    @ViewBuilder private var bodyContent: some View {
        if model.sims.count > 1 {
            HStack(spacing: 8) {
                ForEach(model.sims) { sim in
                    let on = sim.sub == sub
                    let c = model.carrier(sim)
                    Button {
                        guard sub != sim.sub else { return }
                        UISelectionFeedbackGenerator().selectionChanged()
                        sub = sim.sub
                    } label: {
                        HStack(spacing: 5) {
                            Image(systemName: "simcard.fill").font(.system(size: 12, weight: .semibold))
                            VStack(spacing: -1) {
                                Text(verbatim: model.simTitle(sim)).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                                if let d = model.simDigits(sim) { Text(verbatim: d).font(.system(size: 10, weight: .medium).monospacedDigit()).opacity(0.85) }
                            }
                        }
                        .foregroundStyle(on ? c.onColor : c.color)
                        .padding(.horizontal, 13).frame(height: model.simDigits(sim) == nil ? 32 : 40)
                        .background(Capsule().fill(on ? c.color : Color.white.opacity(0.08)))
                        .opacity(on ? 1 : 0.45)
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(on ? .isSelected : [])
                    .accessibilityIdentifier("sim.\(sim.slot)")
                }
            }
            .animation(.easeInOut(duration: 0.18), value: sub)
            .accessibilityIdentifier("sim.picker")
        }
    }
}

extension Date {
    init(millis: Int64) { self.init(timeIntervalSince1970: Double(millis) / 1000) }
}

func shortTime(_ ms: Int64) -> String {
    let d = Date(millis: ms)
    if Calendar.current.isDateInToday(d) { return d.formatted(date: .omitted, time: .shortened) }
    if Calendar.current.isDateInYesterday(d) { return String(localized: "Yesterday") }
    return d.formatted(.dateTime.day().month(.abbreviated))
}


/// Puts the keyboard away (before a menu, sheet or dialog opens over a text field).
@MainActor func hideKeyboard() {
    UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
}

extension View {
    /// A "Done" button above number / phone pads, which have no return key to close them.
    func keyboardDoneButton() -> some View {
        toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("Done") { hideKeyboard() }.fontWeight(.semibold)
            }
        }
    }
}

/// The six tab pages. Each is made the first time it is shown and then kept (its scroll position and open screens
/// stay, as in a TabView); only the current one is visible and touchable.
struct TabHost: View {
    @State private var opened: Set<Router.Tab> = [Router.shared.tab]

    var body: some View { WithPerceptionTracking { bodyContent } }

    @ViewBuilder private var bodyContent: some View {
        let current = Router.shared.tab
        ZStack {
            ForEach(Router.Tab.allCases, id: \.self) { t in
                if t == current || opened.contains(t) {
                    // A page at the back is laid out in the space it is given and asks for no more: the Keypad is
                    // taller than its space, and once opened it pushed the whole stack up on every tab, more with the
                    // keyboard (owner, 2026-12-16: Search slid up, the strip went, the X sat under the battery).
                    PageBox(contain: t != current) { page(t) }
                        // The pages at the back keep out of the keyboard's way: the Keypad cannot shrink, so with the
                        // keyboard up it pushed the whole stack up and Search's field and X went under the status bar
                        // (owner, 2026-12-13: the X could not be tapped).
                        .ignoresSafeArea(t == current && t != .keypad && t != .search ? [] : .keyboard)
                        .opacity(t == current ? 1 : 0)
                        .allowsHitTesting(t == current)
                        .accessibilityHidden(t != current)
                        .zIndex(t == current ? 1 : 0)
                }
            }
        }
        .onChangeCompat(of: current) { t in
            opened.insert(t)
            // A page that goes to the back stays in the window, so its text field would keep the keyboard up.
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
        }
    }

    @ViewBuilder private func page(_ t: Router.Tab) -> some View {
        switch t {
        case .recents: RecentsView()
        case .contacts: ContactsView()
        case .keypad: KeypadView()
        case .messages: MessagesView()
        case .link: LinkView()
        case .search: SearchView()
        }
    }
}

/// Holds one page of TabHost. With [contain] it reports only the space it is offered, whatever the page needs, so a
/// page at the back never changes the size of the stack; otherwise it is the page's own size, as before.
/// One container type either way, so the page keeps its state when it goes to the back.
private struct PageBox: Layout {
    var contain: Bool

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let own = subviews.first?.sizeThatFits(proposal) ?? .zero
        return contain ? proposal.replacingUnspecifiedDimensions(by: own) : own
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: CGPoint(x: bounds.midX, y: bounds.midY), anchor: .center, proposal: proposal)
    }
}

extension View {
    /// Runs [action] each time [tab] comes to the front (a kept page gets onAppear only once).
    func onTabShown(_ tab: Router.Tab, _ action: @escaping () -> Void) -> some View {
        onAppear { if Router.shared.tab == tab { action() } }
            .onChangeCompat(of: Router.shared.tab) { t in if t == tab { action() } }
    }
}

private extension UIResponder {
    static weak var edgeBackFound: UIResponder?
    @objc func edgeBackCapture(_ sender: Any?) { UIResponder.edgeBackFound = self }
    /// The view that has the keyboard (the responder chain answers an action sent to nil).
    static func edgeBackFirstResponder() -> UIResponder? {
        edgeBackFound = nil
        UIApplication.shared.sendAction(#selector(edgeBackCapture(_:)), to: nil, from: nil, for: nil)
        return edgeBackFound
    }
}
