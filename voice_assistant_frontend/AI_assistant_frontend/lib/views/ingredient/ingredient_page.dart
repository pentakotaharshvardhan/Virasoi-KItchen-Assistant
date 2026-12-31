import 'dart:async';
import 'dart:math';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:provider/provider.dart';

import '../../core/constants/app_colors.dart';
import '../../core/routes/app_routes.dart';
import '../../core/utils/app_language.dart';
import '../../services/google_cloud_tts_service.dart';
import '../../services/helper_assistant_launcher.dart';
import '../../services/voice_service.dart';
import '../../view_models/ingredient_viewmodel.dart';
import '../../view_models/language_viewmodel.dart';
import '../../view_models/voice_viewmodel.dart';
import '../../widgets/gradient_button.dart';
import '../../widgets/ingredient_flip_card.dart';

class IngredientPage extends StatefulWidget {
  /// Every recipe of the meal - their ingredients are merged into one shopping list.
  final List<String> recipeIds;

  /// Optional for tests; the real screen uses Google Cloud TTS through the backend.
  final TtsEngine? tts;

  /// Short pause after TTS finishes before reopening the mic so speaker echo/reverb cannot
  /// trigger a false "okay" on the next ingredient card.
  final Duration micResumeDelay;

  const IngredientPage({
    super.key,
    required this.recipeIds,
    this.tts,
    this.micResumeDelay = const Duration(milliseconds: 250),
  });

  @override
  State<IngredientPage> createState() => _IngredientPageState();
}

class _IngredientPageState extends State<IngredientPage>
    with WidgetsBindingObserver {
  late final IngredientViewModel _vm;
  late final VoiceViewModel _voiceVm;
  late final TtsEngine _tts;

  bool _navigating = false;
  bool _handingOff = false;
  bool _voiceReady = false;
  String? _lastAnnouncedItemId;
  int _flipEpoch = 0;
  int _speechEpoch = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _vm = context.read<IngredientViewModel>();
    _voiceVm = context.read<VoiceViewModel>();
    _tts = widget.tts ?? GoogleCloudTtsService();
    _vm.addListener(_onStateChanged);
    _voiceVm.onIngredientAction = _onIngredientCommand;

    WidgetsBinding.instance.addPostFrameCallback((_) async {
      debugPrint('[INGREDIENTS] LOAD recipes=${widget.recipeIds}');
      await _vm.load(widget.recipeIds);
      debugPrint(
          '[INGREDIENTS] LOADED sessionId=${_vm.sessionId} count=${_vm.pending.length} error=${_vm.errorMessage}');
      // Gemini 4 Live listens for "okay"/"next"/"done" while Google Cloud TTS reads
      // the card. Start the socket before the first announcement so the mic is ready
      // to open the instant the card finishes being read.
      if (_vm.sessionId != null) {
        _voiceVm.onRemainingItemsRequest = () async => _vm.remainingNames;
        _voiceVm.onIngredientsRemoved = _onIngredientsRemovedByVoice;
        _voiceVm.onAvailableIngredients = () async => _vm.remainingNames;
        _voiceVm.onHelpRequested = _openHelpAssistant;
        await _voiceVm.init(_vm.sessionId,
            ingredientsMode: true, autoRequestStatus: false);
      }
      if (!mounted) return;
      _voiceReady = true;
      _announceCurrentIngredient();
    });
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.inactive) {
      _voiceVm.pauseSessionHeartbeat();
    } else if (state == AppLifecycleState.resumed) {
      _voiceVm.resumeSessionHeartbeat();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _vm.removeListener(_onStateChanged);
    _voiceVm.onRemainingItemsRequest = null;
    _voiceVm.onIngredientsRemoved = null;
    _voiceVm.onAvailableIngredients = null;
    _voiceVm.onHelpRequested = null;
    _voiceVm.onIngredientAction = null;
    // Invalidate any in-flight announcement so it cannot resume the mic on a dead page.
    _speechEpoch++;
    unawaited(_tts.stop());
    // The cooking screen owns the mic after a hand-off; otherwise release it on the way out.
    if (!_handingOff) {
      _voiceVm.detach();
    }
    _tts.dispose();
    _vm.stopLiveSync();
    super.dispose();
  }

  void _onStateChanged() {
    if (_voiceReady) _announceCurrentIngredient();
    // Auto-transition when all ingredients are confirmed.
    if (_navigating || _handingOff) return;
    if (!_vm.isDoneConfirming ||
        _vm.isLoading ||
        _vm.errorMessage != null ||
        !mounted) {
      return;
    }

    _navigating = true;
    Future.delayed(const Duration(milliseconds: 700), () async {
      if (!mounted || !_vm.isDoneConfirming) {
        _navigating = false;
        return;
      }
      await _goToCooking();
    });
  }

  /// Reads the current card aloud with Google Cloud TTS. The assistant announces the
  /// ingredient name and the quantity needed, spoken in the chosen audio language.
  String _announcementTextFor(dynamic item) {
    final voiceLang = readVoiceLanguage(context);
    final dishLabel = _vm.dishCount > 1 && item.dishNames.isNotEmpty
        ? item.dishNamesLabel.toString()
        : null;
    return AppStrings.ingredientAnnouncement(
      voiceLang,
      name: item.name.toString(),
      quantity: item.quantityLabel.toString(),
      dishLabel: dishLabel,
    );
  }

  void _announceCurrentIngredient() {
    if (_navigating ||
        _handingOff ||
        _vm.isLoading ||
        _vm.errorMessage != null) {
      return;
    }
    final item = _vm.currentItem;
    if (item == null) return;
    if (item.id == _lastAnnouncedItemId) return;
    _lastAnnouncedItemId = item.id;
    unawaited(_speakAnnouncement(_announcementTextFor(item)));
    // Preload the next card's TTS MP3 in the background so card transitions speak instantly.
    if (_vm.pending.length > 1) {
      unawaited(_tts.preload(_announcementTextFor(_vm.pending[1])));
    }
    if (_vm.pending.length > 2) {
      unawaited(_tts.preload(_announcementTextFor(_vm.pending[2])));
    }
  }

  /// Closes the microphone for the duration of the announcement, then re-opens it.
  /// A newer card invalidates this one so a stopped utterance cannot restart the mic
  /// while the next card is already being read.
  Future<void> _speakAnnouncement(String text) async {
    final epoch = ++_speechEpoch;
    debugPrint('[INGREDIENTS] ANNOUNCE_START epoch=$epoch text="$text"');
    await _voiceVm.beginAssistantSpeech();
    try {
      await _tts.speak(text);
      debugPrint('[INGREDIENTS] ANNOUNCE_DONE epoch=$epoch');
    } catch (error) {
      debugPrint('[INGREDIENTS] ANNOUNCE_ERROR epoch=$epoch error=$error');
      // The visual card still changes even if audio is unavailable.
    }
    if (!mounted || epoch != _speechEpoch) return;
    if (widget.micResumeDelay > Duration.zero) {
      await Future<void>.delayed(widget.micResumeDelay);
    }
    if (!mounted || epoch != _speechEpoch) return;
    await _voiceVm.endAssistantSpeech();
  }

  void _onIngredientCommand(String action) {
    debugPrint('[INGREDIENTS] VOICE_CMD_RECEIVED action=$action');
    _handleIngredientAction(action);
  }

  /// Shared by the manual Next/Okay buttons and Gemini 4 Live's ingredient_action tool.
  void _handleIngredientAction(String action) {
    if (_navigating || _handingOff || _vm.pending.isEmpty) {
      debugPrint(
          '[INGREDIENTS] ACTION_IGNORED action=$action nav=$_navigating handoff=$_handingOff pending=${_vm.pending.length}');
      return;
    }
    final normalized = action.trim().toUpperCase();
    const acknowledged = {
      'OKAY',
      'OK',
      'YES',
      'GOT_IT',
      'DONE',
      'NEXT',
      'SKIP',
      'LATER',
    };
    if (!acknowledged.contains(normalized)) return;
    debugPrint(
        '[INGREDIENTS] ACTION_APPLIED action=$normalized item="${_vm.currentItem?.name}" remaining=${_vm.pending.length}');

    // Stop the current card immediately and keep the mic closed until the next
    // announcement actually begins. `_vm.handleIngredientCommand` advances the deck,
    // which synchronously triggers `_announceCurrentIngredient` for the new card.
    _speechEpoch++;
    unawaited(_tts.stop());

    HapticFeedback.lightImpact();
    setState(() => _flipEpoch++);
    _lastAnnouncedItemId = null;
    _vm.handleIngredientCommand(normalized);
  }

  /// Hands the session over to the cooking screen. Also reachable manually, so an ingredient
  /// that was never confirmed (the assistant failed to remove it, a photo never loaded, the
  /// session expired) can never leave the user stuck on this screen.
  Future<void> _goToCooking() async {
    if (_handingOff) return;
    debugPrint('[INGREDIENTS] HANDOFF_TO_COOKING sessionId=${_vm.sessionId}');
    _navigating = true;
    if (mounted) setState(() {});

    // Close our voice socket first so it doesn't speak the first cooking instruction; the
    // cooking screen reconnects and asks for the current snapshot itself.
    // Guard both plugin teardowns with short timeouts so a stalled audio plugin can never
    // trap the user on the "Ready to cook!" card.
    _handingOff = true;
    _speechEpoch++;
    try {
      await _tts.stop().timeout(const Duration(seconds: 2));
    } catch (error) {
      debugPrint('[INGREDIENTS] TTS_STOP_SKIP error=$error');
    }
    try {
      await _voiceVm.detach().timeout(const Duration(seconds: 2));
    } catch (error) {
      debugPrint('[INGREDIENTS] VOICE_DETACH_SKIP error=$error');
    }
    if (!mounted) return;

    // Cooking does NOT start yet - the cooking screen first asks "are you ready?" and only
    // adds the dish (starting the scheduler) once the user says yes.
    Navigator.pushReplacementNamed(
      context,
      AppRoutes.voiceAssistant,
      arguments: {
        'sessionId': _vm.sessionId,
        'awaitingReady': true,
        // The steps panel follows the first dish of the meal.
        'recipeId': widget.recipeIds.isNotEmpty ? widget.recipeIds.first : null,
      },
    );
  }

  /// Voice-driven removals land here: confirm the item and tell the user what changed so a
  /// silently-dropped acknowledgement is immediately visible.
  void _onIngredientsRemovedByVoice(List<String> names) {
    debugPrint('[INGREDIENTS] VOICE_REMOVE names=$names');
    _vm.removeByNames(names);
    if (!mounted || names.isEmpty) return;
    final messenger = ScaffoldMessenger.of(context);
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(
      SnackBar(
        content: Text('Removed from the list: ${names.join(', ')}'),
        duration: const Duration(seconds: 2),
      ),
    );
  }

  Future<void> _openHelpAssistant() async {
    _speechEpoch++;
    await _tts.stop();
    await _voiceVm.pause();
    if (!mounted) return;
    await HelperAssistantLauncher.open(
      context,
      screenName: 'Gather Ingredients',
      sessionId: _vm.sessionId,
    );
    if (!mounted) return;
    await _voiceVm.startListening();
  }

  @override
  Widget build(BuildContext context) {
    final vm = context.watch<IngredientViewModel>();
    final voice = context.watch<VoiceViewModel>();

    return Scaffold(
      appBar: AppBar(title: const Text('Gather Ingredients')),
      body: SafeArea(
        child: LayoutBuilder(
          builder: (context, constraints) {
            return SingleChildScrollView(
              physics: const AlwaysScrollableScrollPhysics(),
              child: ConstrainedBox(
                constraints: BoxConstraints(minHeight: constraints.maxHeight),
                child: Padding(
                  padding: const EdgeInsets.fromLTRB(20, 8, 20, 24),
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      _buildVoiceStatus(voice),
                      if (vm.missingItems.isNotEmpty) ...[
                        const SizedBox(height: 12),
                        _buildMissingBanner(vm),
                      ],
                      const SizedBox(height: 18),
                      _buildDeck(vm),
                      const SizedBox(height: 18),
                      if (vm.pending.isNotEmpty) _buildActionButtons(vm),
                      if (voice.liveTranscript.isNotEmpty) ...[
                        const SizedBox(height: 16),
                        _buildTranscript(voice),
                      ],
                      const SizedBox(height: 22),
                      GradientButton(
                        label: vm.isDoneConfirming
                            ? 'Start cooking'
                            : 'Continue to cooking (${vm.pending.length} left)',
                        icon: Icons.soup_kitchen_rounded,
                        onPressed: (_navigating || _handingOff || vm.isLoading)
                            ? null
                            : _goToCooking,
                      ),
                      const SizedBox(height: 12),
                    ],
                  ),
                ),
              ),
            );
          },
        ),
      ),
    );
  }

  Widget _buildVoiceStatus(VoiceViewModel voice) {
    final listening = voice.state == VoiceState.listening;
    final speaking = voice.state == VoiceState.speaking;
    final accent = listening ? AppColors.secondary : AppColors.primary;
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: AppColors.surfaceCard,
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: AppColors.divider.withOpacity(0.6)),
      ),
      child: Row(
        children: [
          Container(
            width: 44,
            height: 44,
            decoration: BoxDecoration(
              shape: BoxShape.circle,
              color: accent.withOpacity(0.14),
            ),
            child: Icon(
              listening
                  ? Icons.mic_rounded
                  : speaking
                      ? Icons.volume_up_rounded
                      : Icons.record_voice_over_rounded,
              color: accent,
            ),
          ),
          const SizedBox(width: 12),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(
                  listening
                      ? AppStrings.get(
                          appLanguageOf(context), 'ingredientsListening')
                      : speaking
                          ? AppStrings.get(
                              appLanguageOf(context), 'ingredientsSpeaking')
                          : AppStrings.get(
                              appLanguageOf(context), 'ingredientsReady'),
                  style: const TextStyle(
                    fontSize: 14,
                    fontWeight: FontWeight.w700,
                    color: AppColors.textPrimary,
                  ),
                ),
                const SizedBox(height: 3),
                Text(
                  AppStrings.get(appLanguageOf(context), 'ingredientsHint'),
                  style: const TextStyle(
                    fontSize: 12,
                    color: AppColors.textSecondary,
                    height: 1.3,
                  ),
                ),
                if (voice.liveError != null) ...[
                  const SizedBox(height: 6),
                  Text(
                    voice.liveError!,
                    style: const TextStyle(
                      fontSize: 12,
                      color: AppColors.error,
                      height: 1.3,
                    ),
                  ),
                ],
              ],
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildMissingBanner(IngredientViewModel vm) {
    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: AppColors.error.withOpacity(0.1),
        borderRadius: BorderRadius.circular(12),
      ),
      child: Text(
        '${AppStrings.get(appLanguageOf(context), 'missing')}: ${vm.missingItems.join(', ')}',
        style: const TextStyle(
          color: AppColors.error,
          fontWeight: FontWeight.w600,
          fontSize: 13,
        ),
      ),
    );
  }

  Widget _buildDeck(IngredientViewModel vm) {
    if (vm.isLoading) return _buildLoadingCard();
    if (vm.errorMessage != null) {
      return Container(
        padding: const EdgeInsets.all(20),
        decoration: BoxDecoration(
          color: AppColors.surfaceCard,
          borderRadius: BorderRadius.circular(20),
        ),
        child: Text(
          vm.errorMessage!,
          textAlign: TextAlign.center,
          style: const TextStyle(color: AppColors.textSecondary),
        ),
      );
    }
    if (vm.pending.isEmpty) return _buildDoneCard();

    final item = vm.currentItem!;
    final total = vm.totalCount;
    final position = vm.reviewedCount + 1;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            Text(
              'Card $position of $total',
              style: const TextStyle(
                color: AppColors.textPrimary,
                fontSize: 14,
                fontWeight: FontWeight.w700,
              ),
            ),
            const Spacer(),
            Container(
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 5),
              decoration: BoxDecoration(
                color: AppColors.primary.withOpacity(0.12),
                borderRadius: BorderRadius.circular(999),
              ),
              child: Text(
                '${vm.pending.length} left',
                style: const TextStyle(
                  color: AppColors.primary,
                  fontSize: 12,
                  fontWeight: FontWeight.w700,
                ),
              ),
            ),
          ],
        ),
        const SizedBox(height: 14),
        SizedBox(
          height: 430,
          child: AnimatedSwitcher(
            // A deliberately slow flip: the cook must be able to see which card was
            // confirmed or skipped before the next one settles into place.
            duration: const Duration(milliseconds: 1100),
            switchInCurve: Curves.easeOutCubic,
            switchOutCurve: Curves.easeInCubic,
            transitionBuilder: _buildFlipTransition,
            child: IngredientFlipCard(
              key: ValueKey('${item.id}-$_flipEpoch'),
              ingredient: item,
              showDishNames: vm.dishCount > 1,
            ),
          ),
        ),
      ],
    );
  }

  Widget _buildLoadingCard() {
    return Container(
      height: 430,
      decoration: BoxDecoration(
        color: AppColors.surfaceCard,
        borderRadius: BorderRadius.circular(30),
        border: Border.all(color: AppColors.divider.withOpacity(0.5)),
      ),
      child: const Center(
        child: CircularProgressIndicator(color: AppColors.primary),
      ),
    );
  }

  Widget _buildDoneCard() {
    return Container(
      padding: const EdgeInsets.symmetric(vertical: 52, horizontal: 24),
      decoration: BoxDecoration(
        color: AppColors.surfaceCard,
        borderRadius: BorderRadius.circular(30),
        border: Border.all(color: AppColors.success.withOpacity(0.35)),
      ),
      child: const Column(
        children: [
          Icon(Icons.check_circle_rounded, color: AppColors.success, size: 64),
          SizedBox(height: 16),
          Text(
            'Ready to cook!',
            style: TextStyle(
              color: AppColors.textPrimary,
              fontSize: 22,
              fontWeight: FontWeight.w800,
            ),
          ),
          SizedBox(height: 8),
          Text(
            'Every ingredient is confirmed.',
            style: TextStyle(color: AppColors.textSecondary, fontSize: 14),
          ),
        ],
      ),
    );
  }

  Widget _buildActionButtons(IngredientViewModel vm) {
    final disabled =
        vm.isLoading || vm.pending.isEmpty || _navigating || _handingOff;
    return Row(
      children: [
        Expanded(
          child: OutlinedButton.icon(
            onPressed: disabled ? null : () => _handleIngredientAction('NEXT'),
            icon: const Icon(Icons.skip_next_rounded),
            label: const Text('Next'),
            style: OutlinedButton.styleFrom(
              foregroundColor: AppColors.textPrimary,
              side: const BorderSide(color: AppColors.divider),
              padding: const EdgeInsets.symmetric(vertical: 16),
              shape: RoundedRectangleBorder(
                borderRadius: BorderRadius.circular(16),
              ),
              textStyle: const TextStyle(
                fontSize: 16,
                fontWeight: FontWeight.w700,
              ),
            ),
          ),
        ),
        const SizedBox(width: 12),
        Expanded(
          child: GradientButton(
            label: 'Okay',
            icon: Icons.check_rounded,
            onPressed: disabled ? null : () => _handleIngredientAction('OKAY'),
          ),
        ),
      ],
    );
  }

  Widget _buildTranscript(VoiceViewModel voice) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 12),
      decoration: BoxDecoration(
        color: AppColors.primary.withOpacity(0.1),
        borderRadius: BorderRadius.circular(14),
        border: Border.all(color: AppColors.primary.withOpacity(0.3)),
      ),
      child: Row(
        children: [
          const Icon(Icons.hearing_rounded, size: 18, color: AppColors.primary),
          const SizedBox(width: 10),
          Expanded(
            child: Text(
              voice.liveTranscript,
              style: const TextStyle(
                color: AppColors.textPrimary,
                fontWeight: FontWeight.w500,
                fontSize: 14,
              ),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildFlipTransition(Widget child, Animation<double> animation) {
    final curved =
        CurvedAnimation(parent: animation, curve: Curves.easeOutCubic);
    return AnimatedBuilder(
      animation: curved,
      builder: (context, _) {
        final outgoing = animation.status == AnimationStatus.reverse;
        final angle = (1 - curved.value) * (pi / 2);
        return Transform(
          alignment: Alignment.center,
          transform: Matrix4.identity()
            ..setEntry(3, 2, 0.0015)
            ..rotateY(outgoing ? -angle : angle),
          child: Opacity(
            opacity: curved.value.clamp(0.0, 1.0).toDouble(),
            child: child,
          ),
        );
      },
      child: child,
    );
  }
}
