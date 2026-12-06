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

  @override
  Future<void> speak(String text) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty || _disposed) return;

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

      final bytes = base64Decode(encoded);
      await stop();
      if (_disposed) return;
      await _player.play(BytesSource(Uint8List.fromList(bytes)));
      await _player.onPlayerComplete.first
          .timeout(const Duration(seconds: 30), onTimeout: () {});
    } catch (error) {
      debugPrint('Google Cloud TTS unavailable, using on-device voice: $error');
      if (_disposed) return;
      try {
        await _fallback.speak(trimmed);
      } catch (_) {
        // No audio backend at all (e.g. tests); the visual card still updates.
      }
    }
  }

  @override
  Future<void> stop() async {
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

  @override
  void dispose() {
    _disposed = true;
    _player.dispose();
    try {
      _fallback.stop();
    } catch (_) {
      // Ignore teardown races.
    }
  }
}
