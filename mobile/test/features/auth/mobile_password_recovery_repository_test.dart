import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:ruta_fija_conductor/app/ruta_fija_environment.dart';
import 'package:ruta_fija_conductor/core/network/mobile_api_client.dart';
import 'package:ruta_fija_conductor/core/network/mobile_api_exception.dart';
import 'package:ruta_fija_conductor/features/auth/data/mobile_password_recovery_repository.dart';

const _challengeId = 'e6bb824b-dd54-40e4-b317-b6b81e02c5a6';
const _token = 'synthetic-reset-token';
const _password = ' Test password 🔒 ';

MobilePasswordRecoveryRepository _repository(
  Future<http.Response> Function(http.Request) handler,
) => MobilePasswordRecoveryRepository(
  MobileApiClient(
    httpClient: MockClient(handler),
    environment: RouteFijaEnvironment.fromApiBaseUrl(
      'http://127.0.0.1:8080/api/v1',
    ),
  ),
);

void main() {
  test(
    'Request, verification and reset use the public MOBILE contract',
    () async {
      final paths = <String>[];
      final repository = _repository((request) async {
        expect(request.method, 'POST');
        expect(request.headers['authorization'], isNull);
        expect(request.headers['cache-control'], 'no-store');
        expect(request.url.hasQuery, isFalse);
        expect(request.url.path, startsWith('/api/v1/auth/password-recovery/'));
        paths.add(request.url.pathSegments.last);
        final body = jsonDecode(request.body);
        switch (paths.last) {
          case 'request':
            expect(body, {
              'email': 'synthetic@example.invalid',
              'platform': 'MOBILE',
            });
            return http.Response(
              jsonEncode({'challengeId': _challengeId}),
              202,
            );
          case 'verify':
            expect(body, {'challengeId': _challengeId, 'code': '010203'});
            return http.Response(jsonEncode({'resetToken': _token}), 200);
          case 'reset':
            expect(body, {
              'challengeId': _challengeId,
              'resetToken': _token,
              'newPassword': _password,
            });
            return http.Response('', 204);
          default:
            throw StateError('Unexpected recovery path.');
        }
      });
      final challengeId = await repository.requestCode(
        email: ' synthetic@example.invalid ',
      );
      final token = await repository.verifyCode(
        challengeId: challengeId,
        code: '010203',
      );
      await repository.resetPassword(
        challengeId: challengeId,
        resetToken: token,
        newPassword: _password,
      );
      expect(paths, ['request', 'verify', 'reset']);
    },
  );

  test('Rejects malformed challenges, missing tokens and unexpected success status', () async {
    final repository = _repository(
      (request) async => switch (request.url.pathSegments.last) {
        'request' => http.Response('{"challengeId":"malformed"}', 202),
        'verify' => http.Response('{"resetToken":" "}', 200),
        _ => http.Response('{"message":"unexpected response"}', 200),
      },
    );
    final badResponse = throwsA(isA<MobileNetworkException>());
    await expectLater(
      repository.requestCode(email: 'synthetic@example.invalid'),
      badResponse,
    );
    await expectLater(
      repository.verifyCode(challengeId: _challengeId, code: '010203'),
      badResponse,
    );
    await expectLater(
      repository.resetPassword(
        challengeId: _challengeId,
        resetToken: _token,
        newPassword: _password,
      ),
      badResponse,
    );
  });

  test('Propagates the server rejection code', () async {
    final repository = _repository((request) async {
      return http.Response('{"code":"PASSWORD_RECOVERY_INVALID"}', 400);
    });
    await expectLater(
      repository.verifyCode(challengeId: _challengeId, code: '010203'),
      throwsA(
        isA<MobileApiException>().having(
          (error) => error.code,
          'code',
          'PASSWORD_RECOVERY_INVALID',
        ),
      ),
    );
  });
}
