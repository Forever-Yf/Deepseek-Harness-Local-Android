"""Run from the selected flutter_ui directory. Only creates a temporary test."""
from pathlib import Path
import sys

label = sys.argv[1]
assert label in ('before','after')
source = Path('test/engine_home_test.dart').read_text()
prefix = source.split("  testWidgets(\n    'device picker above sessions offers local host and new connection'", 1)[0]
assert len(prefix) < len(source) and 'void main()' in prefix and 'tearDown(()' in prefix
imports = """import 'dart:io' as io;
import 'dart:ui' as ui;
import 'package:flutter/material.dart' as material;
import 'package:flutter/rendering.dart' as rendering;
"""
cases = r"""
  for (final width in [320, 412]) {
    testWidgets('receipt preview LABEL $width', (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = ui.Size(width.toDouble(), 800);
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      await tester.runAsync(() async {
        final file = io.File(io.Platform.environment['PREVIEW_FONT']!);
        final data = file.readAsBytesSync().buffer.asByteData();
        final family = FontLoader('PreviewCJK')..addFont(Future.value(data));
        await family.load();
        final icons = io.File(io.Platform.environment['PREVIEW_ICONS'] ?? '');
        if (icons.existsSync()) {
          await (FontLoader('MaterialIcons')
            ..addFont(Future.value(icons.readAsBytesSync().buffer.asByteData()))).load();
        }
      });
      String? ticket;
      nativeMessenger.setMockMethodCallHandler(nativeChannel, (call) async {
        if (call.method == 'queuedPrompt') {
          final args = call.arguments as Map;
          if (args['action'] == 'list') return {'ids': <String>[], 'receipt': ticket};
          if (args['action'] == 'prepare') return ticket = args['id'] as String;
          if (args['action'] == 'complete') ticket = null;
          return true;
        }
        if (call.method == 'readSessionDraft') return '';
        if (call.method == 'writeSessionDraft') return true;
        return defaultPrefs.handle(call);
      });
      final catalog = _Rpc()..catalog = Future.value({'items': [_row('preview', title: '项目周报')]});
      var peerCount = 0;
      final peer = _Rpc()
        ..sessionValues = {'permissions': {'currentValue': 'read-only'}}
        ..promptReceipt = Future.value(<String,Object?>{});
      const key = material.ValueKey('preview-root');
      await tester.pumpWidget(material.RepaintBoundary(
        key: key,
        child: MaterialApp(
          debugShowCheckedModeBanner: false,
          theme: ThemeData(fontFamily: 'PreviewCJK'),
          home: EngineHome(host: _host('preview'), createRpc: (_) => peerCount++ == 0 ? catalog : peer),
        ),
      ));
      await _settle(tester);
      await _settle(tester);
      const text = '请整理本周的项目进展';
      await tester.enterText(find.byType(EditableText), text);
      await tester.pump();
      material.FocusManager.instance.primaryFocus?.unfocus();
      final controller = tester.widget<ChatShell>(find.byType(ChatShell)).controller;
      final outcome = controller.sendPrompt(text);
      await _settle(tester);
      expect(await outcome, isFalse);
      await _settle(tester);
      expect(peer.calls.where((entry) => entry.endpoint == 'session/prompt'), hasLength(1));
      expect(find.byKey(const ValueKey('forget-prompt-receipt')), EXPECTED);
      expect(find.text(text), findsWidgets);
      final boundary = tester.renderObject<rendering.RenderRepaintBoundary>(find.byKey(key));
      await tester.runAsync(() async {
        final img = await boundary.toImage(pixelRatio: 2);
        final bytes = (await img.toByteData(format: ui.ImageByteFormat.png))!;
        final dir = io.Platform.environment['PREVIEW_DIR']!;
        io.File('$dir/LABEL-$width.png').writeAsBytesSync(bytes.buffer.asUint8List());
        img.dispose();
      });
      await tester.pumpWidget(const SizedBox.shrink());
      await _settle(tester);
    });
  }
}
"""
out = imports+prefix+cases.replace("LABEL",label).replace('EXPECTED','findsOneWidget' if label=='after' else 'findsNothing')
Path('test/qa_outbox_preview_test.dart').write_text(out)
