import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import '../../core/constants/app_colors.dart';
import '../../core/utils/app_language.dart';
import '../../view_models/language_viewmodel.dart';
import '../../view_models/voice_viewmodel.dart';

class SettingsPage extends StatefulWidget {
  const SettingsPage({super.key});

  @override
  State<SettingsPage> createState() => _SettingsPageState();
}

class _SettingsPageState extends State<SettingsPage> {
  bool _notifications = true;
  bool _voiceHapticFeedback = true;
  double _speechRate = 0.48;

  Future<void> _selectLanguage(AppLanguage lang) async {
    final langVm = context.read<LanguageViewModel>();
    final voiceVm = context.read<VoiceViewModel>();
    await langVm.setLanguage(lang);
    voiceVm.setLanguage(lang.code);
  }

  @override
  Widget build(BuildContext context) {
    final langVm = context.watch<LanguageViewModel>();
    final selected = langVm.language;

    return Scaffold(
      appBar: AppBar(title: Text(langVm.tr('settings'))),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          _SectionLabel(langVm.tr('language')),
          Container(
            margin: const EdgeInsets.only(bottom: 18),
            decoration: BoxDecoration(
              color: AppColors.surfaceCard,
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: AppColors.divider.withValues(alpha: 0.5)),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(16, 14, 16, 6),
                  child: Row(
                    children: [
                      const Icon(Icons.translate_rounded,
                          color: AppColors.textSecondary, size: 20),
                      const SizedBox(width: 10),
                      Expanded(
                        child: Text(
                          langVm.tr('languageSubtitle'),
                          style: const TextStyle(
                            color: AppColors.textSecondary,
                            fontSize: 12.5,
                          ),
                        ),
                      ),
                    ],
                  ),
                ),
                for (final lang in AppLanguage.values)
                  _LanguageTile(
                    language: lang,
                    selected: lang == selected,
                    onTap: () => _selectLanguage(lang),
                  ),
              ],
            ),
          ),
          _SectionLabel(langVm.tr('preferences')),
          _SwitchTile(
            icon: Icons.notifications_active_outlined,
            title: langVm.tr('timerNotifications'),
            value: _notifications,
            onChanged: (v) => setState(() => _notifications = v),
          ),
          _SwitchTile(
            icon: Icons.vibration_rounded,
            title: langVm.tr('hapticFeedback'),
            value: _voiceHapticFeedback,
            onChanged: (v) => setState(() => _voiceHapticFeedback = v),
          ),
          const SizedBox(height: 10),
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              color: AppColors.surfaceCard,
              borderRadius: BorderRadius.circular(16),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    const Icon(Icons.speed_rounded,
                        color: AppColors.textSecondary, size: 20),
                    const SizedBox(width: 10),
                    Text(langVm.tr('speechRate')),
                  ],
                ),
                Slider(
                  value: _speechRate,
                  min: 0.25,
                  max: 0.8,
                  onChanged: (v) => setState(() => _speechRate = v),
                  activeColor: AppColors.primary,
                ),
              ],
            ),
          ),
        ],
      ),
    );
  }
}

class _LanguageTile extends StatelessWidget {
  const _LanguageTile({
    required this.language,
    required this.selected,
    required this.onTap,
  });

  final AppLanguage language;
  final bool selected;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return ListTile(
      dense: true,
      contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 2),
      title: Text(
        language.nativeName,
        style: TextStyle(
          fontSize: 15,
          fontWeight: selected ? FontWeight.w700 : FontWeight.w500,
          color: selected ? AppColors.primary : AppColors.textPrimary,
        ),
      ),
      subtitle: language.nativeName == language.englishName
          ? null
          : Text(
              language.englishName,
              style: const TextStyle(
                fontSize: 12,
                color: AppColors.textSecondary,
              ),
            ),
      trailing: selected
          ? const Icon(Icons.check_circle_rounded,
              color: AppColors.primary, size: 22)
          : const Icon(Icons.radio_button_unchecked_rounded,
              color: AppColors.textMuted, size: 20),
      onTap: onTap,
    );
  }
}

class _SectionLabel extends StatelessWidget {
  final String text;
  const _SectionLabel(this.text);
  @override
  Widget build(BuildContext context) => Padding(
        padding: const EdgeInsets.only(bottom: 10, top: 6),
        child: Text(text,
            style: const TextStyle(
                fontWeight: FontWeight.w700,
                color: AppColors.textSecondary,
                fontSize: 13)),
      );
}

class _SwitchTile extends StatelessWidget {
  final IconData icon;
  final String title;
  final bool value;
  final ValueChanged<bool> onChanged;
  const _SwitchTile(
      {required this.icon,
      required this.title,
      required this.value,
      required this.onChanged});

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      decoration: BoxDecoration(
          color: AppColors.surfaceCard,
          borderRadius: BorderRadius.circular(16)),
      child: SwitchListTile(
        secondary: Icon(icon, color: AppColors.textSecondary),
        title: Text(title, style: const TextStyle(fontSize: 13.5)),
        value: value,
        activeThumbColor: AppColors.primary,
        onChanged: onChanged,
      ),
    );
  }
}
