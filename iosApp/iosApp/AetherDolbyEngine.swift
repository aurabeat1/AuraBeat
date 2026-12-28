import Foundation
#if canImport(AetherEngine)
import AetherEngine
#endif

/// Bridge for AetherEngine's Dolby Atmos / TrueHD / DTS:X playback path on iOS 17.4+.
///
/// Note: AetherEngine is an Apple-only Swift package (iOS / tvOS / macOS / visionOS)
/// and handles decoding/rendering of Atmos streams provided by an Atmos-capable source
/// or local file. Android and Windows desktop continue to use their native audio pipelines.
enum AetherDolbyEngine {
    static var isAvailable: Bool {
        #if canImport(AetherEngine)
        return true
        #else
        return false
        #endif
    }
}
