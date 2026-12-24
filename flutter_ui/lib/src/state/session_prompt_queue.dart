import 'dart:async';

import 'package:flutter/foundation.dart';

import '../model/composer_model.dart';

/// Record only explicitly queued messages in this device and Session.
abstract interface class PromptJournal {
  bool get available;
  Future<List<PromptSubmission>> restore();
  Future<void> save(PromptSubmission item);
  Future<void> remove(PromptSubmission item);
}

/// Local drafts waiting for a manual send. One instance belongs to one session
/// in the current host. An outstanding receipt can outlive its chat screen.
class SessionPromptQueue extends ChangeNotifier {
  SessionPromptQueue({
    PromptJournal? journal,
    this.memoryOnlyNotice,
    Future<bool> Function()? readMarker,
    Future<bool> Function(bool pending)? writeMarker,
  }) : _journal = journal, _writeMarker = writeMarker {
    ready = journal == null ? Future<void>.value() : _restore(journal);
    if (readMarker != null) {
      _loadingMarker = true;
      unawaited(_loadMarker(readMarker));
    }
  }

  final PromptJournal? _journal;
  final String? memoryOnlyNotice;
  late final Future<void> ready;
  bool _loadingJournal = false;
  bool _restorationFailed = false;
  bool get restorationFailed => _restorationFailed;
  final _removing = <PromptSubmission>{};

  Future<void> _restore(PromptJournal journal) async {
    _loadingJournal = true;
    try {
      _items.addAll(await journal.restore());
      if (_items.isNotEmpty) _notice = '已找回待发消息，请核对聊天记录后再发送。';
    } on Object {
      // Do not replace an unreadable queue with an empty one.
      _restorationFailed = true;
    }
    _loadingJournal = false;
    notifyListeners();
  }

  // Ordinary file selections remain transient. Their marker is separate from
  // explicit queue records and never contains attachment data.
  final Future<bool> Function(bool pending)? _writeMarker;
  final _files = <PromptAttachment>[];
  bool _loadingMarker = false;
  bool _needsReselection = false;
  bool _saveFailed = false;
  int _markerRevision = 0;
  bool get loadingMarker => _loadingMarker || _loadingJournal;
  bool get needsReselection => _needsReselection;
  bool get markerSaveFailed => _saveFailed;
  List<PromptAttachment> get files => List.unmodifiable(_files);
  int _attempt = 0;
  PromptSubmission? _unconfirmedDraft;
  PromptSubmission? get unconfirmedDraft => _unconfirmedDraft;

  // A late receipt from a replaced screen cannot revive an older retry.
  int startAttempt({bool retry = false}) {
    if (!retry) _unconfirmedDraft = null;
    return ++_attempt;
  }

  void recordAttempt(int attempt, {PromptSubmission? unconfirmed}) {
    if (attempt == _attempt) _unconfirmedDraft = unconfirmed;
  }

  Future<void> _loadMarker(Future<bool> Function() read) async {
    try {
      _needsReselection = await read();
    } on Object {
      // Don't assume that an unreadable marker meant "no files".
      _needsReselection = true;
    }
    _loadingMarker = false;
    notifyListeners();
  }

  Future<void> _persistMarker() async {
    final write = _writeMarker;
    if (write == null) return;
    final revision = ++_markerRevision;
    var saved = false;
    try {
      saved = await write(_files.isNotEmpty || _needsReselection);
    } on Object {
      // Let the user know the selection cannot be recovered on restart.
    }
    if (revision != _markerRevision) return;
    _saveFailed = !saved;
    notifyListeners();
  }

  void replaceFiles(Iterable<PromptAttachment> files) {
    final next = files.toList();
    _files..clear()..addAll(next);
    unawaited(_persistMarker());
    notifyListeners();
  }

  void acknowledgeReselection() {
    if (_loadingMarker || !_needsReselection) return;
    _needsReselection = false;
    unawaited(_persistMarker());
    notifyListeners();
  }

  final _items = <PromptSubmission>[];
  PromptSubmission? _sending;
  final _steerAttempts = <PromptSubmission, PromptSubmission>{};
  String? _notice;

  List<PromptSubmission> get items => List.unmodifiable(_items);
  PromptSubmission? get first => _items.firstOrNull;
  bool get sending => _sending != null;
  String? get notice => _notice ?? memoryOnlyNotice ??
      (_journal?.available == false ? '当前版本无法保存队列，退出前请先发送。' : null);
  bool canRemove(PromptSubmission item) =>
      !identical(item, _sending) && !_removing.contains(item);

  PromptSubmission steerAttempt(PromptSubmission item) =>
      _steerAttempts.putIfAbsent(item, item.asSteer);

  PromptSubmission dispatchAttempt(PromptSubmission item) =>
      _steerAttempts[item] ?? item;

  /// A failed save leaves the composer and its original attachments intact.
  Future<bool> enqueue(PromptSubmission item) async {
    final journal = _journal;
    if (journal != null) {
      await ready;
      if (_restorationFailed) return false;
      if (journal.available) {
        try {
          await journal.save(item);
        } on Object {
          return false;
        }
      }
    }
    add(item);
    return true;
  }

  void add(PromptSubmission item) {
    _items.add(item);
    notifyListeners();
  }

  void remove(PromptSubmission item) {
    if (!_items.contains(item) || !canRemove(item)) return;
    final journal = _journal;
    if (journal != null && journal.available) {
      _removing.add(item);
      notifyListeners();
      unawaited(_removeSaved(journal, item));
      return;
    }
    _removeLocal(item);
  }

  Future<void> _removeSaved(PromptJournal journal, PromptSubmission item) async {
    try {
      await journal.remove(item);
      _removeLocal(item);
    } on Object {
      _notice = '未能移除待发消息，请重试。';
    } finally {
      _removing.remove(item);
      notifyListeners();
    }
  }

  void _removeLocal(PromptSubmission item) {
    if (identical(first, item)) _notice = null;
    _steerAttempts.remove(item);
    if (_items.remove(item)) notifyListeners();
  }

  PromptSubmission? begin() {
    if (sending || _items.isEmpty || _removing.contains(first)) return null;
    _sending = _items.first;
    notifyListeners();
    return _sending;
  }

  Future<void> finish(
    PromptSubmission item, {
    String? error,
    bool retainSteerAttempt = false,
  }) async {
    if (!identical(item, _sending)) return;
    final journal = _journal;
    if (error == null && journal != null && journal.available) {
      try {
        await journal.remove(item);
      } on Object {
        error = '消息已送达，但未能清理本地副本，请点移除。';
      }
    }
    if (error == null) {
      _items.remove(item);
      _steerAttempts.remove(item);
    } else if (!retainSteerAttempt) {
      _steerAttempts.remove(item);
    }
    _sending = null;
    _notice = error;
    notifyListeners();
  }
}
