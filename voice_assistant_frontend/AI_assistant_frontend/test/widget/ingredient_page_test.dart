import 'dart:async';
import 'dart:convert';

import 'package:ai_assistant_frontend/core/network/api_client.dart';
import 'package:ai_assistant_frontend/core/routes/app_routes.dart';
import 'package:ai_assistant_frontend/core/utils/result.dart';
import 'package:ai_assistant_frontend/core/utils/secure_storage.dart';
import 'package:ai_assistant_frontend/models/ingredient_model.dart';
import 'package:ai_assistant_frontend/services/voice_service.dart';
import 'package:ai_assistant_frontend/view_models/ingredient_viewmodel.dart';
import 'package:ai_assistant_frontend/view_models/voice_viewmodel.dart';
import 'package:ai_assistant_frontend/views/ingredient/ingredient_page.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:provider/provider.dart';

import '../helpers/fakes.dart';
import '../helpers/fixtures.dart';

void main() {
  late FakeIngredientService ingredients;
  late FakeUnsplashService unsplash;
  late FakeLiveAudioEngine audio;
  late FakeWebSocket ws;
  late FakeTtsEngine tts;
  late IngredientViewModel vm;
  late VoiceViewModel voiceVm;
  late SecureStorage storage;

  setUp(() {
    SecureStorage.instance = SecureStorage.inMemory();
    storage = SecureStorage.instance;
    ingredients = FakeIngredientService();
    unsplash = FakeUnsplashService();
    audio = FakeLiveAudioEngine();
    ws = FakeWebSocket();
    tts = FakeTtsEngine();

    ingredients.result = Success(
      recipeWithIngredients([
        IngredientModel(
          id: 'ing-onion',
          name: 'Onion',
          quantityPerServe: 2,
          unit: 'pcs',
          dishNames: ['Test Dish'],
        ),
        IngredientModel(
          id: 'ing-salt',
          name: 'Salt',
          quantityPerServe: 1,
          unit: 'tsp',
          dishNames: ['Test Dish'],
        ),
      ]),
    );

    vm = IngredientViewModel(
      ingredientService: ingredients,
      unsplash: unsplash,
      api: ApiClient.withClient(MockClient((request) async {
        if (request.method == 'POST') {
          return http.Response(jsonEncode({'sessionId': 'sess-1'}), 200,
              headers: {'content-type': 'application/json'});
        }
        return http.Response('{}', 200,
            headers: {'content-type': 'application/json'});
      })),
      storage: storage,
      wsFactory: (url, token) => ws,
    );

    voiceVm = VoiceViewModel(
      audioEngine: audio,
      storage: storage,
      wsFactory: (url, token) => ws,
    );
  });

  tearDown(SecureStorage.reset);

  Widget harness() => MultiProvider(
        providers: [
          ChangeNotifierProvider<IngredientViewModel>.value(value: vm),
          ChangeNotifierProvider<VoiceViewModel>.value(value: voiceVm),
        ],
        child: MaterialApp(
          home: IngredientPage(
            recipeIds: const ['r1'],
            tts: tts,
            micResumeDelay: Duration.zero,
          ),
          onGenerateRoute: (settings) {
            if (settings.name == AppRoutes.voiceAssistant) {
              return MaterialPageRoute(
                builder: (_) => Scaffold(
                  body: Text('COOK:${settings.arguments}'),
                ),
              );
            }
            return null;
          },
        ),
      );

  testWidgets('the voice assistant is active when the ingredients page opens',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    expect(voiceVm.ingredientsMode, isTrue);
    expect(voiceVm.sessionId, 'sess-1');
    expect(voiceVm.wsConnected, isTrue);
    expect(audio.permissionCalls, 1);
    expect(audio.capturing, isTrue);
    expect(tts.spoken, contains('Onion. You need 4 pcs.'));
  });

  testWidgets('the microphone is closed while a card is being read aloud',
      (tester) async {
    tts.speakGate = Completer<void>();

    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    expect(tts.spoken, contains('Onion. You need 4 pcs.'));
    expect(audio.capturing, isFalse);
    expect(voiceVm.state, VoiceState.speaking);

    tts.speakGate!.complete();
    await tester.pumpAndSettle();

    expect(audio.capturing, isTrue);
    expect(voiceVm.state, VoiceState.listening);
  });

  testWidgets('the flip animation is deliberately slow', (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    final switcher =
        tester.widget<AnimatedSwitcher>(find.byType(AnimatedSwitcher));
    expect(switcher.duration, const Duration(milliseconds: 1100));
  });

  testWidgets('a voice OKAY cuts the announcement short and confirms the card',
      (tester) async {
    tts.speakGate = Completer<void>();
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();
    final stopCallsBefore = tts.stopCalls;

    voiceVm.onIngredientAction!('OKAY');
    await tester.pump();

    expect(vm.confirmed.map((i) => i.name), ['Onion']);
    expect(vm.pending.map((i) => i.name), ['Salt']);
    expect(tts.stopCalls, greaterThan(stopCallsBefore));

    tts.speakGate!.complete();
    await tester.pumpAndSettle();
  });

  testWidgets('"done" is accepted as a confirmation just like "okay"',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    voiceVm.onIngredientAction!('DONE');
    await tester.pumpAndSettle();

    expect(vm.confirmed.map((i) => i.name), ['Onion']);
    expect(vm.pending.map((i) => i.name), ['Salt']);
  });

  testWidgets(
      'an unconfirmed ingredient no longer traps the user on the screen',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    expect(find.text('Onion'), findsOneWidget);
    final button = find.text('Continue to cooking (2 left)');
    expect(button, findsOneWidget);

    await tester.ensureVisible(button);
    await tester.pumpAndSettle();
    await tester.tap(button);
    await tester.pumpAndSettle();

    expect(find.textContaining('COOK:'), findsOneWidget);
    expect(find.textContaining('awaitingReady: true'), findsOneWidget);
    expect(vm.sessionId, 'sess-1');
  });

  testWidgets('the button switches to "Start cooking" when nothing is left',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    vm.markConfirmedByNames(['Onion', 'Salt']);
    await tester.pump();

    expect(vm.pending, isEmpty);
    expect(find.text('Start cooking'), findsOneWidget);

    // Let the scheduled hand-off fire so no timer is left pending at teardown.
    await tester.pump(const Duration(milliseconds: 800));
    await tester.pumpAndSettle();

    expect(find.textContaining('COOK:'), findsOneWidget);
  });

  testWidgets('a voice removal confirms the card and shows what changed',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    expect(voiceVm.onIngredientsRemoved, isNotNull);
    voiceVm.onIngredientsRemoved!(['Onion']);

    await tester.pump();
    expect(find.text('Removed from the list: Onion'), findsOneWidget);
    expect(vm.pending.map((i) => i.name), ['Salt']);

    await tester.pumpAndSettle();
  });

  testWidgets('confirming everything moves on to cooking by itself',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    voiceVm.onIngredientsRemoved!(['Onion', 'Salt']);

    await tester.pump(const Duration(milliseconds: 800));
    await tester.pumpAndSettle();

    expect(find.textContaining('COOK:'), findsOneWidget);
  });

  testWidgets('the first card is announced with its required quantity',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    expect(find.text('Onion'), findsOneWidget);
    expect(find.text('Need 4 pcs'), findsOneWidget);
    expect(tts.spoken, contains('Onion. You need 4 pcs.'));
  });

  testWidgets('Next moves the skipped card to the back of the deck',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    await tester.ensureVisible(find.text('Next'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Next'));
    await tester.pumpAndSettle();

    expect(find.text('Salt'), findsOneWidget);
    expect(vm.pending.map((i) => i.name), ['Salt', 'Onion']);

    await tester.ensureVisible(find.text('Next'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Next'));
    await tester.pumpAndSettle();

    expect(find.text('Onion'), findsOneWidget);
    expect(vm.pending.map((i) => i.name), ['Onion', 'Salt']);
  });

  testWidgets('Okay confirms the current card and announces the next one',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    await tester.ensureVisible(find.text('Okay'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Okay'));
    await tester.pumpAndSettle();

    expect(vm.pending.map((i) => i.name), ['Salt']);
    expect(vm.confirmed.map((i) => i.name), ['Onion']);
    expect(find.text('Salt'), findsOneWidget);
    expect(tts.spoken.any((s) => s.startsWith('Salt.')), isTrue);
  });

  testWidgets('Gemini Live ingredient commands drive the card deck',
      (tester) async {
    await tester.pumpWidget(harness());
    await tester.pumpAndSettle();

    voiceVm.onIngredientAction!('NEXT');
    await tester.pumpAndSettle();
    expect(find.text('Salt'), findsOneWidget);
    expect(vm.pending.map((i) => i.name), ['Salt', 'Onion']);

    voiceVm.onIngredientAction!('OKAY');
    await tester.pumpAndSettle();
    expect(vm.pending.map((i) => i.name), ['Onion']);
    expect(vm.confirmed.map((i) => i.name), ['Salt']);
  });
}
