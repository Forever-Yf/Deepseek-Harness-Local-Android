import 'package:material_ui/material_ui.dart';

import '../state/turn_plan.dart';
import '../theme/dsh_theme.dart';
import '../transport/native_action_transport.dart';
import '../theme/dsh_tokens.dart';
import 'design/dsh_confirm.dart';

/// What a retraction or an edited send should do, chosen by the person.
class RetractChoice {
  const RetractChoice({required this.includeFiles, required this.replaceDraft});

  /// Also restore the files those Turns changed.
  final bool includeFiles;

  /// Replace the current draft instead of keeping it and appending the text.
  final bool replaceDraft;
}

/// Ask before a retraction changes anything.
///
/// Nothing is assumed on the person's behalf: whether files are rolled back and
/// what happens to a draft already in the composer are both explicit choices,
/// and cancelling leaves the conversation untouched.
/// @param context - build context for the dialog.
/// @param plan - the Host's recorded changes for the addressed Turn.
/// @param hasDraft - whether the composer already holds text.
/// @param title - one line naming what is about to happen.
/// @param confirmLabel - label of the confirming action.
/// @returns the choice, or null when the person cancelled.
Future<RetractChoice?> showRetractDialog(
  BuildContext context, {
  required TurnPlan plan,
  required bool hasDraft,
  bool regenerate = false,
  String? replayText,
  String title = '撤回这条消息？',
  String confirmLabel = '撤回',
}) {
  // The nearest Navigator, not the application root: this dialog belongs to
  // the transcript that asked. When the host replaces that page (engine
  // restart, Session switch) the question goes with it instead of hovering
  // over a screen that no longer exists.
  return showDshDialog<RetractChoice>(
    context,
    builder: (context) => _RetractDialog(
      plan: plan,
      hasDraft: hasDraft,
      regenerate: regenerate,
      replayText: replayText,
      title: title,
      confirmLabel: confirmLabel,
    ),
  );
}

class _RetractDialog extends StatefulWidget {
  const _RetractDialog({
    required this.plan,
    required this.hasDraft,
    required this.regenerate,
    required this.replayText,
    required this.title,
    required this.confirmLabel,
  });

  final TurnPlan plan;
  final bool hasDraft;
  final bool regenerate;
  final String? replayText;
  final String title;
  final String confirmLabel;

  @override
  State<_RetractDialog> createState() => _RetractDialogState();
}

class _RetractDialogState extends State<_RetractDialog> {
  bool _includeFiles = false;
  late bool _replaceDraft = !widget.regenerate;

  @override
  Widget build(BuildContext context) {
    final palette = DshPalette.of(context);
    return DshDialog(
      title: widget.title,
      body: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (widget.replayText case final text?) ...[
              Text(widget.plan.userSeqs.length > 1
                  ? '将按顺序合并原问题和插话，作为一条新消息发送'
                  : '将重新发送以下内容'),
              const SizedBox(height: 6),
              Text(text, key: const ValueKey('regenerate-content')),
              const SizedBox(height: 12),
            ],
            Text(
              !_includeFiles && widget.plan.canRestoreFiles
                  ? '仅撤回对话。记录中有 ${widget.plan.files} 项文件改动，不会自动恢复。'
                  : describeChanges(widget.plan),
              key: const ValueKey('retract-summary'),
              style: TextStyle(color: palette.inkSoft, fontSize: DshTokens.of(context).text.label, height: 1.5),
            ),
            if (widget.plan.canRestoreFiles && widget.plan.paths.isNotEmpty) ...[
              const SizedBox(height: 8),
              _FileList(plan: widget.plan),
            ],
            const SizedBox(height: 12),
            if (widget.plan.canRestoreFiles)
              CheckboxListTile(
                key: const ValueKey('retract-include-files'),
                value: _includeFiles,
                contentPadding: EdgeInsets.zero,
                controlAffinity: ListTileControlAffinity.leading,
                onChanged: (value) => setState(() => _includeFiles = value ?? false),
                title: const Text('同时回滚文件改动'),
                subtitle: Text(
                  '仅恢复可确认是本轮及后续回合通过文件工具修改的主目录文件。终端改动、附加目录和旧快照请手动核对。',
                  style: TextStyle(color: palette.inkFaint, fontSize: DshTokens.of(context).text.meta),
                ),
              ),
            if (widget.hasDraft) ...[
              const SizedBox(height: 6),
              Text(
                '输入框里已经有草稿',
                style: TextStyle(color: palette.inkSoft, fontSize: DshTokens.of(context).text.label),
              ),
              _Choice(
                choiceKey: const ValueKey('retract-draft-replace'),
                label: widget.regenerate ? '新会话不保留草稿' : '用这条消息替换草稿',
                selected: _replaceDraft,
                onSelected: () => setState(() => _replaceDraft = true),
              ),
              _Choice(
                choiceKey: const ValueKey('retract-draft-keep'),
                label: widget.regenerate ? '新会话保留草稿，只重发原问题' : '保留草稿，把这条消息接在后面',
                selected: !_replaceDraft,
                onSelected: () => setState(() => _replaceDraft = false),
              ),
            ],
          ],
        ),
      actions: [
        TextButton(
          key: const ValueKey('retract-cancel'),
          onPressed: () => Navigator.of(context).pop(),
          child: const Text('取消'),
        ),
        // Retracting removes messages and may roll files back.
        dshDialogAction(
          context,
          key: const ValueKey('retract-confirm'),
          label: widget.confirmLabel,
          destructive: true,
          onPressed: () => Navigator.of(context).pop(
            RetractChoice(includeFiles: _includeFiles, replaceDraft: _replaceDraft),
          ),
        ),
      ],
    );
  }
}
/// The files a restore would touch, each with what happens to it, so the
/// person sees the names before agreeing. A few are listed; the rest counted.
class _FileList extends StatefulWidget {
  const _FileList({required this.plan});
  final TurnPlan plan;

  @override
  State<_FileList> createState() => _FileListState();
}

class _FileListState extends State<_FileList> {
  TurnPlan get plan => widget.plan;
  bool expanded = false;
  static const shown = 6;

  static String _verb(RecordedFileStatus status) => switch (status) {
    RecordedFileStatus.created => '删除',
    RecordedFileStatus.modified => '还原',
    RecordedFileStatus.deleted => '恢复',
  };

  @override
  Widget build(BuildContext context) {
    final palette = DshPalette.of(context);
    final listed = expanded ? plan.paths : plan.paths.take(shown).toList();
    final total = plan.files > plan.paths.length ? plan.files : plan.paths.length;
    final rest = total - listed.length;
    final style = TextStyle(
      color: palette.inkSoft,
      fontSize: DshTokens.of(context).text.mono,
      height: 1.45,
      fontFamily: 'monospace',
    );
    return Column(
      key: const ValueKey('retract-files'),
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        for (final file in listed)
          Text(
            _verb(file.status) + '  ' + file.path,
            key: ValueKey('retract-file-' + file.path),
            style: style,
          ),
        if (rest > 0 || expanded)
          TextButton(
            onPressed: () => setState(() => expanded = !expanded),
            child: Text(
              expanded ? '收起文件列表' : '另有 ' + rest.toString() + ' 个文件',
              style: TextStyle(color: palette.inkSoft, fontSize: DshTokens.of(context).text.meta),
            ),
          ),
      ],
    );
  }
}

/// One exclusive choice in the dialog. A plain row keeps the current Flutter
/// release free of the deprecated Radio group API while staying a real target.
class _Choice extends StatelessWidget {
  const _Choice({
    required this.choiceKey,
    required this.label,
    required this.selected,
    required this.onSelected,
  });

  final Key choiceKey;
  final String label;
  final bool selected;
  final VoidCallback onSelected;

  @override
  Widget build(BuildContext context) {
    final palette = DshPalette.of(context);
    return InkWell(
      key: choiceKey,
      borderRadius: BorderRadius.circular(DshTokens.of(context).radius.sm),
      onTap: onSelected,
      child: Padding(
        padding: const EdgeInsets.symmetric(vertical: 10, horizontal: 2),
        child: Row(
          children: [
            Icon(
              selected
                  ? Icons.radio_button_checked_rounded
                  : Icons.radio_button_unchecked_rounded,
              size: 19,
              color: selected ? palette.ice : palette.inkFaint,
            ),
            const SizedBox(width: 10),
            Expanded(
              child: Text(label, style: TextStyle(color: palette.ink, fontSize: DshTokens.of(context).text.label)),
            ),
          ],
        ),
      ),
    );
  }
}
