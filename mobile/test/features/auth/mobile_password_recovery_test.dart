import 'dart:async';
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:ruta_fija_conductor/app/ruta_fija_theme.dart';
import 'package:ruta_fija_conductor/core/network/mobile_api_exception.dart';
import 'package:ruta_fija_conductor/core/session/mobile_session_controller.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_password_recovery_repository.dart';
import 'package:ruta_fija_conductor/features/auth/presentation/mobile_login_page.dart';

import '../../support/mobile_fakes.dart';

const _prefix = 'mobile-password-recovery-';
const _oldCode = '123456';
const _validCode = '654321';
const _password = '  Nueva clave 🔑 de prueba  ';
const _codeInvalid = MobileApiException(
  status: 400,
  code: 'PASSWORD_RECOVERY_INVALID',
  message: 'Forbidden backend details',
);
const _notConfirmed = MobileNetworkException('Forbidden transport details');

Finder _control(String id) => find.byKey(Key('$_prefix$id'));

final class _Gateway implements MobilePasswordRecoveryGateway {
  final emails = <String>[];
  final checks = <(String, String)>[];
  final resets = <(String, String, String)>[];
  Completer<String>? pendingRequest;
  Object? requestError;
  Object? verifyError;
  Object? resetError;

  @override
  Future<String> requestCode({required String email}) async {
    emails.add(email);
    if (requestError case final error?) throw error;
    if (pendingRequest case final request?) return request.future;
    return 'challenge-${emails.length}';
  }

  @override
  Future<String> verifyCode({
    required String challengeId,
    required String code,
  }) async {
    checks.add((challengeId, code));
    if (verifyError case final error?) throw error;
    if (code != _validCode) throw _codeInvalid;
    return 'temporary-token';
  }

  @override
  Future<void> resetPassword({
    required String challengeId,
    required String resetToken,
    required String newPassword,
  }) async {
    resets.add((challengeId, resetToken, newPassword));
    if (resetError case final error?) throw error;
  }
}

Future<void> _tap(WidgetTester tester, Finder control) async {
  await tester.ensureVisible(control);
  await tester.tap(control);
  await tester.pumpAndSettle();
}

Future<void> _enter(WidgetTester tester, String name, String value) async {
  final field = _control(name);
  await tester.ensureVisible(field);
  await tester.enterText(field, value);
  await tester.pumpAndSettle();
}

Future<MobileSessionController> _pumpLogin(
  WidgetTester tester,
  _Gateway gateway, {
  GlobalKey? boundary,
  ThemeData? theme,
  FakeMobileAuthGateway? auth,
  InMemoryRefreshTokenStore? store,
}) async {
  tester.view.physicalSize = const Size(393, 852);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  final session = MobileSessionController(
    authGateway: auth ?? FakeMobileAuthGateway(),
    tokenStore: store ?? InMemoryRefreshTokenStore(),
  );
  await session.restore();
  addTearDown(session.dispose);
  await tester.pumpWidget(
    RepaintBoundary(
      key: boundary,
      child: MaterialApp(
        debugShowCheckedModeBanner: false,
        theme: theme ?? RutaFijaTheme.light(),
        home: MobileLoginPage(
          sessionController: session,
          passwordRecoveryGateway: gateway,
          conductorRecoveryGateway: FakeMobileConductorRecoveryGateway(),
          conductorOnboardingGateway: FakeMobileConductorOnboardingGateway(),
          applicantAccessGateway: FakeMobileApplicantAccessGateway(),
        ),
      ),
    ),
  );
  return session;
}

Future<void> _request(WidgetTester tester) async {
  await _tap(tester, _control('open'));
  await _enter(tester, 'email', 'sintetico@example.invalid');
  await _tap(tester, _control('submit'));
}

Future<void> _validVerification(WidgetTester tester) async {
  await _enter(tester, 'code', _validCode);
  await _tap(tester, _control('submit'));
}

Future<void> _matchingPassword(WidgetTester tester) async {
  await _enter(tester, 'password', _password);
  await _enter(tester, 'confirmation', _password);
}

ThemeData _captureTheme() {
  final theme = RutaFijaTheme.light();
  final text = theme.textTheme.apply(fontFamily: 'Roboto');
  final button = theme.filledButtonTheme.style!;
  return theme.copyWith(
    textTheme: text,
    filledButtonTheme: FilledButtonThemeData(
      style: button.copyWith(
        textStyle: WidgetStateProperty.resolveWith(
          (states) => text.labelLarge!.merge(button.textStyle?.resolve(states)),
        ),
      ),
    ),
  );
}

void main() {
  testWidgets('Recuperación por correo, validación y retorno sin sesión', (
    tester,
  ) async {
    final gateway = _Gateway();
    final auth = FakeMobileAuthGateway();
    final store = InMemoryRefreshTokenStore();
    final session = await _pumpLogin(tester, gateway, auth: auth, store: store);

    expect(find.text('¿Olvidaste tu contraseña?'), findsOneWidget);
    expect(find.text('Completar recuperación autorizada'), findsOneWidget);
    await _tap(tester, _control('open'));
    await _enter(tester, 'email', 'correo-inválido');
    await _tap(tester, _control('submit'));
    expect(find.text('Ingrese un correo válido.'), findsOneWidget);
    expect(gateway.emails, isEmpty);

    gateway.pendingRequest = Completer<String>();
    await _enter(tester, 'email', 'sintetico@example.invalid');
    await _tap(tester, _control('submit'));
    expect(find.text('Procesando…'), findsOneWidget);
    expect(tester.widget<FilledButton>(_control('submit')).onPressed, isNull);
    expect(gateway.emails.length, 1);
    gateway.pendingRequest!.complete('challenge-1');
    await tester.pumpAndSettle();

    expect(find.textContaining('Si existe una cuenta'), findsOneWidget);
    expect(find.textContaining('vence en cinco minutos'), findsOneWidget);
    expect(tester.widget<TextButton>(_control('resend')).onPressed, isNull);
    await _enter(tester, 'code', '12');
    await _tap(tester, _control('submit'));
    expect(find.text('Ingrese los seis dígitos del código.'), findsOneWidget);
    expect(gateway.checks, isEmpty);
    await _enter(tester, 'code', _oldCode);
    await _tap(tester, _control('submit'));
    expect(
      find.textContaining('El código no es válido o ya venció'),
      findsOneWidget,
    );
    expect(find.textContaining('Forbidden'), findsNothing);

    await _validVerification(tester);
    expect(gateway.checks.length, 2);
    expect(
      find
          .byType(EditableText)
          .evaluate()
          .every((element) => (element.widget as EditableText).obscureText),
      isTrue,
    );
    await _tap(tester, find.byTooltip('Mostrar contraseñas'));
    expect(
      find
          .byType(EditableText)
          .evaluate()
          .every((element) => !(element.widget as EditableText).obscureText),
      isTrue,
    );
    await _tap(tester, find.byTooltip('Ocultar contraseñas'));

    await _enter(tester, 'password', 'breve');
    await _tap(tester, _control('submit'));
    expect(find.text('Use al menos 12 caracteres.'), findsOneWidget);
    await _enter(tester, 'password', 'á' * 37);
    await _tap(tester, _control('submit'));
    expect(find.text('La contraseña supera los 72 bytes.'), findsOneWidget);
    await _enter(tester, 'password', ' ' * 12);
    await _tap(tester, _control('submit'));
    expect(
      find.text('Incluya un carácter distinto de espacio.'),
      findsOneWidget,
    );
    await _enter(tester, 'password', _password);
    await _enter(tester, 'confirmation', 'Otra clave de prueba');
    await _tap(tester, _control('submit'));
    expect(find.text('Las contraseñas deben coincidir.'), findsOneWidget);
    expect(gateway.resets, isEmpty);

    await _matchingPassword(tester);
    await _tap(tester, _control('submit'));
    expect(gateway.resets.single, (
      'challenge-1',
      'temporary-token',
      _password,
    ));
    expect(find.textContaining('Contraseña actualizada.'), findsOneWidget);
    expect(auth.loginCalls, 0);
    expect(await store.readRefreshToken(), isNull);
    expect(session.state.status, MobileSessionStatus.unauthenticated);
    await _tap(tester, _control('back'));
    expect(find.text('Iniciar sesión'), findsOneWidget);
    expect(find.text('Completar recuperación autorizada'), findsOneWidget);
  });

  testWidgets('Vencimiento y renovación manual después de 60 segundos', (
    tester,
  ) async {
    final gateway = _Gateway();
    await _pumpLogin(tester, gateway);
    await _request(tester);
    await tester.pump(const Duration(seconds: 59));
    expect(tester.widget<TextButton>(_control('resend')).onPressed, isNull);
    await tester.pump(const Duration(seconds: 1));
    expect(tester.widget<TextButton>(_control('resend')).onPressed, isNotNull);
    expect(gateway.emails.length, 1);
    await tester.pump(const Duration(minutes: 4));
    expect(find.text('El código venció. Solicite uno nuevo.'), findsOneWidget);
    expect(tester.widget<FilledButton>(_control('submit')).onPressed, isNull);
    expect(gateway.emails.length, 1);

    await _tap(tester, _control('resend'));
    expect(gateway.emails.length, 2);
    expect(tester.widget<TextButton>(_control('resend')).onPressed, isNull);
    await _validVerification(tester);
    expect(gateway.checks.single.$1, 'challenge-2');
    await _tap(tester, _control('back'));
  });

  testWidgets('Red incierta durante solicitud y verificación', (tester) async {
    final gateway = _Gateway()..requestError = _notConfirmed;
    await _pumpLogin(tester, gateway);
    await _request(tester);
    expect(
      find.textContaining('No se pudo confirmar la solicitud'),
      findsOneWidget,
    );
    expect(find.textContaining('Si existe una cuenta'), findsNothing);
    expect(tester.widget<FilledButton>(_control('submit')).onPressed, isNull);

    gateway.requestError = null;
    await tester.pump(const Duration(seconds: 60));
    await _tap(tester, _control('submit'));
    gateway.verifyError = _notConfirmed;
    await _validVerification(tester);
    expect(
      find.textContaining('No se pudo confirmar la verificación'),
      findsOneWidget,
    );
    expect(tester.widget<FilledButton>(_control('submit')).onPressed, isNull);
    expect(gateway.checks.length, 1);
    expect(find.textContaining('Forbidden'), findsNothing);
    await _tap(tester, _control('back'));
    await _tap(tester, _control('open'));
    expect(
      tester.widget<TextFormField>(_control('email')).controller!.text,
      isEmpty,
    );
  });

  testWidgets('Rechazo de política y resultado incierto durante el cambio', (
    tester,
  ) async {
    final gateway = _Gateway();
    await _pumpLogin(tester, gateway);
    await _request(tester);
    await _validVerification(tester);
    gateway.resetError = const MobileApiException(
      status: 400,
      code: 'PASSWORD_RECOVERY_PASSWORD_POLICY',
      message: 'Forbidden password details',
    );
    await _matchingPassword(tester);
    await _tap(tester, _control('submit'));
    expect(
      find.textContaining(
        'Use al menos 12 caracteres y un máximo de 72 bytes en UTF-8.',
      ),
      findsNWidgets(2),
    );
    expect(
      tester.widget<TextFormField>(_control('password')).controller!.text,
      isEmpty,
    );

    gateway.resetError = _notConfirmed;
    await _matchingPassword(tester);
    await _tap(tester, _control('submit'));
    expect(
      find.textContaining('No se pudo confirmar el cambio.'),
      findsOneWidget,
    );
    expect(find.textContaining('Contraseña actualizada.'), findsNothing);
    expect(find.textContaining('Forbidden'), findsNothing);
    expect(_control('submit'), findsNothing);
    expect(gateway.resets.length, 2);
    await _tap(tester, _control('back'));
  });

  final evidenceDir = Platform.environment['RF_O04_MOBILE_EVIDENCE_DIR'];
  final fonts = Platform.environment['RF_O04_MATERIAL_FONTS'];
  testWidgets('Capturas Flutter de los estados de recuperación', (
    tester,
  ) async {
    final boundary = GlobalKey();
    Future<void> save(String stage) async {
      final render =
          boundary.currentContext!.findRenderObject()! as RenderRepaintBoundary;
      await tester.runAsync(() async {
        final image = await render.toImage();
        try {
          final bytes = await image.toByteData(format: ui.ImageByteFormat.png);
          await File('$evidenceDir/despues-flutter-$stage.png')
              .writeAsBytes(bytes!.buffer.asUint8List());
        } finally {
          image.dispose();
        }
      });
    }

    await tester.runAsync(() async {
      final roboto = FontLoader('Roboto');
      for (final weight in ['regular', 'medium', 'bold']) {
        roboto.addFont(
          File('$fonts/roboto-$weight.ttf')
              .readAsBytes()
              .then(ByteData.sublistView),
        );
      }
      await roboto.load();
      final material = FontLoader('MaterialIcons');
      material.addFont(
        File('$fonts/materialicons-regular.otf')
            .readAsBytes()
            .then(ByteData.sublistView),
      );
      await material.load();
    });
    await _pumpLogin(
      tester,
      _Gateway(),
      boundary: boundary,
      theme: _captureTheme(),
    );
    await tester.pumpAndSettle();
    await save('login');
    await _tap(tester, _control('open'));
    await save('solicitud');
    await _enter(tester, 'email', 'sintetico@example.invalid');
    await _tap(tester, _control('submit'));
    await save('codigo');
    await _validVerification(tester);
    await save('nueva-contrasena');
    await _matchingPassword(tester);
    await _tap(tester, _control('submit'));
    await save('confirmacion');
  }, skip: evidenceDir == null || fonts == null);
}
