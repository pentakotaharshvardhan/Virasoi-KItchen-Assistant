import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;

import '../core/constants/api_constants.dart';

/// Wakes a sleeping backend (e.g. Render free tier) when the app launches and
/// sends lightweight keep-alive pings while the app is open in the foreground
/// so the server does not sleep mid-cooking.
///
/// Render free tier sleeps after ~15 minutes of inactivity, so [keepAliveInterval]
/// defaults to 10 minutes (well under the sleep threshold).
class ServerWarmupService {
  ServerWarmupService({
    http.Client? client,
    this.attemptTimeout = const Duration(seconds: 15),
    this.retryDelay = const Duration(seconds: 4),
    this.maxWait = const Duration(seconds: 180),
    this.keepAliveInterval = const Duration(minutes: 10),
  }) : _client = client ?? http.Client();

  final http.Client _client;
  final Duration attemptTimeout;
  final Duration retryDelay;
  final Duration maxWait;
  final Duration keepAliveInterval;

  Timer? _keepAliveTimer;
  bool _disposed = false;

  Uri get _healthUri =>
      Uri.parse('${ApiConstants.baseUrl}${ApiConstants.health}');

  /// Sends a single lightweight `GET /api/health` request.
  Future<bool> pingOnce() async {
    try {
      final response = await _client.get(_healthUri).timeout(attemptTimeout);
      return response.statusCode >= 200 && response.statusCode < 300;
    } catch (error) {
      debugPrint('[WARMUP] PING_ERROR $error');
      return false;
    }
  }

  /// Repeatedly pings `/api/health` until the server returns 2xx or [maxWait] expires.
  Future<bool> waitUntilReady({
    void Function(int attempt, Duration elapsed)? onProgress,
  }) async {
    final stopwatch = Stopwatch()..start();
    var attempt = 0;

    while (!_disposed) {
      attempt++;
      onProgress?.call(attempt, stopwatch.elapsed);
      debugPrint(
          '[WARMUP] PING attempt=$attempt elapsed=${stopwatch.elapsed.inSeconds}s');

      final ok = await pingOnce();
      if (ok) {
        debugPrint(
            '[WARMUP] READY attempts=$attempt elapsedMs=${stopwatch.elapsedMilliseconds}');
        return true;
      }

      if (stopwatch.elapsed >= maxWait) {
        debugPrint(
            '[WARMUP] FAILED attempts=$attempt elapsed=${stopwatch.elapsed.inSeconds}s');
        return false;
      }

      final remaining = maxWait - stopwatch.elapsed;
      final wait = remaining < retryDelay ? remaining : retryDelay;
      if (wait > Duration.zero) {
        debugPrint('[WARMUP] RETRY in ${wait.inSeconds}s');
        await Future<void>.delayed(wait);
      }
    }
    return false;
  }

  /// Starts periodic keep-alive pings while the app stays active in the foreground.
  void startKeepAlive() {
    if (_disposed) return;
    _keepAliveTimer?.cancel();
    debugPrint(
        '[WARMUP] KEEPALIVE_START interval=${keepAliveInterval.inMinutes}m');
    _keepAliveTimer = Timer.periodic(keepAliveInterval, (_) {
      if (_disposed) return;
      unawaited(pingOnce().then((ok) {
        debugPrint('[WARMUP] KEEPALIVE_PING ok=$ok');
      }));
    });
  }

  /// Stops keep-alive pings (called when the app moves to the background or exits).
  void stopKeepAlive() {
    if (_keepAliveTimer != null) {
      debugPrint('[WARMUP] KEEPALIVE_STOP');
      _keepAliveTimer?.cancel();
      _keepAliveTimer = null;
    }
  }

  void dispose() {
    _disposed = true;
    stopKeepAlive();
  }
}
