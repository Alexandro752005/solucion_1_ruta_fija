import '../../../core/network/mobile_api_client.dart';
import '../../../core/network/mobile_api_exception.dart';

abstract interface class MobilePasswordRecoveryGateway {
  Future<String> requestCode({required String email});

  Future<String> verifyCode({
    required String challengeId,
    required String code,
  });

  Future<void> resetPassword({
    required String challengeId,
    required String resetToken,
    required String newPassword,
  });
}

final class MobilePasswordRecoveryRepository
    implements MobilePasswordRecoveryGateway {
  MobilePasswordRecoveryRepository(this._apiClient);

  static const _path = 'auth/password-recovery';
  static final _uuid = RegExp(
    r'^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$',
    caseSensitive: false,
  );

  final MobileApiClient _apiClient;

  @override
  Future<String> requestCode({required String email}) async {
    final response = await _apiClient.postObject('$_path/request', {
      'email': email.trim(),
      'platform': 'MOBILE',
    }, authenticated: false);
    final challengeId = response['challengeId'];
    if (challengeId is! String || !_uuid.hasMatch(challengeId)) {
      throw const MobileNetworkException(
        'Ruta Fija devolvió una respuesta de recuperación no válida.',
      );
    }
    return challengeId;
  }

  @override
  Future<String> verifyCode({
    required String challengeId,
    required String code,
  }) async {
    final response = await _apiClient.postObject('$_path/verify', {
      'challengeId': challengeId,
      'code': code,
    }, authenticated: false);
    final resetToken = response['resetToken'];
    if (resetToken is! String || resetToken.trim().isEmpty) {
      throw const MobileNetworkException(
        'Ruta Fija devolvió una autorización de recuperación no válida.',
      );
    }
    return resetToken;
  }

  @override
  Future<void> resetPassword({
    required String challengeId,
    required String resetToken,
    required String newPassword,
  }) => _apiClient.postNoContent(
    '$_path/reset',
    {
      'challengeId': challengeId,
      'resetToken': resetToken,
      'newPassword': newPassword,
    },
    authenticated: false,
    requireNoContentStatus: true,
  );
}
