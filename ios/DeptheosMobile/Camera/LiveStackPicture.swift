import SwiftUI

/// The stack so far, while a burst is stacked as it is shot: the whole
/// picture, fitted. A photo, so never mirrored.
struct LiveStackPicture: View {
    static let cornerRadius: CGFloat = 8
    let image: CGImage

    var body: some View {
        Image(decorative: image, scale: 1)
            .resizable()
            .aspectRatio(contentMode: .fit)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(.black)
            .accessibilityHidden(true)
    }
}
