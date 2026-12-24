import '../transport/native_action_transport.dart';

/// One concrete answer to "which Turn does this message belong to, and what
/// would retracting it change?".
///
/// The Host records one row per Turn; a message addresses a Turn by its seq.
/// Keeping this arithmetic out of the widget layer makes it checkable.
class TurnPlan {
  const TurnPlan({
    required this.turn,
    required this.files,
    required this.incomplete,
    this.paths = const [],
    this.previewId,
    this.userSeqs = const [],
    this.blockedReason,
  });

  /// The Turn that owns the addressed message, or null when the Host has no
  /// record of it (a Turn older than the snapshot store).
  final int? turn;

  /// Files that retracting this message would restore: every recorded change
  /// from this Turn onward, which is exactly what the rewind restores.
  final int files;

  /// At least one of those Turns has an incomplete snapshot, so a restore may
  /// not cover every file. The UI says so instead of promising a full rollback.
  final bool incomplete;

  /// Those files by name, each once, with the status it had in the earliest
  /// of those Turns: that is what the restore undoes. A file the first Turn
  /// created is removed, whatever happened to it later.
  final List<RecordedFile> paths;

  final String? previewId;
  final List<int> userSeqs;
  final String? blockedReason;

  bool get hasSnapshot => turn != null;
  bool get canRestoreFiles => files > 0 && blockedReason == null && !incomplete;
}

/// The Turn that owns [seq], and the total file changes from that Turn onward.
///
/// [turns] must be ordered by turn. A Turn without a recorded start seq cannot
/// be addressed by a message, so it is skipped rather than guessed.
TurnPlan planForSeq(
  List<TurnChangeSummary> turns,
  int seq, {
  bool requirePreview = false,
}) {
  int? owner;
  for (final row in turns) {
    if (row.startSeq == null || (row.endSeq != null && row.endSeq! < seq)) {
      continue;
    }
    if (row.startSeq! <= seq) {
      owner = owner == null || row.turn > owner ? row.turn : owner;
    }
  }
  if (owner == null) {
    return const TurnPlan(turn: null, files: 0, incomplete: false);
  }
  final opening = turns.firstWhere((row) => row.turn == owner);
  final version = opening.previewId;
  final bound = requirePreview || version != null;
  final users = opening.userSeqs;
  var stale = bound && (version == null || version.isEmpty ||
      opening.endSeq == null || users.isEmpty || users.first != opening.startSeq);
  var missing = 0;
  final skipped = <String>{};
  var incomplete = false;
  final paths = <String, RecordedFile>{};
  for (final row in turns) {
    if (row.turn < owner) continue;
    if (bound && (row.previewId != version || row.pathsTruncated ||
        row.files != row.paths.length || row.endSeq == null)) stale = true;
    if (row.files > row.paths.length) missing += row.files - row.paths.length;
    skipped.addAll(row.skipped);
    incomplete = incomplete || row.incomplete || row.truncated;
    for (final file in row.paths) {
      paths.putIfAbsent(file.path, () => file);
      if (file.incomplete) incomplete = true;
    }
  }
  return TurnPlan(
    turn: owner,
    files: paths.length + missing,
    previewId: stale ? null : version,
    userSeqs: users,
    blockedReason: stale
        ? '当前回滚预览不完整或版本不兼容，只能撤回对话。'
        : users.skip(1).contains(seq)
        ? '插话前后的文件共用同一份快照，只能撤回对话。'
        : incomplete || skipped.isNotEmpty
        ? '快照不完整，只能撤回对话。请手动核对文件。' +
            skipped.take(3).join('、')
        : null,
    incomplete: incomplete,
    paths: List.unmodifiable(paths.values),
  );
}

/// The first user-message seq of [turn], or null when it was not recorded.
int? startSeqOfTurn(List<TurnChangeSummary> turns, int turn) {
  for (final row in turns) {
    if (row.turn == turn) return row.startSeq;
  }
  return null;
}

/// One line a person can read before confirming: what happens to files.
String describeChanges(TurnPlan plan) {
  if (!plan.hasSnapshot) {
    return '这一段没有文件快照，只能撤回对话文本';
  }
  if (plan.blockedReason != null) return plan.blockedReason!;
  if (!plan.canRestoreFiles) {
    return '没有可自动回滚的文件，只撤回对话文本。终端改动、附加目录和旧快照请手动核对。';
  }
  final base = '将回滚 ' + plan.files.toString() + ' 个文件的改动';
  return plan.incomplete ? base + '（其中有文件没留下快照，可能恢复不全）' : base;
}
