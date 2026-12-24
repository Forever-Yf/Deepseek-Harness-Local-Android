import 'package:dsh_native_chat/src/model/engine_workspace.dart';
import 'package:flutter_test/flutter_test.dart';

Map<String, Object?> _workspace(String id, List<String> sessions) => {
  'workspaceId': id,
  'path': '/engine/$id',
  'title': 'Workspace $id',
  'sessionIds': sessions,
  'createdAt': '2026-11-22T00:00:00Z',
  'updatedAt': '2026-11-22T00:00:00Z',
};

Map<String, Object?> _snapshot(
  String type,
  List<Map<String, Object?>> items,
) => {
  'type': type,
  'value': {'items': items, 'archivedSessionIds': [], 'pinnedSessionIds': []},
};

void main() {
  test('0.4 environment updates preserve workspace identity and order', () {
    final catalog = EngineWorkspaceCatalog();
    final first = {
      ..._workspace('first', ['a']),
      'defaultEnvironmentId': 'env-a',
    };
    final second = {
      ..._workspace('second', ['b']),
      'defaultEnvironmentId': 'env-b',
      'title': first['title'],
      'path': first['path'],
    };
    Map<String, Object?> environment(String id, String main) => {
      'environmentId': id,
      'resources': [
        {'kind': 'dir', 'path': main},
        {'kind': 'dir', 'path': '/extra'},
      ],
    };
    final baseline = _snapshot('baseline', [first]);
    (baseline['value'] as Map)['environments'] = [
      environment('env-a', '/engine/first'),
    ];
    catalog.accept(baseline);
    catalog.accept({
      'type': 'environment',
      'environment': environment('env-b', '/engine/first'),
    });
    catalog.accept({'type': 'upsert', 'workspace': second});
    catalog.accept({
      'type': 'order',
      'workspaceIds': ['second', 'first'],
    });
    catalog.accept({
      'type': 'environment',
      'environment': environment('env-b', '/moved'),
    });
    expect(catalog.workspaces.first.path, '/engine/first');
    catalog.accept({
      'type': 'upsert',
      'workspace': {...second, 'path': '/moved'},
    });
    expect(catalog.workspaces.map((row) => row.path), ['/moved', '/engine/first']);
    expect(catalog.workspaces.first.sessionIds, ['b']);
    catalog.accept({'type': 'remove', 'workspaceId': 'second'});
    catalog.accept({'type': 'environmentRemoved', 'environmentId': 'env-b'});
    catalog.accept({'type': 'environmentRemoved', 'environmentId': 'hidden'});
    expect(catalog.workspaces.single.id, 'first');
    expect(
      () => catalog.accept({'type': 'environment', 'environment': {}}),
      throwsFormatException,
    );
    expect(
      () => catalog.accept({'type': 'environmentRemoved'}),
      throwsFormatException,
    );
    expect(() => catalog.accept({'type': 'unknown'}), throwsFormatException);
  });

  test('Workspace feed preserves baseline and incremental registry order', () {
    final catalog = EngineWorkspaceCatalog();
    final upsert = {
      'type': 'upsert',
      'workspace': _workspace('c', ['old', 'new']),
    };
    List<String> ids() =>
        catalog.workspaces.map((workspace) => workspace.id).toList();
    expect(() => catalog.accept(upsert), throwsFormatException);
    catalog.accept(
      _snapshot('baseline', [_workspace('b', []), _workspace('a', [])]),
    );
    expect(ids(), ['b', 'a']);
    catalog.accept(upsert);
    expect(ids(), ['b', 'a']);
    catalog.accept({
      'type': 'order',
      'workspaceIds': ['c', 'a', 'b'],
    });
    expect(ids(), ['c', 'a', 'b']);
    expect(catalog.workspaces.first.sessionIds, ['old', 'new']);
    catalog.accept({
      'type': 'archived',
      'archivedSessionIds': ['old'],
    });
    catalog.accept({
      'type': 'pinned',
      'pinnedSessionIds': ['new'],
    });
    expect(catalog.archived, {'old'});
    expect(catalog.pinned, ['new']);
    catalog.accept({'type': 'remove', 'workspaceId': 'a'});
    expect(ids(), ['c', 'b']);
    catalog.accept(
      _snapshot('replace', [
        _workspace('b', ['b-session']),
      ]),
    );
    expect(ids(), ['b']);
    expect(catalog.workspaces.single.sessionIds, ['b-session']);
    expect(catalog.archived, isEmpty);
    expect(catalog.pinned, isEmpty);
  });
}
