import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:package_info_plus/package_info_plus.dart';

import '../build_flags.dart';
import '../models/download_models.dart';
import '../models/media_providers.dart';
import 'app_settings_store.dart';
import 'app_update_service.dart';
import 'id3_tags.dart';
import 'media_backend.dart';
import 'queue_store.dart';
import 'shared_url_service.dart';

enum EngineUpdateState { idle, checking, updated, upToDate, failed }

class AppController extends ChangeNotifier {
  AppController({
    required this.backend,
    required this.sharedUrlService,
    QueueStore? queueStore,
    AppSettingsStore? settingsStore,
    bool? updateEngineOnStartup,
    Future<String?> Function()? clipboardReader,
  }) : queueStore = queueStore ?? MemoryQueueStore(),
       settingsStore = settingsStore ?? MemoryAppSettingsStore(),
       updateEngineOnStartup = updateEngineOnStartup ?? !kFdroidBuild,
       _clipboardReader = clipboardReader ?? _systemClipboardText {
    _backendSubscription = backend.events.listen(_handleBackendEvent);
    _sharedUrlSubscription = sharedUrlService.sharedTextStream.listen(
      receiveSharedText,
    );
  }

  final MediaBackend backend;
  final SharedUrlService sharedUrlService;
  final QueueStore queueStore;
  final AppSettingsStore settingsStore;
  final Future<String?> Function() _clipboardReader;

  /// Whether initialize() refreshes yt-dlp; false in F-Droid builds, where
  /// unattended binary downloads are not allowed. The UI must not wait for
  /// an engine check that never starts.
  final bool updateEngineOnStartup;

  late final StreamSubscription<BackendEvent> _backendSubscription;
  late final StreamSubscription<String> _sharedUrlSubscription;

  AppSection _section = AppSection.home;
  String _urlText = '';
  String? _errorMessage;
  MediaInfo? _mediaInfo;
  PlaylistInfo? _playlistInfo;
  final Set<String> _selectedPlaylistUrls = {};
  ExtractionState _extractionState = ExtractionState.idle;
  MediaKindFilter _formatFilter = MediaKindFilter.all;
  OutputKind _outputKind = OutputKind.mp3;
  CookieStatus _cookieStatus = const CookieStatus.empty();
  EngineUpdateState _engineUpdateState = EngineUpdateState.idle;
  String? _engineVersion;
  String? _engineUpdateMessage;
  bool _sharedDownloadPromptPending = false;
  bool _queuePaused = false;
  int _idSequence = 0;

  /// Live progress (0..1, or null = indeterminate) of the trim currently
  /// being saved; the trim editor listens to this.
  final ValueNotifier<double?> trimProgress = ValueNotifier<double?>(null);
  String? _activeTrimId;

  String _historyQuery = '';
  String? _historyProviderFilter;
  AppSettings _settings = const AppSettings();
  String? _clipboardSuggestion;
  String? _lastClipboardOffer;
  final List<DownloadQueueItem> _queue = [];
  final List<DownloadQueueItem> _history = [];

  /// Items the user chose to download ahead of the rest, in that order. They
  /// start even while the queue is paused. An id stays here until its item
  /// finishes or fails, so automatic retries keep their turn. Not persisted:
  /// a paused queue must not start downloading by itself after a restart.
  final List<String> _priorityIds = [];
  final Set<String> _bulkClearingIds = {};

  /// Delay before re-running a request that hit a transient extractor
  /// error; gives the provider a beat to serve a full page again.
  @visibleForTesting
  Duration transientRetryDelay = const Duration(seconds: 2);

  static const _historyLimit = 200;
  static const _maxTransientRetries = 3;
  static const _maxTagEditBytes = 80 * 1024 * 1024;
  static const _editableAudioExtensions = {
    'mp3',
    'm4a',
    'aac',
    'opus',
    'ogg',
    'wav',
    'flac',
  };
  static const _editableVideoExtensions = {'mp4', 'm4v', 'mov', 'webm', 'mkv'};

  AppSection get section => _section;

  String get urlText => _urlText;

  String? get errorMessage => _errorMessage;

  MediaInfo? get mediaInfo => _mediaInfo;

  PlaylistInfo? get playlistInfo => _playlistInfo;

  Set<String> get selectedPlaylistUrls =>
      Set.unmodifiable(_selectedPlaylistUrls);

  ExtractionState get extractionState => _extractionState;

  MediaKindFilter get formatFilter => _formatFilter;

  OutputKind get outputKind => _outputKind;

  CookieStatus get cookieStatus => _cookieStatus;

  AppUpdateInfo? _availableUpdate;

  /// A newer app release on GitHub, when one exists for this platform.
  AppUpdateInfo? get availableUpdate => _availableUpdate;

  EngineUpdateState get engineUpdateState => _engineUpdateState;

  String? get engineVersion => _engineVersion;

  String? get engineUpdateMessage => _engineUpdateMessage;

  bool get sharedDownloadPromptReady =>
      _sharedDownloadPromptPending &&
      _extractionState == ExtractionState.loaded;

  bool get queuePaused => _queuePaused;

  DownloadTuning get tuning => _settings.tuning;

  bool get clipboardWatch => _settings.clipboardWatch;

  /// URL found in the clipboard that the user has not acted on yet.
  String? get clipboardSuggestion => _clipboardSuggestion;

  List<DownloadQueueItem> get queue => List.unmodifiable(_queue);

  List<DownloadQueueItem> get history => List.unmodifiable(_history);

  String get historyQuery => _historyQuery;

  String? get historyProviderFilter => _historyProviderFilter;

  MediaProviderInfo get currentProvider {
    final info = _mediaInfo;
    if (info != null) {
      return storedMediaProvider(
        providerId: info.providerId,
        providerName: info.providerName,
        url: info.url,
      );
    }

    final playlist = _playlistInfo;
    if (playlist != null) {
      return storedMediaProvider(
        providerId: playlist.providerId,
        providerName: playlist.providerName,
        url: playlist.url,
      );
    }

    return dynamicMediaProvider(url: _urlText);
  }

  List<MediaProviderInfo> get historyProviderOptions {
    final providers = <String, MediaProviderInfo>{};
    for (final item in _history) {
      final provider = storedMediaProvider(
        providerId: item.providerId,
        providerName: item.providerName,
        url: item.url,
      );
      providers[provider.id] = provider;
    }

    final values = providers.values.toList()
      ..sort((a, b) => a.displayName.compareTo(b.displayName));
    return values;
  }

  List<DownloadQueueItem> get filteredHistory {
    final query = _historyQuery.trim().toLowerCase();
    final providerFilter = _historyProviderFilter;
    if (query.isEmpty && providerFilter == null) {
      return history;
    }

    return _history.where((item) {
      final providerId =
          item.providerId ?? storedMediaProvider(url: item.url).id;
      final providerName = providerDisplayName(
        providerId: item.providerId,
        providerName: item.providerName,
      ).toLowerCase();
      final providerMatches =
          providerFilter == null || providerId == providerFilter;
      final queryMatches =
          query.isEmpty ||
          item.title.toLowerCase().contains(query) ||
          item.url.toLowerCase().contains(query) ||
          providerName.contains(query);

      return providerMatches && queryMatches;
    }).toList();
  }

  List<MediaFormat> get visibleFormats {
    final info = _mediaInfo;
    if (info == null) {
      return const [];
    }

    return info.formats.where((format) {
      return switch (_formatFilter) {
        MediaKindFilter.all => true,
        MediaKindFilter.audio => format.hasAudio && !format.hasVideo,
        MediaKindFilter.video => format.hasVideo,
      };
    }).toList();
  }

  Future<void> initialize() async {
    _settings = await settingsStore.load();
    _cookieStatus = await backend.getCookieStatus();
    await _restoreQueue();
    final sharedText = await sharedUrlService.getInitialSharedText();
    if (sharedText != null && sharedText.trim().isNotEmpty) {
      receiveSharedText(sharedText);
    } else {
      notifyListeners();
    }
    // Keeping yt-dlp current is required for working extraction; providers
    // regularly break older releases. The native side serializes the update
    // with downloads, so this can run alongside queue startup.
    if (updateEngineOnStartup) {
      unawaited(updateEngine());
    }
    if (!kFdroidBuild) {
      unawaited(_checkForAppUpdate());
    }
    await _pumpQueue();
    unawaited(checkClipboardForLink());
  }

  Future<void> setTuning(DownloadTuning tuning) async {
    _settings = _settings.copyWith(tuning: tuning);
    notifyListeners();
    await settingsStore.save(_settings);
  }

  Future<void> setClipboardWatch(bool enabled) async {
    _settings = _settings.copyWith(clipboardWatch: enabled);
    if (!enabled) {
      _clipboardSuggestion = null;
    }
    notifyListeners();
    await settingsStore.save(_settings);
  }

  /// Offers a download for a link sitting in the clipboard. Called when the
  /// app comes to the foreground; platforms only allow clipboard reads while
  /// the app has focus.
  Future<void> checkClipboardForLink() async {
    if (!_settings.clipboardWatch) {
      return;
    }

    String? text;
    try {
      text = await _clipboardReader();
    } catch (_) {
      return;
    }

    final url = text == null ? null : extractFirstUrl(text);
    if (url == null) {
      return;
    }

    final normalized = normalizeMediaUrl(url);
    if (!isValidUrl(normalized) ||
        normalized == _lastClipboardOffer ||
        normalized == _urlText) {
      return;
    }

    _lastClipboardOffer = normalized;
    _clipboardSuggestion = normalized;
    notifyListeners();
  }

  void acceptClipboardSuggestion() {
    final url = _clipboardSuggestion;
    if (url == null) {
      return;
    }

    _clipboardSuggestion = null;
    receiveSharedText(url);
  }

  void dismissClipboardSuggestion() {
    if (_clipboardSuggestion == null) {
      return;
    }

    _clipboardSuggestion = null;
    notifyListeners();
  }

  static Future<String?> _systemClipboardText() async {
    // hasStrings checks the clipboard description only, so the system
    // "app read the clipboard" notice appears just when text is present.
    if (!await Clipboard.hasStrings()) {
      return null;
    }

    final data = await Clipboard.getData(Clipboard.kTextPlain);
    return data?.text;
  }

  Future<void> _checkForAppUpdate() async {
    if (kIsWeb) {
      return;
    }

    try {
      final info = await PackageInfo.fromPlatform();
      final marker = switch (defaultTargetPlatform) {
        TargetPlatform.android => 'arm64-v8a',
        TargetPlatform.windows => 'windows-x64',
        TargetPlatform.linux => 'linux-x64',
        _ => '',
      };
      if (marker.isEmpty) {
        return;
      }

      _availableUpdate = await AppUpdateService().checkForUpdate(
        info.version,
        platformAssetMarker: marker,
      );
      if (_availableUpdate != null) {
        notifyListeners();
      }
    } catch (_) {
      // Best-effort check; unavailable in tests and offline runs.
    }
  }

  Future<void> updateEngine() async {
    if (_engineUpdateState == EngineUpdateState.checking) {
      return;
    }

    _engineUpdateState = EngineUpdateState.checking;
    _engineUpdateMessage = null;
    notifyListeners();

    try {
      final result = await backend.updateEngine();
      _engineVersion = result.version ?? _engineVersion;
      _engineUpdateState = result.updated
          ? EngineUpdateState.updated
          : EngineUpdateState.upToDate;
    } catch (error) {
      _engineUpdateState = EngineUpdateState.failed;
      _engineUpdateMessage = _friendlyError(error);
    }

    notifyListeners();
  }

  /// Builds a privacy-safe report suitable for pasting into a public issue.
  /// It intentionally excludes source URLs, direct media URLs, cookies,
  /// headers, tokens, file paths, and raw extractor output.
  Future<String> diagnosticReport() async {
    final package = await PackageInfo.fromPlatform();
    try {
      _engineVersion = await backend.getEngineVersion() ?? _engineVersion;
    } catch (_) {
      // Keep the last known value when an offline/backend check fails.
    }
    final failed = [
      ..._queue.where((item) => item.status == DownloadStatus.failed),
      ..._history.where((item) => item.status == DownloadStatus.failed),
    ].lastOrNull;
    final providerId = failed?.providerId ?? currentProvider.id;
    final rawProvider = failed?.providerName ?? currentProvider.displayName;
    final provider = providerId.startsWith('site:')
        ? 'Uncataloged provider'
        : rawProvider;
    final output = failed?.outputKind ?? _outputKind;
    final formatId = failed?.format.id;
    final failure = failed?.errorMessage ?? _errorMessage;
    return <String>[
      'DBase Downloader diagnostic report',
      'App: ${package.version} (build ${package.buildNumber})',
      'Platform: ${defaultTargetPlatform.name}',
      'yt-dlp: ${_engineVersion ?? 'unknown - check for engine updates first'}',
      'Provider: $provider',
      'Output: ${outputKindLabel(output)}',
      if (formatId != null && formatId.isNotEmpty) 'Format ID: $formatId',
      'Cookies configured: ${_cookieStatus.configured}',
      if (failure != null && failure.isNotEmpty)
        'Error: ${_diagnosticSanitize(failure, privateProvider: providerId.startsWith('site:') ? rawProvider : null)}',
      'Private URLs, cookies, tokens, headers, and file paths: not included',
    ].join('\n');
  }

  String _diagnosticSanitize(String value, {String? privateProvider}) {
    var safe = value
        .replaceAll(RegExp(r'https?://\S+', caseSensitive: false), '<url>')
        .replaceAll(RegExp(r'[A-Za-z]:\\\S+'), '<path>')
        .replaceAll(
          RegExp(
            r'(cookie|token|auth|session)[^\s&=]*=([^\s&]+)',
            caseSensitive: false,
          ),
          r'$1=<redacted>',
        );
    if (privateProvider != null && privateProvider.isNotEmpty) {
      safe = safe.replaceAll(privateProvider, 'Uncataloged provider');
    }
    return safe;
  }

  /// True when the Home screen holds anything a user may want to clear.
  bool get hasAnalysisContent =>
      _urlText.trim().isNotEmpty ||
      _mediaInfo != null ||
      _playlistInfo != null ||
      _errorMessage != null;

  /// Resets the Home screen to its initial state (URL, results, errors).
  void clearAnalysis() {
    if (!hasAnalysisContent && _extractionState == ExtractionState.idle) {
      return;
    }

    _urlText = '';
    _mediaInfo = null;
    _playlistInfo = null;
    _selectedPlaylistUrls.clear();
    _errorMessage = null;
    _extractionState = ExtractionState.idle;
    notifyListeners();
  }

  void setSection(AppSection section) {
    if (_section == section) {
      return;
    }

    _section = section;
    notifyListeners();
  }

  void setUrlText(String value) {
    final normalized = normalizeMediaUrl(value);
    if (_urlText == normalized) {
      return;
    }

    _urlText = normalized;
    if (_errorMessage != null && value.trim().isNotEmpty) {
      _errorMessage = null;
    }
    notifyListeners();
  }

  void setFormatFilter(MediaKindFilter filter) {
    if (_formatFilter == filter) {
      return;
    }

    _formatFilter = filter;
    notifyListeners();
  }

  void setOutputKind(OutputKind outputKind) {
    if (_outputKind == outputKind) {
      return;
    }

    _outputKind = outputKind;
    notifyListeners();
  }

  void receiveSharedText(String text) {
    final url = extractFirstUrl(text);
    if (url == null) {
      _errorMessage = 'Shared text does not contain a URL.';
      _section = AppSection.home;
      notifyListeners();
      return;
    }

    // A shared or clipboard link behaves like a typed one: it lands on
    // Home and analysis starts right away so the format options appear.
    _urlText = normalizeMediaUrl(url);
    _sharedDownloadPromptPending = true;
    _section = AppSection.home;
    _errorMessage = null;
    notifyListeners();
    if (isValidUrl(_urlText)) {
      unawaited(analyzeUrl());
    }
  }

  bool takeSharedDownloadPrompt() {
    if (!sharedDownloadPromptReady) {
      return false;
    }
    _sharedDownloadPromptPending = false;
    return true;
  }

  Future<void> startPresetDownload(OutputKind outputKind) async {
    final info = _mediaInfo;
    if (info == null) {
      return;
    }
    _outputKind = outputKind;
    await _enqueue(
      url: info.url,
      title: info.title,
      format: presetFormatFor(outputKind),
      outputKind: outputKind,
      provider: resolveMediaProvider(url: info.url, extractor: info.extractor),
    );
  }

  Future<void> analyzeUrl() async {
    final url = normalizeMediaUrl(_urlText);
    if (!isValidUrl(url)) {
      _errorMessage = 'Enter a valid URL.';
      _extractionState = ExtractionState.failed;
      notifyListeners();
      return;
    }

    _urlText = url;
    _extractionState = ExtractionState.loading;
    _errorMessage = null;
    _mediaInfo = null;
    _playlistInfo = null;
    _selectedPlaylistUrls.clear();
    notifyListeners();

    final request = MediaInfoRequest(
      url: url,
      useCookies: _cookieStatus.configured,
    );

    try {
      if (isLikelyPlaylistUrl(url)) {
        final playlist = await _withTransientRetry(
          () => backend.getPlaylistInfo(request),
        );
        if (playlist.entries.isEmpty) {
          // Not a real playlist; fall back to single-item analysis.
          _mediaInfo = _withResolvedProvider(
            await _withTransientRetry(() => backend.getInfo(request)),
          );
          _applyProviderDefaults(currentProvider);
        } else {
          _playlistInfo = _withResolvedPlaylistProvider(playlist);
          _applyProviderDefaults(currentProvider);
          _selectedPlaylistUrls.addAll(
            playlist.entries.map((entry) => entry.url),
          );
        }
      } else {
        try {
          _mediaInfo = _withResolvedProvider(
            await _withTransientRetry(() => backend.getInfo(request)),
          );
          _applyProviderDefaults(currentProvider);
        } catch (error) {
          // Pure playlist URLs (albums, channels, profiles) are not covered
          // by the URL heuristic and fail single-item extraction on any
          // provider; retry as a playlist before reporting the error.
          final playlist = await _playlistFallback(request);
          if (playlist == null || playlist.entries.isEmpty) {
            rethrow;
          }
          _playlistInfo = _withResolvedPlaylistProvider(playlist);
          _applyProviderDefaults(currentProvider);
          _selectedPlaylistUrls.addAll(
            playlist.entries.map((entry) => entry.url),
          );
        }
      }
      _extractionState = ExtractionState.loaded;
    } catch (error) {
      _extractionState = ExtractionState.failed;
      _errorMessage = _friendlyError(error, provider: currentProvider);
      unawaited(_refreshCookieStatus());
    }

    notifyListeners();
  }

  Future<PlaylistInfo?> _playlistFallback(MediaInfoRequest request) async {
    try {
      return await backend.getPlaylistInfo(request);
    } catch (_) {
      // The single-item error is the more useful one to surface.
      return null;
    }
  }

  /// Re-runs [action] up to [_maxTransientRetries] extra times when it fails
  /// with a transient extractor error; any other failure is rethrown as-is.
  Future<T> _withTransientRetry<T>(Future<T> Function() action) async {
    var attempt = 0;
    while (true) {
      try {
        return await action();
      } catch (error) {
        if (!isTransientExtractionError(error) ||
            attempt >= _maxTransientRetries) {
          rethrow;
        }
        attempt++;
        await Future<void>.delayed(transientRetryDelay);
      }
    }
  }

  Future<void> _refreshCookieStatus() async {
    try {
      _cookieStatus = await backend.getCookieStatus();
      notifyListeners();
    } catch (_) {
      // Keep the last known status when the backend cannot report one.
    }
  }

  void togglePlaylistEntry(PlaylistEntry entry) {
    if (!_selectedPlaylistUrls.remove(entry.url)) {
      _selectedPlaylistUrls.add(entry.url);
    }
    notifyListeners();
  }

  void setAllPlaylistEntries(bool selected) {
    _selectedPlaylistUrls.clear();
    if (selected) {
      _selectedPlaylistUrls.addAll(
        _playlistInfo?.entries.map((entry) => entry.url) ?? const [],
      );
    }
    notifyListeners();
  }

  Future<void> enqueueSelectedPlaylistEntries() async {
    final playlist = _playlistInfo;
    if (playlist == null) {
      return;
    }

    final format = presetFormatFor(_outputKind);
    for (final entry in playlist.entries) {
      if (!_selectedPlaylistUrls.contains(entry.url)) {
        continue;
      }

      await _enqueue(
        url: entry.url,
        title: entry.title,
        format: format,
        outputKind: _outputKind,
        provider: storedMediaProvider(
          providerId: playlist.providerId,
          providerName: playlist.providerName,
          url: playlist.url,
        ),
      );
    }
  }

  Future<void> startDownload(MediaFormat format) async {
    final info = _mediaInfo;
    if (info == null) {
      return;
    }

    await _enqueue(
      url: info.url,
      title: info.title,
      format: format,
      outputKind: _outputKind,
      provider: resolveMediaProvider(url: _urlText, extractor: info.extractor),
    );
  }

  Future<void> retryDownload(DownloadQueueItem source) async {
    // A retried history entry moves back to the queue instead of piling up
    // duplicate rows in history.
    _history.removeWhere((item) => item.id == source.id);
    await _enqueue(
      url: source.url,
      title: source.title,
      format: source.format,
      outputKind: source.outputKind,
      provider: storedMediaProvider(
        providerId: source.providerId,
        providerName: source.providerName,
        url: source.url,
      ),
    );
  }

  /// Re-enqueues every failed or canceled item in the current history view
  /// (search and provider filters apply). Duplicate entries for the same
  /// URL and output are collapsed into a single retry.
  Future<void> retryAllHistory() async {
    final retryable = filteredHistory
        .where(
          (item) =>
              item.status == DownloadStatus.failed ||
              item.status == DownloadStatus.canceled,
        )
        .toList();
    final seen = <String>{};
    for (final item in retryable) {
      if (seen.add('${item.url}|${item.outputKind.name}')) {
        await retryDownload(item);
      } else {
        _history.removeWhere((entry) => entry.id == item.id);
      }
    }
    notifyListeners();
    await _persistQueue();
  }

  /// Puts a failed queue item back in the waiting line.
  Future<void> retryQueueItem(String id) async {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1 || _queue[index].status != DownloadStatus.failed) {
      return;
    }

    _queue[index] = _queue[index].resetForRetry(paused: _queuePaused);
    notifyListeners();
    await _persistQueue();
    await _pumpQueue();
  }

  /// Whether the item was chosen with [startQueueItemNow] and still waits for
  /// its turn.
  bool isUpNext(String id) {
    return _priorityIds.contains(id) &&
        _queue.any((item) => item.id == id && _isWaiting(item));
  }

  /// Downloads a waiting item ahead of the others, even while the queue is
  /// paused. When another download is active, the item goes right after it.
  Future<void> startQueueItemNow(String id) async {
    if (_priorityIds.contains(id) ||
        !_queue.any((item) => item.id == id && _isWaiting(item))) {
      return;
    }

    _priorityIds.add(id);
    notifyListeners();
    await _pumpQueue();
  }

  Future<void> pauseQueue() async {
    if (_queuePaused) {
      return;
    }

    _queuePaused = true;
    _priorityIds.clear();
    _setWaitingStatuses(DownloadStatus.pending, DownloadStatus.paused);
    notifyListeners();
    await _persistQueue();
  }

  Future<void> resumeQueue() async {
    if (!_queuePaused) {
      return;
    }

    _queuePaused = false;
    _setWaitingStatuses(DownloadStatus.paused, DownloadStatus.pending);
    notifyListeners();
    await _persistQueue();
    await _pumpQueue();
  }

  /// Removes every queued item without adding hundreds of canceled entries to
  /// History. When a download is active, [cancelRunning] must be explicitly
  /// enabled so the backend can stop and clean up its current process first.
  Future<void> clearQueue({bool cancelRunning = false}) async {
    final running = _queue
        .where((item) => item.status == DownloadStatus.running)
        .toList();
    if (running.isNotEmpty && !cancelRunning) {
      return;
    }

    _bulkClearingIds.addAll(running.map((item) => item.id));
    for (final item in running) {
      try {
        await backend.cancelDownload(item.id);
      } catch (_) {
        _bulkClearingIds.remove(item.id);
        rethrow;
      }
    }

    _queue.clear();
    _priorityIds.clear();
    _queuePaused = false;
    notifyListeners();
    await _persistQueue();
  }

  Future<void> cancelDownload(String id) async {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return;
    }

    if (_queue[index].status == DownloadStatus.running) {
      // The backend confirms with a canceled event that finishes the item.
      await backend.cancelDownload(id);
      return;
    }

    if (_queue[index].status == DownloadStatus.failed) {
      // Dismissing a failed item files it under history with its error.
      _finishQueueItem(id, (current) => current);
      return;
    }

    _finishQueueItem(
      id,
      (current) => current.copyWith(status: DownloadStatus.canceled),
    );
  }

  /// Imports raw `cookies.txt` content. Returns null on success or a
  /// user-facing error message on failure.
  Future<String?> importCookies(String content) async {
    if (!isValidCookiesFile(content)) {
      return 'Not a valid cookies.txt file (Netscape format expected).';
    }

    try {
      await backend.importCookies(content);
    } catch (error) {
      return _friendlyError(error);
    }

    _cookieStatus = await backend.getCookieStatus();
    notifyListeners();
    return null;
  }

  Future<void> clearCookies() async {
    await backend.clearCookies();
    _cookieStatus = await backend.getCookieStatus();
    notifyListeners();
  }

  void setHistoryQuery(String query) {
    if (_historyQuery == query) {
      return;
    }

    _historyQuery = query;
    notifyListeners();
  }

  void setHistoryProviderFilter(String? providerId) {
    if (_historyProviderFilter == providerId) {
      return;
    }

    _historyProviderFilter = providerId;
    notifyListeners();
  }

  void deleteHistoryItem(String id) {
    _history.removeWhere((item) => item.id == id);
    notifyListeners();
    unawaited(_persistQueue());
  }

  /// Permanently deletes the saved file and its history entry. The entry stays
  /// when the file could not be deleted; [message] is always user-facing.
  Future<({bool removed, String message})> deleteOutput(
    DownloadQueueItem item,
  ) async {
    final location = item.outputLocation;
    if (location == null) {
      return (removed: false, message: 'This item has no saved file.');
    }

    final bool deleted;
    try {
      deleted = await backend.deleteOutput(location);
    } on PlatformException catch (error) {
      return (
        removed: false,
        message: error.message ?? 'Could not delete this file.',
      );
    } catch (error) {
      return (removed: false, message: _friendlyError(error));
    }

    deleteHistoryItem(item.id);
    return (
      removed: true,
      message: deleted
          ? 'File deleted.'
          : 'The file was already gone. Removed it from history.',
    );
  }

  void clearHistory() {
    _history.clear();
    notifyListeners();
    unawaited(_persistQueue());
  }

  var _disposed = false;

  @override
  void dispose() {
    _disposed = true;
    _backendSubscription.cancel();
    _sharedUrlSubscription.cancel();
    backend.dispose();
    sharedUrlService.dispose();
    super.dispose();
  }

  /// Fire-and-forget flows (auto-analyze of shared links, engine updates)
  /// may finish after the controller is gone; notifying then would throw.
  @override
  void notifyListeners() {
    if (!_disposed) {
      super.notifyListeners();
    }
  }

  Future<void> _enqueue({
    required String url,
    required String title,
    required MediaFormat format,
    required OutputKind outputKind,
    MediaProviderInfo? provider,
  }) async {
    // The same URL and output must not wait in the queue twice - retrying
    // duplicated history entries used to download the same file two times.
    final alreadyQueued = _queue.any(
      (item) => item.url == url && item.outputKind == outputKind,
    );
    if (alreadyQueued) {
      _section = AppSection.queue;
      notifyListeners();
      return;
    }

    // A timestamp alone can collide when two items are enqueued within the
    // same clock tick, so a session-local sequence keeps ids unique.
    final resolvedProvider = provider ?? dynamicMediaProvider(url: url);
    final item = DownloadQueueItem(
      id: '${DateTime.now().microsecondsSinceEpoch}-${_idSequence++}',
      url: url,
      title: title,
      format: format,
      outputKind: outputKind,
      status: _queuePaused ? DownloadStatus.paused : DownloadStatus.pending,
      providerId: resolvedProvider.id,
      providerName: resolvedProvider.displayName,
    );

    _queue.add(item);
    _section = AppSection.queue;
    notifyListeners();
    await _persistQueue();
    await _pumpQueue();
  }

  Future<void> _pumpQueue() async {
    if (_queue.any((item) => item.status == DownloadStatus.running)) {
      return;
    }

    final index = _nextQueueIndex();
    if (index == -1) {
      return;
    }

    final item = _queue[index].copyWith(status: DownloadStatus.running);
    _queue[index] = item;
    notifyListeners();
    await _persistQueue();

    try {
      await backend.startDownload(
        DownloadRequest(
          id: item.id,
          url: item.url,
          formatId: effectiveFormatSelector(item.format, item.outputKind),
          outputKind: item.outputKind,
          title: item.title,
          tuning: _settings.tuning,
        ),
      );
    } catch (error) {
      final provider = storedMediaProvider(
        providerId: item.providerId,
        providerName: item.providerName,
        url: item.url,
      );
      _failQueueItem(item.id, _friendlyError(error, provider: provider));
    }
  }

  /// Index of the item to start next: chosen items first, then the regular
  /// order unless the queue is paused. Returns -1 when nothing may start.
  int _nextQueueIndex() {
    for (final id in _priorityIds) {
      final index = _queue.indexWhere(
        (item) => item.id == id && _isWaiting(item),
      );
      if (index != -1) {
        return index;
      }
    }

    return _queuePaused
        ? -1
        : _queue.indexWhere((item) => item.status == DownloadStatus.pending);
  }

  bool _isWaiting(DownloadQueueItem item) {
    return item.status == DownloadStatus.pending ||
        item.status == DownloadStatus.paused;
  }

  Future<void> _restoreQueue() async {
    final snapshot = await queueStore.load();
    if (snapshot == null) {
      return;
    }

    _queuePaused = snapshot.paused;
    _queue
      ..clear()
      ..addAll(snapshot.items.where(_isWaitingOrRunning).map(_restoredItem));
    _history
      ..clear()
      ..addAll(_dedupedHistory(snapshot.history).take(_historyLimit));
  }

  /// Keeps only the newest failed/canceled history entry per URL and output
  /// kind; repeated failures used to pile up as duplicates. Completed
  /// entries are never dropped - each one points at a real saved file.
  List<DownloadQueueItem> _dedupedHistory(List<DownloadQueueItem> items) {
    final seen = <String>{};
    return items.where((item) {
      if (item.status != DownloadStatus.failed &&
          item.status != DownloadStatus.canceled) {
        return true;
      }
      return seen.add(
        '${item.url}|${item.outputKind.name}|${item.status.name}',
      );
    }).toList();
  }

  bool _isWaitingOrRunning(DownloadQueueItem item) {
    return item.status == DownloadStatus.pending ||
        item.status == DownloadStatus.paused ||
        item.status == DownloadStatus.running ||
        item.status == DownloadStatus.failed;
  }

  DownloadQueueItem _restoredItem(DownloadQueueItem item) {
    // Failed items keep waiting in the queue for a retry across restarts.
    if (item.status == DownloadStatus.failed) {
      return item;
    }

    // Native downloads do not survive an app restart, so a persisted running
    // item is re-queued instead of restored as running.
    return item.copyWith(
      status: _queuePaused ? DownloadStatus.paused : DownloadStatus.pending,
    );
  }

  void _setWaitingStatuses(DownloadStatus from, DownloadStatus to) {
    for (var i = 0; i < _queue.length; i++) {
      if (_queue[i].status == from) {
        _queue[i] = _queue[i].copyWith(status: to);
      }
    }
  }

  Future<void> _persistQueue() async {
    try {
      await queueStore.save(
        QueueSnapshot(
          items: List.of(_queue),
          paused: _queuePaused,
          history: _history.take(_historyLimit).toList(),
        ),
      );
    } catch (_) {
      // Persistence failures must not break active downloads.
    }
  }

  void _handleBackendEvent(BackendEvent event) {
    switch (event) {
      case DownloadProgressEvent(:final progress):
        _replaceQueueItem(
          progress.id,
          (current) => current.copyWith(
            status: DownloadStatus.running,
            progress: progress,
          ),
        );
      case DownloadCompletedEvent(
        :final id,
        :final outputLocation,
        :final outputDisplayName,
      ):
        _finishQueueItem(
          id,
          (current) => current.copyWith(
            status: DownloadStatus.completed,
            outputLocation: outputLocation,
            outputDisplayName: outputDisplayName,
          ),
        );
      case DownloadFailedEvent(:final id, :final message):
        if (_scheduleTransientRetry(id, message)) {
          return;
        }
        final provider = _queueProviderFor(id);
        _failQueueItem(id, _friendlyError(message, provider: provider));
        unawaited(_refreshCookieStatus());
      case DownloadCanceledEvent(:final id):
        if (_bulkClearingIds.remove(id)) {
          return;
        }
        _finishQueueItem(
          id,
          (current) => current.copyWith(status: DownloadStatus.canceled),
        );
      case BackendMessageEvent(:final message):
        _errorMessage = message;
        notifyListeners();
      case TrimProgressEvent(:final id, :final fraction):
        if (id == _activeTrimId) {
          trimProgress.value = fraction;
        }
    }
  }

  /// Re-queues a download that failed with a transient extractor error, up
  /// to [_maxTransientRetries] times per item. Returns false when the error
  /// is not transient or the retry budget is spent, so the failure is
  /// surfaced normally.
  bool _scheduleTransientRetry(String id, String message) {
    if (!isTransientExtractionError(message)) {
      return false;
    }

    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return false;
    }

    final item = _queue[index];
    if (item.autoRetryCount >= _maxTransientRetries) {
      return false;
    }

    _queue[index] = item.copyWith(
      status: _queuePaused ? DownloadStatus.paused : DownloadStatus.pending,
      autoRetryCount: item.autoRetryCount + 1,
    );
    notifyListeners();
    unawaited(_persistQueue());
    unawaited(
      Future<void>.delayed(transientRetryDelay).then((_) => _pumpQueue()),
    );
    return true;
  }

  void _replaceQueueItem(
    String id,
    DownloadQueueItem Function(DownloadQueueItem current) update,
  ) {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return;
    }

    _queue[index] = update(_queue[index]);
    notifyListeners();
  }

  void _finishQueueItem(
    String id,
    DownloadQueueItem Function(DownloadQueueItem current) update,
  ) {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return;
    }

    _priorityIds.remove(id);
    final finished = update(_queue.removeAt(index))
        .copyWith(finishedAt: DateTime.now());
    // Repeated failures/cancellations of the same request replace the older
    // history entry instead of piling up duplicates.
    if (finished.status == DownloadStatus.failed ||
        finished.status == DownloadStatus.canceled) {
      _history.removeWhere(
        (entry) =>
            entry.status == finished.status &&
            entry.url == finished.url &&
            entry.outputKind == finished.outputKind,
      );
    }
    _history.insert(0, finished);
    if (_history.length > _historyLimit) {
      _history.removeRange(_historyLimit, _history.length);
    }
    notifyListeners();
    unawaited(_persistQueue());
    _schedulePump();
  }

  /// Marks a queue item as failed but keeps it in the queue awaiting a
  /// manual retry; the next waiting item still gets its turn.
  void _failQueueItem(String id, String message) {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return;
    }

    _priorityIds.remove(id);
    _queue[index] = _queue[index].copyWith(
      status: DownloadStatus.failed,
      errorMessage: message,
    );
    notifyListeners();
    unawaited(_persistQueue());
    _schedulePump();
  }

  /// Starts the next waiting item, honoring the configured pause between
  /// queue items.
  void _schedulePump() {
    final gap = _settings.tuning.queueGapSeconds;
    if (gap <= 0) {
      unawaited(_pumpQueue());
      return;
    }

    unawaited(
      Future<void>.delayed(Duration(seconds: gap)).then((_) => _pumpQueue()),
    );
  }

  /// Renames a finished output. [newBaseName] excludes the extension, which
  /// is preserved. Returns a user-facing error message, or null on success.
  Future<String?> renameOutput(
    DownloadQueueItem item,
    String newBaseName,
  ) async {
    final location = item.outputLocation;
    if (location == null) {
      return 'This item has no saved file.';
    }

    final sanitized = sanitizeFileBaseName(newBaseName);
    if (sanitized.isEmpty) {
      return 'Enter a file name.';
    }

    final extension = outputFileExtension(item);
    final displayName = extension == null ? sanitized : '$sanitized.$extension';

    try {
      final renamed = await backend.renameOutput(location, displayName);
      _updateStoredItem(
        item.id,
        (current) => current.copyWith(
          outputLocation: renamed.location,
          outputDisplayName: renamed.displayName,
        ),
      );
      return null;
    } catch (error) {
      return _friendlyError(error);
    }
  }

  /// Whether the finished output is an MP3 whose tags this app can edit.
  bool canEditTags(DownloadQueueItem item) {
    if (item.status != DownloadStatus.completed ||
        item.outputLocation == null) {
      return false;
    }

    final name = (item.outputDisplayName ?? item.outputLocation!).toLowerCase();
    return name.endsWith('.mp3') || item.outputKind == OutputKind.mp3;
  }

  /// Current tags of a finished MP3, or null when they cannot be read.
  Future<AudioTags?> readOutputTags(DownloadQueueItem item) async {
    final location = item.outputLocation;
    if (location == null) {
      return null;
    }

    try {
      final bytes = await backend.readOutputBytes(
        location,
        maxBytes: _maxTagEditBytes,
      );
      return looksLikeMp3(bytes) ? readId3Tags(bytes) : null;
    } catch (_) {
      return null;
    }
  }

  /// Writes [tags] into a finished MP3. Returns a user-facing error message,
  /// or null on success.
  Future<String?> writeOutputTags(
    DownloadQueueItem item,
    AudioTags tags,
  ) async {
    final location = item.outputLocation;
    if (location == null) {
      return 'This item has no saved file.';
    }

    try {
      final bytes = await backend.readOutputBytes(
        location,
        maxBytes: _maxTagEditBytes,
      );
      if (!looksLikeMp3(bytes)) {
        return 'Tag editing is only supported for MP3 files.';
      }

      await backend.writeOutputBytes(location, applyId3Tags(bytes, tags));
      return null;
    } catch (error) {
      return _friendlyError(error);
    }
  }

  bool canTrimOutput(DownloadQueueItem item) {
    if (item.status != DownloadStatus.completed ||
        item.outputLocation == null) {
      return false;
    }

    if (item.outputKind == OutputKind.mp3 ||
        item.outputKind == OutputKind.m4a ||
        item.outputKind == OutputKind.mp4) {
      return true;
    }

    final extension = outputFileExtension(item)?.toLowerCase();
    return extension != null &&
        (_editableAudioExtensions.contains(extension) ||
            _editableVideoExtensions.contains(extension));
  }

  bool canSetAsRingtone(DownloadQueueItem item) {
    if (defaultTargetPlatform != TargetPlatform.android ||
        item.status != DownloadStatus.completed ||
        item.outputLocation == null) {
      return false;
    }

    final extension = outputFileExtension(item)?.toLowerCase();
    return item.outputKind == OutputKind.mp3 || extension == 'mp3';
  }

  Future<EditableOutput> prepareOutputForEditing(DownloadQueueItem item) async {
    final location = item.outputLocation;
    if (location == null) {
      throw StateError('This item has no saved file.');
    }

    return backend.prepareOutputForEditing(location);
  }

  Future<void> releaseEditableOutput(EditableOutput output) {
    return backend.releaseEditableOutput(output);
  }

  Future<Uint8List?> loadOutputWaveform(EditableOutput output) async {
    try {
      return await backend.loadOutputWaveform(output.previewLocation);
    } catch (_) {
      return null;
    }
  }

  Future<String?> saveTrimmedOutput({
    required DownloadQueueItem source,
    required EditableOutput editable,
    required Duration start,
    required Duration end,
    required String outputBaseName,
  }) async {
    if (start < Duration.zero || end <= start) {
      return 'Choose a valid start and end time.';
    }
    if (editable.duration > Duration.zero && end > editable.duration) {
      return 'The selected end time is outside the file.';
    }

    final sanitized = sanitizeFileBaseName(outputBaseName);
    if (sanitized.isEmpty) {
      return 'Enter a file name.';
    }

    final trimId = '${DateTime.now().microsecondsSinceEpoch}-${_idSequence++}';
    _activeTrimId = trimId;
    trimProgress.value = null;
    try {
      final trimmed = await backend.trimOutput(
        TrimOutputRequest(
          id: trimId,
          location: editable.previewLocation,
          start: start,
          end: end,
          outputBaseName: sanitized,
          outputKind: _trimOutputKindFor(source, editable),
        ),
      );
      final item = DownloadQueueItem(
        id: '${DateTime.now().microsecondsSinceEpoch}-${_idSequence++}',
        url: source.url,
        title: sanitized,
        format: MediaFormat(
          id: 'trimmed',
          extension: _extensionFromDisplayName(trimmed.displayName),
          kind: trimmed.hasVideo
              ? trimmed.hasAudio
                    ? MediaKind.muxed
                    : MediaKind.video
              : MediaKind.audio,
          qualityLabel: 'Trimmed clip',
        ),
        outputKind: trimmed.outputKind,
        status: DownloadStatus.completed,
        providerId: source.providerId,
        providerName: source.providerName,
        outputLocation: trimmed.location,
        outputDisplayName: trimmed.displayName,
        finishedAt: DateTime.now(),
      );

      _history.insert(0, item);
      if (_history.length > _historyLimit) {
        _history.removeRange(_historyLimit, _history.length);
      }
      notifyListeners();
      await _persistQueue();
      return null;
    } catch (error) {
      return _friendlyError(error);
    } finally {
      _activeTrimId = null;
      trimProgress.value = null;
    }
  }

  Future<String?> setAsRingtone(DownloadQueueItem item) async {
    final location = item.outputLocation;
    if (location == null) {
      return 'This item has no saved file.';
    }
    if (!canSetAsRingtone(item)) {
      return 'Only MP3 files can be set as ringtones.';
    }

    try {
      await backend.setAsRingtone(location);
      return null;
    } catch (error) {
      return _friendlyError(error);
    }
  }

  /// Applies [update] to a queue or history entry with the given id.
  void _updateStoredItem(
    String id,
    DownloadQueueItem Function(DownloadQueueItem current) update,
  ) {
    final queueIndex = _queue.indexWhere((item) => item.id == id);
    if (queueIndex != -1) {
      _queue[queueIndex] = update(_queue[queueIndex]);
    }

    final historyIndex = _history.indexWhere((item) => item.id == id);
    if (historyIndex != -1) {
      _history[historyIndex] = update(_history[historyIndex]);
    }

    if (queueIndex != -1 || historyIndex != -1) {
      notifyListeners();
      unawaited(_persistQueue());
    }
  }

  MediaProviderInfo? _queueProviderFor(String id) {
    final index = _queue.indexWhere((item) => item.id == id);
    if (index == -1) {
      return null;
    }

    final item = _queue[index];
    return storedMediaProvider(
      providerId: item.providerId,
      providerName: item.providerName,
      url: item.url,
    );
  }

  String _friendlyError(Object error, {MediaProviderInfo? provider}) {
    if (error is FormatException) {
      return error.message;
    }

    final message = error.toString().replaceFirst('Exception: ', '').trim();
    final lower = message.toLowerCase();
    final providerName = provider?.displayName ?? 'this site';

    // Reaching here means the automatic retries were already exhausted.
    if (isTransientExtractionError(message)) {
      return '$providerName briefly served an incomplete page (anti-bot '
          'check); this happens at random and is not a problem with your '
          'device or network. The app already retried a few times - wait a '
          'moment and retry once more.';
    }

    if (lower.contains('unsupported url') ||
        lower.contains('no suitable extractor') ||
        lower.contains('no video formats found')) {
      return 'This URL is not supported by the current yt-dlp engine. Update yt-dlp in Settings, then try a public media URL from $providerName again.';
    }

    if (lower.contains('login required') ||
        lower.contains('sign in') ||
        lower.contains('cookies') ||
        lower.contains('private video') ||
        lower.contains('not a bot') ||
        lower.contains('confirm your age')) {
      final cookieHint = provider?.cookiesOftenNeeded == true
          ? '$providerName often requires account cookies for restricted media.'
          : 'This media appears to require account access.';
      return '$cookieHint Import a fresh cookies.txt file in Settings and try again.';
    }

    // YouTube phrases DNS-enforced Restricted Mode as "Video unavailable.
    // This video is restricted. Please check the Google Workspace
    // administrator and/or the network administrator restrictions." —
    // check before the generic "unavailable" branch below.
    if (lower.contains('workspace administrator') ||
        lower.contains('network administrator')) {
      return 'A DNS filter or parental-control app on this device or '
          'network (AdGuard, family shield, work profile...) is forcing '
          '$providerName into Restricted Mode. Pause the filter or exclude '
          'this app from it, then try again.';
    }

    if (lower.contains('private') ||
        lower.contains('unavailable') ||
        lower.contains('not available')) {
      return '$providerName says this media is private, removed, or unavailable.';
    }

    if (lower.contains('geo') ||
        lower.contains('country') ||
        lower.contains('region')) {
      return '$providerName is blocking this media in the current region.';
    }

    if (lower.contains('rate limit') ||
        lower.contains('too many requests') ||
        lower.contains('temporarily blocked')) {
      return '$providerName is rate-limiting requests. Wait a bit, update yt-dlp if needed, then try again.';
    }

    if (lower.contains('drm') || lower.contains('protected')) {
      return '$providerName appears to use DRM or protected media. DBase does not bypass DRM.';
    }

    return message.isEmpty ? 'The media request failed.' : message;
  }

  MediaInfo _withResolvedProvider(MediaInfo info) {
    final provider = dynamicMediaProvider(
      url: _urlText,
      extractor: info.extractor,
    );
    return info.copyWith(
      providerId: info.providerId ?? provider.id,
      providerName: info.providerName ?? provider.displayName,
    );
  }

  PlaylistInfo _withResolvedPlaylistProvider(PlaylistInfo playlist) {
    final provider = dynamicMediaProvider(url: playlist.url);
    return playlist.copyWith(
      providerId: playlist.providerId ?? provider.id,
      providerName: playlist.providerName ?? provider.displayName,
    );
  }

  void _applyProviderDefaults(MediaProviderInfo provider) {
    if (!provider.audioFirst) {
      return;
    }

    if (_outputKind == OutputKind.mp4) {
      _outputKind = OutputKind.mp3;
    }
    if (_formatFilter == MediaKindFilter.video) {
      _formatFilter = MediaKindFilter.audio;
    }
  }

  OutputKind _trimOutputKindFor(
    DownloadQueueItem source,
    EditableOutput editable,
  ) {
    if (editable.hasVideo) {
      return OutputKind.mp4;
    }

    final extension = outputFileExtension(source)?.toLowerCase();
    return switch (extension) {
      'mp3' => OutputKind.mp3,
      'm4a' => OutputKind.m4a,
      _ =>
        source.outputKind == OutputKind.mp4
            ? OutputKind.mp3
            : source.outputKind,
    };
  }
}

/// Builds the yt-dlp format selector for a queue item. Sites like Facebook,
/// Instagram, and YouTube serve DASH video-only streams; requesting such a
/// format alone produces a silent video, so best audio is merged in. A
/// video-only pick with an audio output falls back to the best audio stream.
String effectiveFormatSelector(MediaFormat format, OutputKind outputKind) {
  final videoOnly = format.hasVideo && !format.hasAudio;
  if (!videoOnly) {
    return format.id;
  }

  return switch (outputKind) {
    OutputKind.mp3 || OutputKind.m4a => 'bestaudio/best',
    OutputKind.mp4 ||
    OutputKind.original => '${format.id}+bestaudio/${format.id}',
  };
}

/// True for yt-dlp failures where the provider randomly served an incomplete
/// page and an immediate re-run usually succeeds. Seen on TikTok, which
/// intermittently returns its web page without the embedded JSON payload
/// ("universal data for rehydration") regardless of network or DNS setup.
bool isTransientExtractionError(Object error) {
  final lower = error.toString().toLowerCase();
  return lower.contains('unable to extract universal data for rehydration') ||
      lower.contains('unable to extract webpage video data') ||
      lower.contains('unexpected response from webpage request');
}

bool isValidUrl(String value) {
  final uri = Uri.tryParse(value);
  return uri != null &&
      (uri.scheme == 'http' || uri.scheme == 'https') &&
      uri.host.isNotEmpty;
}

/// Strips characters that are illegal in file names on Android and Windows.
String sanitizeFileBaseName(String value) {
  return value
      .replaceAll(RegExp(r'[\\/:*?"<>|]+'), '_')
      .replaceAll(RegExp(r'\s+'), ' ')
      .trim()
      .replaceAll(RegExp(r'[. ]+$'), '')
      .split('')
      .take(180)
      .join();
}

/// File extension of a finished output, from its display name or location.
String? outputFileExtension(DownloadQueueItem item) {
  final source = item.outputDisplayName ?? item.outputLocation;
  if (source == null) {
    return null;
  }

  final name = source.split(RegExp(r'[\\/]+')).last;
  final dot = name.lastIndexOf('.');
  if (dot <= 0 || dot == name.length - 1) {
    return null;
  }

  final extension = name.substring(dot + 1);
  return RegExp(r'^[A-Za-z0-9]{1,5}$').hasMatch(extension) ? extension : null;
}

String _extensionFromDisplayName(String displayName) {
  final dot = displayName.lastIndexOf('.');
  if (dot <= 0 || dot == displayName.length - 1) {
    return 'media';
  }

  final extension = displayName.substring(dot + 1).toLowerCase();
  return RegExp(r'^[a-z0-9]{1,5}$').hasMatch(extension) ? extension : 'media';
}

/// User-facing name for a finished output; raw content:// URIs mean nothing
/// to people, so they get a generic label.
String friendlyOutputName(DownloadQueueItem item) {
  final display = item.outputDisplayName;
  if (display != null && display.isNotEmpty) {
    return display;
  }

  final location = item.outputLocation ?? '';
  if (location.startsWith('content://')) {
    return 'Saved to media library';
  }

  final segments = location
      .split(RegExp(r'[\\/]+'))
      .where((segment) => segment.isNotEmpty);
  return segments.isEmpty ? location : segments.last;
}

String? extractFirstUrl(String text) {
  final match = RegExp(r'https?://[^\s]+').firstMatch(text);
  if (match == null) {
    return null;
  }

  return match.group(0)?.replaceAll(RegExp(r'[),.;]+$'), '');
}

bool isLikelyPlaylistUrl(String url) {
  final uri = Uri.tryParse(url);
  if (uri == null) {
    return false;
  }

  final host = uri.host.toLowerCase();
  final path = uri.path.toLowerCase();
  final isJioSaavnCollection =
      (host == 'jiosaavn.com' ||
          host.endsWith('.jiosaavn.com') ||
          host == 'saavn.com' ||
          host.endsWith('.saavn.com')) &&
      (path.contains('/album/') ||
          path.contains('/artist/') ||
          path.contains('/featured/') ||
          path.contains('/playlist/') ||
          RegExp(r'^/shows/[^/]+/\d+/').hasMatch(path));

  return uri.queryParameters.containsKey('list') ||
      uri.path.contains('/playlist') ||
      uri.path.contains('/sets/') ||
      isJioSaavnCollection;
}

/// Accepts Netscape-format cookie files: comment/blank lines plus at least
/// one cookie line with seven tab-separated fields.
bool isValidCookiesFile(String content) {
  if (content.length > 1024 * 1024) {
    return false;
  }

  return content.split('\n').any((line) {
    final trimmed = line.trim();
    if (trimmed.isEmpty || trimmed.startsWith('#')) {
      return false;
    }

    return line.split('\t').length == 7;
  });
}
