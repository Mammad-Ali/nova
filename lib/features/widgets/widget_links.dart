import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../app/home_shell.dart';
import '../../shell/compact_mode.dart';
import '../../shell/tray_service.dart';
import '../call_check/presentation/call_check_sheet.dart';
import '../diagnose/presentation/diagnosis_sheet.dart';
import '../lan_scan/presentation/lan_scan_sheet.dart';
import '../lan_scan/presentation/network_watch_provider.dart';
import '../speedtest/presentation/providers/speedtest_provider.dart';
import 'widget_bridge.dart';

/// Carries out a tap on a widget. Each one arrives as a nova:// link
/// (NovaLinks in MainFlutterWindow.swift, NovaEngine.kt on Android):
///
///   nova://test   bring Nova forward and start a speed test
///   nova://call   … and start the call check
///   nova://cause  … and start "Find the cause"
///   nova://open   just bring Nova forward
///   nova://usage  … on the Monitor tab
///   nova://test?quiet=1
///                 start a speed test and stay out of the way: a widget's
///                 "Start test", whose result shows on the widget
///   nova://scan   scan the network quietly, for the Network widget
///
/// `bg=1` marks work an Android widget started with no window open
/// (NovaTasks.kt): Android hears when it is over, so it can stop.
///
/// A click can also launch Nova; its link then waits on the native side
/// until [listen] asks for it.
class WidgetLinks {
  WidgetLinks(this._ref, this._navigator);

  final WidgetRef _ref;
  final GlobalKey<NavigatorState> _navigator;

  static const _channel = MethodChannel('net_pulse/links');
  static const _widgets = MethodChannel('net_pulse/widgets');

  Future<void> listen() async {
    if (kIsWeb ||
        (defaultTargetPlatform != TargetPlatform.macOS && defaultTargetPlatform != TargetPlatform.android)) {
      return;
    }
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'open') await _handle(call.arguments as String);
    });
    try {
      final waiting = await _channel.invokeListMethod<String>('take') ?? const [];
      for (final link in waiting) {
        await _handle(link);
      }
    } on MissingPluginException {
      // A build without the widget extension.
    }
  }

  Future<void> _handle(String link) async {
    final uri = Uri.tryParse(link);
    final action = uri?.host;
    if (uri == null || action == null) return;
    final background = uri.queryParameters['bg'] == '1';

    // A test from a widget runs where Nova is — in the menu bar, or behind
    // other windows — without moving anything; the widget shows the result.
    if (action == 'test' && uri.queryParameters['quiet'] == '1') {
      if (!_ref.read(speedTestControllerProvider).isRunning) {
        _ref.read(speedTestControllerProvider.notifier).start();
      }
      if (background) unawaited(_report('test', _testOver));
      return;
    }

    // The Network widget's "Scan": its summary shows on the widget.
    if (action == 'scan') {
      final scan = _ref.read(networkWatchProvider.notifier).scanNow();
      if (background) unawaited(_report('scan', () => scan));
      return;
    }

    // Out of the menu-bar panel and onto the speed test, in front. On a
    // phone the tap itself brought Nova up.
    if (defaultTargetPlatform == TargetPlatform.macOS) {
      final compact = _ref.read(compactModeProvider.notifier);
      if (_ref.read(compactModeProvider)) await compact.exit();
      await TrayService.instance.showWindow();
    }
    // The traffic, apps and network widgets open on the Monitor tab, the
    // rest on the speed test.
    _ref.read(homeTabProvider.notifier).show(const {'usage', 'apps', 'lan'}.contains(action) ? 1 : 0);

    // Whatever sheet was open gives way to the one asked for.
    final navigator = _navigator.currentState;
    navigator?.popUntil((route) => route.isFirst);
    final context = _navigator.currentContext;

    switch (action) {
      case 'test':
        final test = _ref.read(speedTestControllerProvider);
        if (!test.isRunning) _ref.read(speedTestControllerProvider.notifier).start();
      case 'call':
        if (context != null && context.mounted) showCallCheckSheet(context, start: true);
      case 'cause':
        if (context != null && context.mounted) showDiagnosisSheet(context, start: true);
      case 'lan':
        if (context != null && context.mounted) showLanScanSheet(context);
      default:
        break; // "open", "usage", "apps": being in front is the whole point
    }
  }

  /// Until the running test is over: finished, failed or stopped.
  Future<void> _testOver() async {
    final giveUp = DateTime.now().add(const Duration(minutes: 3));
    while (_ref.read(speedTestControllerProvider).isRunning && DateTime.now().isBefore(giveUp)) {
      await Future<void>.delayed(const Duration(milliseconds: 500));
    }
  }

  /// Does [work] for a widget's button (Android): the widget gets the
  /// result straight away, then Android hears that [kind] is over.
  Future<void> _report(String kind, Future<void> Function() work) async {
    try {
      await work();
      await _ref.read(widgetBridgeProvider)?.flush();
    } catch (_) {
      // Over all the same.
    } finally {
      try {
        await _widgets.invokeMethod<void>('finished', kind);
      } catch (_) {}
    }
  }
}
