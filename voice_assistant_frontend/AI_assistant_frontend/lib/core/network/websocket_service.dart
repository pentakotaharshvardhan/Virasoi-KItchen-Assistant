import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:web_socket_channel/web_socket_channel.dart';
import 'package:web_socket_channel/io.dart';

/// Generic reconnecting WebSocket wrapper used by:
///  - the Ingredient screen (server pushes "item confirmed" events while
///    the user talks to the assistant so the grid updates live)
///  - the Voice Assistant screen (bi-directional STT text / assistant
///    reply / TTS-ready events)
///
/// Usage:
///   final ws = AppWebSocketService(url: ApiConstants.wsVoiceAssistant(id));
///   ws.connect();
///   ws.messages.listen((json) { ... });
///   ws.send({'type': 'user_text', 'text': 'I have two onions'});
class AppWebSocketService {
  AppWebSocketService({
    required this.url,
    this.token,
    this.maxReconnectAttempts = 5,
    this.initialReconnectDelay = const Duration(seconds: 3),
    this.maxReconnectDelay = const Duration(seconds: 30),
    this.onFatalClose,
  });

  final String url;
  final String? token;
  final int maxReconnectAttempts;
  final Duration initialReconnectDelay;
  final Duration maxReconnectDelay;

  /// Fired when the server closes the socket with a non-retryable code (1003/1007/1008)
  /// so the ViewModel can always surface the error even if no JSON error frame arrived.
  void Function(int? code, String? reason)? onFatalClose;

  WebSocketChannel? _channel;
  final _controller = StreamController<Map<String, dynamic>>.broadcast();
  final _binaryController = StreamController<Uint8List>.broadcast();
  final _connectionController = StreamController<bool>.broadcast();
  Timer? _reconnectTimer;
  int _reconnectAttempts = 0;
  bool _reconnectPending = false;
  bool _reconnectDisabled = false;
  bool _backgroundPaused = false;
  bool _isConnected = false;
  bool _manuallyClosed = false;
  bool _disposed = false;

  Stream<Map<String, dynamic>> get messages => _controller.stream;
  Stream<Uint8List> get binaryMessages => _binaryController.stream;
  Stream<bool> get connectionState => _connectionController.stream;

  void connect() {
    if (_disposed) return;
    _manuallyClosed = false;
    _reconnectDisabled = false;
    _reconnectPending = false;
    _reconnectTimer?.cancel();

    try {
      Uri uri = Uri.parse(url);
      uri = switch (uri.scheme) {
        'http' => uri.replace(scheme: 'ws'),
        'https' => uri.replace(scheme: 'wss'),
        'ws' || 'wss' => uri,
        _ => throw ArgumentError.value(
            uri.scheme, 'url', 'Unsupported WebSocket URL scheme'),
      };

      // Attach token as query param
      if (token != null) {
        uri = uri.replace(queryParameters: {
          ...uri.queryParameters,
          'token': token!,
        });
      }

      debugPrint(
          "[WS] CONNECTING ${uri.scheme}://${uri.authority}${uri.path} (attempt=${_reconnectAttempts + 1})");

      final channel = IOWebSocketChannel.connect(uri);
      _channel = channel;

      channel.stream.listen(
        (event) {
          if (_disposed || !identical(_channel, channel)) return;
          if (event is List<int>) {
            _binaryController.add(Uint8List.fromList(event));
            return;
          }
          try {
            final decoded =
                jsonDecode(event.toString()) as Map<String, dynamic>;
            _controller.add(decoded);
          } catch (e) {
            debugPrint("[WS] DECODE_ERROR $e");
          }
        },
        onError: (e) {
          if (_disposed || !identical(_channel, channel)) return;
          debugPrint("[WS] ERROR $e");
          _isConnected = false;
          _connectionController.add(false);
          if (!_manuallyClosed && !_reconnectDisabled && !_backgroundPaused) {
            _scheduleReconnect();
          }
        },
        onDone: () {
          if (_disposed || !identical(_channel, channel)) return;
          final code = channel.closeCode;
          final reason = channel.closeReason;
          debugPrint("[WS] CLOSED code=$code reason=$reason");
          _isConnected = false;
          _connectionController.add(false);
          if (_isFatalCloseCode(code)) {
            debugPrint("[WS] FATAL_CLOSE stopping reconnects (code=$code, reason=$reason)");
            _reconnectDisabled = true;
            _reconnectTimer?.cancel();
            onFatalClose?.call(code, reason);
            return;
          }
          if (!_manuallyClosed && !_reconnectDisabled && !_backgroundPaused) {
            _scheduleReconnect();
          }
        },
      );
      channel.ready.then<void>(
        (_) {
          if (!_disposed && identical(_channel, channel) && !_manuallyClosed) {
            debugPrint("[WS] CONNECTED ${uri.scheme}://${uri.authority}${uri.path}");
            _reconnectAttempts = 0;
            _isConnected = true;
            _connectionController.add(true);
          }
        },
        onError: (Object error) {
          if (_disposed || !identical(_channel, channel) || _manuallyClosed) {
            return;
          }
          debugPrint("[WS] HANDSHAKE_FAILED $error");
          _isConnected = false;
          _connectionController.add(false);
          if (!_reconnectDisabled && !_backgroundPaused) _scheduleReconnect();
        },
      );
    } catch (e) {
      debugPrint("[WS] SETUP_ERROR $e");
      if (!_disposed) _connectionController.add(false);
      if (!_manuallyClosed && !_reconnectDisabled) _scheduleReconnect();
    }
  }

  static bool _isFatalCloseCode(int? code) =>
      code == 1003 || code == 1007 || code == 1008;

  /// Disables further automatic reconnect attempts (used after a fatal server error).
  void stopReconnecting() {
    debugPrint("[WS] RECONNECT_DISABLED");
    _reconnectDisabled = true;
    _reconnectPending = false;
    _reconnectTimer?.cancel();
  }

  /// Pauses retry timers while the app is backgrounded/locked so Android's
  /// cut DNS/network does not exhaust [maxReconnectAttempts].
  void pauseReconnects() {
    _backgroundPaused = true;
    _reconnectPending = false;
    _reconnectTimer?.cancel();
  }

  /// Resumes reconnection when returning from background/lock and reconnects
  /// immediately if the socket dropped while away.
  void resumeAndReconnectIfNeeded() {
    if (_disposed || _manuallyClosed) return;
    _backgroundPaused = false;
    if (_reconnectDisabled) return;
    if (!_isConnected) {
      _reconnectAttempts = 0;
      _reconnectPending = false;
      _reconnectTimer?.cancel();
      debugPrint("[WS] RESUME_RECONNECT");
      connect();
    }
  }

  void _scheduleReconnect() {
    if (_manuallyClosed ||
        _disposed ||
        _reconnectDisabled ||
        _reconnectPending ||
        _backgroundPaused) {
      return;
    }
    if (_reconnectAttempts >= maxReconnectAttempts) {
      debugPrint("[WS] RECONNECT_EXHAUSTED max=$maxReconnectAttempts");
      return;
    }
    final multiplier = 1 << _reconnectAttempts;
    final delayMs = (initialReconnectDelay.inMilliseconds * multiplier)
        .clamp(initialReconnectDelay.inMilliseconds, maxReconnectDelay.inMilliseconds);
    _reconnectAttempts++;
    _reconnectPending = true;
    debugPrint("[WS] RECONNECT_SCHEDULED attempt=$_reconnectAttempts/$maxReconnectAttempts delayMs=$delayMs");
    _reconnectTimer?.cancel();
    _reconnectTimer = Timer(Duration(milliseconds: delayMs), () {
      _reconnectPending = false;
      if (!_manuallyClosed && !_disposed && !_reconnectDisabled) connect();
    });
  }

  void send(dynamic payload) {
    if (_disposed) return;
    try {
      if (payload is Map<String, dynamic>) {
        _channel?.sink.add(jsonEncode(payload));
      } else {
        // Direct binary support for raw audio bytes
        _channel?.sink.add(payload);
      }
    } catch (e) {
      debugPrint("[WS] SEND_ERROR $e");
    }
  }

  void sendBinary(Uint8List payload) {
    if (_disposed) return;
    try {
      _channel?.sink.add(payload);
    } catch (e) {
      debugPrint("[WS] SEND_BINARY_ERROR $e");
    }
  }

  void close() {
    if (_manuallyClosed || _disposed) return;
    _manuallyClosed = true;
    _reconnectPending = false;
    _reconnectTimer?.cancel();
    _channel?.sink.close();
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _manuallyClosed = true;
    _reconnectPending = false;
    _reconnectTimer?.cancel();
    _channel?.sink.close();
    _controller.close();
    _binaryController.close();
    _connectionController.close();
  }
}
