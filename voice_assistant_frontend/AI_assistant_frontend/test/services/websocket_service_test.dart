import 'dart:async';
import 'dart:io';

import 'package:ai_assistant_frontend/core/network/websocket_service.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  test('reports connected only after the WebSocket handshake completes',
      () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    final requestReceived = Completer<void>();
    final allowUpgrade = Completer<void>();
    final connected = Completer<void>();
    final states = <bool>[];
    final service = AppWebSocketService(
      url: 'http://127.0.0.1:${server.port}/ws/audio',
    );
    final subscription = service.connectionState.listen((state) {
      states.add(state);
      if (state && !connected.isCompleted) connected.complete();
    });

    server.listen((request) async {
      if (!requestReceived.isCompleted) requestReceived.complete();
      await allowUpgrade.future;
      final socket = await WebSocketTransformer.upgrade(request);
      socket.listen((_) {});
    });

    try {
      service.connect();
      await requestReceived.future.timeout(const Duration(seconds: 5));
      expect(states, isEmpty);

      allowUpgrade.complete();
      await connected.future.timeout(const Duration(seconds: 5));
      expect(states, [true]);
    } finally {
      if (!allowUpgrade.isCompleted) allowUpgrade.complete();
      await subscription.cancel();
      service.dispose();
      await server.close(force: true);
    }
  });

  test('does not reconnect after a fatal close code (1007)', () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    var connections = 0;
    final closed = Completer<void>();
    final service = AppWebSocketService(
      url: 'http://127.0.0.1:${server.port}/ws/audio',
      initialReconnectDelay: const Duration(milliseconds: 50),
      maxReconnectDelay: const Duration(milliseconds: 100),
    );
    final subscription = service.connectionState.listen((state) {
      if (!state && !closed.isCompleted) closed.complete();
    });

    server.listen((request) async {
      connections++;
      final socket = await WebSocketTransformer.upgrade(request);
      await socket.close(1007, 'Unsupported response modality');
    });

    try {
      service.connect();
      await closed.future.timeout(const Duration(seconds: 5));
      await Future<void>.delayed(const Duration(milliseconds: 250));
      expect(connections, 1);
    } finally {
      await subscription.cancel();
      service.dispose();
      await server.close(force: true);
    }
  });

  test('ignores a late socket close event after dispose', () async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    final serverClosedSocket = Completer<void>();
    final clientConnected = Completer<void>();
    final service = AppWebSocketService(
      url: 'http://127.0.0.1:${server.port}/ws/audio',
    );
    final subscription = service.connectionState.listen((state) {
      if (state && !clientConnected.isCompleted) clientConnected.complete();
    });

    server.listen((request) async {
      final socket = await WebSocketTransformer.upgrade(request);
      socket.listen(
        (_) {},
        onDone: () {
          if (!serverClosedSocket.isCompleted) serverClosedSocket.complete();
        },
      );
    });

    try {
      service.connect();
      await clientConnected.future.timeout(const Duration(seconds: 5));
      await subscription.cancel();
      service.dispose();
      await serverClosedSocket.future.timeout(const Duration(seconds: 5));
    } finally {
      await subscription.cancel();
      service.dispose();
      await server.close(force: true);
    }
  });
}
