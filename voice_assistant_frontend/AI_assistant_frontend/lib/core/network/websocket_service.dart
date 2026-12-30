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
  });

  final String url;
  final String? token;
  final int maxReconnectAttempts;
  final Duration initialReconnectDelay;
  final Duration maxReconnectDelay;

  WebSocketChannel? _channel;
  final _controller = StreamController<Map<String, dynamic>>.broadcast();
  final _binaryController = StreamController<Uint8List>.broadcast();
  final _connectionController = StreamController<bool>.broadcast();
  Timer? _reconnectTimer;
  int _reconnectAttempts = 0;
  bool _reconnectDisabled = false;
  bool _manuallyClosed = false;
  bool _disposed = false;

  Stream<Map<String, dynamic>> get messages => _controller.stream;
  Stream<Uint8List> get binaryMessages => _binaryController.stream;
  Stream<bool> get connectionState => _connectionController.stream;

  void connect() {
    if (_disposed) return;
    _manuallyClosed = false;
    _reconnectDisabled = false;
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
          "WS: Connecting to ${uri.scheme}://${uri.authority}${uri.path}");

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
            debugPrint("WS Decode error: $e");
          }
        },
        onError: (e) {
          if (_disposed || !identical(_channel, channel)) return;
          debugPrint("WS Error: $e");
          _connectionController.add(false);
          if (!_manuallyClosed && !_reconnectDisabled) _scheduleReconnect();
        },
        onDone: () {
          if (_disposed || !identical(_channel, channel)) return;
          final code = channel.closeCode;
          debugPrint("WS Closed code=$code reason=${channel.closeReason}");
          _connectionController.add(false);
          if (_isFatalCloseCode(code)) {
            _reconnectDisabled = true;
            _reconnectTimer?.cancel();
            return;
          }
          if (!_manuallyClosed && !_reconnectDisabled) _scheduleReconnect();
        },
      );
      channel.ready.then<void>(
        (_) {
          if (!_disposed && identical(_channel, channel) && !_manuallyClosed) {
            _reconnectAttempts = 0;
            _connectionController.add(true);
          }
        },
        onError: (Object error) {
          if (_disposed || !identical(_channel, channel) || _manuallyClosed) {
            return;
          }
          debugPrint("WS Connection error: $error");
          _connectionController.add(false);
          if (!_reconnectDisabled) _scheduleReconnect();
        },
      );
    } catch (e) {
      debugPrint("WS Setup error: $e");
      if (!_disposed) _connectionController.add(false);
      if (!_manuallyClosed && !_reconnectDisabled) _scheduleReconnect();
    }
  }

  static bool _isFatalCloseCode(int? code) =>
      code == 1003 || code == 1007 || code == 1008;

  /// Disables further automatic reconnect attempts (used after a fatal server error).
  void stopReconnecting() {
    _reconnectDisabled = true;
    _reconnectTimer?.cancel();
  }

  void _scheduleReconnect() {
    if (_manuallyClosed || _disposed || _reconnectDisabled) return;
    if (_reconnectAttempts >= maxReconnectAttempts) {
      debugPrint("WS: Max reconnect attempts ($maxReconnectAttempts) reached.");
      return;
    }
    final multiplier = 1 << _reconnectAttempts;
    final delayMs = (initialReconnectDelay.inMilliseconds * multiplier)
        .clamp(initialReconnectDelay.inMilliseconds, maxReconnectDelay.inMilliseconds);
    _reconnectAttempts++;
    _reconnectTimer?.cancel();
    _reconnectTimer = Timer(Duration(milliseconds: delayMs), () {
      if (!_manuallyClosed && !_disposed && !_reconnectDisabled) connect();
    });
  }

  void send(dynamic payload) {
    if (_disposed) return;
    if (payload is Map<String, dynamic>) {
      _channel?.sink.add(jsonEncode(payload));
    } else {
      // Direct binary support for raw audio bytes
      _channel?.sink.add(payload);
    }
  }

  void sendBinary(Uint8List payload) {
    if (_disposed) return;
    _channel?.sink.add(payload);
  }

  void close() {
    if (_manuallyClosed || _disposed) return;
    _manuallyClosed = true;
    _reconnectTimer?.cancel();
    _channel?.sink.close();
  }

  void dispose() {
    if (_disposed) return;
    _disposed = true;
    _manuallyClosed = true;
    _reconnectTimer?.cancel();
    _channel?.sink.close();
    _controller.close();
    _binaryController.close();
    _connectionController.close();
  }
}
