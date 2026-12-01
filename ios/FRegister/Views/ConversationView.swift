import SwiftUI
import UIKit

// Transcript, bubbles and composer laid out like Messages (after tether's iOS app, MIT).

/// One bubble on screen: a stored SMS or a message still being sent from this iPhone.
struct ChatItem: Identifiable {
    let id: String
    let body: String
    let date: Int64
    let mine: Bool
    var sending = false
    var failed = false
    var error: String?
    var pending: Pending?
    var sms: SMS?
    var header: String?
    var tail = true
    var status: String?
}

struct ConversationView: View {
    let addr: String
    @Environment(Store.self) private var store
    @Environment(Bridge.self) private var bridge
    @State private var draft = ""
    @State private var sim = -1
    @State private var retryItem: ChatItem?
    @State private var callInfo = false

    private var key: String { Phones.key(addr) }
    private var thread: ThreadSummary? { store.thread(forKey: key) }
    private var title: String { store.title(addr: thread?.addr ?? addr, name: thread?.name) }

    var body: some View {
        let items = chatItems
        ScrollViewReader { proxy in
            ScrollView {
                // A plain stack, not a lazy one: bubbles of very different heights made the lazy stack's bottom
                // estimate wrong. Older texts come a page at a time with the button at the top.
                VStack(spacing: 0) {
                    if let tid = thread?.tid {
                        if store.loading.contains(tid) {
                            ProgressView().padding(.vertical, 10)
                        } else if store.more[tid] == true {
                            Button {
                                loadOlder(tid)
                            } label: {
                                Label("Show earlier messages", systemImage: "arrow.up.circle")
                                    .font(.footnote.weight(.semibold))
                            }
                            .buttonStyle(.borderless)
                            .padding(.vertical, 10)
                        }
                    }
                    ForEach(items) { item in
                        row(item)
                    }
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 8)
            }
            .defaultScrollAnchor(.bottom)
            .defaultScrollAnchor(.bottom, for: .sizeChanges)
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: items.last?.id) { _, last in
                if let last { withAnimation { proxy.scrollTo(last, anchor: .bottom) } }
            }
        }
        .overlay {
            if items.isEmpty, let tid = thread?.tid, store.messages[tid] == nil, bridge.isConnected {
                ProgressView()
            }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) {
            ComposeBar(text: $draft, sim: $sim, sims: store.status?.sims ?? [], canSend: bridge.isConnected, onSend: send)
        }
        // Like Messages: no tab bar inside a conversation.
        .toolbar(.hidden, for: .tabBar)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .principal) {
                VStack(spacing: 1) {
                    AvatarView(name: title, size: 26)
                    Text(title).font(.caption2).lineLimit(1)
                }
                .accessibilityElement(children: .combine)
            }
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    callInfo = true
                } label: {
                    Image(systemName: "phone")
                }
                .accessibilityLabel("Call")
            }
        }
        .alert("Calling Is Coming", isPresented: $callInfo) {
            Button("OK", role: .cancel) {}
        } message: {
            Text("Calls through your Android phone arrive in the next update.")
        }
        .confirmationDialog(
            "Your message was not delivered.", isPresented: retryShown, titleVisibility: .visible, presenting: retryItem
        ) { item in
            Button("Try Again") { retry(item) }
        } message: { item in
            if let e = item.error { Text(e) }
        }
        .onAppear {
            store.viewingKey = key
            if let tid = thread?.tid {
                store.markSeen(tid)
                bridge.requestThread(tid)
            }
        }
        .onDisappear {
            if store.viewingKey == key { store.viewingKey = nil }
        }
        .onChange(of: thread?.tid) { _, tid in
            guard let tid else { return }
            store.markSeen(tid)
            if store.messages[tid] == nil { bridge.requestThread(tid) }
        }
    }

    // MARK: - Rows

    @ViewBuilder
    private func row(_ item: ChatItem) -> some View {
        if let h = item.header {
            Text(h)
                .font(.caption2.weight(.medium))
                .foregroundStyle(.secondary)
                .padding(.top, 14)
                .padding(.bottom, 6)
        }
        Bubble(
            text: item.body, mine: item.mine, tail: item.tail, failed: item.failed,
            code: item.mine ? nil : OneTimeCode.find(item.body),
            onFailedTap: { retryItem = item },
            onRetry: item.failed ? { retry(item) } : nil
        )
        .opacity(item.sending ? 0.7 : 1)
        .padding(.bottom, item.tail ? 8 : 2)
        .id(item.id)
        if let st = item.status {
            Text(st)
                .font(.caption2.weight(item.failed ? .semibold : .regular))
                .foregroundStyle(item.failed ? Color.red : Color.secondary)
                .frame(maxWidth: .infinity, alignment: .trailing)
                .padding(.trailing, 6)
                .padding(.top, -4)
                .padding(.bottom, 8)
        }
    }

    private var retryShown: Binding<Bool> {
        Binding(get: { retryItem != nil }, set: { if !$0 { retryItem = nil } })
    }

    // MARK: - Data

    private var chatItems: [ChatItem] {
        var list: [ChatItem] = []
        if let tid = thread?.tid {
            for m in store.messages[tid] ?? [] where !m.draft {
                list.append(ChatItem(
                    id: "m\(m.id)", body: m.body, date: m.date, mine: !m.incoming,
                    sending: m.type == 4 || m.type == 6, failed: m.failed,
                    error: m.failed ? "The Android phone couldn't send this message." : nil, sms: m
                ))
            }
        }
        for p in store.pending(forKey: key) {
            list.append(ChatItem(
                id: "p\(p.id)", body: p.body, date: p.date, mine: true,
                sending: p.state == .sending, failed: p.state == .failed, error: p.error, pending: p
            ))
        }
        list.sort { $0.date < $1.date }

        let gap: Int64 = 15 * 60_000
        for i in list.indices {
            let prev = i > 0 ? list[i - 1] : nil
            let next = i + 1 < list.count ? list[i + 1] : nil
            if prev == nil || list[i].date - prev!.date > gap { list[i].header = transcriptTime(list[i].date) }
            list[i].tail = next == nil || next!.mine != list[i].mine || next!.date - list[i].date > gap
            if list[i].failed {
                list[i].status = "Not Delivered"
            } else if list[i].sending {
                list[i].status = "Sending…"
            } else if next == nil && list[i].mine {
                list[i].status = "Sent as Text Message"
            }
        }
        return list
    }

    // MARK: - Actions

    private func send() {
        let body = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !body.isEmpty else { return }
        draft = ""
        bridge.sendSMS(to: thread?.addr ?? addr, body: body, sim: sim)
    }

    private func retry(_ item: ChatItem) {
        retryItem = nil
        if let p = item.pending {
            bridge.retry(p)
        } else if let m = item.sms {
            bridge.sendSMS(to: m.addr, body: m.body, sim: sim)
        }
    }

    private func loadOlder(_ tid: Int64) {
        guard let oldest = store.messages[tid]?.first else { return }
        bridge.requestThread(tid, before: oldest.date)
    }
}

// MARK: - Bubble

/// Bubble outline: a rounded rectangle with the small tail Messages draws on the last bubble of a run.
struct BubbleShape: Shape {
    var onRight: Bool
    var tail: Bool

    func path(in rect: CGRect) -> Path {
        let r: CGFloat = min(18, rect.height / 2)
        var p = Path(roundedRect: rect, cornerRadius: r, style: .continuous)
        if tail {
            // Drawn for the right side, then mirrored for incoming bubbles.
            var t = Path()
            let x = rect.maxX, y = rect.maxY
            t.move(to: CGPoint(x: x - r, y: y))
            t.addLine(to: CGPoint(x: x - 4, y: y))
            t.addQuadCurve(to: CGPoint(x: x + 6, y: y), control: CGPoint(x: x + 1, y: y + 0.5))
            t.addQuadCurve(to: CGPoint(x: x, y: y - 9), control: CGPoint(x: x + 0.5, y: y - 2))
            t.addLine(to: CGPoint(x: x, y: y - r))
            t.closeSubpath()
            if !onRight {
                t = t.applying(CGAffineTransform(translationX: rect.minX + rect.maxX, y: 0).scaledBy(x: -1, y: 1))
            }
            // A union, not addPath: opposite winding would punch a notch where the two overlap.
            p = p.union(t)
        }
        return p
    }
}

struct Bubble: View {
    let text: String
    let mine: Bool
    var tail = true
    var failed = false
    var code: String?
    var onFailedTap: () -> Void = {}
    var onRetry: (() -> Void)?
    @State private var copied = false

    var body: some View {
        VStack(alignment: mine ? .trailing : .leading, spacing: 4) {
            HStack(spacing: 0) {
                if mine { Spacer(minLength: 60) }
                Text(RichText.make(text, mine: mine))
                    // The text's own direction (Persian / English) decides its alignment.
                    .environment(\.layoutDirection, RichText.isRTL(text) ? .rightToLeft : .leftToRight)
                    .multilineTextAlignment(.leading)
                    .tint(mine ? .white : .blue)
                    .padding(.horizontal, 13)
                    .padding(.vertical, 8)
                    .foregroundStyle(mine ? .white : .primary)
                    .background(mine ? Color.green : Color(.systemGray5), in: BubbleShape(onRight: mine, tail: tail))
                    .contentShape(.contextMenuPreview, BubbleShape(onRight: mine, tail: false))
                    .contextMenu {
                        Button {
                            UIPasteboard.general.string = text
                        } label: {
                            Label("Copy", systemImage: "doc.on.doc")
                        }
                        if let code {
                            Button {
                                UIPasteboard.general.string = code
                            } label: {
                                Label("Copy Code \(code)", systemImage: "number")
                            }
                        }
                        if let onRetry {
                            Button(action: onRetry) {
                                Label("Try Again", systemImage: "arrow.clockwise")
                            }
                        }
                    }
                if failed {
                    Button(action: onFailedTap) {
                        Image(systemName: "exclamationmark.circle.fill").foregroundStyle(.red)
                    }
                    .buttonStyle(.plain)
                    .padding(.leading, 6)
                    .accessibilityLabel("Not Delivered")
                }
                if !mine { Spacer(minLength: 60) }
            }
            // One-time code: a one-tap copy button under the bubble, as Messages does.
            if let code {
                Button {
                    UIPasteboard.general.string = code
                    copied = true
                } label: {
                    Label(copied ? "Copied" : "Copy Code \(code)", systemImage: copied ? "checkmark" : "doc.on.doc")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 5)
                        .background(Color(.tertiarySystemFill), in: Capsule())
                }
                .buttonStyle(.plain)
                .padding(.leading, 8)
            }
        }
    }
}

/// Links in a text become tappable; Persian / Arabic text is laid out right to left.
enum RichText {
    private static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)

    static func make(_ text: String, mine: Bool) -> AttributedString {
        var out = AttributedString(text)
        guard let detector else { return out }
        let ns = text as NSString
        for m in detector.matches(in: text, range: NSRange(location: 0, length: ns.length)) {
            guard let url = m.url, let r = Range(m.range, in: text), let ar = Range(r, in: out) else { continue }
            out[ar].link = url
        }
        return out
    }

    static func isRTL(_ text: String) -> Bool {
        for s in text.unicodeScalars where s.properties.isAlphabetic {
            switch s.value {
            case 0x0590...0x08FF, 0xFB1D...0xFDFF, 0xFE70...0xFEFF: return true
            default: return false
            }
        }
        return false
    }
}

// MARK: - Composer

struct ComposeBar: View {
    @Binding var text: String
    @Binding var sim: Int
    let sims: [SimInfo]
    var canSend = true
    let onSend: () -> Void

    private var ready: Bool { canSend && !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    var body: some View {
        HStack(alignment: .bottom, spacing: 8) {
            SimPicker(sim: $sim, sims: sims)
                .padding(.bottom, 3)
            HStack(alignment: .bottom, spacing: 4) {
                TextField("Text Message · SMS", text: $text, axis: .vertical)
                    .lineLimit(1...6)
                    .padding(.leading, 12)
                    .padding(.vertical, 7)
                Button(action: onSend) {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.system(size: 28))
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, ready ? Color.green : Color(.systemGray3))
                }
                .disabled(!ready)
                .padding(.trailing, 3)
                .padding(.bottom, 3)
                .accessibilityLabel("Send")
            }
            .overlay(RoundedRectangle(cornerRadius: 18).strokeBorder(Color(.separator), lineWidth: 1))
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(.bar)
    }
}
