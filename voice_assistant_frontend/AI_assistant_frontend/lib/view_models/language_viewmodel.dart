import 'package:flutter/widgets.dart';
import 'package:provider/provider.dart';

import '../core/utils/app_language.dart';
import '../core/utils/secure_storage.dart';

/// Reads the active [AppLanguage] from the widget tree, falling back to English
/// when a widget is rendered in isolation (e.g. a unit/widget test).
AppLanguage appLanguageOf(BuildContext context) {
  try {
    return context.watch<LanguageViewModel>().language;
  } on ProviderNotFoundException {
    return AppLanguage.english;
  }
}

/// Non-listening read for callbacks (menus, dialogs, bottom sheets).
AppLanguage readAppLanguage(BuildContext context) {
  try {
    return context.read<LanguageViewModel>().language;
  } on ProviderNotFoundException {
    return AppLanguage.english;
  }
}

/// Convenience helper for translating a UI key using the active language.
String appTr(BuildContext context, String key) =>
    AppStrings.get(appLanguageOf(context), key);

/// Holds the active app/chat/voice language (English, Hindi, or Telugu) and
/// persists it so the selection survives app restarts.
class LanguageViewModel extends ChangeNotifier {
  LanguageViewModel({SecureStorage? storage})
      : _storage = storage ?? SecureStorage.instance;

  final SecureStorage _storage;
  AppLanguage _language = AppLanguage.english;
  bool _loaded = false;

  AppLanguage get language => _language;
  String get code => _language.code;
  String get ttsLocale => _language.ttsLocale;
  bool get isLoaded => _loaded;

  String tr(String key) => AppStrings.get(_language, key);

  Future<void> load() async {
    final saved = await _storage.languageCode;
    _language = AppLanguage.fromCode(saved);
    _loaded = true;
    notifyListeners();
  }

  Future<void> setLanguage(AppLanguage language) async {
    if (_language == language && _loaded) return;
    _language = language;
    _loaded = true;
    await _storage.saveLanguageCode(language.code);
    notifyListeners();
  }
}
