import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'package:ai_assistant_frontend/core/network/websocket_service.dart';
import 'package:ai_assistant_frontend/core/utils/result.dart';
import 'package:ai_assistant_frontend/models/recipe_model.dart';
import 'package:ai_assistant_frontend/services/ai_service.dart';
import 'package:ai_assistant_frontend/services/google_cloud_tts_service.dart';
import 'package:ai_assistant_frontend/services/ingredient_service.dart';
import 'package:ai_assistant_frontend/services/recipe_service.dart';
import 'package:ai_assistant_frontend/services/unsplash_service.dart';
import 'package:ai_assistant_frontend/services/voice_service.dart';
import 'package:ai_assistant_frontend/services/live_audio_service.dart';
import 'package:http/http.dart' as http;

import 'fixtures.dart';

http.Response jsonResponse(Object body, {int status = 200}) =>
    http.Response(jsonEncode(body), status,
        headers: {'content-type': 'application/json'});

/// A WebSocket stand-in. Extends the real service so ViewModels can accept
/// it through the same factory type, but never touches the network.
class FakeWebSocket extends AppWebSocketService {
  FakeWebSocket() : super(url: 'wss://test.local/ws');

  final _controller = StreamController<Map<String, dynamic>>.broadcast();
  final _binaryController = StreamController<Uint8List>.broadcast();
  final _connController = StreamController<bool>.broadcast();
  final List<dynamic> sent = [];
  int connectCalls = 0;
  int closeCalls = 0;
  int disposeCalls = 0;
  int stopReconnectingCalls = 0;
  bool connected = false;

  @override
  Stream<Map<String, dynamic>> get messages => _controller.stream;

  @override
  Stream<Uint8List> get binaryMessages => _binaryController.stream;

  @override
  Stream<bool> get connectionState => _connController.stream;

  @override
  void connect() {
    connectCalls++;
    connected = true;
    // Tests reuse one fake across several init() calls, so the controller may already be
    // closed by a previous dispose(); the real service always builds a fresh instance.
    if (!_connController.isClosed) _connController.add(true);
    if (!_controller.isClosed) _controller.add({'type': 'connected'});
  }

  @override
  void send(dynamic payload) {
    sent.add(payload);
  }

  @override
  void sendBinary(Uint8List payload) {
    sent.add(payload);
  }

  @override
  void close() {
    closeCalls++;
    connected = false;
  }

  @override
  void stopReconnecting() {
    stopReconnectingCalls++;
  }

  @override
  void dispose() {
    disposeCalls++;
    close();
    _controller.close();
    _binaryController.close();
    _connController.close();
  }

  void emit(Map<String, dynamic> message) => _controller.add(message);

  void emitBinary(Uint8List bytes) => _binaryController.add(bytes);

  /// Mimics the real service announcing a successful (re)connect, so a view model can reset
  /// its last-seen sequence number the way it must after a dropped socket.
  void emitConnected({bool value = true}) => _connController.add(value);
}

class FakeLiveAudioEngine implements LiveAudioEngine {
  bool permissionGranted = true;
  bool capturing = false;
  bool disposed = false;
  int permissionCalls = 0;
  int startCaptureCalls = 0;
  int stopCaptureCalls = 0;
  int flushCalls = 0;
  final List<Uint8List> played = [];
  void Function(Uint8List)? onFrame;

  @override
  Future<bool> requestMicPermission() async {
    permissionCalls++;
    return permissionGranted;
  }

  @override
  Future<void> startCapture(void Function(Uint8List frame) onFrame) async {
    startCaptureCalls++;
    capturing = true;
    this.onFrame = onFrame;
  }

  @override
  Future<void> stopCapture() async {
    stopCaptureCalls++;
    capturing = false;
  }

  @override
  Future<void> playPcm(Uint8List pcm) async {
    played.add(pcm);
  }

  @override
  Future<void> flushPlayback() async {
    flushCalls++;
  }

  @override
  Future<void> dispose() async {
    disposed = true;
    capturing = false;
  }

  void emitFrame(Uint8List frame) => onFrame?.call(frame);
}

class FakeTtsEngine implements TtsEngine {
  final List<String> spoken = [];
  int stopCalls = 0;
  bool disposed = false;

  /// When set, `speak` stays pending until the test completes it, matching the real
  /// engine's "resolve after playback finished" contract.
  Completer<void>? speakGate;

  @override
  Future<void> speak(String text) async {
    spoken.add(text);
    final gate = speakGate;
    if (gate != null) await gate.future;
  }

  @override
  Future<void> preload(String text) async {}

  @override
  Future<void> stop() async {
    stopCalls++;
  }

  @override
  void dispose() {
    disposed = true;
  }
}

class FakeVoiceEngine implements VoiceEngine {
  bool permissionGranted = true;
  bool sttReady = true;
  bool listening = false;
  bool disposed = false;

  final List<String> spoken = [];
  final List<String?> audioPayloads = [];

  /// When set, playback blocks until the test completes it, so queued speech can be observed.
  Completer<void>? playbackGate;
  int startCalls = 0;
  int stopCalls = 0;
  int stopSpeakingCalls = 0;
  int initTtsCalls = 0;
  int micPermissionCalls = 0;

  /// Records `(code, permanent)` failures reported by the engine so tests can assert the
  /// view model backs off instead of hot-restarting.
  final List<String> errors = [];

  void Function(String text, bool isFinal)? onResult;
  void Function(String status)? onStatus;
  void Function(String code, bool permanent)? onError;

  @override
  Future<bool> requestMicPermission() async {
    micPermissionCalls++;
    return permissionGranted;
  }

  @override
  Future<bool> initSpeech({
    void Function(String status)? onStatus,
    void Function(String code, bool permanent)? onError,
  }) async {
    this.onStatus = onStatus;
    this.onError = onError;
    return sttReady;
  }

  void emitError(String code, {bool permanent = true}) {
    errors.add(code);
    onError?.call(code, permanent);
  }

  @override
  Future<void> initTts() async {
    initTtsCalls++;
  }

  @override
  Future<void> startListening({
    required void Function(String text, bool isFinal) onResult,
  }) async {
    startCalls++;
    listening = true;
    this.onResult = onResult;
  }

  @override
  Future<void> stopListening() async {
    stopCalls++;
    listening = false;
  }

  @override
  bool get isListening => listening;

  @override
  Future<void> speakLocally(String text) async {
    spoken.add(text);
  }

  @override
  Future<void> synthesizeAndPlay(String text, {String? audioBase64}) async {
    spoken.add(text);
    audioPayloads.add(audioBase64);
    final gate = playbackGate;
    if (gate != null) await gate.future;
  }

  /// Cuts the current utterance short - the view model calls this before another screen speaks.
  @override
  Future<void> stopSpeaking() async {
    stopSpeakingCalls++;
  }

  @override
  void dispose() {
    disposed = true;
    listening = false;
  }

  void emitResult(String text, {bool isFinal = false}) =>
      onResult?.call(text, isFinal);

  void emitStatus(String status) => onStatus?.call(status);
}

class FakeAiService extends AiService {
  Result<VoiceCommandResult> commandResult = const Failure('AI unavailable');
  Result<String> helpResult = const Success('You can ask me to remove items.');
  Result<String> suggestionResult = const Success('');
  Result<List<CommandExample>> commandsResult = Success(const []);

  final List<String> classifiedTranscripts = [];
  final List<List<String>> ingredientCandidates = [];
  final List<String> helpQuestions = [];
  final List<String> suggestions = [];

  @override
  Future<Result<VoiceCommandResult>> classifyCommand(
    String transcript, {
    List<String> availableIngredientNames = const [],
  }) async {
    classifiedTranscripts.add(transcript);
    ingredientCandidates.add(List<String>.from(availableIngredientNames));
    return commandResult;
  }

  @override
  Future<Result<String>> askHelp(String question) async {
    helpQuestions.add(question);
    return helpResult;
  }

  @override
  Future<Result<List<CommandExample>>> getHelpCommands() async =>
      commandsResult;

  @override
  Future<Result<String>> suggestDishName(String partialName) async {
    suggestions.add(partialName);
    return suggestionResult;
  }
}

class FakeRecipeService extends RecipeService {
  Result<List<RecipeModel>> listResult = Success(sampleRecipes());
  Result<RecipeModel> byIdResult = Success(sampleRecipe());
  Result<RecipeModel> generateResult = Success(sampleRecipe());
  Result<RecipeModel> findOrGenerateResult = Success(sampleRecipe());

  Duration listDelay = Duration.zero;
  Duration generateDelay = Duration.zero;

  int listCalls = 0;
  int listByUserCalls = 0;
  int byIdCalls = 0;
  int generateCalls = 0;
  int batchCalls = 0;
  final List<String> generatedDishNames = [];
  final List<List<String>> batchDishNames = [];
  final List<String?> batchUserIds = [];
  Result<List<RecipeModel>> batchResult = Success([sampleRecipe()]);
  Result<void> deleteResult = const Success(null);
  Duration batchDelay = Duration.zero;
  String? lastSearch;
  RecipeSortOption? lastSort;
  String? lastUserId;
  String? lastGenerateDish;
  String? lastGenerateUserId;
  String? lastRequestedId;
  int deleteCalls = 0;
  String? lastDeletedId;

  @override
  Future<Result<List<RecipeModel>>> getRecipes({
    String? search,
    RecipeSortOption? sort,
  }) async {
    listCalls++;
    lastSearch = search;
    lastSort = sort;
    if (listDelay > Duration.zero) await Future<void>.delayed(listDelay);
    return listResult;
  }

  @override
  Future<Result<List<RecipeModel>>> getRecipesByUserId(String userId) async {
    listByUserCalls++;
    lastUserId = userId;
    if (listDelay > Duration.zero) await Future<void>.delayed(listDelay);
    return listResult;
  }

  @override
  Future<Result<RecipeModel>> getRecipeById(String id) async {
    byIdCalls++;
    lastRequestedId = id;
    return byIdResult;
  }

  @override
  Future<Result<RecipeModel>> generateRecipe({
    required String dishName,
    String? userId,
  }) async {
    generateCalls++;
    lastGenerateDish = dishName;
    lastGenerateUserId = userId;
    generatedDishNames.add(dishName);
    if (generateDelay > Duration.zero) {
      await Future<void>.delayed(generateDelay);
    }
    return generateResult;
  }

  @override
  Future<Result<List<RecipeModel>>> generateRecipesBatch({
    required List<String> dishNames,
    String? userId,
  }) async {
    batchCalls++;
    batchDishNames.add(List<String>.from(dishNames));
    batchUserIds.add(userId);
    if (batchDelay > Duration.zero) {
      await Future<void>.delayed(batchDelay);
    }
    return batchResult;
  }

  @override
  Future<Result<RecipeModel>> findOrGenerateRecipe({
    required String dishName,
  }) async {
    lastGenerateDish = dishName;
    return findOrGenerateResult;
  }

  @override
  Future<Result<void>> deleteRecipe(String id) async {
    deleteCalls++;
    lastDeletedId = id;
    return deleteResult;
  }
}

class FakeIngredientService extends IngredientService {
  Result<RecipeModel> result = Success(recipeWithIngredients([]));

  /// Per-id overrides so a multi-dish meal can be faked dish by dish.
  final Map<String, Result<RecipeModel>> resultById = {};

  final List<String> requestedIds = [];
  int get calls => requestedIds.length;
  String? get lastRecipeId => requestedIds.isEmpty ? null : requestedIds.last;

  @override
  Future<Result<RecipeModel>> getRecipeWithIngredients(String recipeId) async {
    requestedIds.add(recipeId);
    return resultById[recipeId] ?? result;
  }

  @override
  Future<Result<List<RecipeModel>>> getRecipesWithIngredients(
      List<String> recipeIds) async {
    final recipes = <RecipeModel>[];
    for (final id in recipeIds) {
      final res = await getRecipeWithIngredients(id);
      switch (res) {
        case Success(data: final recipe):
          recipes.add(recipe);
        case Failure(message: final m):
          return Failure(m);
      }
    }
    return Success(recipes);
  }
}

class FakeUnsplashService extends UnsplashService {
  String? url = 'https://images.example.test/item.jpg';
  final List<String> queries = [];

  @override
  Future<String?> fetchImageUrl(String query) async {
    queries.add(query);
    return url;
  }
}
