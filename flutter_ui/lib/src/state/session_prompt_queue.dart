import 'dart:async';

import 'package:flutter/foundation.dart';

import '../model/composer_model.dart';

/// Local drafts waiting for a manual send. One instance belongs to one session
/// in the current host. An outstanding receipt can outlive its chat screen.
class SessionPromptQueue extends ChangeNotifier {
  SessionPromptQueue({
    Future<bool> Function()? readMarker,
    Future<bool> Function(bool pending)? writeMarker,
  }) : _writeMarker = writeMarker {
    if (readMarker != null) {
      _loadingMarker = true;
      unawaited(_loadMarker(readMarker));
    }
  }

  // This object belongs to one device and Session, not to its disposable chat
  // screen. Only a missing-files marker survives process death.
  final Future<bool> Function(bool pending)? _writeMarker;
  final _files = <PromptAttachment>[];
  bool _loadingMarker = false;
  bool _needsReselection = false;
  bool _saveFailed = false;
  int _markerRevision = 0;
  bool get loadingMarker => _loadingMarker;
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
  String? get notice => _notice;
  bool canRemove(PromptSubmission item) => !identical(item, _sending);

  PromptSubmission steerAttempt(PromptSubmission item) =>
      _steerAttempts.putIfAbsent(item, item.asSteer);

  PromptSubmission dispatchAttempt(PromptSubmission item) =>
      _steerAttempts[item] ?? item;

  void add(PromptSubmission item) {
    _items.add(item);
    notifyListeners();
  }

  void remove(PromptSubmission item) {
    if (!canRemove(item)) return;
    if (identical(first, item)) _notice = null;
    _steerAttempts.remove(item);
    if (_items.remove(item)) notifyListeners();
  }

  PromptSubmission? begin() {
    if (sending || _items.isEmpty) return null;
    _sending = _items.first;
    notifyListeners();
    return _sending;
  }

  void finish(
    PromptSubmission item, {
    String? error,
    bool retainSteerAttempt = false,
  }) {
    if (!identical(item, _sending)) return;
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
