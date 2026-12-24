import 'package:dbase_downloader/src/app.dart';
import 'package:dbase_downloader/src/models/download_models.dart';
import 'package:dbase_downloader/src/services/fake_media_backend.dart';
import 'package:dbase_downloader/src/services/queue_store.dart';
import 'package:dbase_downloader/src/services/app_controller.dart';
import 'package:dbase_downloader/src/services/shared_url_service.dart';
import 'package:dbase_downloader/src/ui/history_page.dart';
import 'package:dbase_downloader/src/ui/queue_page.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  testWidgets('shows downloader app shell', (tester) async {
    await tester.pumpWidget(
      DBaseDownloaderApp(
        backend: FakeMediaBackend(),
        sharedUrlService: const FakeSharedUrlService(),
      ),
    );
    await tester.pump();

    expect(find.text('DBase Downloader'), findsOneWidget);
    expect(find.text('New Download'), findsOneWidget);
    expect(find.text('Media URL'), findsOneWidget);
    expect(find.text('Analyze'), findsOneWidget);
    expect(find.text('Queue'), findsOneWidget);
    expect(find.text('History'), findsOneWidget);
    expect(find.text('Settings'), findsOneWidget);
  });

  testWidgets(
    'dismisses the splash when the startup engine update is skipped',
    (tester) async {
      // F-Droid builds never call updateEngine() on startup, so the engine
      // state stays idle; the splash must not wait for it (regression: the
      // app used to sit on the splash screen forever).
      await tester.pumpWidget(
        MaterialApp(
          home: DBaseDownloaderHome(
            backend: FakeMediaBackend(),
            sharedUrlService: const FakeSharedUrlService(),
            updateEngineOnStartup: false,
          ),
        ),
      );
      await tester.pump();

      expect(find.text('New Download'), findsOneWidget);
      expect(find.text('Analyze'), findsOneWidget);
    },
  );

  testWidgets('analyzes a URL and queues a fake download', (tester) async {
    await tester.binding.setSurfaceSize(const Size(1200, 900));
    addTearDown(() => tester.binding.setSurfaceSize(null));

    await tester.pumpWidget(
      DBaseDownloaderApp(
        backend: FakeMediaBackend(),
        sharedUrlService: const FakeSharedUrlService(),
      ),
    );
    await tester.pump();

    await tester.enterText(
      find.byType(TextField),
      'https://www.youtube.com/watch?v=test',
    );
    await tester.tap(find.text('Analyze'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));

    expect(find.text('Sample media preview'), findsOneWidget);
    expect(find.text('Advanced formats'), findsOneWidget);
    await tester.tap(find.text('Advanced formats'));
    await tester.pumpAndSettle();
    expect(find.text('1080p - mp4'), findsOneWidget);

    final addButton = find.byTooltip('Add to queue').first;
    await tester.ensureVisible(addButton);
    await tester.pumpAndSettle();
    await tester.tap(addButton);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));

    expect(find.text('Queue'), findsWidgets);
    expect(find.text('Sample media preview'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
  });

  testWidgets('prefills shared URL text', (tester) async {
    await tester.pumpWidget(
      DBaseDownloaderApp(
        backend: FakeMediaBackend(),
        sharedUrlService: const FakeSharedUrlService(
          initialText: 'Watch this: https://youtu.be/test.',
        ),
      ),
    );
    await tester.pump();
    await tester.pump();

    final field = tester.widget<TextField>(find.byType(TextField));
    expect(field.controller?.text, 'https://youtu.be/test');

    // Shared links auto-analyze; let the fake backend finish its work.
    await tester.pump(const Duration(milliseconds: 400));
  });

  testWidgets('clear queue confirms and removes every queued item', (
    tester,
  ) async {
    final backend = FakeMediaBackend();
    final store = MemoryQueueStore();
    const format = MediaFormat(
      id: 'best',
      extension: 'm4a',
      kind: MediaKind.audio,
      qualityLabel: 'Best audio',
    );
    await store.save(
      const QueueSnapshot(
        paused: true,
        items: [
          DownloadQueueItem(
            id: 'one',
            url: 'https://example.com/one',
            title: 'One',
            format: format,
            outputKind: OutputKind.m4a,
            status: DownloadStatus.paused,
          ),
          DownloadQueueItem(
            id: 'two',
            url: 'https://example.com/two',
            title: 'Two',
            format: format,
            outputKind: OutputKind.m4a,
            status: DownloadStatus.paused,
          ),
        ],
      ),
    );
    final controller = AppController(
      backend: backend,
      sharedUrlService: const FakeSharedUrlService(),
      queueStore: store,
    );
    addTearDown(controller.dispose);
    await controller.initialize();

    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AnimatedBuilder(
            animation: controller,
            builder: (context, _) => QueuePage(controller: controller),
          ),
        ),
      ),
    );

    expect(find.byTooltip('Clear queue'), findsOneWidget);
    await tester.tap(find.byTooltip('Clear queue'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));
    expect(find.text('Clear queue?'), findsOneWidget);
    expect(find.textContaining('all 2 items'), findsOneWidget);

    await tester.tap(find.widgetWithText(FilledButton, 'Clear queue'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 300));

    expect(controller.queue, isEmpty);
    expect(find.text('Queue is empty'), findsOneWidget);
  });

  testWidgets('shows support and about cards in Settings', (tester) async {
    await tester.pumpWidget(
      DBaseDownloaderApp(
        backend: FakeMediaBackend(),
        sharedUrlService: const FakeSharedUrlService(),
      ),
    );
    await tester.pump();

    await tester.tap(find.text('Settings'));
    await tester.pumpAndSettle();

    await tester.scrollUntilVisible(
      find.text('Support the Developer'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    expect(find.text('Support the Developer'), findsOneWidget);
    expect(find.text('Become a supporter'), findsOneWidget);
    expect(find.text('Supporter Pro'), findsOneWidget);

    await tester.scrollUntilVisible(
      find.text('Open Source Licenses'),
      200,
      scrollable: find.byType(Scrollable).first,
    );
    expect(find.text('Open Source Licenses'), findsOneWidget);
  });

  const audioFormat = MediaFormat(
    id: 'best',
    extension: 'm4a',
    kind: MediaKind.audio,
    qualityLabel: 'Best audio',
  );

  DownloadQueueItem storedItem(String id, DownloadStatus status) {
    return DownloadQueueItem(
      id: id,
      url: 'https://example.com/$id',
      title: id,
      format: audioFormat,
      outputKind: OutputKind.m4a,
      status: status,
      outputLocation: status == DownloadStatus.completed ? 'out/$id.m4a' : null,
    );
  }

  Future<AppController> restoredController(QueueSnapshot snapshot) async {
    final store = MemoryQueueStore();
    await store.save(snapshot);
    final controller = AppController(
      backend: FakeMediaBackend(),
      sharedUrlService: const FakeSharedUrlService(),
      queueStore: store,
    );
    await controller.initialize();
    return controller;
  }

  Future<void> pumpPage(
    WidgetTester tester,
    AppController controller,
    Widget Function() page,
  ) {
    return tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: AnimatedBuilder(
            animation: controller,
            builder: (context, _) => page(),
          ),
        ),
      ),
    );
  }

  testWidgets('paused queue items can be started individually', (tester) async {
    await tester.binding.setSurfaceSize(const Size(412, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));
    final controller = await restoredController(
      QueueSnapshot(
        paused: true,
        items: [
          storedItem('one', DownloadStatus.paused),
          storedItem('two', DownloadStatus.paused),
          storedItem('three', DownloadStatus.paused),
        ],
      ),
    );
    await pumpPage(tester, controller, () => QueuePage(controller: controller));

    expect(find.byTooltip('Download now'), findsNWidgets(3));
    await tester.tap(find.byTooltip('Download now').at(1));
    await tester.pump(const Duration(milliseconds: 200));
    expect(controller.queue[1].status, DownloadStatus.running);

    await tester.tap(find.byTooltip('Download now').last);
    await tester.pump(const Duration(milliseconds: 200));
    expect(find.text('Up next'), findsOneWidget);
    expect(find.byTooltip('Download now'), findsOneWidget);
    expect(controller.queuePaused, isTrue);

    // Stops the fake download timer before the test ends.
    await tester.pumpWidget(const SizedBox());
    controller.dispose();
  });

  testWidgets('deleting a finished item asks about the file', (tester) async {
    final controller = await restoredController(
      QueueSnapshot(
        paused: false,
        items: const [],
        history: [
          storedItem('one', DownloadStatus.completed),
          storedItem('two', DownloadStatus.completed),
          storedItem('three', DownloadStatus.canceled),
        ],
      ),
    );
    addTearDown(controller.dispose);
    await pumpPage(
      tester,
      controller,
      () => HistoryPage(controller: controller),
    );

    await tester.tap(find.byTooltip('Delete').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(controller.history, hasLength(3));

    await tester.tap(find.byTooltip('Delete').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Remove from history only'));
    await tester.pumpAndSettle();
    expect(controller.history.map((item) => item.id), ['two', 'three']);
    expect(find.text('File deleted.'), findsNothing);

    await tester.tap(find.byTooltip('Delete').first);
    await tester.pumpAndSettle();
    await tester.tap(find.text('Delete file'));
    await tester.pumpAndSettle();
    expect(controller.history.map((item) => item.id), ['three']);
    expect(find.text('File deleted.'), findsOneWidget);

    // Nothing was saved for a canceled item, so there is nothing to ask.
    await tester.tap(find.byTooltip('Remove from history'));
    await tester.pumpAndSettle();
    expect(controller.history, isEmpty);
  });
}
