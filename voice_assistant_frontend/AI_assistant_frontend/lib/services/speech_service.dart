import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:http/http.dart' as http;

import '../core/constants/api_constants.dart';
import '../core/utils/result.dart';
import '../core/utils/secure_storage.dart';

class SpeechService {
  SpeechService({
    http.Client? client,
    SecureStorage? storage,
    this.singleUploadLimitBytes = 4 * 1024 * 1024,
    this.maxChunkSeconds = 60,
    this.maxTotalBytes = 100 * 1024 * 1024,
  })  : _client = client ?? http.Client(),
        _storage = storage ?? SecureStorage.instance;

  final http.Client _client;
  final SecureStorage _storage;

  /// Recordings up to this size are sent in one request (~2 minutes of 16 kHz mono WAV).
  /// Larger recordings are split into valid PCM WAV chunks before uploading so they stay
  /// comfortably below the backend's 10 MB upload limit and Gemini's per-call timeout.
  final int singleUploadLimitBytes;
  final int maxChunkSeconds;
  final int maxTotalBytes;

  static const int _backendSingleFileLimit = 9 * 1024 * 1024;

  Future<Result<String>> transcribeWav(
    File file, {
    void Function(int completed, int total)? onProgress,
  }) async {
    if (!await file.exists()) {
      return const Failure('The audio file is missing.');
    }
    final size = await file.length();
    if (size == 0) return const Failure('The audio file is empty.');
    if (size > maxTotalBytes) {
      return const Failure('Recording is too large (max 100 MB).');
    }

    final token = await _storage.accessToken;
    if (token == null || token.isEmpty) {
      return const Failure('Please sign in again before uploading audio.');
    }

    if (size <= singleUploadLimitBytes) {
      onProgress?.call(1, 1);
      return _transcribeSingleFile(file, token);
    }

    final tempFiles = <File>[];
    try {
      final chunks = await _splitWavIntoChunks(file, tempFiles);
      if (chunks == null) {
        if (size > _backendSingleFileLimit) {
          return const Failure(
              'This WAV format cannot be split automatically. Choose a smaller PCM WAV recording (under 9 MB).');
        }
        onProgress?.call(1, 1);
        return _transcribeSingleFile(file, token);
      }

      debugPrint('[ANCESTOR] CHUNKED_UPLOAD totalChunks=${chunks.length} totalBytes=$size');
      final parts = <String>[];
      var lastEmptyFailure =
          'No speech was recognized. Try a clearer or longer recording.';
      for (var i = 0; i < chunks.length; i++) {
        onProgress?.call(i + 1, chunks.length);
        final res = await _transcribeSingleFile(chunks[i], token);
        switch (res) {
          case Success(data: final text):
            if (text.trim().isNotEmpty) parts.add(text.trim());
            break;
          case Failure(message: final message):
            // A silent pause chunk at the start/middle/end shouldn't abort a long recording.
            if (message.toLowerCase().contains('no speech')) {
              lastEmptyFailure = message;
              debugPrint('[ANCESTOR] CHUNK_EMPTY index=${i + 1}/${chunks.length}');
              continue;
            }
            return Failure(
                'Part ${i + 1} of ${chunks.length} failed: $message');
        }
      }

      if (parts.isEmpty) return Failure(lastEmptyFailure);
      return Success(parts.join(' '));
    } on Exception catch (error) {
      debugPrint('[ANCESTOR] CHUNK_ERROR error=$error');
      return const Failure('Could not prepare the recording for upload.');
    } finally {
      for (final temp in tempFiles) {
        try {
          if (await temp.exists()) await temp.delete();
        } catch (_) {
          // Best-effort cleanup of temp chunk files.
        }
      }
    }
  }

  Future<Result<String>> _transcribeSingleFile(File file, String token) async {
    try {
      final request = http.MultipartRequest(
        'POST',
        Uri.parse('${ApiConstants.baseUrl}${ApiConstants.transcribe}'),
      );
      request.headers['Authorization'] = 'Bearer $token';
      request.files.add(
        await http.MultipartFile.fromPath(
          'file',
          file.path,
          filename: file.uri.pathSegments.last,
        ),
      );

      final streamed =
          await _client.send(request).timeout(const Duration(seconds: 60));
      final response = await http.Response.fromStream(streamed);
      dynamic decoded;
      try {
        decoded = response.body.isEmpty ? {} : jsonDecode(response.body);
      } on FormatException {
        return const Failure(
            'The transcription service returned an invalid response.');
      }
      if (response.statusCode < 200 || response.statusCode >= 300) {
        final message = decoded is Map && decoded['message'] != null
            ? decoded['message'].toString()
            : 'Audio transcription failed (${response.statusCode}).';
        return Failure(message);
      }
      final transcript = decoded is Map ? decoded['text']?.toString() : null;
      if (transcript == null || transcript.trim().isEmpty) {
        return const Failure(
            'No speech was recognized. Try a clearer or longer recording.');
      }
      return Success(transcript.trim());
    } on Exception catch (error) {
      if (error is SocketException) {
        return const Failure('No internet connection. Check your network.');
      }
      if (error is TimeoutException) {
        return const Failure('Transcription timed out. Please try again.');
      }
      return const Failure('Could not upload the recording. Please try again.');
    }
  }

  /// Splits a PCM WAV file into frame-aligned chunk files on disk (without loading the
  /// entire recording into memory). Returns `null` if the file is not a standard PCM WAV.
  Future<List<File>?> _splitWavIntoChunks(File file, List<File> tempFiles) async {
    final raf = await file.open(mode: FileMode.read);
    try {
      final header = await _parseWavHeader(raf);
      if (header == null || header.dataSize <= 0) return null;

      final bytesPerSecond = header.byteRate;
      if (bytesPerSecond <= 0 || header.blockAlign <= 0) return null;

      var chunkDataBytes = bytesPerSecond * maxChunkSeconds;
      if (chunkDataBytes > _backendSingleFileLimit - 44) {
        chunkDataBytes = _backendSingleFileLimit - 44;
      }
      // Align chunk size down to a whole audio frame so no sample is cut mid-frame.
      chunkDataBytes -= chunkDataBytes % header.blockAlign;
      if (chunkDataBytes <= 0) return null;

      if (header.dataSize <= chunkDataBytes) return [file];

      final chunks = <File>[];
      final parent = file.parent;
      final stamp = DateTime.now().microsecondsSinceEpoch;
      var remaining = header.dataSize;
      var offset = header.dataOffset;
      var index = 0;

      while (remaining > 0) {
        index++;
        var take = remaining < chunkDataBytes ? remaining : chunkDataBytes;
        take -= take % header.blockAlign;
        if (take <= 0) break;

        final chunkFile =
            File('${parent.path}${Platform.pathSeparator}chunk_${stamp}_$index.wav');
        tempFiles.add(chunkFile);
        final out = await chunkFile.open(mode: FileMode.write);
        try {
          await out.writeFrom(_buildWavHeader(
            dataSize: take,
            numChannels: header.numChannels,
            sampleRate: header.sampleRate,
            bitsPerSample: header.bitsPerSample,
          ));
          await raf.setPosition(offset);
          var left = take;
          while (left > 0) {
            final readSize = left < 65536 ? left : 65536;
            final bytes = await raf.read(readSize);
            if (bytes.isEmpty) break;
            await out.writeFrom(bytes);
            left -= bytes.length;
          }
        } finally {
          await out.close();
        }
        chunks.add(chunkFile);
        offset += take;
        remaining -= take;
      }
      return chunks.isEmpty ? null : chunks;
    } finally {
      await raf.close();
    }
  }

  Future<_WavHeader?> _parseWavHeader(RandomAccessFile raf) async {
    final fileLen = await raf.length();
    if (fileLen < 44) return null;
    await raf.setPosition(0);
    final riff = await raf.read(12);
    if (riff.length < 12) return null;
    final riffTag = ascii.decode(riff.sublist(0, 4), allowInvalid: true);
    final waveTag = ascii.decode(riff.sublist(8, 12), allowInvalid: true);
    if (riffTag != 'RIFF' || waveTag != 'WAVE') return null;

    int? audioFormat;
    int? numChannels;
    int? sampleRate;
    int? byteRate;
    int? blockAlign;
    int? bitsPerSample;
    int? dataOffset;
    int? dataSize;

    var pos = 12;
    while (pos + 8 <= fileLen) {
      await raf.setPosition(pos);
      final chunkHeader = await raf.read(8);
      if (chunkHeader.length < 8) break;
      final id = ascii.decode(chunkHeader.sublist(0, 4), allowInvalid: true);
      final bd = ByteData.sublistView(chunkHeader);
      final size = bd.getUint32(4, Endian.little);
      final payloadPos = pos + 8;

      if (id == 'fmt ' && size >= 16 && payloadPos + 16 <= fileLen) {
        final fmt = await raf.read(16);
        final fbd = ByteData.sublistView(fmt);
        audioFormat = fbd.getUint16(0, Endian.little);
        numChannels = fbd.getUint16(2, Endian.little);
        sampleRate = fbd.getUint32(4, Endian.little);
        byteRate = fbd.getUint32(8, Endian.little);
        blockAlign = fbd.getUint16(12, Endian.little);
        bitsPerSample = fbd.getUint16(14, Endian.little);
      } else if (id == 'data') {
        dataOffset = payloadPos;
        final available = fileLen - payloadPos;
        dataSize = (size == 0 || size > available) ? available : size;
        break;
      }

      // Chunks are padded to an even byte boundary per RIFF spec.
      final nextPos = payloadPos + size + (size.isOdd ? 1 : 0);
      if (nextPos <= pos || nextPos > fileLen) break;
      pos = nextPos;
    }

    if (audioFormat != 1 ||
        numChannels == null ||
        sampleRate == null ||
        byteRate == null ||
        blockAlign == null ||
        bitsPerSample == null ||
        dataOffset == null ||
        dataSize == null) {
      return null;
    }
    return _WavHeader(
      numChannels: numChannels,
      sampleRate: sampleRate,
      byteRate: byteRate,
      blockAlign: blockAlign,
      bitsPerSample: bitsPerSample,
      dataOffset: dataOffset,
      dataSize: dataSize,
    );
  }

  Uint8List _buildWavHeader({
    required int dataSize,
    required int numChannels,
    required int sampleRate,
    required int bitsPerSample,
  }) {
    final byteRate = sampleRate * numChannels * bitsPerSample ~/ 8;
    final blockAlign = numChannels * bitsPerSample ~/ 8;
    final header = ByteData(44);
    final bytes = header.buffer.asUint8List();
    bytes.setRange(0, 4, ascii.encode('RIFF'));
    header.setUint32(4, 36 + dataSize, Endian.little);
    bytes.setRange(8, 12, ascii.encode('WAVE'));
    bytes.setRange(12, 16, ascii.encode('fmt '));
    header.setUint32(16, 16, Endian.little); // PCM fmt chunk size
    header.setUint16(20, 1, Endian.little); // PCM format
    header.setUint16(22, numChannels, Endian.little);
    header.setUint32(24, sampleRate, Endian.little);
    header.setUint32(28, byteRate, Endian.little);
    header.setUint16(32, blockAlign, Endian.little);
    header.setUint16(34, bitsPerSample, Endian.little);
    bytes.setRange(36, 40, ascii.encode('data'));
    header.setUint32(40, dataSize, Endian.little);
    return bytes;
  }
}

class _WavHeader {
  const _WavHeader({
    required this.numChannels,
    required this.sampleRate,
    required this.byteRate,
    required this.blockAlign,
    required this.bitsPerSample,
    required this.dataOffset,
    required this.dataSize,
  });

  final int numChannels;
  final int sampleRate;
  final int byteRate;
  final int blockAlign;
  final int bitsPerSample;
  final int dataOffset;
  final int dataSize;
}
