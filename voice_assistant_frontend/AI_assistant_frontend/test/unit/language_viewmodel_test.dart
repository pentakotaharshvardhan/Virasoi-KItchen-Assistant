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
  test('LanguageViewModel persists text and audio languages independently',
      () async {
    final storage = SecureStorage.inMemory();
    final vm = LanguageViewModel(storage: storage);
    await vm.load();
    expect(vm.textLanguage, AppLanguage.english);
    expect(vm.voiceLanguage, AppLanguage.english);

    await vm.setTextLanguage(AppLanguage.hindi);
    expect(vm.textLanguage, AppLanguage.hindi);
    expect(vm.voiceLanguage, AppLanguage.english);
    expect(await storage.textLanguageCode, 'hi');
    expect(await storage.voiceLanguageCode, 'en');
    expect(vm.tr('statusListening'), 'सुन रहे हैं');

    await vm.setVoiceLanguage(AppLanguage.telugu);
    expect(vm.textLanguage, AppLanguage.hindi);
    expect(vm.voiceLanguage, AppLanguage.telugu);
    expect(vm.ttsLocale, 'te-IN');
    expect(await storage.voiceLanguageCode, 'te');
  });

  test('ingredient announcement uses the selected audio language', () {
    expect(
      AppStrings.ingredientAnnouncement(
        AppLanguage.telugu,
        name: 'ghee',
        quantity: '2 tbsp',
        dishLabel: 'jeera rice',
      ),
      'ghee. jeera rice కోసం 2 tbsp కావాలి.',
    );
    expect(
      AppStrings.ingredientAnnouncement(
        AppLanguage.hindi,
        name: 'ghee',
        quantity: '2 tbsp',
      ),
      'ghee। 2 tbsp चाहिए।',
    );
  });

  testWidgets('SettingsPage has separate Text and Audio language options',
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

    expect(find.text('Text language'), findsOneWidget);
    expect(find.text('Audio language'), findsOneWidget);
    expect(find.text('తెలుగు'), findsNWidgets(2));

    // Select Telugu ONLY for Audio language (the second card).
    await tester.tap(find.text('తెలుగు').last);
    await tester.pumpAndSettle();

    // App UI text stays English while voice/audio switches to Telugu!
    expect(langVm.textLanguage, AppLanguage.english);
    expect(langVm.voiceLanguage, AppLanguage.telugu);
    expect(voiceVm.languageCode, 'te');
    expect(find.text('Settings'), findsOneWidget);
    voiceVm.dispose();
  });
}
