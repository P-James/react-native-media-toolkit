import AVFoundation
import Foundation

/// Handles audio trim on iOS using AVAssetExportSession.
/// Output is always M4A (AAC). Source can be any format AVFoundation can decode
/// (mp3, m4a, wav, aac, caf, ...).
@objc
class AudioProcessor: NSObject {

  typealias ProgressHandler = (_ progress: Float) -> Void
  typealias Completion = (_ result: [String: Any]?, _ error: Error?) -> Void

  // ─── TRIM ────────────────────────────────────────────────────────────────

  @objc
  static func trimAudio(
    uri: String,
    startMs: Double,
    endMs: Double,
    outputPath: String?,
    onProgress: @escaping ProgressHandler,
    completion: @escaping Completion
  ) {
    guard let asset = loadAsset(uri) else {
      completion(nil, MediaToolkitError.invalidInput("Cannot load audio: \(uri)"))
      return
    }
    guard !asset.tracks(withMediaType: .audio).isEmpty else {
      completion(nil, MediaToolkitError.processingFailed("No audio track in source"))
      return
    }

    let out = outputPath ?? tempPath(ext: "m4a")
    let outURL = URL(fileURLWithPath: out)
    removeIfExists(outURL)

    // AppleM4A preset transcodes the audio track to AAC in an M4A container.
    // This works for any decodable input (mp3, wav, etc.) — passthrough is not
    // used because it would fail for non-AAC sources being wrapped in M4A.
    guard let session = AVAssetExportSession(
      asset: asset,
      presetName: AVAssetExportPresetAppleM4A
    ) else {
      completion(nil, MediaToolkitError.processingFailed("Cannot create export session"))
      return
    }

    let start = CMTime(seconds: startMs / 1000.0, preferredTimescale: 600)
    let end   = CMTime(seconds: endMs   / 1000.0, preferredTimescale: 600)
    session.outputFileType = .m4a
    session.outputURL      = outURL
    session.timeRange      = CMTimeRange(start: start, end: end)

    pollProgress(session: session, onProgress: onProgress)

    session.exportAsynchronously {
      switch session.status {
      case .completed:
        completion(audioResult(path: out), nil)
      default:
        completion(nil, session.error ?? MediaToolkitError.processingFailed("Export failed"))
      }
    }
  }

  // ─── Helpers ─────────────────────────────────────────────────────────────

  private static func loadAsset(_ uri: String) -> AVAsset? {
    let path = uri.hasPrefix("file://") ? String(uri.dropFirst(7)) : uri
    let url: URL
    if path.hasPrefix("/") {
      url = URL(fileURLWithPath: path)
    } else if let u = URL(string: uri) {
      url = u
    } else {
      return nil
    }
    // Precise timing for files on the device: without it a VBR MP3 is cut
    // by its Xing table of contents, seconds from the times asked for
    return AVURLAsset(url: url, options: url.isFileURL ? [AVURLAssetPreferPreciseDurationAndTimingKey: true] : nil)
  }

  private static func tempPath(ext: String) -> String {
    let name = UUID().uuidString + "." + ext
    return (NSTemporaryDirectory() as NSString).appendingPathComponent(name)
  }

  private static func removeIfExists(_ url: URL) {
    try? FileManager.default.removeItem(at: url)
  }

  private static func pollProgress(session: AVAssetExportSession, onProgress: @escaping ProgressHandler) {
    // Same blended estimate as VideoProcessor — session.progress is unreliable
    let startTime = Date()
    let estimatedDuration: TimeInterval = 4.0 // audio-only is quicker than video

    let timer = Timer.scheduledTimer(withTimeInterval: 0.08, repeats: true) { t in
      switch session.status {
      case .completed:
        onProgress(1.0)
        t.invalidate()
      case .failed, .cancelled:
        t.invalidate()
      case .exporting, .waiting:
        let elapsed = Date().timeIntervalSince(startTime)
        let timeFraction = min(elapsed / estimatedDuration, 1.0)
        let smoothEstimate = Float(1.0 - pow(1.0 - timeFraction, 2.5)) * 0.92
        let real = session.progress
        let blended = smoothEstimate * 0.8 + real * 0.2
        onProgress(min(blended, 0.95))
      default:
        break
      }
    }
    RunLoop.main.add(timer, forMode: .common)
  }

  private static func audioResult(path: String) -> [String: Any] {
    let fileSize: Int
    if let attrs = try? FileManager.default.attributesOfItem(atPath: path),
       let size = attrs[.size] as? Int {
      fileSize = size
    } else {
      fileSize = 0
    }

    let outAsset = AVURLAsset(url: URL(fileURLWithPath: path))
    let durationMs = Int(outAsset.duration.seconds * 1000)

    return [
      "uri":      "file://" + path,
      "size":     fileSize,
      "width":    0,
      "height":   0,
      "duration": durationMs,
      "mime":     "audio/mp4",
    ]
  }
}
