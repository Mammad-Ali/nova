import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../data/lan_scan_engine.dart';
import '../domain/known_device.dart';
import '../domain/lan_device.dart';
import 'known_devices_provider.dart';
import 'lan_scan_provider.dart';

/// The network at a glance, for the Network widget.
class NetworkSummary {
  const NetworkSummary({required this.online, required this.at, this.newest});

  /// Devices that answered the last scan, this machine included.
  final int online;

  /// When that scan finished.
  final DateTime at;

  /// The most recently found device among those that are new (first seen
  /// in the last day), if any.
  final KnownDevice? newest;
}

/// Keeps [NetworkSummary] current: a quiet scan every half hour while Nova
/// runs — on Android only while a Network widget is on the home screen,
/// since a scan costs a phone battery — plus every scan the user or the
/// widget's button runs in the meantime. The last summary is kept, so the
/// widget has one straight after Nova starts.
final networkWatchProvider =
    NotifierProvider<NetworkWatchNotifier, NetworkSummary?>(NetworkWatchNotifier.new);

class NetworkWatchNotifier extends Notifier<NetworkSummary?> {
  static const _every = Duration(minutes: 30);
  static const _key = 'network_summary_v1';
  static const _widgets = MethodChannel('net_pulse/widgets');

  LanScanEngine? _engine;
  Future<void>? _scanning;

  @override
  NetworkSummary? build() {
    final watched = !kIsWeb &&
        (defaultTargetPlatform == TargetPlatform.macOS || defaultTargetPlatform == TargetPlatform.android);
    if (watched) {
      // The first one waits a little: Nova has enough to do at launch.
      final first = Timer(const Duration(minutes: 1), _scheduled);
      final timer = Timer.periodic(_every, (_) => _scheduled());
      ref.onDispose(() {
        first.cancel();
        timer.cancel();
        _engine?.cancel();
      });
      _restore();
    }
    return null;
  }

  Future<void> _scheduled() async {
    if (defaultTargetPlatform == TargetPlatform.android && !await _widgetShown()) return;
    await scanNow();
  }

  /// Scans now, or joins the scan under way, and records the result.
  Future<void> scanNow() => _scanning ??= _scan().whenComplete(() => _scanning = null);

  Future<void> _scan() async {
    final engine = _engine = LanScanEngine();
    try {
      final vendors = await loadVendors();
      LanScanUpdate? last;
      await for (final update in engine.run()) {
        last = update;
      }
      if (last == null || last.failure != null || !ref.mounted) return;
      await publish([
        for (final device in last.devices) device.copyWith(vendor: vendors[device.macPrefix]),
      ]);
    } catch (_) {
      // Next time, then.
    } finally {
      _engine = null;
    }
  }

  /// Records a finished scan — this one's or the user's — and sums it up.
  Future<void> publish(List<LanDevice> devices) async {
    final known = ref.read(knownDevicesProvider.notifier);
    await known.recordScan(devices);
    if (!ref.mounted) return;
    final now = DateTime.now();
    final everyone = ref.read(knownDevicesProvider);
    final fresh = [
      for (final device in devices)
        if (everyone[deviceId(device)] case final k? when !device.isSelf && k.isNew(now)) k,
    ]..sort((a, b) => b.firstSeen.compareTo(a.firstSeen));
    final summary = NetworkSummary(online: devices.length, at: now, newest: fresh.firstOrNull);
    state = summary;
    unawaited(_save(summary));
  }

  Future<bool> _widgetShown() async {
    try {
      return await _widgets.invokeMethod<bool>('has', 'network') ?? false;
    } catch (_) {
      return false;
    }
  }

  Future<void> _save(NetworkSummary summary) async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final newest = summary.newest;
      await prefs.setString(
        _key,
        jsonEncode({
          'online': summary.online,
          'at': summary.at.millisecondsSinceEpoch,
          if (newest != null) ...{'newestId': newest.id, 'newest': newest.toJson()},
        }),
      );
    } catch (_) {}
  }

  Future<void> _restore() async {
    try {
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString(_key);
      // A scan that finished meanwhile is newer.
      if (raw == null || !ref.mounted || state != null) return;
      final json = jsonDecode(raw) as Map<String, dynamic>;
      final newest = json['newest'];
      final newestId = json['newestId'];
      state = NetworkSummary(
        online: (json['online'] as num).toInt(),
        at: DateTime.fromMillisecondsSinceEpoch((json['at'] as num).toInt()),
        newest: newest is Map<String, dynamic> && newestId is String
            ? KnownDevice.fromJson(newestId, newest)
            : null,
      );
    } catch (_) {
      // Nothing saved yet, or from an older Nova: the next scan fills in.
    }
  }
}
