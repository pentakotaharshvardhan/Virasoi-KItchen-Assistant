import 'package:flutter/widgets.dart';
import 'package:provider/provider.dart';

import '../core/utils/app_language.dart';
import '../core/utils/secure_storage.dart';

/// Reads the active text [AppLanguage] from the widget tree, falling back to
/// English when a widget is rendered in isolation (e.g. a unit/widget test).
AppLanguage appLanguageOf(BuildContext context) {
  try {
    return context.watch<LanguageViewModel>().textLanguage;
  } on ProviderNotFoundException {
    return AppLanguage.english;
  }
}

/// Non-listening read for callbacks (menus, dialogs, bottom sheets).
AppLanguage readAppLanguage(BuildContext context) {
  try {
    return context.read<LanguageViewModel>().textLanguage;
  } on ProviderNotFoundException {
    return AppLanguage.english;
  }
}

/// Reads the active spoken audio [AppLanguage] from the widget tree.
AppLanguage readVoiceLanguage(BuildContext context) {
  try {
    return context.read<LanguageViewModel>().voiceLanguage;
  } on ProviderNotFoundException {
    return AppLanguage.english;
  }
}

/// Convenience helper for translating a UI key using the active language.
String appTr(BuildContext context, String key) =>
    AppStrings.get(appLanguageOf(context), key);

/// Holds separate preferences for app/UI text language and spoken audio language
/// (English, Hindi, or Telugu), persisted across app restarts.
class LanguageViewModel extends ChangeNotifier {
  LanguageViewModel({SecureStorage? storage})
      : _storage = storage ?? SecureStorage.instance;

  final SecureStorage _storage;
  AppLanguage _textLanguage = AppLanguage.english;
  AppLanguage _voiceLanguage = AppLanguage.english;
  bool _loaded = false;

  AppLanguage get language => _textLanguage;
  AppLanguage get textLanguage => _textLanguage;
  AppLanguage get voiceLanguage => _voiceLanguage;
  String get code => _textLanguage.code;
  String get voiceCode => _voiceLanguage.code;
  String get ttsLocale => _voiceLanguage.ttsLocale;
  bool get isLoaded => _loaded;

  String tr(String key) => AppStrings.get(_textLanguage, key);

  Future<void> load() async {
    final savedText = await _storage.textLanguageCode;
    final savedVoice = await _storage.voiceLanguageCode;
    _textLanguage = AppLanguage.fromCode(savedText);
    _voiceLanguage = AppLanguage.fromCode(savedVoice);
    _loaded = true;
    notifyListeners();
  }

  Future<void> setLanguage(AppLanguage language) async {
    _textLanguage = language;
    _voiceLanguage = language;
    _loaded = true;
    await _storage.saveLanguageCode(language.code);
    notifyListeners();
  }

  Future<void> setTextLanguage(AppLanguage language) async {
    if (_textLanguage == language && _loaded) return;
    _textLanguage = language;
    _loaded = true;
    await _storage.saveTextLanguageCode(language.code);
    notifyListeners();
  }

  Future<void> setVoiceLanguage(AppLanguage language) async {
    if (_voiceLanguage == language && _loaded) return;
    _voiceLanguage = language;
    _loaded = true;
    await _storage.saveVoiceLanguageCode(language.code);
    notifyListeners();
  }
}
