import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:uuid/uuid.dart';

import '../core/constants/api_constants.dart';
import '../core/network/websocket_service.dart';
import '../core/utils/secure_storage.dart';
import '../models/chat_message_model.dart';
import '../services/live_audio_service.dart';
import '../services/voice_service.dart';

class VoiceViewModel extends ChangeNotifier {
  VoiceViewModel({
    LiveAudioEngine? audioEngine,
    SecureStorage? storage,
    AppWebSocketService Function(String url, String? token)? wsFactory,
    this.ingredientCommandCooldown = const Duration(milliseconds: 900),
  })  : _audio = audioEngine ?? LiveAudioService(),
        _storage = storage ?? SecureStorage.instance,
        _wsFactory = wsFactory ??
            ((url, token) => AppWebSocketService(url: url, token: token));

  final LiveAudioEngine _audio;
  final SecureStorage _storage;
  final AppWebSocketService Function(String url, String? token) _wsFactory;
  final Duration ingredientCommandCooldown;

  AppWebSocketService? _ws;
  StreamSubscription<Map<String, dynamic>>? _wsSub;
  StreamSubscription<Uint8List>? _audioSub;
  StreamSubscription<bool>? _wsConnSub;
  Timer? _heartbeatTimer;

  String? sessionId;
  bool isHelpMode = false;
  bool ingredientsMode = false;
  bool wsConnected = false;
  bool micPermissionDenied = false;
  bool mealComplete = false;
  bool readyCheckActive = false;
  bool _active = false;
  bool _wantListening = false;
  bool _liveReady = false;
  bool _hasBackendSession = false;
  bool _autoRequestStatus = true;

  /// True while another service (Google Cloud TTS on the ingredients screen) owns the
  /// speaker. The microphone is stopped so the assistant never transcribes its own voice,
  /// and it starts again as soon as the announcement finishes.
  bool _externalSpeech = false;

  /// Optional half-duplex safeguard for devices whose speaker leaks past hardware AEC.
  /// Left false by default so hands-free barge-in works during cooking.
  bool pauseMicWhileSpeaking = false;
  bool _liveSpeaking = false;
  bool _awaitingIngredientSpeech = false;
  DateTime? _lastIngredientActionAt;
  int _lastSeq = 0;
  int _wsEpoch = 0;
  String? _lastSpokenStepKey;
  String _pendingOutput = '';
  final List<Map<String, String>> _pendingText = [];

  VoiceState state = VoiceState.idle;
  String liveTranscript = '';
  String? liveError;
  String languageCode = 'en';
  final List<ChatMessageModel> transcript = [];
  Map<String, dynamic>? lastSnapshot;

  Future<void> Function()? onUserReady;
  Future<List<String>> Function()? onAvailableIngredients;
  Future<void> Function()? onHelpRequested;
  Future<List<String>> Function()? onRemainingItemsRequest;
  void Function(List<String> names)? onIngredientsRemoved;

  /// Gemini 4 Live in ingredients mode only emits OKAY/NEXT decisions.
  void Function(String action)? onIngredientAction;

  Future<void> init(
    String? sid, {
    bool helpMode = false,
    bool ingredientsMode = false,
    bool autoRequestStatus = true,
  }) async {
    await _stopAudioCapture();
    _wsSub?.cancel();
    _audioSub?.cancel();
    _wsConnSub?.cancel();
    _wsEpoch++;
    _ws?.dispose();
    _ws = null;
    _heartbeatTimer?.cancel();

    isHelpMode = helpMode;
    this.ingredientsMode = ingredientsMode;
    _autoRequestStatus = autoRequestStatus;
    _hasBackendSession = sid != null;
    sessionId = sid ?? const Uuid().v4();
    _active = true;
    _wantListening = true;
    _liveReady = false;
    _externalSpeech = false;
    _liveSpeaking = false;
    _awaitingIngredientSpeech = false;
    _lastIngredientActionAt = null;
    _lastSeq = 0;
    _lastSpokenStepKey = null;
    _pendingOutput = '';
    _pendingText.clear();
    liveTranscript = '';
    liveError = null;
    lastSnapshot = null;
    mealComplete = false;
    readyCheckActive = false;
    transcript.clear();
    state = VoiceState.idle;
    debugPrint(
        '[VOICE] INIT sessionId=$sessionId mode=${ingredientsMode ? 'ingredients' : helpMode ? 'help' : 'cooking'} autoStatus=$_autoRequestStatus');
    notifyListeners();

    micPermissionDenied = !await _audio.requestMicPermission();
    if (micPermissionDenied) {
      debugPrint('[VOICE] MIC_PERMISSION_DENIED');
      state = VoiceState.idle;
      notifyListeners();
    }

    final token = await _storage.accessToken;
    languageCode = await _storage.voiceLanguageCode;
    final url = ApiConstants.wsVoiceAssistant(
      token ?? '',
      sessionId!,
      mode: ingredientsMode ? 'ingredients' : 'cooking',
      lang: languageCode,
    );
    final socket = _wsFactory(url, token);
    final epoch = ++_wsEpoch;
    socket.onFatalClose = (code, reason) {
      if (epoch != _wsEpoch) return;
      final detail = (reason != null && reason.isNotEmpty)
          ? reason
          : 'connection closed (code $code)';
      liveError ??= 'Voice connection stopped: $detail';
      wsConnected = false;
      _liveReady = false;
      _liveSpeaking = false;
      unawaited(_stopAudioCapture());
      state = VoiceState.idle;
      debugPrint('[VOICE] FATAL_CLOSE code=$code msg=$liveError');
      notifyListeners();
    };
    _ws = socket;
    _wsSub = socket.messages.listen((message) {
      if (epoch == _wsEpoch) _handleServerMessage(message);
    });
    _audioSub = socket.binaryMessages.listen((pcm) {
      if (epoch == _wsEpoch && _active && !ingredientsMode) {
        unawaited(_audio.playPcm(pcm).catchError((Object error) {
          debugPrint('[VOICE] PLAY_PCM_ERROR $error');
        }));
      }
    });
    _wsConnSub = socket.connectionState.listen((connected) {
      if (epoch != _wsEpoch) return;
      wsConnected = connected;
      debugPrint('[VOICE] WS_CONNECTION connected=$connected liveReady=$_liveReady');
      if (!connected) {
        _liveReady = false;
        _liveSpeaking = false;
        unawaited(_stopAudioCapture());
        state = VoiceState.idle;
      }
      notifyListeners();
    });
    _startSessionHeartbeat();
    socket.connect();
  }

  Future<void> _startAudioCapture() async {
    if (!_active ||
        !_wantListening ||
        !_liveReady ||
        micPermissionDenied ||
        _externalSpeech) {
      return;
    }
    try {
      await _audio.startCapture((frame) {
        if (_active &&
            _wantListening &&
            _liveReady &&
            !_externalSpeech &&
            !(pauseMicWhileSpeaking && _liveSpeaking)) {
          _ws?.sendBinary(frame);
        }
      });
      state = VoiceState.listening;
      liveError = null;
      debugPrint('[VOICE] MIC_START ok (mode=${ingredientsMode ? 'ingredients' : 'cooking'})');
    } catch (error) {
      liveError = 'Could not start microphone streaming: $error';
      debugPrint('[VOICE] MIC_START_FAILED $error');
      state = VoiceState.idle;
    }
    notifyListeners();
  }

  Future<void> _stopAudioCapture() async {
    await _audio.stopCapture();
  }

  Future<void> startListening() async {
    _active = true;
    _wantListening = true;
    if (mealComplete) return;
    if (micPermissionDenied) {
      micPermissionDenied = !await _audio.requestMicPermission();
      if (micPermissionDenied) {
        notifyListeners();
        return;
      }
    }
    await _startAudioCapture();
  }

  Future<void> stopListening() async {
    _wantListening = false;
    await _stopAudioCapture();
    state = VoiceState.idle;
    notifyListeners();
  }

  /// Called before another service (Google Cloud TTS) starts speaking. Closing the mic
  /// first prevents Live from transcribing the assistant's own voice.
  Future<void> beginAssistantSpeech() async {
    final alreadySpeaking = _externalSpeech;
    _externalSpeech = true;
    _awaitingIngredientSpeech = false;
    await _stopAudioCapture();
    if (!alreadySpeaking && _liveReady) {
      debugPrint('[VOICE] AUDIO_END sent before external speech');
      _ws?.send({'type': 'audio_end'});
    }
    await _audio.flushPlayback();
    state = VoiceState.speaking;
    if (!alreadySpeaking) {
      debugPrint('[VOICE] EXTERNAL_SPEECH_START micClosed=true');
    }
    notifyListeners();
  }

  /// Re-opens the microphone once the external announcement has finished. If the Live
  /// socket is still connecting, the `connected` event will start capture when it lands.
  Future<void> endAssistantSpeech() async {
    _externalSpeech = false;
    _awaitingIngredientSpeech = ingredientsMode;
    debugPrint('[VOICE] EXTERNAL_SPEECH_END active=$_active wantListening=$_wantListening liveReady=$_liveReady');
    if (!_active || !_wantListening) {
      state = VoiceState.idle;
      notifyListeners();
      return;
    }
    await _startAudioCapture();
    if (state != VoiceState.listening) {
      state = _liveReady ? VoiceState.listening : VoiceState.idle;
      notifyListeners();
    }
  }

  Future<void> pause() async {
    _active = false;
    _wantListening = false;
    _externalSpeech = false;
    await _stopAudioCapture();
    await _audio.flushPlayback();
    state = VoiceState.idle;
    liveTranscript = '';
    notifyListeners();
  }

  Future<void> detach() async {
    await pause();
    final audio = _audio;
    if (audio is LiveAudioService) {
      try {
        await audio.releaseAudioSession().timeout(const Duration(seconds: 2));
      } catch (error) {
        debugPrint('[VOICE] AUDIO_SESSION_RELEASE_SKIP $error');
      }
    }
    pauseSessionHeartbeat();
    _wsSub?.cancel();
    _wsSub = null;
    _audioSub?.cancel();
    _audioSub = null;
    _wsConnSub?.cancel();
    _wsConnSub = null;
    _wsEpoch++;
    _ws?.dispose();
    _ws = null;
    sessionId = null;
    _liveReady = false;
  }

  void requestStatus() {
    if (!isHelpMode) _ws?.send({'type': 'status'});
  }

  /// Updates the active voice/chat language immediately on an open session.
  void setLanguage(String code) {
    languageCode = code;
    if (_liveReady) {
      _ws?.send({'type': 'set_language', 'language': code});
    }
  }

  /// Repeats the current cooking step aloud in the selected language.
  void repeatCurrentStep() {
    if (isHelpMode || mealComplete) return;
    if (_liveReady) {
      _ws?.send({'type': 'repeat'});
      return;
    }
    final fallback = lastSnapshot?['message']?.toString() ?? '';
    if (fallback.isNotEmpty) {
      _sendLiveText('Repeat this step clearly for the user: $fallback',
          prompt: true);
    }
  }

  void sendTypedText(String text) => _sendUserText(text);

  void _sendUserText(String text) {
    final trimmed = text.trim();
    if (trimmed.isEmpty || (!_active && !isHelpMode)) return;
    if (!isHelpMode && mealComplete) return;

    transcript.add(ChatMessageModel(text: trimmed, sender: ChatSender.user));
    liveTranscript = '';
    state = VoiceState.thinking;
    notifyListeners();
    _sendLiveText(trimmed);
  }

  void _sendLiveText(String text, {bool prompt = false}) {
    if (text.trim().isEmpty) return;
    final message = {
      'type': prompt ? 'prompt' : 'text_input',
      'text': text,
    };
    if (_liveReady) {
      _ws?.send(message);
    } else {
      _pendingText.add(message);
    }
  }

  void speakText(String text, {String? audioBase64}) {
    if (text.trim().isEmpty) return;
    _sendLiveText(text, prompt: true);
  }

  void _handleServerMessage(Map<String, dynamic> message) {
    final seq = message['seq'];
    if (seq is num) {
      final value = seq.toInt();
      if (value <= _lastSeq) return;
      _lastSeq = value;
    }

    final type = message['type']?.toString() ?? '';
    final data = message['data'] is Map<String, dynamic>
        ? message['data'] as Map<String, dynamic>
        : <String, dynamic>{};

    switch (type) {
      case 'connected':
        _liveReady = true;
        _lastSeq = 0;
        liveError = null;
        debugPrint(
            '[VOICE] LIVE_CONNECTED pendingText=${_pendingText.length} autoStatus=$_autoRequestStatus');
        for (final message in _pendingText) {
          _ws?.send(message);
        }
        _pendingText.clear();
        _sendHeartbeat();
        if (_hasBackendSession &&
            !isHelpMode &&
            !ingredientsMode &&
            _autoRequestStatus) {
          debugPrint('[VOICE] REQUEST_STATUS sent on connect');
          requestStatus();
        }
        unawaited(_startAudioCapture());
        return;
      case 'INPUT_TRANSCRIPT':
        // Audio captured just before an announcement can still be in flight when TTS
        // starts. Ignore it so the assistant never acts on its own voice.
        if (_externalSpeech) {
          debugPrint('[VOICE] INPUT_IGNORED (external speech active): ${message['text']}');
          return;
        }
        final text = message['text']?.toString() ?? '';
        if (text.isNotEmpty) {
          debugPrint('[VOICE] INPUT_TRANSCRIPT: $text');
          liveError = null;
          liveTranscript = text;
          _addTranscript(text, ChatSender.user);
          if (ingredientsMode) {
            final action = _matchIngredientAction(text);
            if (action != null) {
              _dispatchIngredientAction(action, source: 'input_transcript');
            }
          } else {
            _handleRecognizedInput(text);
          }
        }
        notifyListeners();
        return;
      case 'INTERIM_INPUT_TRANSCRIPT':
        if (_externalSpeech) return;
        liveTranscript = message['text']?.toString() ?? '';
        notifyListeners();
        return;
      case 'OUTPUT_TRANSCRIPT':
        if (ingredientsMode) return;
        _liveSpeaking = true;
        final chunk = message['text']?.toString() ?? '';
        _pendingOutput = _mergeTranscript(_pendingOutput, chunk);
        liveTranscript = _pendingOutput;
        state = VoiceState.speaking;
        notifyListeners();
        return;
      case 'INTERRUPTED':
        _liveSpeaking = false;
        debugPrint('[VOICE] INTERRUPTED partialLen=${_pendingOutput.length}');
        if (!ingredientsMode && _pendingOutput.trim().isNotEmpty) {
          _addTranscript(_pendingOutput, ChatSender.assistant);
        }
        _pendingOutput = '';
        liveTranscript = '';
        unawaited(_audio.flushPlayback());
        state = _externalSpeech
            ? VoiceState.speaking
            : (_wantListening ? VoiceState.listening : VoiceState.idle);
        notifyListeners();
        return;
      case 'TURN_COMPLETE':
        _liveSpeaking = false;
        debugPrint('[VOICE] TURN_COMPLETE output=$_pendingOutput');
        if (!ingredientsMode && _pendingOutput.trim().isNotEmpty) {
          _addTranscript(_pendingOutput, ChatSender.assistant);
        }
        _pendingOutput = '';
        liveTranscript = '';
        state = _externalSpeech
            ? VoiceState.speaking
            : (_wantListening ? VoiceState.listening : VoiceState.idle);
        if (mealComplete) unawaited(stopListening());
        notifyListeners();
        return;
      case 'session_expiring':
        debugPrint(
            '[VOICE] SESSION_EXPIRING timeLeft=${message['timeLeft']}');
        return;
      case 'READY_CONFIRMED':
        debugPrint('[VOICE] READY_CONFIRMED active=$readyCheckActive');
        if (readyCheckActive) {
          readyCheckActive = false;
          final callback = onUserReady;
          onUserReady = null;
          unawaited(callback?.call());
          notifyListeners();
        }
        return;
      case 'error':
        final isFatal = message['fatal'] == true;
        final nestedMessage = data['message']?.toString();
        final isRecoverable =
            !isFatal && (data['recoverable'] == true || (nestedMessage != null && !message.containsKey('fatal')));
        final resolvedMessage = message['message']?.toString() ??
            nestedMessage ??
            'Voice connection interrupted.';
        liveError = resolvedMessage;
        debugPrint(
            '[VOICE] SERVER_ERROR fatal=$isFatal recoverable=$isRecoverable msg=$resolvedMessage');
        if (isFatal) {
          _ws?.stopReconnecting();
        }
        if (isRecoverable) {
          // Command/validation errors arrive on an open socket; keep streaming & listening.
          notifyListeners();
          return;
        }
        wsConnected = false;
        _liveReady = false;
        _liveSpeaking = false;
        unawaited(_stopAudioCapture());
        state = VoiceState.idle;
        notifyListeners();
        return;
      case 'ingredient_command':
        // Ignore delayed or spontaneous tool calls unless external speech is finished AND
        // the user actually spoke for this card (prevents Live tool-loop auto-removals).
        final action =
            message['action']?.toString() ?? data['action']?.toString() ?? '';
        if (action.isEmpty) return;
        if (!_awaitingIngredientSpeech) {
          debugPrint(
              '[VOICE] INGREDIENT_CMD_IGNORED (no new user speech for card): $action');
          return;
        }
        _dispatchIngredientAction(action, source: 'tool');
        return;
      case 'session_snapshot':
        if (ingredientsMode) return;
        _handleSnapshot(message, data);
        return;
      case 'remaining_items_request':
        unawaited(_speakRemainingItems());
        return;
      case 'remove_ingredient':
        _handleRemoveIngredients(message, data);
        return;
      case 'prompt':
        final text =
            data['message']?.toString() ?? message['message']?.toString() ?? '';
        if (text.isNotEmpty) {
          _addTranscript(text, ChatSender.assistant);
          notifyListeners();
        }
        return;
      case 'text':
        final text = message['text']?.toString() ?? '';
        if (text.isNotEmpty) {
          _addTranscript(text, ChatSender.assistant);
          notifyListeners();
        }
        return;
      default:
        if (message['message'] != null) {
          _addTranscript(message['message'].toString(), ChatSender.assistant);
          notifyListeners();
        }
    }
  }

  void _handleSnapshot(
      Map<String, dynamic> message, Map<String, dynamic> data) {
    if (data.isNotEmpty) lastSnapshot = data;
    _markMealCompleteIfDone(data);

    final text =
        data['message']?.toString() ?? message['message']?.toString() ?? '';
    final stepId = data['announcementStepId']?.toString();
    final kind = data['announcementKind']?.toString();
    final stepKey = stepId != null && stepId.isNotEmpty && kind != null
        ? '$stepId|$kind'
        : null;
    debugPrint(
        '[VOICE] SNAPSHOT stepKey=$stepKey spokenByTool=${data['spokenByTool']} replay=${message['replay']} text=$text');
    if (stepKey != null && stepKey == _lastSpokenStepKey) {
      debugPrint('[VOICE] SNAPSHOT_SKIPPED (duplicate stepKey=$stepKey)');
      return;
    }

    if (text.isNotEmpty) {
      liveError = null;
      if (data['spokenByTool'] == true) {
        // The backend already returned this updated step inside Gemini's toolResponse;
        // update UI state only so the assistant does not speak the same step twice.
        debugPrint('[VOICE] SNAPSHOT_UI_ONLY (spokenByTool=true)');
        _lastSpokenStepKey = stepKey;
        notifyListeners();
        return;
      }
      final repeatsLast = transcript.isNotEmpty &&
          transcript.last.sender == ChatSender.assistant &&
          transcript.last.text == text;
      if (message['replay'] == true && repeatsLast) {
        debugPrint('[VOICE] SNAPSHOT_SKIPPED (replay repeats last assistant message)');
        return;
      }
      _lastSpokenStepKey = stepKey;
      _sendLiveText(text, prompt: true);
    }
    notifyListeners();
  }

  void _handleRemoveIngredients(
      Map<String, dynamic> message, Map<String, dynamic> data) {
    final rawNames = data['ingredientNames'] ?? message['ingredientNames'];
    final names = rawNames is List
        ? rawNames
            .map((name) => name.toString().trim())
            .where((name) => name.isNotEmpty)
            .toList()
        : <String>[];
    if (names.isEmpty) {
      final name = data['ingredientName']?.toString() ??
          message['ingredientName']?.toString();
      if (name != null && name.trim().isNotEmpty) names.add(name.trim());
    }
    if (names.isNotEmpty) onIngredientsRemoved?.call(names);
  }

  void _dispatchIngredientAction(String action, {required String source}) {
    if (_externalSpeech) {
      debugPrint(
          '[VOICE] INGREDIENT_CMD_IGNORED (external speech active, source=$source): $action');
      return;
    }
    final now = DateTime.now();
    final last = _lastIngredientActionAt;
    if (last != null && now.difference(last) < ingredientCommandCooldown) {
      debugPrint(
          '[VOICE] INGREDIENT_CMD_IGNORED (cooldown ${now.difference(last).inMilliseconds}ms, source=$source): $action');
      return;
    }
    _lastIngredientActionAt = now;
    _awaitingIngredientSpeech = false;
    debugPrint('[VOICE] INGREDIENT_CMD_ACCEPTED (source=$source): $action');
    onIngredientAction?.call(action);
  }

  static String? _matchIngredientAction(String raw) {
    final normalized = raw
        .toLowerCase()
        .trim()
        .replaceAll(RegExp(r'[.!?,;:]+'), ' ')
        .replaceAll(RegExp(r'\s+'), ' ');
    if (normalized.isEmpty) return null;
    // Check negations / NEXT BEFORE OKAY so phrases like "I don't have it" or "no, skip"
    // never falsely match "have it" or "ok".
    const nextWords = {
      'next',
      'skip',
      'later',
      'not now',
      'no',
      'nope',
      'nahi',
      'nah',
      'dont have',
      "don't have",
      'not have',
      'missing',
      'अगला',
      'आगे',
      'नहीं',
      'తర్వాత',
      'లేదు',
      'వద్దు',
      'దాటవేయి',
      'આગળ',
      'નહીં',
    };
    const okWords = {
      'okay',
      'ok',
      'yes',
      'yep',
      'yeah',
      'got it',
      'i have it',
      'have it',
      'done',
      'haan',
      'ha',
      'thik',
      'theek',
      'thik hai',
      'theek hai',
      'हाँ',
      'हां',
      'ठीक',
      'ठीक है',
      'సరే',
      'అవును',
      'ఉంది',
      'అయింది',
      'ఓకే',
      'હા',
      'ঠিক',
    };
    final tokens = normalized.split(' ');
    for (final phrase in nextWords) {
      if (normalized == phrase ||
          (phrase.contains(' ')
              ? normalized.contains(phrase)
              : tokens.contains(phrase))) {
        return 'NEXT';
      }
    }
    for (final phrase in okWords) {
      if (normalized == phrase ||
          (phrase.contains(' ')
              ? normalized.contains(phrase)
              : tokens.contains(phrase))) {
        return 'OKAY';
      }
    }
    return null;
  }

  void _handleRecognizedInput(String text) {
    if (!isHelpMode && onHelpRequested != null && _isHelpRequest(text)) {
      unawaited(() async {
        await pause();
        await onHelpRequested?.call();
      }());
    }
  }

  String _mergeTranscript(String existing, String incoming) {
    if (incoming.isEmpty) return existing;
    if (existing.isEmpty) return incoming;
    if (incoming.startsWith(existing)) return incoming;
    if (existing.endsWith(incoming)) return existing;
    return '$existing$incoming';
  }

  void _addTranscript(String text, ChatSender sender) {
    final normalized = text.trim();
    if (normalized.isEmpty) return;
    if (transcript.isNotEmpty &&
        transcript.last.sender == sender &&
        transcript.last.text == normalized) {
      return;
    }
    transcript.add(ChatMessageModel(text: normalized, sender: sender));
  }

  void _markMealCompleteIfDone(Map<String, dynamic>? data) {
    if (data == null || mealComplete || isHelpMode) return;
    final status = data['sessionStatus']?.toString();
    final dishes = data['dishes'];
    final allDishesDone = dishes is List &&
        dishes.isNotEmpty &&
        dishes.every(
            (dish) => dish is Map && dish['status']?.toString() == 'COMPLETED');
    if (status != 'COMPLETED' && !allDishesDone) return;
    mealComplete = true;
    pauseSessionHeartbeat();
    notifyListeners();
  }

  Future<void> _speakRemainingItems() async {
    final callback = onRemainingItemsRequest;
    final items = callback == null ? const <String>[] : await callback();
    final text = items.isEmpty
        ? "You've got everything you need - nothing is left on the list."
        : 'You still need: ${items.join(', ')}.';
    speakText(text);
  }

  Future<void> beginReadyCheck({
    required Future<void> Function() onReady,
    bool announce = true,
  }) async {
    readyCheckActive = true;
    onUserReady = onReady;
    if (announce) {
      _sendLiveText(
        'Ask the user whether they are ready to start cooking. '
        'If they affirm, call confirm_cooking_ready.',
        prompt: true,
      );
    }
    notifyListeners();
  }

  static bool _isHelpRequest(String raw) {
    final normalized = raw
        .toLowerCase()
        .trim()
        .replaceAll(RegExp(r'[.!?,]+$'), '')
        .replaceAll(RegExp(r'\s+'), ' ');
    return normalized == 'help' ||
        normalized.startsWith('help me') ||
        normalized.startsWith('open help') ||
        normalized.startsWith('open the helper') ||
        normalized.startsWith('i need help');
  }

  void _startSessionHeartbeat() {
    _heartbeatTimer?.cancel();
    if (!_hasBackendSession || sessionId == null) return;
    _heartbeatTimer = Timer.periodic(
      const Duration(seconds: 45),
      (_) => _sendHeartbeat(),
    );
  }

  void _sendHeartbeat() {
    if (_hasBackendSession && sessionId != null) {
      _ws?.send({'type': 'heartbeat', 'sessionId': sessionId});
    }
  }

  void pauseSessionHeartbeat() {
    _heartbeatTimer?.cancel();
    _heartbeatTimer = null;
  }

  void resumeSessionHeartbeat() {
    _sendHeartbeat();
    _startSessionHeartbeat();
  }

  void onAppPaused() {
    pauseSessionHeartbeat();
    _ws?.pauseReconnects();
  }

  void onAppResumed() {
    _ws?.resumeAndReconnectIfNeeded();
    resumeSessionHeartbeat();
  }

  @override
  void dispose() {
    _active = false;
    _wantListening = false;
    _heartbeatTimer?.cancel();
    _wsSub?.cancel();
    _audioSub?.cancel();
    _wsConnSub?.cancel();
    _ws?.dispose();
    unawaited(_audio.dispose());
    super.dispose();
  }
}
