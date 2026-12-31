import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:record/record.dart';

abstract class LiveAudioEngine {
  Future<bool> requestMicPermission();
  Future<void> startCapture(void Function(Uint8List frame) onFrame);
  Future<void> stopCapture();
  Future<void> playPcm(Uint8List pcm);
  Future<void> flushPlayback();
  Future<void> dispose();
}

class LiveAudioService implements LiveAudioEngine {
  static const MethodChannel _channel =
      MethodChannel('com.example.ai_assistant_frontend/live_audio');

  /// Keeps the phone screen awake during hands-free cooking so Android does not
  /// drop DNS/network or cut off the microphone mid-recipe.
  static Future<void> setKeepScreenOn(bool enabled) async {
    try {
      await _channel
          .invokeMethod<void>('setKeepScreenOn', {'enabled': enabled});
    } catch (_) {
      // Ignore on unsupported platforms or widget tests without the channel.
    }
  }

  final AudioRecorder _recorder = AudioRecorder();
  StreamSubscription<Uint8List>? _recording;

  @override
  Future<bool> requestMicPermission() async =>
      (await Permission.microphone.request()).isGranted;

  @override
  Future<void> startCapture(void Function(Uint8List frame) onFrame) async {
    if (_recording != null) return;
    await _channel.invokeMethod<void>('startAudioSession');
    final frames = await _recorder.startStream(
      const RecordConfig(
        encoder: AudioEncoder.pcm16bits,
        sampleRate: 16000,
        numChannels: 1,
        androidConfig: AndroidRecordConfig(
          audioSource: AndroidAudioSource.voiceCommunication,
          audioManagerMode: AudioManagerMode.modeInCommunication,
          speakerphone: true,
        ),
        iosConfig: IosRecordConfig(manageAudioSession: false),
      ),
    );
    _recording = frames.listen(onFrame);
  }

  @override
  Future<void> stopCapture() async {
    final recording = _recording;
    _recording = null;
    await recording?.cancel();
    if (await _recorder.isRecording()) await _recorder.stop();
  }

  @override
  Future<void> playPcm(Uint8List pcm) async {
    await _channel.invokeMethod<void>('playPcm', {'bytes': pcm});
  }

  @override
  Future<void> flushPlayback() async {
    await _channel.invokeMethod<void>('flushPlayback');
  }

  Future<void> releaseAudioSession() async {
    await stopCapture();
    await _channel.invokeMethod<void>('stopAudioSession');
  }

  @override
  Future<void> dispose() async {
    await releaseAudioSession();
    await _recorder.dispose();
  }
}
