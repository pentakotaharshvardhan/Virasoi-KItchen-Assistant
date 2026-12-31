import 'dart:async';

import 'package:flutter/material.dart';
import 'package:provider/provider.dart';

import 'core/constants/app_colors.dart';
import 'core/routes/app_routes.dart';
import 'core/theme/app_theme.dart';
import 'core/utils/secure_storage.dart';

import 'view_models/auth_viewmodel.dart';
import 'view_models/home_viewmodel.dart';
import 'view_models/recipe_list_viewmodel.dart';
import 'view_models/recipe_detail_viewmodel.dart';
import 'view_models/create_recipe_viewmodel.dart';
import 'view_models/ingredient_viewmodel.dart';
import 'view_models/language_viewmodel.dart';
import 'view_models/voice_viewmodel.dart';

import 'views/auth/login_page.dart';
import 'views/auth/register_page.dart';
import 'views/home/home_page.dart';
import 'views/recipe/recipe_list_page.dart';
import 'views/recipe/recipe_detail_page.dart';
import 'views/create/create_recipe_page.dart';
import 'views/create/creation_choice_page.dart';
import 'views/create/ancestor_recipe_page.dart';
import 'views/ingredient/ingredient_page.dart';
import 'views/voice/voice_assistant_page.dart';
import 'views/settings/settings_page.dart';
import 'views/help/help_page.dart';
import 'views/help/app_guide_page.dart';
import 'services/screen_capture_service.dart';
import 'services/server_warmup_service.dart';

void main() {
  runApp(const AiAssistantApp());
}

class AiAssistantApp extends StatelessWidget {
  const AiAssistantApp({
    super.key,
    this.warmupService,
    this.skipWarmup = false,
  });

  /// Optional override for tests. When omitted, a real [ServerWarmupService] is used.
  final ServerWarmupService? warmupService;

  /// Lets widget tests bypass the startup splash wait when testing post-boot flows.
  final bool skipWarmup;

  @override
  Widget build(BuildContext context) {
    return MultiProvider(
      providers: [
        ChangeNotifierProvider(create: (_) => LanguageViewModel()..load()),
        ChangeNotifierProvider(create: (_) => AuthViewModel()),
        ChangeNotifierProvider(create: (_) => HomeViewModel()),
        ChangeNotifierProvider(create: (_) => RecipeListViewModel()),
        ChangeNotifierProvider(create: (_) => RecipeDetailViewModel()),
        ChangeNotifierProvider(create: (_) => CreateRecipeViewModel()),
        ChangeNotifierProvider(create: (_) => IngredientViewModel()),
        ChangeNotifierProvider(create: (_) => VoiceViewModel()),
      ],
      child: MaterialApp(
        title: 'Virasoi Kitchen Assistant',
        debugShowCheckedModeBanner: false,
        theme: AppTheme.darkTheme,
        themeMode: ThemeMode.dark,
        builder: (context, child) => RepaintBoundary(
          key: ScreenCaptureService.boundaryKey,
          child: child ?? const SizedBox.shrink(),
        ),
        home: _StartupGate(
          warmupService: warmupService,
          skipWarmup: skipWarmup,
        ),
        onGenerateRoute: (settings) {
          switch (settings.name) {
            case AppRoutes.login:
              return MaterialPageRoute(builder: (_) => const LoginPage());
            case AppRoutes.register:
              return MaterialPageRoute(builder: (_) => const RegisterPage());
            case AppRoutes.home:
              return MaterialPageRoute(builder: (_) => const HomePage());
            case AppRoutes.recipeList:
              return MaterialPageRoute(builder: (_) => const RecipeListPage());
            case AppRoutes.recipeDetail:
              final id = settings.arguments as String;
              return MaterialPageRoute(
                  builder: (_) => RecipeDetailPage(recipeId: id));
            case AppRoutes.createRecipe:
              final args = settings.arguments;
              final initialDish = args is String
                  ? args
                  : args is Map
                      ? args['dishName']?.toString()
                      : null;
              return MaterialPageRoute(
                  builder: (_) =>
                      CreateRecipePage(initialDishName: initialDish));
            case AppRoutes.creationChoices:
              return MaterialPageRoute(
                  builder: (_) => const CreationChoicePage());
            case AppRoutes.ancestorRecipe:
              return MaterialPageRoute(
                  builder: (_) => const AncestorRecipePage());
            case AppRoutes.ingredients:
              // Accepts a single recipe id or a list of ids for a multi-dish meal.
              final rawIds = settings.arguments;
              final recipeIds = rawIds is List
                  ? rawIds.map((e) => e.toString()).toList()
                  : <String>[rawIds.toString()];
              return MaterialPageRoute(
                  builder: (_) => IngredientPage(recipeIds: recipeIds));
            case AppRoutes.voiceAssistant:
              final args = settings.arguments;
              String? sid;
              bool help = false;
              bool awaitingReady = false;
              String? recipeId;
              if (args is String) sid = args;
              if (args is Map) {
                sid = args['sessionId'] as String?;
                help = args['helpMode'] as bool? ?? false;
                awaitingReady = args['awaitingReady'] as bool? ?? false;
                recipeId = args['recipeId'] as String?;
              }
              return MaterialPageRoute(
                builder: (_) => VoiceAssistantPage(
                  sessionId: sid,
                  helpMode: help,
                  awaitingReady: awaitingReady,
                  recipeId: recipeId,
                ),
              );
            case AppRoutes.settings:
              return MaterialPageRoute(builder: (_) => const SettingsPage());
            case AppRoutes.help:
              return MaterialPageRoute(builder: (_) => const HelpPage());
            case AppRoutes.appGuide:
              return MaterialPageRoute(builder: (_) => const AppGuidePage());
            default:
              return MaterialPageRoute(builder: (_) => const LoginPage());
          }
        },
      ),
    );
  }
}

/// Wakes the backend server with a branded splash screen, then routes to Login or Home
/// based on whether a stored JWT token exists. Also manages foreground keep-alive pings
/// so Render free-tier instances stay awake while the app is actively open.
class _StartupGate extends StatefulWidget {
  const _StartupGate({this.warmupService, this.skipWarmup = false});

  final ServerWarmupService? warmupService;
  final bool skipWarmup;

  @override
  State<_StartupGate> createState() => _StartupGateState();
}

class _StartupGateState extends State<_StartupGate>
    with SingleTickerProviderStateMixin, WidgetsBindingObserver {
  late final ServerWarmupService _warmup;
  late final bool _ownsWarmup;
  late final AnimationController _pulseController;

  Timer? _elapsedTimer;
  bool? _loggedIn;
  bool _serverReady = false;
  bool _failed = false;
  bool _bypassed = false;
  int _elapsedSeconds = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _ownsWarmup = widget.warmupService == null;
    _warmup = widget.warmupService ?? ServerWarmupService();
    _pulseController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 1100),
    );
    if (!widget.skipWarmup) {
      _pulseController.repeat(reverse: true);
    }

    unawaited(_loadAuthAndWarmUp());
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (widget.skipWarmup) return;
    if (state == AppLifecycleState.resumed) {
      unawaited(_warmup.pingOnce());
      _warmup.startKeepAlive();
    } else if (state == AppLifecycleState.paused ||
        state == AppLifecycleState.detached) {
      _warmup.stopKeepAlive();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _elapsedTimer?.cancel();
    _pulseController.dispose();
    if (_ownsWarmup) {
      _warmup.dispose();
    } else {
      _warmup.stopKeepAlive();
    }
    super.dispose();
  }

  Future<void> _loadAuthAndWarmUp() async {
    final tokenFuture = SecureStorage.instance.accessToken;
    if (widget.skipWarmup) {
      final token = await tokenFuture;
      if (!mounted) return;
      setState(() {
        _loggedIn = (token != null && token.isNotEmpty);
        _serverReady = true;
      });
      return;
    }

    _elapsedTimer?.cancel();
    if (!_pulseController.isAnimating) {
      _pulseController.repeat(reverse: true);
    }
    setState(() {
      _failed = false;
      _elapsedSeconds = 0;
    });
    _elapsedTimer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted && !_serverReady && !_failed) {
        setState(() => _elapsedSeconds++);
      }
    });

    final results = await Future.wait<Object?>([
      tokenFuture,
      _warmup.waitUntilReady(),
    ]);
    _elapsedTimer?.cancel();
    if (!mounted) return;

    final token = results[0] as String?;
    final ready = results[1] as bool;
    setState(() {
      _loggedIn = (token != null && token.isNotEmpty);
      _serverReady = ready;
      _failed = !ready;
    });

    if (ready) {
      _pulseController.stop();
      _warmup.startKeepAlive();
    }
  }

  Future<void> _continueAnyway() async {
    final token = await SecureStorage.instance.accessToken;
    if (!mounted) return;
    _elapsedTimer?.cancel();
    _pulseController.stop();
    setState(() {
      _loggedIn = (token != null && token.isNotEmpty);
      _bypassed = true;
    });
    _warmup.startKeepAlive();
  }

  @override
  Widget build(BuildContext context) {
    if (_loggedIn != null && (_serverReady || _bypassed)) {
      return _loggedIn! ? const HomePage() : const LoginPage();
    }

    final statusText = _failed
        ? 'Could not reach the kitchen server. Please check your connection.'
        : _elapsedSeconds >= 15
            ? 'Waking up the server — please wait, this can take up to 3 minutes...'
            : 'Starting kitchen server...';

    return Scaffold(
      backgroundColor: AppColors.background,
      body: SafeArea(
        child: Center(
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 32),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                // Replace Icons.soup_kitchen_rounded with Image.asset('assets/images/app_icon.png')
                // once the final app icon asset is added.
                AnimatedBuilder(
                  animation: _pulseController,
                  builder: (context, child) {
                    final scale = 1.0 + (_pulseController.value * 0.08);
                    return Transform.scale(scale: scale, child: child);
                  },
                  child: Container(
                    width: 108,
                    height: 108,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      gradient: AppColors.primaryGradient,
                      boxShadow: [
                        BoxShadow(
                          color: AppColors.primary.withValues(alpha: 0.35),
                          blurRadius: 34,
                          spreadRadius: 6,
                        ),
                      ],
                    ),
                    child: const Icon(
                      Icons.soup_kitchen_rounded,
                      color: Colors.black,
                      size: 54,
                    ),
                  ),
                ),
                const SizedBox(height: 26),
                const Text(
                  'Virasoi',
                  style: TextStyle(
                    fontSize: 30,
                    fontWeight: FontWeight.w900,
                    letterSpacing: -0.5,
                    color: AppColors.textPrimary,
                  ),
                ),
                const SizedBox(height: 8),
                Text(
                  statusText,
                  textAlign: TextAlign.center,
                  style: TextStyle(
                    fontSize: 14,
                    height: 1.4,
                    color: _failed ? AppColors.error : AppColors.textSecondary,
                  ),
                ),
                const SizedBox(height: 24),
                if (!_failed) ...[
                  const SizedBox(
                    width: 28,
                    height: 28,
                    child: CircularProgressIndicator(
                      strokeWidth: 2.8,
                      color: AppColors.primary,
                    ),
                  ),
                  if (_elapsedSeconds >= 3) ...[
                    const SizedBox(height: 12),
                    Text(
                      '${_elapsedSeconds}s',
                      style: const TextStyle(
                        fontSize: 12,
                        color: AppColors.textMuted,
                      ),
                    ),
                  ],
                ],
                if (_failed) ...[
                  FilledButton.icon(
                    onPressed: _loadAuthAndWarmUp,
                    icon: const Icon(Icons.refresh_rounded),
                    label: const Text('Retry'),
                  ),
                  const SizedBox(height: 12),
                  TextButton(
                    onPressed: _continueAnyway,
                    child: const Text('Continue anyway'),
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}
