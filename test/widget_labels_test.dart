import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:net_pulse/core/l10n/app_strings.dart';
import 'package:net_pulse/features/widgets/widget_bridge.dart';

/// The widgets — the Mac's (Swift) and Android's (Kotlin) — ask for their
/// words by key; the app (Dart) supplies them. A key missing on the Dart
/// side would quietly fall back to English, so this keeps the lists in step.
void main() {
  Set<String> keysIn(String path, RegExp pattern) =>
      pattern.allMatches(File(path).readAsStringSync()).map((m) => m[1]!).toSet();

  void expectSupplied(Set<String> used) {
    expect(used, isNotEmpty);
    for (final locale in AppLocale.values) {
      final labels = widgetLabels(AppStrings.of(locale));
      expect(labels.keys.toSet(), containsAll(used), reason: '$locale');
      expect(labels.values.where((v) => v.trim().isEmpty), isEmpty, reason: '$locale');
    }
  }

  test('every label the Mac widgets use is supplied in every language', () {
    expectSupplied(keysIn('macos/NovaWidgets/NovaWidgets.swift', RegExp(r'label\("(\w+)"')));
  });

  test('every label the Android widgets use is supplied in every language', () {
    // d.label("testing", …) and NovaWidgets.label(this, "scanning", …).
    final pattern = RegExp(r'label\((?:\w+, )?"(\w+)"');
    const dir = 'android/app/src/main/kotlin/com/example/net_pulse';
    expectSupplied({
      ...keysIn('$dir/NovaWidgets.kt', pattern),
      ...keysIn('$dir/NovaTasks.kt', pattern),
      // The phase of a running test, looked up by name.
      'ping', 'download', 'upload',
    });
  });
}
