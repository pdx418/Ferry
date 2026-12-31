import 'dart:async';
import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:isolate';

import 'package:ffi/ffi.dart';
import 'package:localsend_app/provider/remote/windows_key.dart';
import 'package:path/path.dart' as path;

typedef RemoteJson = Map<String, dynamic>;
typedef RemoteCall = Future<Object?> Function(String op, [RemoteJson parameters]);

class RemoteError implements Exception {
  final String message;
  const RemoteError(this.message);

  @override
  String toString() => message;
}

String remoteError(Object error) => switch (error) {
  RemoteError() => error.message,
  FileSystemException() => '无法读写本机文件，请检查保存目录、权限和剩余空间。',
  _ => '远程操作失败，请检查连接并重试。',
};

typedef _CallNative = Pointer<Utf8> Function(Pointer<Utf8>);
typedef _FreeNative = Void Function(Pointer<Utf8>);

/// 将完整请求和敏感返回值限制在短生命周期中，不向日志转发格式异常或原始数据。
Object? decodeRemoteResponse(String raw) {
  try {
    final result = jsonDecode(raw) as RemoteJson;
    if (result['ok'] == true) return result['data'];
    if (result['ok'] == false && result['error'] is String) throw RemoteError(result['error'] as String);
  } on RemoteError {
    rethrow;
  } catch (_) {
    // FormatException 可能携带原始输入。
  }
  throw const RemoteError('无法识别远程服务的响应，请检查 Ferry 版本。');
}

class _Native {
  final DynamicLibrary library;
  late final _CallNative call = library.lookupFunction<_CallNative, _CallNative>('ferry_remote_call');
  late final void Function(Pointer<Utf8>) free = library.lookupFunction<_FreeNative, void Function(Pointer<Utf8>)>('ferry_remote_free');

  _Native(String dll) : library = DynamicLibrary.open(dll);

  Object? execute(RemoteJson request) {
    if (request['op'] == 'init') {
      try {
        request['master'] = readWindowsMaster(Directory(request['root'] as String));
      } on FormatException catch (e) {
        throw RemoteError(e.message);
      } catch (_) {
        throw const RemoteError('无法在本机安全保存远程密钥，请检查用户目录权限。');
      }
    }
    final input = jsonEncode(request).toNativeUtf8();
    try {
      // 先查找释放函数，避免旧版本库缺少符号时泄漏返回的指针。
      final release = free;
      final output = call(input);
      if (output == nullptr) throw const RemoteError('远程服务没有响应。');
      try {
        return decodeRemoteResponse(output.toDartString());
      } finally {
        release(output);
      }
    } finally {
      final buffer = input.cast<Uint8>().asTypedList(input.length);
      buffer.fillRange(0, buffer.length, 0);
      malloc.free(input);
    }
  }
}

const _missingLibrary = RemoteError('无法加载远程服务，请检查 Ferry 程序和网络库版本是否一致。');

Object? _longCall(String dll, RemoteJson request) {
  try {
    final api = _Native(dll);
    try {
      return api.execute(request);
    } finally {
      api.library.close();
    }
  } on RemoteError {
    rethrow;
  } catch (_) {
    throw _missingLibrary;
  }
}

// 高频快照和普通命令共用后台线程。账号、域名核验和部署单独执行，期间仍能查看进度、取消部署。
void _runBridge((SendPort, String) boot) {
  final (out, dll) = boot;
  final input = ReceivePort();
  _Native? loaded;
  try {
    loaded = _Native(dll);
    loaded.call;
    loaded.free;
  } catch (_) {
    loaded?.library.close();
    input.close();
    out.send(_missingLibrary);
    return;
  }
  final native = loaded;
  out.send(input.sendPort);
  input.listen((message) {
    if (message == null) {
      input.close();
      native.library.close();
      return;
    }
    final (number, request) = message as (int, RemoteJson);
    try {
      out.send((number, native.execute(request)));
    } on RemoteError catch (e) {
      out.send((number, e));
    } catch (_) {
      out.send((number, const RemoteError('远程服务暂时不可用，请重试。')));
    }
  });
}

class RemoteNativeBridge {
  final String dll;
  final _pending = <int, Completer<Object?>>{};
  int _serial = 0;
  Future<SendPort>? _starting;
  SendPort? _worker;

  RemoteNativeBridge({String? libraryPath}) : dll = libraryPath ?? path.join(path.dirname(Platform.resolvedExecutable), 'rust_lib_localsend_app.dll');

  Future<SendPort> _start() async {
    final messages = ReceivePort();
    final ready = Completer<SendPort>();
    try {
      await Isolate.spawn(_runBridge, (messages.sendPort, dll), onExit: messages.sendPort, debugName: 'FerryRemote');
    } catch (_) {
      messages.close();
      _starting = null;
      throw _missingLibrary;
    }
    messages.listen((message) {
      if (message == null || message is RemoteError) {
        messages.close();
        _worker = null;
        _starting = null;
        if (!ready.isCompleted) ready.completeError(_missingLibrary);
        for (final pending in _pending.values) {
          pending.completeError(const RemoteError('远程服务已停止。'));
        }
        _pending.clear();
      } else if (message is SendPort) {
        _worker = message;
        ready.complete(message);
      } else {
        final (number, data) = message as (int, Object?);
        final completer = _pending.remove(number);
        if (data is RemoteError) {
          completer?.completeError(data);
        } else {
          completer?.complete(data);
        }
      }
    });
    return ready.future;
  }

  Future<Object?> call(String op, [RemoteJson parameters = const {}]) async {
    final port = _worker ?? await (_starting ??= _start());
    final request = {...parameters, 'op': op};
    if (op == 'accounts' || op == 'zones' || op == 'deploy' || op == 'configureEmqx') {
      return _runLong(dll, request);
    }
    final number = ++_serial;
    final completer = _pending[number] = Completer<Object?>();
    try {
      port.send((number, request));
      return await completer.future;
    } finally {
      _pending.remove(number);
    }
  }

  static Future<Object?> _runLong(String dll, RemoteJson request) => Isolate.run(() => _longCall(dll, request), debugName: 'FerryDeploy');

  Future<void> close() async {
    if (_starting == null) return;
    final worker = await _starting!;
    try {
      await call('shutdown');
    } finally {
      worker.send(null);
    }
  }
}
