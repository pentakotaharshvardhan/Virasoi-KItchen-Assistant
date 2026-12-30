import 'dart:typed_data';

import 'package:ai_assistant_frontend/core/utils/secure_storage.dart';
import 'package:ai_assistant_frontend/models/chat_message_model.dart';
import 'package:ai_assistant_frontend/services/voice_service.dart';
import 'package:ai_assistant_frontend/view_models/voice_viewmodel.dart';
import 'package:flutter_test/flutter_test.dart';

import '../helpers/fakes.dart';

void main() {
  late FakeLiveAudioEngine audio;
  late FakeWebSocket ws;
  late SecureStorage storage;

  setUp(() {
    audio = FakeLiveAudioEngine();
    ws = FakeWebSocket();
    storage = SecureStorage.inMemory();
  });

  VoiceViewModel buildViewModel({Duration? cooldown}) => VoiceViewModel(
        audioEngine: audio,
        storage: storage,
        wsFactory: (url, token) => ws,
        ingredientCommandCooldown: cooldown ?? const Duration(milliseconds: 900),
      );

  Future<void> flush() => Future<void>.delayed(Duration.zero);

  test('connects once and streams microphone PCM continuously', () async {
    final vm = buildViewModel();

    await vm.init('cook-session');
    await flush();
    final pcm = Uint8List.fromList([0, 1, 2, 3]);
    audio.emitFrame(pcm);

    expect(audio.permissionCalls, 1);
    expect(audio.capturing, isTrue);
    expect(ws.connected, isTrue);
    expect(vm.state, VoiceState.listening);
    expect(ws.sent.whereType<Uint8List>().single, pcm);
    expect(vm.sessionId, 'cook-session');
    vm.dispose();
  });

  test('accepts live captions and audio chunks from the bridge', () async {
    final vm = buildViewModel();
    await vm.init('s');

    ws.emit({'type': 'INPUT_TRANSCRIPT', 'text': 'આગળનું પગલું'});
    ws.emitBinary(Uint8List.fromList([10, 11]));
    await flush();

    expect(vm.transcript.single.text, 'આગળનું પગલું');
    expect(vm.transcript.single.sender, ChatSender.user);
    expect(audio.played.single, Uint8List.fromList([10, 11]));
    expect(vm.liveTranscript, 'આગળનું પગલું');
    vm.dispose();
  });

  test('an interruption immediately flushes queued playback audio', () async {
    final vm = buildViewModel();
    await vm.init('s');
    ws.emitBinary(Uint8List.fromList([1, 2]));
    ws.emit({'type': 'INTERRUPTED'});
    await flush();

    expect(audio.flushCalls, 1);
    expect(vm.state, VoiceState.listening);
    vm.dispose();
  });

  test('typed questions use the same live model connection', () async {
    final vm = buildViewModel();
    await vm.init('s', helpMode: true);
    await flush();

    vm.sendTypedText('How do I remove onions?');

    final textMessages = ws.sent.whereType<Map<String, dynamic>>();
    expect(
      textMessages.any((message) =>
          message['type'] == 'text_input' &&
          message['text'] == 'How do I remove onions?'),
      isTrue,
    );
    expect(vm.transcript.single.sender, ChatSender.user);
    vm.dispose();
  });

  test('interruption captions and completion return the orb to listening',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Add the tomatoes.'});
    await flush();
    expect(vm.state, VoiceState.speaking);
    ws.emit({'type': 'TURN_COMPLETE'});
    await flush();

    expect(vm.transcript.single.text, 'Add the tomatoes.');
    expect(vm.transcript.single.sender, ChatSender.assistant);
    expect(vm.state, VoiceState.listening);
    vm.dispose();
  });

  test('session snapshots are relayed to the live model as spoken prompts',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();
    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Stir the sauce for two minutes.',
        'announcementStepId': 'step-1',
        'announcementKind': 'ASSIGNED',
      },
    });
    await flush();

    expect(
      ws.sent.whereType<Map<String, dynamic>>().any((message) =>
          message['type'] == 'prompt' &&
          message['text'] == 'Stir the sauce for two minutes.'),
      isTrue,
    );
    vm.dispose();
  });

  test('ready confirmation invokes the existing cooking callback', () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();
    var started = false;
    await vm.beginReadyCheck(
        onReady: () async => started = true, announce: false);

    ws.emit({'type': 'READY_CONFIRMED'});
    await flush();

    expect(started, isTrue);
    expect(vm.readyCheckActive, isFalse);
    vm.dispose();
  });

  test('ingredients mode opens the ingredients socket and skips cooking status',
      () async {
    String? openedUrl;
    final vm = VoiceViewModel(
      audioEngine: audio,
      storage: storage,
      wsFactory: (url, token) {
        openedUrl = url;
        return ws;
      },
    );

    await vm.init('s', ingredientsMode: true);
    await flush();

    expect(vm.ingredientsMode, isTrue);
    expect(openedUrl, contains('mode=ingredients'));
    expect(
      ws.sent
          .whereType<Map<String, dynamic>>()
          .any((m) => m['type'] == 'status'),
      isFalse,
      reason:
          'the cooking status request must not run on the ingredients screen',
    );
    vm.dispose();
  });

  test('cooking mode keeps the default socket URL', () async {
    String? openedUrl;
    final vm = VoiceViewModel(
      audioEngine: audio,
      storage: storage,
      wsFactory: (url, token) {
        openedUrl = url;
        return ws;
      },
    );

    await vm.init('s');
    await flush();

    expect(vm.ingredientsMode, isFalse);
    expect(openedUrl, isNot(contains('mode=')));
    expect(
      ws.sent
          .whereType<Map<String, dynamic>>()
          .any((m) => m['type'] == 'status'),
      isTrue,
    );
    vm.dispose();
  });

  test('ingredient_command dispatches the action callback', () async {
    final vm = buildViewModel(cooldown: Duration.zero);
    final actions = <String>[];
    vm.onIngredientAction = actions.add;
    await vm.init('s', ingredientsMode: true);
    await flush();

    await vm.endAssistantSpeech();
    ws.emit({'type': 'ingredient_command', 'action': 'OKAY'});
    await flush();
    await vm.endAssistantSpeech();
    ws.emit({
      'type': 'ingredient_command',
      'data': {'action': 'NEXT'},
    });
    await flush();

    expect(actions, ['OKAY', 'NEXT']);
    vm.dispose();
  });

  test('spontaneous ingredient_command without card listening is ignored',
      () async {
    final vm = buildViewModel();
    final actions = <String>[];
    vm.onIngredientAction = actions.add;
    await vm.init('s', ingredientsMode: true);
    await flush();

    // Reproduces the device bug where Gemini kept firing OKAY without new user speech.
    ws.emit({'type': 'ingredient_command', 'action': 'OKAY'});
    await flush();

    expect(actions, isEmpty);
    vm.dispose();
  });

  test('ingredients mode matches OKAY and NEXT directly from INPUT_TRANSCRIPT',
      () async {
    final vm = buildViewModel(cooldown: Duration.zero);
    final actions = <String>[];
    vm.onIngredientAction = actions.add;
    await vm.init('s', ingredientsMode: true);
    await flush();

    ws.emit({'type': 'INPUT_TRANSCRIPT', 'text': 'Okay.'});
    ws.emit({'type': 'INPUT_TRANSCRIPT', 'text': "I don't have it, skip."});
    await flush();

    expect(actions, ['OKAY', 'NEXT']);
    vm.dispose();
  });

  test('nested recoverable error keeps socket alive and shows real message',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({
      'type': 'error',
      'data': {
        'message': "I couldn't tell which step you mean.",
        'recoverable': true,
      },
    });
    await flush();

    expect(vm.liveError, "I couldn't tell which step you mean.");
    expect(vm.wsConnected, isTrue);
    expect(audio.capturing, isTrue);
    vm.dispose();
  });

  test('ingredients mode ignores cooking session snapshots', () async {
    final vm = buildViewModel();
    await vm.init('s', ingredientsMode: true);
    await flush();

    ws.emit({
      'type': 'session_snapshot',
      'data': {'message': 'Stir the sauce for two minutes.'},
    });
    await flush();

    expect(
      ws.sent
          .whereType<Map<String, dynamic>>()
          .any((m) => m['type'] == 'prompt'),
      isFalse,
    );
    vm.dispose();
  });

  test('ingredients mode ignores binary PCM audio and output transcripts',
      () async {
    final vm = buildViewModel();
    await vm.init('s', ingredientsMode: true);
    await flush();

    ws.emitBinary(Uint8List.fromList([1, 2, 3, 4]));
    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Okay, got it.'});
    ws.emit({'type': 'TURN_COMPLETE'});
    await flush();

    expect(audio.played, isEmpty);
    expect(vm.transcript, isEmpty);
    expect(vm.liveTranscript, isEmpty);
    vm.dispose();
  });

  test('cooking mode merges incremental and cumulative output transcripts',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Add '});
    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'the onions.'});
    ws.emit({'type': 'TURN_COMPLETE'});
    await flush();

    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Stir'});
    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Stir for 2 min.'});
    ws.emit({'type': 'TURN_COMPLETE'});
    await flush();

    expect(vm.transcript.map((m) => m.text).toList(), [
      'Add the onions.',
      'Stir for 2 min.',
    ]);
    vm.dispose();
  });

  test('interrupted output preserves the partial assistant transcript',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({'type': 'OUTPUT_TRANSCRIPT', 'text': 'Heat the oil and '});
    ws.emit({'type': 'INTERRUPTED'});
    await flush();

    expect(audio.flushCalls, 1);
    expect(vm.transcript.single.sender, ChatSender.assistant);
    expect(vm.transcript.single.text, 'Heat the oil and');
    expect(vm.liveTranscript, isEmpty);
    expect(vm.state, VoiceState.listening);
    vm.dispose();
  });

  test('an external announcement closes the mic until playback finishes',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();
    expect(audio.capturing, isTrue);

    await vm.beginAssistantSpeech();
    await vm.beginAssistantSpeech();
    expect(audio.capturing, isFalse);
    expect(audio.flushCalls, 2);
    expect(
      ws.sent
          .whereType<Map<String, dynamic>>()
          .where((m) => m['type'] == 'audio_end')
          .length,
      1,
    );
    expect(vm.state, VoiceState.speaking);

    await vm.endAssistantSpeech();
    expect(audio.capturing, isTrue);
    expect(vm.state, VoiceState.listening);
    vm.dispose();
  });

  test('late ingredient_command is ignored while external speech is active',
      () async {
    final vm = buildViewModel();
    final actions = <String>[];
    vm.onIngredientAction = actions.add;
    await vm.init('s', ingredientsMode: true);
    await flush();

    await vm.beginAssistantSpeech();
    ws.emit({'type': 'ingredient_command', 'action': 'OKAY'});
    await flush();

    expect(actions, isEmpty);
    vm.dispose();
  });

  test('session_snapshot marked spokenByTool updates state without re-prompting',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Heat the pan.',
        'announcementStepId': 'step-2',
        'announcementKind': 'ASSIGNED',
        'spokenByTool': true,
      },
    });
    await flush();

    expect(vm.lastSnapshot?['message'], 'Heat the pan.');
    expect(
      ws.sent.whereType<Map<String, dynamic>>().any((m) => m['type'] == 'prompt'),
      isFalse,
    );
    vm.dispose();
  });

  test('fatal server error stops automatic reconnection', () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.emit({'type': 'error', 'message': 'Invalid setup', 'fatal': true});
    await flush();

    expect(ws.stopReconnectingCalls, 1);
    expect(vm.liveError, 'Invalid setup');
    vm.dispose();
  });

  test('fatal close without JSON error frame still surfaces liveError',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    ws.onFatalClose?.call(1008, 'Unsupported setup');
    await flush();

    expect(vm.liveError, contains('Unsupported setup'));
    expect(vm.wsConnected, isFalse);
    expect(audio.capturing, isFalse);
    vm.dispose();
  });

  test('rapid duplicate ingredient_command calls are suppressed by cooldown',
      () async {
    final vm = buildViewModel();
    final actions = <String>[];
    vm.onIngredientAction = actions.add;
    await vm.init('s', ingredientsMode: true);
    await flush();

    await vm.endAssistantSpeech();
    ws.emit({'type': 'ingredient_command', 'action': 'OKAY'});
    await flush();
    await vm.endAssistantSpeech();
    ws.emit({'type': 'ingredient_command', 'action': 'OKAY'});
    ws.emit({'type': 'ingredient_command', 'action': 'NEXT'});
    await flush();

    expect(actions, ['OKAY']);
    vm.dispose();
  });

  test('autoRequestStatus false skips sending status on connect', () async {
    final vm = buildViewModel();
    await vm.init('s', autoRequestStatus: false);
    await flush();

    expect(
      ws.sent.whereType<Map<String, dynamic>>().any((m) => m['type'] == 'status'),
      isFalse,
    );
    vm.dispose();
  });

  test('input transcripts are ignored while an external announcement speaks',
      () async {
    final vm = buildViewModel();
    await vm.init('s');
    await flush();

    await vm.beginAssistantSpeech();
    ws.emit({'type': 'INPUT_TRANSCRIPT', 'text': 'okay'});
    await flush();

    expect(vm.transcript, isEmpty);
    vm.dispose();
  });

  test('denied microphone access leaves typed chat available', () async {
    audio.permissionGranted = false;
    final vm = buildViewModel();
    await vm.init('s', helpMode: true);

    expect(vm.micPermissionDenied, isTrue);
    expect(audio.capturing, isFalse);
    vm.sendTypedText('Hello');
    expect(vm.transcript.single.text, 'Hello');
    vm.dispose();
  });
}
