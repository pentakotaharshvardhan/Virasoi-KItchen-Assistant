import 'dart:async';

import 'package:ai_assistant_frontend/services/server_warmup_service.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';

void main() {
  test('defaults wait up to 3 minutes for cold-starting server', () {
    final service = ServerWarmupService();
    expect(service.attemptTimeout, const Duration(seconds: 15));
    expect(service.retryDelay, const Duration(seconds: 4));
    expect(service.maxWait, const Duration(seconds: 180));
    service.dispose();
  });

  test('returns true immediately when server responds 200', () async {
    var calls = 0;
    final service = ServerWarmupService(
      client: MockClient((request) async {
        calls++;
        expect(request.url.path, '/api/health');
        return http.Response('{"status":"UP"}', 200);
      }),
      retryDelay: const Duration(milliseconds: 10),
      maxWait: const Duration(seconds: 2),
    );

    expect(await service.waitUntilReady(), isTrue);
    expect(calls, 1);
    service.dispose();
  });

  test('retries past 503 responses until server is ready', () async {
    var calls = 0;
    final service = ServerWarmupService(
      client: MockClient((_) async {
        calls++;
        if (calls < 3) return http.Response('starting', 503);
        return http.Response('{"status":"UP"}', 200);
      }),
      retryDelay: const Duration(milliseconds: 10),
      maxWait: const Duration(seconds: 2),
    );

    expect(await service.waitUntilReady(), isTrue);
    expect(calls, 3);
    service.dispose();
  });

  test('returns false when maxWait expires without a 200 response', () async {
    final service = ServerWarmupService(
      client: MockClient((_) async => http.Response('down', 503)),
      retryDelay: const Duration(milliseconds: 20),
      maxWait: const Duration(milliseconds: 80),
    );

    expect(await service.waitUntilReady(), isFalse);
    service.dispose();
  });

  test('keep-alive sends periodic pings and stops cleanly', () async {
    final pinged = Completer<void>();
    var calls = 0;
    final service = ServerWarmupService(
      client: MockClient((_) async {
        calls++;
        if (!pinged.isCompleted) pinged.complete();
        return http.Response('{"status":"UP"}', 200);
      }),
      keepAliveInterval: const Duration(milliseconds: 25),
    );

    service.startKeepAlive();
    await pinged.future.timeout(const Duration(seconds: 2));
    service.stopKeepAlive();
    final afterStop = calls;
    await Future<void>.delayed(const Duration(milliseconds: 80));

    expect(calls, afterStop);
    service.dispose();
  });
}
