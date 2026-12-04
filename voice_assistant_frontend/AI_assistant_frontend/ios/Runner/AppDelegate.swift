import Flutter
import AVFoundation
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate {
  private let liveAudio = LivePcmAudio()

  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    GeneratedPluginRegistrant.register(with: self)
    if let controller = window?.rootViewController as? FlutterViewController {
      let channel = FlutterMethodChannel(
        name: "com.example.ai_assistant_frontend/live_audio",
        binaryMessenger: controller.binaryMessenger
      )
      channel.setMethodCallHandler { [weak self] call, result in
        guard let self else { return }
        do {
          switch call.method {
          case "startAudioSession":
            try self.liveAudio.start()
            result(nil)
          case "playPcm":
            guard
              let arguments = call.arguments as? [String: Any],
              let bytes = arguments["bytes"] as? FlutterStandardTypedData
            else {
              result(FlutterError(code: "invalid_pcm", message: "PCM audio data is missing.", details: nil))
              return
            }
            try self.liveAudio.play(bytes.data)
            result(nil)
          case "flushPlayback":
            self.liveAudio.flush()
            result(nil)
          case "stopAudioSession":
            self.liveAudio.stop()
            result(nil)
          default:
            result(FlutterMethodNotImplemented)
          }
        } catch {
          result(FlutterError(code: "live_audio", message: error.localizedDescription, details: nil))
        }
      }
    }
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }
}

private final class LivePcmAudio {
  private let engine = AVAudioEngine()
  private let player = AVAudioPlayerNode()
  private var isAttached = false
  private lazy var format = AVAudioFormat(
    standardFormatWithSampleRate: 24000,
    channels: 1
  )!

  func start() throws {
    let session = AVAudioSession.sharedInstance()
    try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.defaultToSpeaker, .allowBluetooth])
    try session.setPreferredSampleRate(24000)
    try session.setPreferredIOBufferDuration(0.01)
    try session.setActive(true)
    if !isAttached {
      engine.attach(player)
      engine.connect(player, to: engine.mainMixerNode, format: format)
      isAttached = true
    }
    if !engine.isRunning {
      try engine.start()
    }
  }

  func play(_ data: Data) throws {
    guard data.count >= 2 else { return }
    try start()
    let sampleCount = data.count / MemoryLayout<Int16>.size
    guard let buffer = AVAudioPCMBuffer(
      pcmFormat: format,
      frameCapacity: AVAudioFrameCount(sampleCount)
    ), let channel = buffer.floatChannelData?[0] else {
      throw NSError(domain: "LivePcmAudio", code: 1, userInfo: [
        NSLocalizedDescriptionKey: "Could not allocate the PCM playback buffer."
      ])
    }
    buffer.frameLength = AVAudioFrameCount(sampleCount)
    data.withUnsafeBytes { rawBuffer in
      let samples = rawBuffer.bindMemory(to: Int16.self)
      for index in 0..<sampleCount {
        channel[index] = Float(samples[index]) / 32768.0
      }
    }
    player.scheduleBuffer(buffer)
    if !player.isPlaying {
      player.play()
    }
  }

  func flush() {
    player.stop()
    player.reset()
    if engine.isRunning {
      player.play()
    }
  }

  func stop() {
    player.stop()
    engine.stop()
    try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
  }
}
