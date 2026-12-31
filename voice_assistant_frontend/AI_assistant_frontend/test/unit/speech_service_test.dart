import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:ai_assistant_frontend/core/utils/result.dart';
import 'package:ai_assistant_frontend/core/utils/secure_storage.dart';
import 'package:ai_assistant_frontend/services/speech_service.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;

class _CapturingClient extends http.BaseClient {
  _CapturingClient(this.handler);

  final Future<http.Response> Function(int call, List<int> fileBytes) handler;
  int calls = 0;
  final List<int> fileLengths = [];

  @override
  Future<http.StreamedResponse> send(http.BaseRequest request) async {
    calls++;
    final multipart = request as http.MultipartRequest;
    final bytes = await multipart.files.single.finalize().toBytes();
    fileLengths.add(bytes.length);
    final response = await handler(calls, bytes);
    return http.StreamedResponse(
      Stream.value(utf8.encode(response.body)),
      response.statusCode,
      headers: response.headers,
    );
  }
}

Uint8List _makePcmWav({
  required int dataSize,
  int sampleRate = 16000,
  int channels = 1,
  int bitsPerSample = 16,
}) {
  final byteRate = sampleRate * channels * bitsPerSample ~/ 8;
  final blockAlign = channels * bitsPerSample ~/ 8;
  final out = Uint8List(44 + dataSize);
  final bd = ByteData.sublistView(out);
  out.setRange(0, 4, ascii.encode('RIFF'));
  bd.setUint32(4, 36 + dataSize, Endian.little);
  out.setRange(8, 12, ascii.encode('WAVE'));
  out.setRange(12, 16, ascii.encode('fmt '));
  bd.setUint32(16, 16, Endian.little);
  bd.setUint16(20, 1, Endian.little);
  bd.setUint16(22, channels, Endian.little);
  bd.setUint32(24, sampleRate, Endian.little);
  bd.setUint32(28, byteRate, Endian.little);
  bd.setUint16(32, blockAlign, Endian.little);
  bd.setUint16(34, bitsPerSample, Endian.little);
  out.setRange(36, 40, ascii.encode('data'));
  bd.setUint32(40, dataSize, Endian.little);
  for (var i = 0; i < dataSize; i++) {
    out[44 + i] = i % 251;
  }
  return out;
}

void main() {
  late Directory tempDir;
  late SecureStorage storage;

  setUp(() async {
    tempDir = await Directory.systemTemp.createTemp('speech_service_test_');
    storage = SecureStorage.inMemory();
    await storage.saveSession(accessToken: 'jwt-test', userId: 'u-1');
  });

  tearDown(() async {
    if (await tempDir.exists()) await tempDir.delete(recursive: true);
  });

  test('uploads small WAV files in a single request', () async {
    final wav = File('${tempDir.path}${Platform.pathSeparator}small.wav');
    await wav.writeAsBytes(_makePcmWav(dataSize: 32000)); // 1 second

    final client = _CapturingClient((call, _) async =>
        http.Response(jsonEncode({'text': 'Boil water.'}), 200));
    final service = SpeechService(client: client, storage: storage);
    final progress = <String>[];

    final res = await service.transcribeWav(
      wav,
      onProgress: (c, t) => progress.add('$c/$t'),
    );

    expect(res, isA<Success<String>>());
    expect((res as Success<String>).data, 'Boil water.');
    expect(client.calls, 1);
    expect(progress, ['1/1']);
  });

  test('chunks long PCM WAV files cleanly, combines transcripts, and deletes temp files',
      () async {
    // 5 seconds at 16 kHz mono 16-bit = 160,000 bytes; test with 2s chunks & 1s threshold.
    final wav = File('${tempDir.path}${Platform.pathSeparator}long.wav');
    await wav.writeAsBytes(_makePcmWav(dataSize: 160000));

    final client = _CapturingClient((call, bytes) async {
      // Every uploaded chunk must be a valid PCM WAV with matching RIFF/data headers.
      expect(ascii.decode(bytes.sublist(0, 4)), 'RIFF');
      expect(ascii.decode(bytes.sublist(8, 12)), 'WAVE');
      expect(ascii.decode(bytes.sublist(36, 40)), 'data');
      final bd = ByteData.sublistView(Uint8List.fromList(bytes));
      final dataSize = bd.getUint32(40, Endian.little);
      expect(dataSize, bytes.length - 44);
      expect(dataSize % 2, 0);
      return http.Response(jsonEncode({'text': 'Part $call.'}), 200);
    });

    final service = SpeechService(
      client: client,
      storage: storage,
      singleUploadLimitBytes: 32000,
      maxChunkSeconds: 2,
    );
    final progress = <String>[];

    final res = await service.transcribeWav(
      wav,
      onProgress: (c, t) => progress.add('$c/$t'),
    );

    expect(res, isA<Success<String>>());
    expect((res as Success<String>).data, 'Part 1. Part 2. Part 3.');
    expect(client.calls, 3);
    expect(client.fileLengths, [64044, 64044, 32044]);
    expect(progress, ['1/3', '2/3', '3/3']);
    // Only the original wav should remain after chunk cleanup.
    final remaining = tempDir.listSync().map((e) => e.path).toList();
    expect(remaining, [wav.path]);
  });

  test('skips silent chunk while preserving speech from other chunks', () async {
    final wav = File('${tempDir.path}${Platform.pathSeparator}silence.wav');
    await wav.writeAsBytes(_makePcmWav(dataSize: 128000)); // 4 seconds

    final client = _CapturingClient((call, _) async {
      if (call == 2) {
        return http.Response(jsonEncode({'text': '   '}), 200);
      }
      return http.Response(jsonEncode({'text': 'Chunk $call speech.'}), 200);
    });

    final service = SpeechService(
      client: client,
      storage: storage,
      singleUploadLimitBytes: 32000,
      maxChunkSeconds: 2,
    );

    final res = await service.transcribeWav(wav);
    expect(res, isA<Success<String>>());
    expect((res as Success<String>).data, 'Chunk 1 speech.');
  });
}
