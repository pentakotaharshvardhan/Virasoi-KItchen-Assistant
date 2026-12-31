import 'package:ai_assistant_frontend/core/utils/app_language.dart';
import 'package:ai_assistant_frontend/core/utils/secure_storage.dart';
import 'package:ai_assistant_frontend/view_models/language_viewmodel.dart';
import 'package:ai_assistant_frontend/views/settings/settings_page.dart';
import 'package:ai_assistant_frontend/view_models/voice_viewmodel.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provider/provider.dart';

import '../helpers/fakes.dart';

void main() {
  test('LanguageViewModel persists Hindi and Telugu selections', () async {
    final storage = SecureStorage.inMemory();
    final vm = LanguageViewModel(storage: storage);
    await vm.load();
    expect(vm.language, AppLanguage.english);

    await vm.setLanguage(AppLanguage.hindi);
    expect(vm.code, 'hi');
    expect(vm.ttsLocale, 'hi-IN');
    expect(await storage.languageCode, 'hi');
    expect(vm.tr('statusListening'), 'सुन रहे हैं');

    await vm.setLanguage(AppLanguage.telugu);
    expect(vm.code, 'te');
    expect(vm.ttsLocale, 'te-IN');
    expect(await storage.languageCode, 'te');
    expect(vm.tr('statusSpeaking'), 'మాట్లాడుతోంది');
    expect(vm.tr('repeat'), 'మళ్లీ చెప్పు');
  });

  testWidgets('SettingsPage switches language to Telugu and notifies voice VM',
      (tester) async {
    final storage = SecureStorage.inMemory();
    final langVm = LanguageViewModel(storage: storage);
    final ws = FakeWebSocket();
    final voiceVm = VoiceViewModel(
      audioEngine: FakeLiveAudioEngine(),
      storage: storage,
      wsFactory: (url, token) => ws,
    );

    await tester.pumpWidget(
      MultiProvider(
        providers: [
          ChangeNotifierProvider<LanguageViewModel>.value(value: langVm),
          ChangeNotifierProvider<VoiceViewModel>.value(value: voiceVm),
        ],
        child: const MaterialApp(home: SettingsPage()),
      ),
    );
    await tester.pumpAndSettle();

    expect(find.text('Settings'), findsOneWidget);
    expect(find.text('हिन्दी'), findsOneWidget);
    expect(find.text('తెలుగు'), findsOneWidget);

    await tester.tap(find.text('తెలుగు'));
    await tester.pumpAndSettle();

    expect(langVm.language, AppLanguage.telugu);
    expect(voiceVm.languageCode, 'te');
    expect(find.text('సెట్టింగ్స్'), findsOneWidget);
    voiceVm.dispose();
  });
}
