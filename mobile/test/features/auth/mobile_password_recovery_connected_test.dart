import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' show Request, Response;
import 'package:http/io_client.dart';
import 'package:ruta_fija_conductor/app/ruta_fija_environment.dart';
import 'package:ruta_fija_conductor/app/ruta_fija_theme.dart';
import 'package:ruta_fija_conductor/core/network/mobile_api_client.dart';
import 'package:ruta_fija_conductor/core/session/mobile_session_controller.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_applicant_access_repository.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_auth_repository.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_conductor_onboarding_repository.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_conductor_recovery_repository.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_password_recovery_repository.dart';
import 'package:ruta_fija_conductor/features/auth/presentation/mobile_login_page.dart';

import '../../support/mobile_fakes.dart' show InMemoryRefreshTokenStore;

Finder _recovery(String control) =>
    find.byKey(Key('mobile-password-recovery-$control'));

bool _loopback(Uri uri, {required String scheme, required String path}) =>
    uri.scheme == scheme &&
    uri.host == '127.0.0.1' &&
    uri.port > 0 &&
    uri.port <= 65535 &&
    uri.userInfo.isEmpty &&
    !uri.hasQuery &&
    !uri.hasFragment &&
    uri.path == path;

void main() {
  final env = Platform.environment;
  final apiBase = env['RF_O04_MOBILE_API_BASE'];
  test('El fixture acepta el puerto HTTPS predeterminado de loopback', () {
    expect(
      _loopback(
        Uri.parse('https://127.0.0.1:443/fixture'),
        scheme: 'https',
        path: '/fixture',
      ),
      isTrue,
    );
  });

  testWidgets('Orden 04, Flutter y API reales con correo simulado TLS', (
    tester,
  ) async {
    final apiUri = Uri.parse(apiBase!);
    final fixtureUri = Uri.parse(env['RF_O04_FIXTURE_URL']!);
    if (!_loopback(apiUri, scheme: 'http', path: '/api/v1') ||
        !_loopback(fixtureUri, scheme: 'https', path: '/fixture')) {
      throw StateError('La prueba conectada exige URL locales aisladas.');
    }

    final initialSerial = int.parse(env['RF_O04_FIXTURE_SERIAL']!);
    final email = env['RF_O04_MOBILE_EMAIL']!;
    final oldPassword = env['RF_O04_MOBILE_OLD_PASSWORD']!;
    final newPassword = env['RF_O04_MOBILE_NEW_PASSWORD']!;
    final previousOverrides = HttpOverrides.current;
    HttpOverrides.global = null;
    final http = IOClient(HttpClient());
    final tls = SecurityContext(withTrustedRoots: false)
      ..setTrustedCertificates(env['RF_O04_FIXTURE_CERT']!);
    final fixture = IOClient(HttpClient(context: tls));
    final api = MobileApiClient(
      httpClient: http,
      environment: RouteFijaEnvironment.fromApiBaseUrl(apiUri.toString()),
    );
    final store = InMemoryRefreshTokenStore();
    final session = MobileSessionController(
      authGateway: MobileAuthRepository(api),
      tokenStore: store,
    );

    addTearDown(() {
      session.dispose();
      http.close();
      fixture.close();
      HttpOverrides.global = previousOverrides;
      tester.view.resetPhysicalSize();
      tester.view.resetDevicePixelRatio();
    });
    tester.view.physicalSize = const Size(393, 852);
    tester.view.devicePixelRatio = 1;

    Future<void> waitFor(bool Function() condition, String phase) async {
      for (var i = 0; i < 150; i++) {
        await tester.runAsync(
          () => Future<void>.delayed(const Duration(milliseconds: 100)),
        );
        await tester.pump(const Duration(milliseconds: 20));
        if (condition()) return;
      }
      throw StateError('La pantalla no alcanzó el estado esperado: $phase.');
    }

    Future<void> tap(Finder finder) async {
      await tester.ensureVisible(finder);
      await tester.runAsync(() async {
        await tester.tap(finder);
        await Future<void>.delayed(const Duration(milliseconds: 30));
      });
      // Complete the navigation animation without waiting on a network spinner
      // in fake time. The caller polls for the actual server-driven state.
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 400));
    }

    Future<void> enter(Finder finder, String text) async {
      await tester.ensureVisible(finder);
      await tester.enterText(finder, text);
      await tester.pump();
    }

    Future<String> readFixtureCode() async {
      for (var i = 0; i < 40; i++) {
        final request = Request('GET', fixtureUri)
          ..followRedirects = false
          ..headers['fixture-key'] = env['RF_O04_FIXTURE_KEY']!;
        final response = await fixture
            .send(request)
            .then(Response.fromStream)
            .timeout(const Duration(seconds: 3));
        if (response.statusCode == 200) {
          final match = RegExp(r'^(\d+)\|(\d{6})$')
              .firstMatch(response.body.trim());
          if (match == null && response.body.trim() != '0') {
            throw StateError('Formato de fixture inesperado.');
          }
          if (match != null && int.parse(match.group(1)!) > initialSerial) {
            return match.group(2)!;
          }
        } else if (response.statusCode != 404) {
          throw StateError('No se pudo leer el fixture TLS.');
        }
        await Future<void>.delayed(const Duration(milliseconds: 150));
      }
      throw StateError('El fixture TLS no recibió un código nuevo.');
    }

    await session.restore();
    await tester.pumpWidget(
      MaterialApp(
        theme: RutaFijaTheme.light(),
        home: MobileLoginPage(
          sessionController: session,
          passwordRecoveryGateway: MobilePasswordRecoveryRepository(api),
          conductorRecoveryGateway: MobileConductorRecoveryRepository(api),
          conductorOnboardingGateway: MobileConductorOnboardingRepository(api),
          applicantAccessGateway: MobileApplicantAccessRepository(api),
        ),
      ),
    );
    await tap(_recovery('open'));
    await enter(_recovery('email'), email);
    await tap(_recovery('submit'));
    await waitFor(
      () => _recovery('code').evaluate().isNotEmpty,
      'solicitud aceptada',
    );
    expect(find.textContaining('Si existe una cuenta'), findsOneWidget);
    final otp = await tester.runAsync(readFixtureCode);
    if (otp == null) {
      throw StateError('La lectura del fixture no devolvió código.');
    }
    final invalid = otp == '000000' ? '999999' : '000000';
    await enter(_recovery('code'), invalid);
    await tap(_recovery('submit'));
    await waitFor(
      () => find
          .textContaining('El código no es válido o ya venció')
          .evaluate()
          .isNotEmpty,
      'rechazo de código',
    );
    await enter(_recovery('code'), otp);
    await tap(_recovery('submit'));
    await waitFor(
      () => _recovery('password').evaluate().isNotEmpty,
      'código válido',
    );
    await enter(_recovery('password'), newPassword);
    await enter(_recovery('confirmation'), newPassword);
    await tap(_recovery('submit'));
    await waitFor(
      () =>
          find.textContaining('Contraseña actualizada.').evaluate().isNotEmpty,
      'cambio confirmado',
    );
    expect(session.state.status, MobileSessionStatus.unauthenticated);
    expect(await store.readRefreshToken(), isNull);
    await tap(_recovery('back'));
    expect(find.text('Completar recuperación autorizada'), findsOneWidget);

    final loginFields = find.byType(TextFormField);
    final submitLogin = find.byKey(const Key('mobile-login-submit'));
    await enter(loginFields.at(0), email);
    await enter(loginFields.at(1), oldPassword);
    await tap(submitLogin);
    await waitFor(
      () => find
          .text('El correo o la contraseña no son correctos.')
          .evaluate()
          .isNotEmpty,
      'rechazo de contraseña anterior',
    );
    expect(await store.readRefreshToken(), isNull);

    await enter(loginFields.at(0), email);
    await enter(loginFields.at(1), newPassword);
    await tap(submitLogin);
    await waitFor(
      () => session.state.status == MobileSessionStatus.authenticated,
      'inicio de sesión con contraseña nueva',
    );
    expect((await store.readRefreshToken())?.isNotEmpty, isTrue);
    await tester.runAsync(session.logout);
    expect(session.state.status, MobileSessionStatus.unauthenticated);
    expect(await store.readRefreshToken(), isNull);
    await tester.pumpWidget(const SizedBox.shrink());
  }, skip: apiBase == null);
}
