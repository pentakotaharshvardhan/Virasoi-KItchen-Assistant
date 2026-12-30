import 'dart:async';
import 'dart:convert';

import 'package:audioplayers/audioplayers.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_tts/flutter_tts.dart';
import 'package:http/http.dart' as http;

import '../core/constants/api_constants.dart';
import '../core/utils/secure_storage.dart';

/// Small contract so widget tests can capture announcements without touching
/// the network or the platform audio plugins.
abstract class TtsEngine {
  Future<void> speak(String text);
  Future<void> stop();
  void dispose();
}

/// Speaks ingredient cards with Google Cloud TTS (backend endpoint, authenticated
/// with the app JWT). The backend owns the `AI_API_KEY`; the app never sees it.
/// If the cloud call fails we fall back to on-device TTS so the checklist never
/// goes silent.
class GoogleCloudTtsService implements TtsEngine {
  GoogleCloudTtsService({
    http.Client? client,
    SecureStorage? storage,
    AudioPlayer? player,
    FlutterTts? fallback,
  })  : _client = client ?? http.Client(),
        _storage = storage ?? SecureStorage.instance,
        _player = player ?? AudioPlayer(),
        _fallback = fallback ?? FlutterTts();

  final http.Client _client;
  final SecureStorage _storage;
  final AudioPlayer _player;
  final FlutterTts _fallback;
  bool _disposed = false;

  /// `speak` only resolves once the utterance has finished playing. The ingredient
  /// screen uses that to keep the microphone closed for exactly as long as the
  /// assistant is talking, so Live never hears (and acts on) its own voice.
  int _generation = 0;
  Completer<void>? _playback;

  @override
  Future<void> speak(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty || _disposed) return;

    final generation = ++_generation;
    await _haltPlayback();
    if (_disposed || generation != _generation) return;

    try {
      final token = await _storage.accessToken;
      final response = await _client
          .post(
            Uri.parse('${ApiConstants.baseUrl}${ApiConstants.synthesize}'),
            headers: {
              'Content-Type': 'application/json',
              if (token != null && token.isNotEmpty)
                'Authorization': 'Bearer $token',
            },
            body: jsonEncode({'text': trimmed}),
          )
          .timeout(const Duration(seconds: 20));

      if (response.statusCode < 200 || response.statusCode >= 300) {
        throw StateError('TTS request failed (${response.statusCode})');
      }
      final decoded = jsonDecode(response.body) as Map<String, dynamic>;
      final encoded = decoded['audioBase64']?.toString() ?? '';
      if (encoded.isEmpty) throw StateError('TTS returned no audio');
      if (_disposed || generation != _generation) return;

      final bytes = base64Decode(encoded);
      debugPrint('[TTS] CLOUD_OK chars=${trimmed.length} bytes=${bytes.length}');
      await _playCloud(Uint8List.fromList(bytes), generation);
    } catch (error) {
      if (_disposed || generation != _generation) return;
      debugPrint('[TTS] CLOUD_FALLBACK_TO_DEVICE error=$error');
      await _playOnDevice(trimmed, generation);
    }
  }

  Future<void> _playCloud(Uint8List bytes, int generation) async {
    final completer = Completer<void>();
    _playback = completer;
    final subscription = _player.onPlayerComplete.listen((_) {
      if (!completer.isCompleted) completer.complete();
    });
    try {
      await _player.play(BytesSource(bytes));
      if (_disposed || generation != _generation) return;
      try {
        await completer.future.timeout(const Duration(seconds: 30));
      } on TimeoutException {
        // Playback did start; never fall back to on-device and speak over it.
      }
    } finally {
      await subscription.cancel();
      if (identical(_playback, completer)) _playback = null;
    }
  }

  Future<void> _playOnDevice(String text, int generation) async {
    final completer = Completer<void>();
    _playback = completer;
    try {
      _fallback.setCompletionHandler(() {
        if (!completer.isCompleted) completer.complete();
      });
      _fallback.setCancelHandler(() {
        if (!completer.isCompleted) completer.complete();
      });
      _fallback.setErrorHandler((_) {
        if (!completer.isCompleted) completer.complete();
      });
      await _fallback.speak(text);
      if (_disposed || generation != _generation) return;
      try {
        await completer.future.timeout(const Duration(seconds: 45));
      } on TimeoutException {
        // Some platforms never fire the completion handler; resume listening anyway.
      }
    } catch (error) {
      debugPrint('[TTS] DEVICE_TTS_FAILED error=$error');
      // No audio backend at all (e.g. tests); the visual card still updates.
      if (!completer.isCompleted) completer.complete();
    } finally {
      if (identical(_playback, completer)) _playback = null;
    }
  }

  Future<void> _haltPlayback() async {
    _completePlayback();
    try {
      await _player.stop();
    } catch (_) {
      // Player may not be attached yet.
    }
    try {
      await _fallback.stop();
    } catch (_) {
      // Fallback engine may not be initialised.
    }
  }

  void _completePlayback() {
    final pending = _playback;
    _playback = null;
    if (pending != null && !pending.isCompleted) pending.complete();
  }

  @override
  Future<void> stop() async {
    _generation++;
    await _haltPlayback();
  }

  @override
  void dispose() {
    _disposed = true;
    _generation++;
    _completePlayback();
    _player.dispose();
    try {
      _fallback.stop();
    } catch (_) {
      // Ignore teardown races.
    }
  }
}
