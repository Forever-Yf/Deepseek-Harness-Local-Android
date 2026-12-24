import 'package:flutter/services.dart';

import '../model/composer_model.dart';
import '../state/session_prompt_queue.dart';

/// Only explicit local queue entries are saved. No remotely connected device,
/// composer selection, session credentials or attachment paths enter this store.
class NativePromptJournal implements PromptJournal {
  NativePromptJournal(this.domain, this.sessionId);

  final String domain;
  final String sessionId;
  static const _channel = MethodChannel('app.dsh.mobile/native_chat');
  static const _codec = StandardMessageCodec();
  bool _available = true;

  @override
  bool get available => _available;

  Future<Object?> _invoke(String action, [Map<String, Object?> args = const {}]) =>
      _channel.invokeMethod<Object?>('queuedPrompt', {
        'action': action,
        'domain': domain,
        'sessionId': sessionId,
        ...args,
      });

  @override
  Future<List<PromptSubmission>> restore() async {
    final Object? ids;
    try {
      ids = await _invoke('list');
    } on MissingPluginException {
      _available = false;
      return const [];
    }
    // Hosts predating the outbox and widget previews have no such channel.
    if (ids == null) {
      _available = false;
      return const [];
    }
    if (ids is! List) throw const FormatException('Invalid outbox index');
    final items = <PromptSubmission>[];
    for (final id in ids.cast<String>()) {
      final bytes = await _invoke('read', {'id': id}) as Uint8List;
      final value = _codec.decodeMessage(ByteData.sublistView(bytes));
      if (value is! Map || value['version'] != 1 || value['id'] != id) {
        throw const FormatException('Invalid queued message');
      }
      final files = (value['files'] as List).cast<Map>();
      items.add(PromptSubmission(
        requestId: id,
        text: value['text'] as String,
        permission: ComposerPermission.values.byName(value['permission'] as String),
        modelId: value['modelId'] as String?,
        reasoningEffort: value['effort'] as String?,
        applyPermission: value['applyPermission'] as bool,
        applyModel: value['applyModel'] as bool,
        attachments: [
          for (final file in files)
            PromptAttachment(
              id: file['id'] as String,
              name: file['name'] as String,
              bytes: file['bytes'] as Uint8List,
            ),
        ],
      ));
    }
    return items;
  }

  @override
  Future<void> save(PromptSubmission item) async {
    final payload = _codec.encodeMessage({
      'version': 1,
      'id': item.requestId,
      'text': item.text,
      'permission': item.permission.name,
      'modelId': item.modelId,
      'effort': item.reasoningEffort,
      'applyPermission': item.applyPermission,
      'applyModel': item.applyModel,
      'files': [
        for (final file in item.attachments)
          {'id': file.id, 'name': file.name, 'bytes': file.bytes},
      ],
    })!;
    if (await _invoke('save', {
      'id': item.requestId,
      'payload': Uint8List.sublistView(payload),
    }) != true) {
      throw StateError('Outbox not saved');
    }
  }

  @override
  Future<void> remove(PromptSubmission item) async {
    if (await _invoke('remove', {
      'id': item.requestId,
      'shared': [
        for (final file in item.attachments)
          if (file.id.startsWith('shared:')) file.id.substring(7),
      ],
    }) != true) {
      throw StateError('Outbox not cleared');
    }
  }
}
