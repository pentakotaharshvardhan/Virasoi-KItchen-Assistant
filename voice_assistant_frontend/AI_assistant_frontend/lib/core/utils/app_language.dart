/// Supported app & voice assistant languages.
enum AppLanguage {
  english(
    code: 'en',
    ttsLocale: 'en-IN',
    backendName: 'English',
    nativeName: 'English',
    englishName: 'English',
  ),
  hindi(
    code: 'hi',
    ttsLocale: 'hi-IN',
    backendName: 'Hindi',
    nativeName: 'हिन्दी',
    englishName: 'Hindi',
  ),
  telugu(
    code: 'te',
    ttsLocale: 'te-IN',
    backendName: 'Telugu',
    nativeName: 'తెలుగు',
    englishName: 'Telugu',
  );

  const AppLanguage({
    required this.code,
    required this.ttsLocale,
    required this.backendName,
    required this.nativeName,
    required this.englishName,
  });

  final String code;
  final String ttsLocale;
  final String backendName;
  final String nativeName;
  final String englishName;

  static AppLanguage fromCode(String? code) {
    final normalized = (code ?? '').trim().toLowerCase();
    for (final lang in values) {
      if (lang.code == normalized) return lang;
    }
    return AppLanguage.english;
  }
}

/// Lightweight localized UI copy for English, Hindi, and Telugu.
/// Avoids codegen setup while keeping every visible string consistent and human.
class AppStrings {
  const AppStrings._();

  static String get(AppLanguage lang, String key) {
    final table = _translations[lang.code] ?? _en;
    return table[key] ?? _en[key] ?? key;
  }

  static String greeting(AppLanguage lang, String name) {
    final who = name.trim().isEmpty
        ? get(lang, 'chef')
        : name.trim().split(' ').first;
    return switch (lang) {
      AppLanguage.hindi => 'नमस्ते, $who',
      AppLanguage.telugu => 'నమస్కారం, $who',
      AppLanguage.english => 'Hi, $who',
    };
  }

  static String activeTimers(AppLanguage lang, int count) {
    return switch (lang) {
      AppLanguage.hindi =>
        count == 1 ? '1 टाइमर चालू है' : '$count टाइमर चालू हैं',
      AppLanguage.telugu =>
        count == 1 ? '1 టైమర్ నడుస్తోంది' : '$count టైమర్లు నడుస్తున్నాయి',
      AppLanguage.english =>
        count == 1 ? '1 active timer' : '$count active timers',
    };
  }

  static String recipeStepsTitle(AppLanguage lang, int dishCount) {
    if (dishCount <= 0) return get(lang, 'recipeSteps');
    return switch (lang) {
      AppLanguage.hindi =>
        'रेसिपी स्टेप्स · $dishCount ${dishCount == 1 ? 'डिश' : 'डिशेस'}',
      AppLanguage.telugu =>
        'వంట దశలు · $dishCount ${dishCount == 1 ? 'వంటకం' : 'వంటకాలు'}',
      AppLanguage.english =>
        'Recipe steps · $dishCount ${dishCount == 1 ? 'dish' : 'dishes'}',
    };
  }

  static String stepOf(AppLanguage lang, int current, int total) {
    return switch (lang) {
      AppLanguage.hindi => 'स्टेप $current / $total',
      AppLanguage.telugu => 'దశ $current / $total',
      AppLanguage.english => 'Step $current of $total',
    };
  }

  static String allStepsDone(AppLanguage lang, int total) {
    return switch (lang) {
      AppLanguage.hindi => 'सभी $total स्टेप्स पूरे',
      AppLanguage.telugu => 'అన్ని $total దశలు పూర్తయ్యాయి',
      AppLanguage.english => 'All $total steps done',
    };
  }

  static String waitingHeader(
      AppLanguage lang, String dishName, Object? stepNum, int extraCount) {
    final step = stepNum != null ? ' · S$stepNum' : '';
    final extra = extraCount > 0 ? ' (+$extraCount)' : '';
    return switch (lang) {
      AppLanguage.hindi => 'इंतज़ार: $dishName$step$extra',
      AppLanguage.telugu => 'వేచి ఉంది: $dishName$step$extra',
      AppLanguage.english => 'Waiting: $dishName$step$extra',
    };
  }

  static String stoveLabel(AppLanguage lang, Object stove) {
    return switch (lang) {
      AppLanguage.hindi => 'चूल्हा $stove',
      AppLanguage.telugu => 'స్టవ్ $stove',
      AppLanguage.english => 'Stove $stove',
    };
  }

  static String ingredientAnnouncement(
    AppLanguage voiceLang, {
    required String name,
    required String quantity,
    String? dishLabel,
  }) {
    final hasDish = dishLabel != null && dishLabel.trim().isNotEmpty;
    return switch (voiceLang) {
      AppLanguage.hindi => hasDish
          ? '$name। $dishLabel के लिए $quantity चाहिए।'
          : '$name। $quantity चाहिए।',
      AppLanguage.telugu => hasDish
          ? '$name. $dishLabel కోసం $quantity కావాలి.'
          : '$name. $quantity కావాలి.',
      AppLanguage.english => hasDish
          ? '$name. You need $quantity for $dishLabel.'
          : '$name. You need $quantity.',
    };
  }

  static const Map<String, Map<String, String>> _translations = {
    'en': _en,
    'hi': _hi,
    'te': _te,
  };

  static const Map<String, String> _en = {
    'chef': 'Chef',
    'appName': 'Virasoi',
    'settings': 'Settings',
    'preferences': 'Preferences',
    'language': 'Language',
    'languageSubtitle': 'App text, chat, and voice replies',
    'textLanguage': 'Text language',
    'textLanguageSubtitle': 'Menus, buttons, and labels in the app',
    'voiceLanguage': 'Audio language',
    'voiceLanguageSubtitle': 'Language used when speaking out loud',
    'voiceCaptionsNote':
        'Live voice replies are transcribed in the audio language you pick.',
    'timerNotifications': 'Timer & step notifications',
    'hapticFeedback': 'Haptic feedback while listening',
    'speechRate': 'Speaking speed',
    'appGuide': 'App Guide',
    'faq': 'FAQ',
    'logout': 'Log out',
    'welcomeBack': 'Welcome back',
    'signInSubtitle': 'Sign in to your kitchen notebook',
    'username': 'Username',
    'password': 'Password',
    'email': 'Email',
    'login': 'Log In',
    'register': 'Register',
    'noAccount': "Don't have an account?",
    'createAccount': 'Create account',
    'joinKitchen': 'Join the kitchen',
    'joinSubtitle': 'Create an account to save your recipes',
    'heroTitle': 'Virasoi Kitchen',
    'heroBody':
        'Save family recipes, check off ingredients by voice, and cook step by step with hands-free timers.',
    'yourRecipes': 'Your Recipes',
    'allRecipes': 'All recipes',
    'ancestor': 'Family',
    'suggested': 'Kitchen',
    'retry': 'Retry',
    'noRecipesHome':
        'No recipes here yet. Add a family recipe or start cooking a meal.',
    'searchRecipes': 'Search recipes...',
    'noRecipesList': 'No recipes yet — tap + to add one.',
    'sortRecipesBy': 'Sort recipes by',
    'sortNewest': 'Date: newest first',
    'sortOldest': 'Date: oldest first',
    'sortAZ': 'Name: A-Z',
    'sortZA': 'Name: Z-A',
    'sortTime': 'Total time required',
    'whatToDo': 'What would you like to do?',
    'chooseKitchenAction': 'Pick how you want to cook today.',
    'addAncestorTitle': 'Add a family recipe',
    'addAncestorDesc':
        'Record a recipe in your own voice or upload an audio file to save it.',
    'startCookingTitle': 'Start a cooking session',
    'startCookingDesc':
        'Choose dishes, stoves, and servings, then cook with guided steps.',
    'cookingAssistant': 'Cooking',
    'helperAssistant': 'Help',
    'statusReady': 'Ready',
    'statusListening': 'Listening',
    'statusThinking': 'Thinking',
    'statusSpeaking': 'Speaking',
    'mealComplete': 'Meal complete — enjoy!',
    'repeat': 'Repeat',
    'repeatCommand': 'Repeat this step',
    'typeCommandHint': 'Type a message...',
    'emptyChatCooking': 'Say a step command or type below to get started.',
    'emptyChatHelp': 'Ask anything about how the app works.',
    'send': 'Send',
    'connectionLost': 'Connection lost — reconnecting...',
    'micOff': 'Microphone is off. Turn it on in Settings, or type below.',
    'endSessionTitle': 'End cooking session?',
    'endSessionBody':
        'This stops the session and clears your active timers.',
    'keepCooking': 'Keep cooking',
    'endSession': 'End session',
    'recipeSteps': 'Recipe steps',
    'openHelper': 'Help',
    'waitingFirstStep': 'Waiting for the first step...',
    'done': 'Done',
    'cooking': 'Cooking',
    'stopped': 'Stopped',
    'queued': 'Queued',
    'timerDone': 'Timer done',
    'ingredientsListening': 'Listening for "okay", "done" or "next"',
    'ingredientsSpeaking': 'Reading this card aloud...',
    'ingredientsReady': 'Voice ready',
    'ingredientsHint': 'Listening pauses while this card is read aloud.',
    'helpTitle': 'Help & Support',
    'appGuideTitle': 'How Virasoi works',
    'missing': 'Missing',
  };

  static const Map<String, String> _hi = {
    'chef': 'शेफ',
    'appName': 'विरासोई',
    'settings': 'सेटिंग्स',
    'preferences': 'प्राथमिकताएँ',
    'language': 'भाषा',
    'languageSubtitle': 'ऐप का टेक्स्ट, चैट और बोलने की भाषा',
    'textLanguage': 'टेक्स्ट की भाषा',
    'textLanguageSubtitle': 'ऐप के मेन्यू, बटन और लेबल',
    'voiceLanguage': 'ऑडियो की भाषा',
    'voiceLanguageSubtitle': 'बोलकर जवाब देने की भाषा',
    'voiceCaptionsNote':
        'वॉइस जवाब का टेक्स्ट उसी भाषा में दिखेगा जो ऑडियो के लिए चुनी गई है।',
    'timerNotifications': 'टाइमर और स्टेप नोटिफिकेशन',
    'hapticFeedback': 'सुनते समय वाइब्रेशन',
    'speechRate': 'बोलने की गति',
    'appGuide': 'ऐप गाइड',
    'faq': 'सवाल-जवाब',
    'logout': 'लॉग आउट',
    'welcomeBack': 'वापस स्वागत है',
    'signInSubtitle': 'अपनी रसोई में साइन इन करें',
    'username': 'यूज़रनेम',
    'password': 'पासवर्ड',
    'email': 'ईमेल',
    'login': 'लॉग इन',
    'register': 'रजिस्टर करें',
    'noAccount': 'खाता नहीं है?',
    'createAccount': 'खाता बनाएँ',
    'joinKitchen': 'रसोई से जुड़ें',
    'joinSubtitle': 'अपनी रेसिपी सेव करने के लिए खाता बनाएँ',
    'heroTitle': 'विरासोई किचन',
    'heroBody':
        'पारिवारिक रेसिपी सेव करें, आवाज़ से सामग्री जाँचें और टाइमर के साथ आसानी से खाना बनाएँ।',
    'yourRecipes': 'आपकी रेसिपी',
    'allRecipes': 'सभी रेसिपी',
    'ancestor': 'पारिवारिक',
    'suggested': 'किचन',
    'retry': 'फिर कोशिश करें',
    'noRecipesHome':
        'यहाँ अभी कोई रेसिपी नहीं है। कोई पारिवारिक रेसिपी जोड़ें या खाना बनाना शुरू करें।',
    'searchRecipes': 'रेसिपी खोजें...',
    'noRecipesList': 'अभी कोई रेसिपी नहीं — जोड़ने के लिए + दबाएँ।',
    'sortRecipesBy': 'क्रम बदलें',
    'sortNewest': 'तारीख: नई पहले',
    'sortOldest': 'तारीख: पुरानी पहले',
    'sortAZ': 'नाम: A-Z',
    'sortZA': 'नाम: Z-A',
    'sortTime': 'कुल समय',
    'whatToDo': 'आज क्या करना चाहेंगे?',
    'chooseKitchenAction': 'चुनें कि आप कैसे शुरू करना चाहते हैं।',
    'addAncestorTitle': 'पारिवारिक रेसिपी जोड़ें',
    'addAncestorDesc':
        'अपनी आवाज़ में रेसिपी रिकॉर्ड करें या ऑडियो फ़ाइल अपलोड करें।',
    'startCookingTitle': 'खाना बनाना शुरू करें',
    'startCookingDesc':
        'डिश, चूल्हे और लोगों की संख्या चुनें, फिर स्टेप-बाय-स्टेप बनाएँ।',
    'cookingAssistant': 'कुकिंग',
    'helperAssistant': 'मदद',
    'statusReady': 'तैयार',
    'statusListening': 'सुन रहे हैं',
    'statusThinking': 'सोच रहे हैं',
    'statusSpeaking': 'बोल रहे हैं',
    'mealComplete': 'खाना तैयार है — आनंद लें!',
    'repeat': 'दोहराएँ',
    'repeatCommand': 'यह स्टेप दोहराएँ',
    'typeCommandHint': 'मैसेज लिखें...',
    'emptyChatCooking': 'शुरू करने के लिए बोलें या नीचे लिखें।',
    'emptyChatHelp': 'ऐप कैसे काम करता है, कुछ भी पूछें।',
    'send': 'भेजें',
    'connectionLost': 'कनेक्शन टूट गया — फिर जुड़ रहे हैं...',
    'micOff': 'माइक बंद है। सेटिंग्स से चालू करें या नीचे लिखें।',
    'endSessionTitle': 'कुकिंग सेशन बंद करें?',
    'endSessionBody': 'इससे सेशन रुक जाएगा और चालू टाइमर बंद हो जाएँगे।',
    'keepCooking': 'जारी रखें',
    'endSession': 'सेशन बंद करें',
    'recipeSteps': 'रेसिपी स्टेप्स',
    'openHelper': 'मदद',
    'waitingFirstStep': 'पहले स्टेप का इंतज़ार...',
    'done': 'पूरा',
    'cooking': 'बन रहा है',
    'stopped': 'रुका हुआ',
    'queued': 'कतार में',
    'timerDone': 'टाइमर पूरा',
    'ingredientsListening': '"ओके", "हाँ" या "अगला" बोलें',
    'ingredientsSpeaking': 'यह कार्ड पढ़ रहे हैं...',
    'ingredientsReady': 'आवाज़ तैयार',
    'ingredientsHint': 'कार्ड पढ़ते समय माइक थोड़ी देर रुकता है।',
    'helpTitle': 'मदद और सहायता',
    'appGuideTitle': 'विरासोई कैसे काम करता है',
    'missing': 'बाकी',
  };

  static const Map<String, String> _te = {
    'chef': 'షెఫ్',
    'appName': 'విరాసోయి',
    'settings': 'సెట్టింగ్స్',
    'preferences': 'ప్రాధాన్యతలు',
    'language': 'భాష',
    'languageSubtitle': 'యాప్ టెక్స్ట్, చాట్ మరియు మాట్లాడే భాష',
    'textLanguage': 'టెక్స్ట్ భాష',
    'textLanguageSubtitle': 'యాప్‌లోని మెనూలు, బటన్లు మరియు లేబుల్స్',
    'voiceLanguage': 'ఆడియో భాష',
    'voiceLanguageSubtitle': 'మాట్లాడేటప్పుడు ఉపయోగించే భాష',
    'voiceCaptionsNote':
        'వాయిస్ సమాధానం మీరు ఎంచుకున్న ఆడియో భాషలోనే వినిపిస్తుంది.',
    'timerNotifications': 'టైమర్ మరియు దశల నోటిఫికేషన్లు',
    'hapticFeedback': 'వింటున్నప్పుడు వైబ్రేషన్',
    'speechRate': 'మాట్లాడే వేగం',
    'appGuide': 'యాప్ గైడ్',
    'faq': 'ప్రశ్నలు',
    'logout': 'లాగ్ అవుట్',
    'welcomeBack': 'తిరిగి స్వాగతం',
    'signInSubtitle': 'మీ వంటగదిలో సైన్ ఇన్ చేయండి',
    'username': 'యూజర్‌నేమ్',
    'password': 'పాస్‌వర్డ్',
    'email': 'ఇమెయిల్',
    'login': 'లాగిన్',
    'register': 'నమోదు చేసుకోండి',
    'noAccount': 'ఖాతా లేదా?',
    'createAccount': 'ఖాతా తెరవండి',
    'joinKitchen': 'వంటగదిలో చేరండి',
    'joinSubtitle': 'మీ వంటకాలను సేవ్ చేయడానికి ఖాతా తెరవండి',
    'heroTitle': 'విరాసోయి వంటగది',
    'heroBody':
        'కుటుంబ వంటకాలను సేవ్ చేయండి, వాయిస్ ద్వారా దినుసులను చూసుకోండి, టైమర్లతో సులభంగా వండండి.',
    'yourRecipes': 'మీ వంటకాలు',
    'allRecipes': 'అన్ని వంటకాలు',
    'ancestor': 'కుటుంబ',
    'suggested': 'వంటగది',
    'retry': 'మళ్లీ ప్రయత్నించండి',
    'noRecipesHome':
        'ఇంకా వంటకాలు లేవు. కుటుంబ వంటకాన్ని జోడించండి లేదా వంట ప్రారంభించండి.',
    'searchRecipes': 'వంటకాలు వెతకండి...',
    'noRecipesList': 'ఇంకా వంటకాలు లేవు — జోడించడానికి + నొక్కండి.',
    'sortRecipesBy': 'క్రమం మార్చండి',
    'sortNewest': 'తేదీ: కొత్తవి ముందు',
    'sortOldest': 'తేదీ: పాతవి ముందు',
    'sortAZ': 'పేరు: A-Z',
    'sortZA': 'పేరు: Z-A',
    'sortTime': 'మొత్తం సమయం',
    'whatToDo': 'మీరు ఏమి చేయాలనుకుంటున్నారు?',
    'chooseKitchenAction': 'ఈరోజు ఎలా ప్రారంభించాలో ఎంచుకోండి.',
    'addAncestorTitle': 'కుటుంబ వంటకం జోడించండి',
    'addAncestorDesc':
        'మీ గొంతుతో వంటకాన్ని రికార్డ్ చేయండి లేదా ఆడియో ఫైల్ అప్‌లోడ్ చేయండి.',
    'startCookingTitle': 'వంట ప్రారంభించండి',
    'startCookingDesc':
        'వంటకాలు, స్టవ్‌లు మరియు సంఖ్యను ఎంచుకుని దశలవారీగా వండండి.',
    'cookingAssistant': 'వంట',
    'helperAssistant': 'సహాయం',
    'statusReady': 'సిద్ధం',
    'statusListening': 'వింటోంది',
    'statusThinking': 'ఆలోచిస్తోంది',
    'statusSpeaking': 'మాట్లాడుతోంది',
    'mealComplete': 'వంట పూర్తయింది!',
    'repeat': 'మళ్లీ చెప్పు',
    'repeatCommand': 'ఈ దశను మళ్లీ చెప్పు',
    'typeCommandHint': 'సందేశం టైప్ చేయండి...',
    'emptyChatCooking': 'ప్రారంభించడానికి మాట్లాడండి లేదా కింద టైప్ చేయండి.',
    'emptyChatHelp': 'యాప్ గురించి ఏదైనా అడగండి.',
    'send': 'పంపు',
    'connectionLost': 'కనెక్షన్ పోయింది — మళ్లీ కలుస్తోంది...',
    'micOff': 'మైక్ ఆఫ్‌లో ఉంది. సెట్టింగ్స్‌లో ఆన్ చేయండి లేదా టైప్ చేయండి.',
    'endSessionTitle': 'వంట సెషన్ ముగించాలా?',
    'endSessionBody': 'దీనితో సెషన్ ఆగిపోయి టైమర్లు క్లియర్ అవుతాయి.',
    'keepCooking': 'కొనసాగించు',
    'endSession': 'సెషన్ ముగించు',
    'recipeSteps': 'వంట దశలు',
    'openHelper': 'సహాయం',
    'waitingFirstStep': 'మొదటి దశ కోసం వేచి ఉంది...',
    'done': 'పూర్తి',
    'cooking': 'వండుతోంది',
    'stopped': 'ఆగింది',
    'queued': 'వరుసలో ఉంది',
    'timerDone': 'టైమర్ పూర్తయింది',
    'ingredientsListening': '"సరే", "అయింది" లేదా "తర్వాత" అని చెప్పండి',
    'ingredientsSpeaking': 'ఈ కార్డ్ చదువుతోంది...',
    'ingredientsReady': 'వాయిస్ సిద్ధం',
    'ingredientsHint': 'కార్డ్ చదువుతున్నప్పుడు మైక్ కాసేపు ఆగుతుంది.',
    'helpTitle': 'సహాయం',
    'appGuideTitle': 'విరాసోయి ఎలా పనిచేస్తుంది',
    'missing': 'లేనివి',
  };
}
