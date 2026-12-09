import SwiftUI
@preconcurrency import DeptheosEngine

/// The stack's renders, newest first, heading its list: thumbnail, "#4 ★ ·
/// sharper" over the method and its main setting ("Pyramid · S4"), and for
/// an edited base the engine's count ("2 changes") and Edited; the render
/// shown checked. A tap shows that render, nothing else; one on its way
/// shows progress (a tap on another meanwhile shows that one). Absent
/// before the first render.
struct RendersSection: View {
    static let title = LocalizedStringResource(
        "Renders", comment: "Head of the section of the stack's list (the Frames page, the side bar) that lists its renders, newest first.")

    @Environment(AppModel.self) private var model

    var body: some View {
        if !model.stackRenders.isEmpty {
            // Asked once for the list: the base's row says it whatever is shown.
            let base = model.showing(of: model.base)
            Section {
                ForEach(model.stackRenders, id: \.id) { render in
                    RenderRow(
                        render: render,
                        edits: render.id == model.base && base.edited ? base.baseTileLine ?? "" : nil)
                    // Selecting is for frames.
                    .selectionDisabled()
                }
            } header: {
                Text(Self.title)
                    .foregroundStyle(.secondary)
                    .sourcesHead()
            }
            .disabled(model.held)
        }
    }
}

/// A render's row, with its swipe actions and menu (`renderMenu`).
private struct RenderRow: View {
    @Environment(AppModel.self) private var model
    @Environment(\.sourcesHost) private var host
    @Environment(\.onSourcesReveal) private var onSourcesReveal
    let render: RenderInfo
    /// The edited base's count ("2 changes") and "• Edited"; `nil` for any
    /// other row.
    let edits: String?

    var body: some View {
        let shown = model.result?.renderID == render.id
        Button {
            onSourcesReveal?()
            model.revealViewer(from: host)
            Task { await model.open(render) }
        } label: {
            RenderCard(
                render: render,
                loading: model.opening?.target.render == render.id,
                badge: edits != nil ? AppModel.editedLabel : nil,
                // The engine's words.
                lines: [AppWords.words.algorithmSummary(algorithm: render.settings.algorithm)]
                    + (edits.map { [$0] } ?? [])
            ) {
                if shown {
                    Image(systemName: "checkmark")
                        .font(.body.weight(.semibold))
                        .foregroundStyle(.tint)
                        .accessibilityHidden(true)
                }
            }
        }
        .buttonStyle(.plain)
        // The engine's words: "Render 4, Pyramid, starred".
        .accessibilityLabel(Text(verbatim: render.spokenLabel))
        .accessibilityValue(edits != nil ? AppModel.editedLabel : .empty)
        .accessibilityAddTraits(shown ? .isSelected : [])
        .swipeActions(edge: .leading) {
            Button(
                render.picked ? RenderMenu.unstar : RenderMenu.star,
                systemImage: render.picked ? "star.slash" : "star"
            ) {
                Task { await model.history.togglePicked(render) }
            }
            .tint(.yellow)
        }
        .swipeActions(edge: .trailing) {
            Button(RenderMenu.delete, systemImage: "trash", role: .destructive) {
                let id = render.id
                Task { await model.deleteRenders([id]) }
            }
            .disabled(model.busy)
            Button(RenderInfoView.title, systemImage: "info.circle") {
                model.present(.renderInfo(render.id))
            }
            .tint(.blue)
        }
        .renderMenu(render)
    }
}

extension View {
    /// A render's menu, as the desktop's: Render Info, Compare with
    /// Result, Revert to #n, Rename, the star, then the deletes, at once
    /// into Recently Deleted with Undo (ADR-140).
    func renderMenu(_ render: RenderInfo) -> some View {
        modifier(RenderMenu(render: render))
    }
}

private struct RenderMenu: ViewModifier {
    static let star = LocalizedStringResource("Star", comment: "Render menu item and swipe action: marks the render to keep.")
    static let unstar = LocalizedStringResource("Unstar", comment: "Render menu item and swipe action: takes the star off the render.")
    static let delete = LocalizedStringResource(
        "Delete Render", comment: "Render menu item and swipe action: moves the render to Recently Deleted.")

    @Environment(AppModel.self) private var model
    @Environment(\.sourcesHost) private var host
    @Environment(\.onSourcesReveal) private var onSourcesReveal
    let render: RenderInfo
    /// Asking to be confirmed.
    @State private var asking: RevertInfo?
    @State private var renaming = false
    @State private var draftName = ""

    func body(content: Content) -> some View {
        let shown = model.result?.renderID == render.id
        content
        // As the desktop's: what to look at and Revert, the star, then
        // what deletes.
        .contextMenu {
            Button(RenderInfoView.title, systemImage: "info.circle") {
                model.present(.renderInfo(render.id))
            }
            if model.result?.display != nil, !shown {
                Button(
                    LocalizedStringResource(
                        "Compare with Result",
                        comment: "Render menu item, in the stack's list: lays the render out with the render shown, the result."),
                    systemImage: "square.split.2x1"
                ) {
                    model.closeSources()
                    model.compare(withRender: render.id)
                }
                .disabled(model.busy)
            }
            // As the change line's Revert would, were this render shown.
            let revert = model.showing(of: render.id).revert
            Button(ChangeLine.revertTitle(render.number), systemImage: "arrow.counterclockwise") {
                guard let revert else { return }
                if revert.alert == nil {
                    Task { await model.revert(to: revert.render) }
                } else {
                    asking = revert
                }
            }
            .disabled(revert == nil || model.busy)
            Divider()
            Button(
                LocalizedStringResource("Rename Render…", comment: "Render menu item: asks for a custom name for this render."),
                systemImage: "pencil"
            ) {
                draftName = render.name ?? ""
                renaming = true
            }
            Button(
                render.picked ? Self.unstar : Self.star,
                systemImage: render.picked ? "star.slash" : "star"
            ) {
                Task { await model.history.togglePicked(render) }
            }
            Divider()
            Button(Self.delete, systemImage: "trash", role: .destructive) {
                let id = render.id
                Task { await model.deleteRenders([id]) }
            }
            .disabled(model.busy)
            // The cleanup once this is the result wanted; starred ones stay.
            Button(otherRendersItem(render), systemImage: "trash", role: .destructive) {
                let others = model.history.others(of: render)
                Task { await model.deleteRenders(others) }
            }
            .disabled(model.busy || model.history.others(of: render).isEmpty)
        }
        .revertDialog($asking)
        .alert(
            Text("Rename Render", comment: "Title of the alert that renames a render."),
            isPresented: $renaming
        ) {
            TextField(
                LocalizedStringResource("Name", comment: "Rename Render alert: placeholder of the name field."),
                text: $draftName)
            Button(LocalizedStringResource("Rename", comment: "Rename Render alert: gives the render the name typed.")) {
                let updated = draftName
                Task { await model.history.rename(render, to: updated) }
            }
            Button(LocalizedStringResource("Cancel", comment: "Rename Render alert: closes it without renaming."), role: .cancel) {}
        } message: {
            Text(
                "Give this render a short label to tell it apart in Renders and Search. Leave empty to clear.",
                comment: "Rename Render alert's text.")
        }
    }

    /// "Delete 3 Other Renders": the stack's unstarred renders but `render`.
    private func otherRendersItem(_ render: RenderInfo) -> LocalizedStringResource {
        LocalizedStringResource(
            "Delete \(model.history.others(of: render).count) Other Renders",
            comment: "Menu item on a render in the stack's list: moves the stack's other unstarred renders to Recently Deleted. The placeholder is how many; zero reads 'Delete Other Renders'.")
    }
}

/// Its thumbnail (with `badge`, progress while `loading`), "#4 ★ ·
/// sharper" over `lines`, and `trailing`.
struct RenderCard<Trailing: View>: View {
    @Environment(AppModel.self) private var model
    let render: RenderInfo
    var loading = false
    var badge: LocalizedStringResource?
    let lines: [String]
    @ViewBuilder var trailing: () -> Trailing

    var body: some View {
        HStack(spacing: 12) {
            TileImage(image: model.history.thumbnails[render.id], loading: loading, badge: badge)
            VStack(alignment: .leading, spacing: 2) {
                TileTitle(render: render)
                ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                    Text(verbatim: line)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .lineLimit(2)
                }
            }
            Spacer(minLength: 8)
            trailing()
        }
        .padding(.vertical, 4)
        .contentShape(.rect)
        .showsThumbnail(of: render.id)
    }
}

/// The render glyph, then the engine's "#4 ★ · sharper", the star drawn as
/// `star.fill`.
private struct TileTitle: View {
    let render: RenderInfo

    var body: some View {
        let parts = render.nameLabel(starred: true).string
            .split(separator: "★", maxSplits: 1, omittingEmptySubsequences: false)
            .map { $0.trimmingCharacters(in: .whitespaces) }
        HStack(spacing: 3) {
            Image(systemName: RenderInfo.symbol).font(.caption)
            Text(verbatim: parts[0])
            if parts.count > 1 {
                Image(systemName: "star.fill").font(.caption).foregroundStyle(.yellow)
                if !parts[1].isEmpty {
                    Text(verbatim: parts[1]).lineLimit(1)
                }
            }
        }
        .font(.callout.weight(.medium))
        .monospacedDigit()
        .lineLimit(1)
    }
}

/// Its picture, a badge, and progress while on its way to the viewer.
private struct TileImage: View {
    /// Off in the 300-point side bar, whose thumbnails are smaller so the
    /// lines fit.
    @Environment(\.phoneLayout) private var phoneLayout
    let image: CGImage?
    var loading = false
    var badge: LocalizedStringResource?

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            Group {
                if let image {
                    Image(decorative: image, scale: 1).resizable().scaledToFill()
                } else {
                    Rectangle().fill(.white.opacity(0.08))
                }
            }
            .frame(width: phoneLayout ? 96 : 64, height: phoneLayout ? 54 : 36)
            .clipShape(RoundedRectangle(cornerRadius: 6))
            if let badge {
                HStack(spacing: 4) {
                    EditedDot().accessibilityHidden(true)
                    Text(badge)
                }
                .font(.caption2.weight(.semibold))
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .hudPill()
                .padding(4)
            }
        }
        .overlay {
            if loading {
                ProgressView()
                    .padding(6)
                    .hudPill()
            }
        }
    }
}
