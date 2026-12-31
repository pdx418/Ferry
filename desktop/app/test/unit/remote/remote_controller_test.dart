import 'dart:async';
import 'dart:io';

import 'package:localsend_app/provider/outbox.dart';
import 'package:localsend_app/provider/remote/native_bridge.dart';
import 'package:localsend_app/provider/remote/remote_controller.dart';
import 'package:localsend_app/provider/remote/remote_state.dart';
import 'package:localsend_app/provider/remote/remote_store.dart';
import 'package:localsend_app/provider/remote/windows_network.dart';
import 'package:localsend_app/util/native/windows_active_nics.dart';
import 'package:path/path.dart' as path;
import 'package:test/test.dart';

void main() {
  const peer = {'id': 'phone', 'binding': 'first', 'name': '手机', 'online': true};
  late Directory root;
  late RemoteController controller;
  late RemoteJson snapshot;
  late List<RemoteJson> calls;
  late List<String> notices;
  late List<String> published;
  late List<String> revealed;
  PublishReceived? publishHook;
  List<String>? excluded;
  Set<int>? routes;
  Future<Object?> Function(String, RemoteJson)? hook;

  Future<Object?> api(String op, [RemoteJson args = const {}]) async {
    calls.add({'op': op, ...args});
    if (hook != null) return hook!(op, args);
    return switch (op) {
      'init' || 'state' => snapshot,
      'send' => 'id',
      _ => null,
    };
  }

  Future<void> start() => controller.start('电脑', 'cert', (online: true, mobile: false));

  RemoteController createController() => RemoteController(
    call: api,
    readExcludedIps: () => excluded,
    readRoutes: () => routes,
    store: RemoteStore(Directory(path.join(root.path, 'remote'))),
    defaultDirectory: () async => root.path,
    publish: (task, paths) async {
      published.add(task.id);
      if (publishHook != null) return publishHook!(task, paths);
      return paths;
    },
    notify: notices.add,
    revealIncoming: (id) async => revealed.add(id),
  );

  setUp(() {
    root = (Directory('build')..createSync(recursive: true)).createTempSync('remote_engine_').absolute;
    hook = null;
    snapshot = {
      'deployed': true,
      'enabled': true,
      'online': true,
      'connected': true,
      'peers': [peer],
    };
    calls = [];
    notices = [];
    published = [];
    revealed = [];
    publishHook = null;
    excluded = null;
    routes = null;
    controller = createController();
  });
  tearDown(() {
    controller.dispose();
    root.deleteSync(recursive: true);
  });

  test('初始化先交代真实网络，身份和网络只在变更时刷新', () async {
    await start();
    expect(calls.map((c) => c['op']), ['init', 'network', 'state']);
    await controller.updateNetwork((online: true, mobile: false));
    await controller.updateIdentity('电脑', 'cert');
    expect(calls.length, 3);
    await controller.updateNetwork((online: true, mobile: true));
    await controller.updateIdentity('新名称', 'cert2');
    expect(calls[3]['changed'], true);
    expect(calls[3]['mobile'], true);
    expect(calls.last['fingerprint'], 'cert2');
  });

  test('直连用网卡类型、描述和名称排除虚拟地址，保留蜂窝、共享地址和原生 IPv6', () {
    WindowsNicRecord nic(String name, List<String> ips, {String desc = '', int type = 6, int status = 1, List<String> v6 = const []}) =>
        WindowsNicRecord(name: name, description: desc, ifType: type, operStatus: status, ipv4s: ips, ipv6s: v6);
    final adapters = [
      nic('Ethernet', ['10.0.0.1', '198.18.0.5'], v6: ['2001:db8::1']),
      nic('Mobile', ['100.64.0.3'], type: 243),
      nic('TUN', ['10.0.0.1', '10.0.0.2']),
      nic('Ethernet 2', [], desc: 'WireGuard Tunnel', v6: ['fd00::1']),
      nic('Other', ['10.0.0.3'], type: 53),
      nic('LAN', ['10.0.0.4'], status: 2),
    ];
    final excluded = remoteExcludedIps(adapters);
    expect(excluded, ['10.0.0.2', '10.0.0.3', '10.0.0.4', '198.18.0.5', 'fd00::1']);
    expect(remoteExcludedIps(adapters.reversed), excluded);
    expect(
      remoteExcludedIps([
        nic('TUN', ['10.0.0.2']),
      ]),
      ['10.0.0.2'],
    );
    expect(remoteExcludedIps([]), isEmpty);
  });

  test('仅更新候选过滤不重连，枚举失败保留上次结果，网卡消失可清空', () async {
    excluded = ['10.0.0.2'];
    await start();
    expect(calls[1]['excludedIps'], excluded);
    excluded = null;
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.length, 3);
    excluded = [];
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.last['changed'], false);
    expect(calls.last['excludedIps'], isEmpty);
    await controller.updateNetwork((online: true, mobile: false), changed: true);
    expect(calls.last['changed'], true);
  });

  test('默认路由变化单独报告，网卡地址不变也能识别，不上报路由明细', () async {
    routes = {1, 2};
    await start();
    routes = {2, 1};
    await controller.updateNetwork((online: true, mobile: false));
    routes = null;
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.length, 3);
    routes = {1, 3};
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.last, {'op': 'network', 'online': true, 'mobile': false, 'changed': false, 'routeChanged': true, 'excludedIps': []});
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.length, 4);
    routes = {};
    await controller.updateNetwork((online: true, mobile: true));
    expect(calls.last['changed'], true);
    expect(calls.last['routeChanged'], isNot(true));
  });

  test('第一次读到路由只建立基线，失败的通知可以重发', () async {
    await start();
    routes = {5};
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.length, 3);
    routes = {6};
    hook = (op, args) async => throw StateError('offline');
    await expectLater(controller.updateNetwork((online: true, mobile: false)), throwsStateError);
    hook = null;
    await controller.updateNetwork((online: true, mobile: false));
    expect(calls.last['routeChanged'], true);
    expect(calls.length, 5);
  });

  test('Windows 路由表可以连续读取，非 Windows 不调用系统库', () {
    for (var i = 0; i < 8; i++) {
      final snapshot = windowsRouteSnapshot();
      expect(snapshot, Platform.isWindows ? isNotNull : isNull);
    }
  });

  test('慢快照在新命令后返回不会丢失后一帧', () async {
    await start();
    final deferred = Completer<RemoteJson>();
    var rounds = 0;
    hook = (op, data) async {
      if (op == 'state' && ++rounds == 1) return deferred.future;
      return {...snapshot, 'mobile': true};
    };
    final first = controller.refresh();
    final second = controller.refresh();
    deferred.complete(snapshot);
    await Future.wait([first, second]);
    expect(rounds, 2);
    expect(controller.state.mobile, true);
  });

  RemoteJson batch(String id, String version, {int? count, int done = 0}) => {
    'id': id,
    'direction': 'receive',
    'phase': 'transferring',
    'kind': 'files',
    'done': done,
    if (version.isNotEmpty) 'fileSet': version,
    if (count != null) 'files': List.generate(count, (i) => {'name': '目录/$i.txt', 'path': '$version/$i', 'size': 1}),
  };

  test('恢复两万项清单后只更新进度，省略文件时复用同一个只读列表且不额外刷新界面', () async {
    final initial = {
      ...snapshot,
      'tasks': [batch('bulk', 'one', count: 20000)],
    };
    var notifications = 0;
    controller.addListener(() => notifications++);
    snapshot = {
      ...snapshot,
      'tasks': [batch('bulk', 'one')],
    };
    hook = (op, data) async => op == 'init' ? initial : snapshot;
    await start();
    final first = controller.state.tasks.single.files;
    expect(first.length, 20000);
    expect(first.last.path, 'one/19999');
    expect(calls.last['knownFiles'], {'bulk': 'one'});
    expect(notifications, 1);
    await controller.refresh();
    expect(notifications, 1);
    snapshot = {
      ...snapshot,
      'tasks': [batch('bulk', 'one', done: 42)],
    };
    await controller.refresh();
    expect(notifications, 2);
    expect(controller.state.tasks.single.files, same(first));
    expect(controller.state.tasks.single.done, 42);
    expect(() => first.clear(), throwsUnsupportedError);
    snapshot = {
      ...snapshot,
      'tasks': [batch('bulk', 'two', count: 32)],
    };
    await controller.refresh();
    expect(calls.last['knownFiles'], {'bulk': 'one'});
    expect(controller.state.tasks.single.files.first.path, 'two/0');
    expect(controller.state.tasks.single.files, isNot(same(first)));
    snapshot = {...snapshot, 'tasks': []};
    await controller.refresh();
    expect(calls.last['knownFiles'], {'bulk': 'two'});
    await controller.refresh();
    expect(calls.last, {'op': 'state'});
    expect(controller.state.tasks, isEmpty);
  });

  test('异步刷新按每轮实际版本协商，新任务不能误用其他任务的同名版本', () async {
    snapshot = {
      ...snapshot,
      'tasks': [batch('a', 'one', count: 32)],
    };
    await start();
    final deferred = Completer<RemoteJson>();
    final requests = <RemoteJson>[];
    hook = (op, data) async {
      requests.add(data);
      if (requests.length == 1) return deferred.future;
      if (requests.length == 2) {
        return {
          'tasks': [batch('b', 'two')],
        };
      }
      return {
        'tasks': [batch('b', 'two', count: 50)],
      };
    };
    final first = controller.refresh();
    final again = controller.refresh();
    deferred.complete({
      'tasks': [batch('a', 'two', count: 35)],
    });
    await Future.wait([first, again]);
    expect(requests, [
      {
        'knownFiles': {'a': 'one'},
      },
      {
        'knownFiles': {'a': 'two'},
      },
      <String, dynamic>{},
    ]);
    expect(controller.state.tasks.single.id, 'b');
    expect(controller.state.tasks.single.files.length, 50);
    expect(controller.problem, isEmpty);
  });

  test('缺失不同版本的清单只补拉一次，失败保留上帧，不得误发接收回执', () async {
    snapshot = {
      ...snapshot,
      'tasks': [batch('a', 'one', count: 32)],
    };
    await start();
    final prior = controller.state.tasks.single;
    calls.clear();
    snapshot = {
      ...snapshot,
      'tasks': [
        {...batch('a', 'two'), 'phase': 'received'},
      ],
    };
    await controller.refresh();
    expect(calls, [
      {
        'op': 'state',
        'knownFiles': {'a': 'one'},
      },
      {'op': 'state'},
    ]);
    expect(controller.problem, contains('文件清单'));
    expect(controller.state.tasks.single, same(prior));
    expect(published, isEmpty);
    snapshot = {
      ...snapshot,
      'tasks': [batch('a', 'three', count: 33)],
    };
    await controller.refresh();
    expect(controller.problem, isEmpty);
    expect(controller.state.tasks.single.files.length, 33);
  });

  test('小清单及旧内核使用完整快照，旧版同一任务路径变化不被深比较漏掉', () async {
    snapshot = {
      ...snapshot,
      'tasks': [batch('legacy', '', count: 40), batch('small', 'new', count: 31)],
    };
    await start();
    final legacy = batch('legacy', '', count: 40);
    (legacy['files'] as List).first['path'] = '更新路径';
    snapshot = {
      ...snapshot,
      'tasks': [legacy, batch('small', 'new', count: 31)],
    };
    await controller.refresh();
    expect(calls.where((call) => call.containsKey('knownFiles')), isEmpty);
    expect(controller.state.task('legacy')!.files.first.path, '更新路径');
    expect(controller.state.task('small')!.files, hasLength(31));
  });

  test('同一绑定的两条线路分开授权，换绑或每次询问均不沿用免确认', () async {
    snapshot = {
      ...snapshot,
      'peers': [
        {...peer, 'cloudOnline': true, 'emqxOnline': true, 'emqxPaired': true},
      ],
    };
    await start();
    bool accepts(String line) => controller.canAutoReceive(
      RemoteTask({
        'id': 'in',
        'phase': 'incoming',
        'direction': 'receive',
        'kind': 'files',
        'peer': 'phone',
        'line': line,
      }),
    );
    controller.store.setSettings(auto: {'remote:phone:first'});
    expect(accepts('cloud'), isTrue);
    expect(accepts('emqx'), isFalse);
    controller.setReceiveLine('cloud', false);
    controller.setReceiveLine('emqx', true);
    expect(accepts('cloud'), isFalse);
    expect(accepts('emqx'), isTrue);
    controller.setReceive(ask: true);
    controller.setReceiveLine('cloud', true);
    expect(accepts('emqx'), isFalse);
    expect(accepts('cloud'), isTrue);
    snapshot = {
      ...snapshot,
      'peers': [
        {...peer, 'binding': 'next', 'cloudOnline': true, 'emqxOnline': true},
      ],
    };
    await controller.refresh();
    expect(accepts('emqx'), isFalse);
    expect(accepts('cloud'), isFalse);
  });

  test('普通文件默认询问，免确认只覆盖当时已绑定设备，每次询问优先', () async {
    await start();
    final incoming = RemoteTask({'id': 'in', 'phase': 'incoming', 'direction': 'receive', 'kind': 'image', 'peer': 'phone'});
    expect(controller.canAutoReceive(incoming), false);
    controller.setReceive(automatic: true);
    expect(controller.canAutoReceive(incoming), true);
    controller.setReceive(ask: true);
    expect(controller.canAutoReceive(incoming), false);
    controller.setReceive(ask: false);
    snapshot = {
      ...snapshot,
      'peers': [
        {...peer, 'binding': 'next'},
      ],
    };
    await controller.refresh();
    expect(controller.canAutoReceive(incoming), false);
    expect(controller.autoReceive, false);
    await expectLater(controller.send('remote:phone:first', RemoteDraft(files: [], text: 'a')), throwsA(isA<RemoteError>()));
    expect(calls.where((c) => c['op'] == 'send'), isEmpty);
  });

  test('仅首次需要手动确认的文件或文字唤起窗口，同一请求重复轮询或网络变化不抢焦点', () async {
    const request = {'id': 'file', 'direction': 'receive', 'kind': 'files', 'phase': 'incoming', 'peer': 'phone'};
    snapshot = {
      ...snapshot,
      'tasks': [
        request,
        {...request, 'id': 'unknown', 'peer': 'gone'},
        {...request, 'id': 'out', 'direction': 'send'},
      ],
    };
    await start();
    expect(revealed, ['file']);
    snapshot = {...snapshot, 'online': false};
    await controller.refresh();
    snapshot = {
      ...snapshot,
      'online': true,
      'tasks': [
        request,
        {...request, 'id': 'text', 'kind': 'text'},
      ],
    };
    await controller.refresh();
    await controller.refresh();
    expect(revealed, ['file', 'text']);
    expect(calls.where((c) => c['op'] == 'accept'), isEmpty);
  });

  test('实时、剪贴板和免确认收件静默接受，开启每次询问目录后新请求才唤起', () async {
    await start();
    hook = (op, args) async {
      if (op == 'accept') snapshot = {...snapshot, 'tasks': []};
      return snapshot;
    };
    Future<void> receive(String kind) async {
      snapshot = {
        ...snapshot,
        'tasks': [
          {'id': kind, 'direction': 'receive', 'kind': kind, 'phase': 'incoming', 'peer': 'phone'},
        ],
      };
      await controller.refresh();
      for (var i = 0; i < 20 && controller.busy.isNotEmpty; i++) {
        await Future<void>.delayed(Duration.zero);
      }
    }

    await receive('realtimeText');
    await receive('clipboardText');
    controller.setReceive(automatic: true);
    await receive('files');
    expect(revealed, isEmpty);
    expect(calls.where((c) => c['op'] == 'accept'), hasLength(3));
    controller.setReceive(ask: true);
    await receive('image');
    expect(revealed, ['image']);
  });

  test('文字完成后在转存和失败期间拒绝关闭，重试成功后保留回执到移除，重启不重新发布', () async {
    const done = {'id': 'note', 'direction': 'send', 'kind': 'text', 'phase': 'done', 'text': '正文', 'peer': 'phone'};
    snapshot = {
      ...snapshot,
      'tasks': [done],
    };
    final deferred = Completer<List<String>>();
    publishHook = (_, _) => deferred.future;
    await start();
    final task = controller.state.tasks.single;
    expect(controller.busy, contains('note'));
    await controller.act(task, 'dismiss');
    await controller.retryPublish(task);
    await expectLater(controller.command('dismiss', {'id': 'note'}), throwsA(isA<RemoteError>()));
    expect(calls.where((c) => c['op'] == 'dismiss'), isEmpty);
    expect(published, ['note']);
    deferred.completeError(const RemoteError('写盘失败'));
    await Future<void>.delayed(Duration.zero);
    expect(controller.busy, isEmpty);
    expect(controller.errors['note'], '写盘失败');
    expect(controller.store.published('note'), isFalse);
    await controller.act(task, 'dismiss');
    expect(calls.where((c) => c['op'] == 'dismiss'), isEmpty);
    expect(controller.errors['note'], '写盘失败');
    publishHook = null;
    await controller.retryPublish(task);
    expect(controller.errors, isEmpty);
    expect(controller.store.published('note'), isTrue);
    expect(published, ['note', 'note']);
    controller.dispose();
    published.clear();
    controller = createController();
    await start();
    expect(published, isEmpty);
    expect(controller.store.published('note'), isTrue);
    hook = (op, args) async {
      if (op == 'dismiss') snapshot = {...snapshot, 'tasks': []};
      return snapshot;
    };
    await controller.act(controller.state.tasks.single, 'dismiss');
    expect(calls.where((c) => c['op'] == 'dismiss'), hasLength(1));
    expect(controller.store.published('note'), isFalse);
  });

  test('实时消息由引擎接收，保存回执失败时只补交回执', () async {
    await start();
    final message = {'id': 'in', 'phase': 'incoming', 'direction': 'receive', 'kind': 'realtimeText', 'peer': 'phone', 'text': '正文'};
    snapshot = {
      ...snapshot,
      'tasks': [message],
    };
    var acknowledged = false;
    hook = (op, data) async {
      if (op == 'accept') {
        snapshot = {
          ...snapshot,
          'tasks': [
            {...message, 'phase': 'received'},
          ],
        };
      }
      if (op == 'saved') {
        if (!acknowledged) throw const RemoteError('回执发送失败');
        snapshot = {...snapshot, 'tasks': []};
      }
      return snapshot;
    };
    await controller.refresh();
    for (var i = 0; i < 24 && controller.busy.isNotEmpty; i++) {
      await Future<void>.delayed(Duration.zero);
    }
    expect(controller.errors['in'], '回执发送失败');
    expect(calls.where((c) => c['op'] == 'accept'), hasLength(1));
    acknowledged = true;
    await controller.save(controller.state.task('in')!);
    expect(published, ['in']);
    expect(calls.where((c) => c['op'] == 'saved'), hasLength(2));
    expect(controller.errors, isEmpty);
  });

  test('达到提醒线、上限和跨月时按阈值提示一次', () async {
    await start();
    for (final used in [799, 800, 820, 900, 1000, 1010]) {
      snapshot = {...snapshot, 'usage': used, 'limit': 1000};
      await controller.refresh();
    }
    expect(notices, hasLength(2));
    snapshot = {...snapshot, 'usage': 801, 'month': 'new'};
    await controller.refresh();
    expect(notices, hasLength(3));
  });

  test('临时链接一次只提交所选文件的名称和稳定副本，携带期限、次数和独立取件码开关', () async {
    await start();
    final file = snapshotFile(name: '目录/照片.png', size: 2, bytes: [7, 8]);
    hook = (op, args) async {
      if (op == 'share') return 'link';
      return snapshot;
    };
    expect(await controller.share(file, ttl: 3600, times: 3, pin: true), 'link');
    final data = calls.singleWhere((c) => c['op'] == 'share');
    expect(data['name'], '照片.png');
    expect(data['ttl'], 3600);
    expect(data['times'], 3);
    expect(data['pin'], true);
    final source = File(data.string('path'));
    expect(await source.readAsBytes(), [7, 8]);
    expect(path.isWithin(controller.store.sources.path, source.path), true);
    snapshot = {...snapshot, 'online': false};
    await controller.refresh();
    await expectLater(controller.share(file, ttl: 900, times: 1, pin: false), throwsA(isA<RemoteError>()));
    expect(calls.where((c) => c['op'] == 'share'), hasLength(1));
  });

  test('临时链接耗尽后为最后一段续传保留副本，内核解除保留才清理', () async {
    await start();
    final draft = RemoteDraft(
      kind: 'share',
      files: [
        snapshotFile(name: 'a.png', size: 2, bytes: [2, 3]),
      ],
    );
    final source = File(((await controller.store.prepare(draft))['files'] as List).single['path']);
    Future<void> snapshotLink(bool keep) async {
      snapshot = {
        ...snapshot,
        'links': [
          {'id': 'link', 'clientId': draft.clientId, 'left': 0, 'state': 'empty', 'retainSource': keep},
        ],
      };
      await controller.refresh();
    }

    await snapshotLink(true);
    await controller.store.reconcileSources(controller.state);
    expect(source.readAsBytesSync(), [2, 3]);
    await snapshotLink(false);
    for (var retry = 0; retry < 50 && source.existsSync(); retry++) {
      await Future<void>.delayed(const Duration(milliseconds: 10));
    }
    expect(source.existsSync(), false);
  });

  test('后台任务以 clientId 重试时不重复创建源文件，绑定代次传入内核', () async {
    await start();
    final image = snapshotFile(name: '照片.png', size: 1, bytes: [1]);
    final draft = RemoteDraft(files: [image], kind: 'realtimeImage', text: '配文');
    const key = 'remote:phone:first';
    expect(await controller.send(key, draft), 'id');
    final first = calls.singleWhere((c) => c['op'] == 'send');
    expect(first['binding'], 'first');
    expect(first['text'], '配文');
    final file = File((first['files'] as List).single['path']);
    expect(file.readAsBytesSync(), [1]);
    expect(path.isWithin(controller.store.engine.path, file.path), false);
    snapshot = {
      ...snapshot,
      'tasks': [
        {'id': 'id', 'peer': 'phone', 'clientId': draft.clientId, 'phase': 'failed'},
      ],
    };
    await controller.refresh();
    expect(await controller.send(key, draft), 'id');
    expect(calls.where((c) => c['op'] == 'send'), hasLength(1));
    expect(calls.where((c) => c['op'] == 'resume'), hasLength(1));
  });
}
