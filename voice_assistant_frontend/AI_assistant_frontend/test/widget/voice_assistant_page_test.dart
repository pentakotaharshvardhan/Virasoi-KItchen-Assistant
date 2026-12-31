import 'package:ai_assistant_frontend/core/utils/secure_storage.dart';
import 'package:ai_assistant_frontend/view_models/voice_viewmodel.dart';
import 'package:ai_assistant_frontend/views/voice/voice_assistant_page.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provider/provider.dart';

import '../helpers/fakes.dart';

void main() {
  late FakeLiveAudioEngine audio;
  late FakeWebSocket ws;
  late VoiceViewModel vm;

  setUp(() {
    audio = FakeLiveAudioEngine();
    ws = FakeWebSocket();
    vm = VoiceViewModel(
      audioEngine: audio,
      storage: SecureStorage.inMemory(),
      wsFactory: (url, token) => ws,
    );
  });

  Widget harness({bool helpMode = false}) =>
      ChangeNotifierProvider<VoiceViewModel>.value(
        value: vm,
        child: MaterialApp(
          home: VoiceAssistantPage(sessionId: 'sess-ui', helpMode: helpMode),
        ),
      );

  /// The listening indicator pulses forever, so `pumpAndSettle` can never be used here.
  Future<void> start(WidgetTester tester, {bool helpMode = false}) async {
    await tester.pumpWidget(harness(helpMode: helpMode));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump();
  }

  Future<void> finish(WidgetTester tester) async {
    vm.stopListening();
    await tester.pump();
    await tester.pumpWidget(const SizedBox());
    vm.dispose();
  }

  testWidgets('renders the chat input and starts listening automatically', (tester) async {
    await start(tester);

    expect(find.byType(TextField), findsOneWidget);
    // While connected the mic button shows the stop symbol.
    expect(find.byIcon(Icons.stop_rounded), findsOneWidget);
    expect(find.text('Listening'), findsOneWidget);
    expect(find.text('Repeat'), findsOneWidget);
    expect(audio.startCaptureCalls, greaterThanOrEqualTo(1));

    await finish(tester);
  });

  testWidgets('shows the helper title in help mode', (tester) async {
    await start(tester, helpMode: true);

    expect(find.text('Help'), findsOneWidget);

    await finish(tester);
  });

  testWidgets('tapping the mic while listening stops the session', (tester) async {
    await start(tester);

    await tester.tap(find.byIcon(Icons.stop_rounded));
    await tester.pump();

    expect(find.text('Ready'), findsOneWidget);
    expect(audio.capturing, isFalse);

    await finish(tester);
  });

  testWidgets('tapping the mic while idle starts listening again', (tester) async {
    await start(tester);
    await tester.tap(find.byIcon(Icons.stop_rounded));
    await tester.pump();

    await tester.tap(find.byIcon(Icons.mic_rounded));
    await tester.pump();

    expect(find.text('Listening'), findsOneWidget);

    await finish(tester);
  });

  testWidgets('tapping Repeat sends a repeat request for the current step',
      (tester) async {
    await start(tester);

    await tester.tap(find.text('Repeat'));
    await tester.pump();

    expect(ws.sent.any((m) => m is Map && m['type'] == 'repeat'), isTrue);

    await finish(tester);
  });

  testWidgets('the top-right button expands the recipe steps panel', (tester) async {
    await start(tester);

    expect(find.text('Recipe steps'), findsNothing);

    await tester.tap(find.byIcon(Icons.menu_book_rounded));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));

    expect(find.text('Recipe steps'), findsOneWidget);

    await finish(tester);
  });

  testWidgets('renders an assistant response from the server', (tester) async {
    await start(tester);

    ws.emit({'type': 'text', 'text': 'Add the paneer now.'});
    await tester.pump();
    await tester.pump();

    expect(find.text('Add the paneer now.'), findsOneWidget);

    await finish(tester);
  });

  testWidgets('renders a live transcript while the user speaks', (tester) async {
    await start(tester);

    ws.emit({'type': 'INPUT_TRANSCRIPT', 'text': 'I have onions'});
    await tester.pump();

    expect(find.text('I have onions'), findsNWidgets(2));

    await finish(tester);
  });

  testWidgets('says so when the connection to the kitchen drops', (tester) async {
    await start(tester);
    expect(find.text('Connection lost — reconnecting...'), findsNothing);

    ws.emitConnected(value: false);
    await tester.pump();

    expect(find.text('Connection lost — reconnecting...'), findsOneWidget);
    expect(find.byIcon(Icons.wifi_off_rounded), findsOneWidget);

    ws.emitConnected();
    await tester.pump();

    expect(find.text('Connection lost — reconnecting...'), findsNothing);

    await finish(tester);
  });

  testWidgets('tells the user when the microphone permission is denied',
      (tester) async {
    audio.permissionGranted = false;

    await start(tester);

    expect(find.textContaining('Microphone is off'), findsOneWidget);
    // The input row stays, so typing is an obvious fallback.
    expect(find.byType(TextField), findsOneWidget);

    await finish(tester);
  });

  testWidgets('shows active timer count and removes a timer once the step completes',
      (tester) async {
    await start(tester);

    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Simmer rice and boil dal.',
        'spokenByTool': true,
        'dishes': [
          {
            'dishName': 'Jeera Rice',
            'status': 'IN_PROGRESS',
            'steps': [
              {
                'stepNumber': 4,
                'status': 'TIMER_RUNNING',
                'secondsRemaining': 120,
              }
            ],
          },
          {
            'dishName': 'Dal',
            'status': 'IN_PROGRESS',
            'steps': [
              {
                'stepNumber': 2,
                'status': 'TIMER_COMPLETED_AWAITING_USER',
              }
            ],
          },
        ],
      },
    });
    await tester.pump();

    expect(find.text('2 active timers'), findsOneWidget);
    expect(find.textContaining('Jeera Rice · S4'), findsOneWidget);
    expect(find.textContaining('Dal · S2 · Timer done'), findsOneWidget);

    // Passing Dal step 2 removes its timer chip and drops the count to 1.
    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Next step.',
        'spokenByTool': true,
        'dishes': [
          {
            'dishName': 'Jeera Rice',
            'status': 'IN_PROGRESS',
            'steps': [
              {
                'stepNumber': 4,
                'status': 'TIMER_RUNNING',
                'secondsRemaining': 115,
              }
            ],
          },
          {
            'dishName': 'Dal',
            'status': 'IN_PROGRESS',
            'steps': [
              {'stepNumber': 2, 'status': 'COMPLETED'}
            ],
          },
        ],
      },
    });
    await tester.pump();

    expect(find.text('1 active timer'), findsOneWidget);
    expect(find.textContaining('Dal · S2'), findsNothing);

    await finish(tester);
  });

  testWidgets('shows blocked-task lock card, sends quick unlock command, and hides when unlocked',
      (tester) async {
    await start(tester);

    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Waiting on stove 1.',
        'spokenByTool': true,
        'blockedTasks': [
          {
            'dishName': 'Jeera Rice',
            'stepNumber': 2,
            'lockedBy': 'STOVE',
            'reason': 'Stove 1 is busy with Paneer Masala (step 2: Heat butter).',
            'unlockCommand': 'Say "stove 1 is done" when finished.',
            'quickCommand': 'stove 1 is done',
          },
        ],
      },
    });
    await tester.pump();

    expect(find.text('Waiting: Jeera Rice · S2'), findsOneWidget);
    expect(find.textContaining('Stove 1 is busy with Paneer Masala'), findsOneWidget);
    expect(find.text('stove 1 is done'), findsOneWidget);

    await tester.tap(find.text('stove 1 is done'));
    await tester.pump();

    expect(
      ws.sent.any((m) =>
          m is Map && m['type'] == 'text_input' && m['text'] == 'stove 1 is done'),
      isTrue,
    );

    ws.emit({
      'type': 'session_snapshot',
      'data': {
        'message': 'Start Jeera Rice step 2.',
        'spokenByTool': true,
        'blockedTasks': [],
      },
    });
    await tester.pump();

    expect(find.text('Waiting: Jeera Rice · S2'), findsNothing);

    await finish(tester);
  });
}
