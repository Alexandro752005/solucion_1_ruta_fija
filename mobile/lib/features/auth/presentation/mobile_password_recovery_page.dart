import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../../core/network/mobile_api_exception.dart';
import '../data/mobile_password_recovery_repository.dart';
import 'mobile_access_message_card.dart';

enum _Step { email, code, password, finished }

class MobilePasswordRecoveryPage extends StatefulWidget {
  const MobilePasswordRecoveryPage({
    required this.gateway,
    this.initialEmail = '',
    super.key,
  });

  final MobilePasswordRecoveryGateway gateway;
  final String initialEmail;

  @override
  State<MobilePasswordRecoveryPage> createState() =>
      _MobilePasswordRecoveryPageState();
}

class _MobilePasswordRecoveryPageState
    extends State<MobilePasswordRecoveryPage> {
  static const _resendSeconds = 60;
  static const _expirySeconds = 5 * 60;
  static const _sentNotice =
      'Si existe una cuenta asociada a este correo, recibirás un código de recuperación';
  static const _passwordPolicy =
      'Use al menos 12 caracteres y un máximo de 72 bytes en UTF-8. Incluya un carácter distinto de espacio.';
  static final _emailPattern = RegExp(r'^[^\s@]+@[^\s@]+$');
  static final _onlyWhitespace = RegExp(
    r'^[\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+$',
    unicode: true,
  );

  final _formKey = GlobalKey<FormState>();
  late final _email = TextEditingController(text: widget.initialEmail.trim());
  final _code = TextEditingController();
  final _password = TextEditingController();
  final _confirmation = TextEditingController();
  _Step _step = _Step.email;
  String? _challengeId;
  String? _resetToken;
  String? _error;
  Timer? _clock;
  int _elapsed = _resendSeconds;
  bool _busy = false;
  bool _showPasswords = false;

  int get _cooldown =>
      _elapsed >= _resendSeconds ? 0 : _resendSeconds - _elapsed;

  @override
  void dispose() {
    _clock?.cancel();
    _challengeId = null;
    _resetToken = null;
    _email.dispose();
    _code.dispose();
    _password.dispose();
    _confirmation.dispose();
    super.dispose();
  }

  void _startClock() {
    _clock?.cancel();
    _elapsed = 0;
    _clock = Timer.periodic(const Duration(seconds: 1), (timer) {
      setState(() {
        _elapsed = timer.tick;
        if (_elapsed >= _expirySeconds && _challengeId != null) {
          _challengeId = null;
          _code.clear();
          _error = 'El código venció. Solicite uno nuevo.';
        }
      });
      if (_cooldown == 0 && _challengeId == null) timer.cancel();
    });
  }

  void _startOperation() {
    FocusScope.of(context).unfocus();
    setState(() {
      _busy = true;
      _error = null;
    });
  }

  Future<void> _requestCode() async {
    if (_busy || _cooldown > 0) return;
    if (_step == _Step.email && !_formKey.currentState!.validate()) return;

    _startOperation();
    _challengeId = null;
    _code.clear();
    _startClock();
    try {
      final challengeId = await widget.gateway.requestCode(email: _email.text);
      if (!mounted) return;
      setState(() {
        _challengeId = challengeId;
        _step = _Step.code;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        _error = error is MobileApiException && error.status == 400
            ? 'Revise el formato del correo e intente de nuevo.'
            : 'No se pudo confirmar la solicitud. Puede pedir un código '
                  'nuevo cuando se habilite el botón.';
      });
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _verifyCode() async {
    final challengeId = _challengeId;
    if (_busy || challengeId == null || !_formKey.currentState!.validate()) {
      return;
    }

    _startOperation();
    try {
      final resetToken = await widget.gateway.verifyCode(
        challengeId: challengeId,
        code: _code.text,
      );
      if (!mounted) return;
      _clock?.cancel();
      _email.clear();
      setState(() {
        _challengeId = challengeId;
        _resetToken = resetToken;
        _step = _Step.password;
      });
    } catch (error) {
      if (!mounted) return;
      setState(() {
        if (error is MobileApiException &&
            error.code == 'PASSWORD_RECOVERY_INVALID') {
          _error = 'El código no es válido o ya venció. Revíselo o solicite uno nuevo.';
        } else {
          _challengeId = null;
          _error =
              'No se pudo confirmar la verificación. Solicite un código nuevo.';
        }
      });
    } finally {
      if (mounted) {
        _code.clear();
        setState(() => _busy = false);
      }
    }
  }

  Future<void> _resetPassword() async {
    if (_busy || !_formKey.currentState!.validate()) return;

    _startOperation();
    try {
      await widget.gateway.resetPassword(
        challengeId: _challengeId!,
        resetToken: _resetToken!,
        newPassword: _password.text,
      );
      if (mounted) _finish();
    } catch (error) {
      if (!mounted) return;
      if (error is MobileApiException) {
        switch (error.code) {
          case 'PASSWORD_RECOVERY_PASSWORD_POLICY':
            setState(() => _error = _passwordPolicy);
            return;
          case 'PASSWORD_RECOVERY_INVALID':
            _finish(
              'La autorización venció o dejó de ser válida. '
              'Vuelva al inicio de sesión y solicite un código nuevo.',
            );
            return;
        }
      }
      _finish(
        'No se pudo confirmar el cambio. Vuelva al inicio de sesión e '
        'intente ingresar con la contraseña nueva para comprobarlo.',
      );
    } finally {
      if (mounted) {
        _password.clear();
        _confirmation.clear();
        setState(() {
          _showPasswords = false;
          _busy = false;
        });
      }
    }
  }

  void _finish([String? error]) {
    setState(() {
      _challengeId = null;
      _resetToken = null;
      _step = _Step.finished;
      _error = error;
    });
  }

  void _changeEmail() {
    _code.clear();
    setState(() {
      _challengeId = null;
      _error = null;
      _step = _Step.email;
    });
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final notice = switch (_step) {
      _Step.email => 'Ingrese el correo registrado de su cuenta de conductor.',
      _Step.code => _sentNotice,
      _Step.password => _passwordPolicy,
      _Step.finished => null,
    };

    return Scaffold(
      appBar: AppBar(title: const Text('Ruta Fija Conductor')),
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(24),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 460),
              child: Form(
                key: _formKey,
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    ExcludeSemantics(
                      child: Icon(
                        Icons.lock_reset,
                        size: 56,
                        color: theme.colorScheme.primary,
                      ),
                    ),
                    const SizedBox(height: 20),
                    Semantics(
                      header: true,
                      child: Text(
                        'Recuperar contraseña',
                        textAlign: TextAlign.center,
                        style: theme.textTheme.headlineSmall?.copyWith(
                          fontWeight: FontWeight.w800,
                        ),
                      ),
                    ),
                    if (notice != null) ...[
                      const SizedBox(height: 8),
                      Semantics(
                        liveRegion: true,
                        child: Text(notice, textAlign: TextAlign.center),
                      ),
                    ],
                    if (_error != null) ...[
                      const SizedBox(height: 20),
                      MobileAccessMessageCard(message: _error!, isError: true),
                    ],
                    const SizedBox(height: 24),
                    ...switch (_step) {
                      _Step.email => _emailFields(),
                      _Step.code => _codeFields(),
                      _Step.password => _passwordFields(),
                      _Step.finished => [
                        if (_error == null)
                          const MobileAccessMessageCard(
                            message:
                                'Contraseña actualizada. '
                                'Inicie sesión con su nueva contraseña.',
                          ),
                      ],
                    },
                    const SizedBox(height: 8),
                    TextButton(
                      key: const Key('mobile-password-recovery-back'),
                      onPressed: _busy
                          ? null
                          : () => Navigator.of(context).pop(),
                      child: const Text('Volver al inicio de sesión'),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }

  List<Widget> _emailFields() => [
    TextFormField(
      key: const Key('mobile-password-recovery-email'),
      controller: _email,
      enabled: !_busy,
      keyboardType: TextInputType.emailAddress,
      textInputAction: TextInputAction.done,
      autocorrect: false,
      enableSuggestions: false,
      enableIMEPersonalizedLearning: false,
      onFieldSubmitted: (_) => _requestCode(),
      decoration: const InputDecoration(
        labelText: 'Correo electrónico',
        prefixIcon: Icon(Icons.alternate_email_outlined),
      ),
      validator: (value) {
        final email = value?.trim() ?? '';
        if (email.isEmpty) return 'Ingrese su correo electrónico.';
        return email.length <= 180 && _emailPattern.hasMatch(email)
            ? null
            : 'Ingrese un correo válido.';
      },
    ),
    const SizedBox(height: 24),
    _actionButton(
      label: _cooldown == 0 ? 'Solicitar código' : 'Solicitar en $_cooldown s',
      action: _cooldown == 0 ? _requestCode : null,
    ),
  ];

  List<Widget> _codeFields() => [
    const Text(
      'El código tiene seis dígitos y vence en cinco minutos.',
      textAlign: TextAlign.center,
    ),
    const SizedBox(height: 16),
    TextFormField(
      key: const Key('mobile-password-recovery-code'),
      controller: _code,
      enabled: !_busy && _challengeId != null,
      keyboardType: TextInputType.number,
      textInputAction: TextInputAction.done,
      enableIMEPersonalizedLearning: false,
      inputFormatters: [
        FilteringTextInputFormatter.digitsOnly,
        LengthLimitingTextInputFormatter(6),
      ],
      onFieldSubmitted: (_) => _verifyCode(),
      decoration: const InputDecoration(
        labelText: 'Código de recuperación',
        prefixIcon: Icon(Icons.pin_outlined),
      ),
      validator: (value) => (value ?? '').length == 6
          ? null
          : 'Ingrese los seis dígitos del código.',
    ),
    const SizedBox(height: 24),
    _actionButton(
      label: 'Verificar código',
      action: _challengeId == null ? null : _verifyCode,
    ),
    const SizedBox(height: 8),
    if (_cooldown > 0)
      Text(
        'Puede reenviar el código en $_cooldown s.',
        textAlign: TextAlign.center,
      ),
    TextButton(
      key: const Key('mobile-password-recovery-resend'),
      onPressed: _busy || _cooldown > 0 ? null : _requestCode,
      child: const Text('Reenviar código'),
    ),
    TextButton(
      onPressed: _busy ? null : _changeEmail,
      child: const Text('Cambiar correo'),
    ),
  ];

  List<Widget> _passwordFields() => [
    TextFormField(
      key: const Key('mobile-password-recovery-password'),
      controller: _password,
      enabled: !_busy,
      obscureText: _busy || !_showPasswords,
      enableSuggestions: false,
      autocorrect: false,
      enableIMEPersonalizedLearning: false,
      textInputAction: TextInputAction.next,
      decoration: InputDecoration(
        labelText: 'Nueva contraseña',
        prefixIcon: const Icon(Icons.lock_outline),
        suffixIcon: IconButton(
          tooltip: _showPasswords
              ? 'Ocultar contraseñas'
              : 'Mostrar contraseñas',
          onPressed: _busy
              ? null
              : () => setState(() => _showPasswords = !_showPasswords),
          icon: Icon(_showPasswords ? Icons.visibility_off : Icons.visibility),
        ),
      ),
      validator: (value) {
        final password = value ?? '';
        if (password.length < 12) return 'Use al menos 12 caracteres.';
        if (utf8.encode(password).length > 72) {
          return 'La contraseña supera los 72 bytes.';
        }
        if (_onlyWhitespace.hasMatch(password)) {
          return 'Incluya un carácter distinto de espacio.';
        }
        return null;
      },
    ),
    const SizedBox(height: 16),
    TextFormField(
      key: const Key('mobile-password-recovery-confirmation'),
      controller: _confirmation,
      enabled: !_busy,
      obscureText: _busy || !_showPasswords,
      enableSuggestions: false,
      autocorrect: false,
      enableIMEPersonalizedLearning: false,
      textInputAction: TextInputAction.done,
      onFieldSubmitted: (_) => _resetPassword(),
      decoration: const InputDecoration(
        labelText: 'Confirme la nueva contraseña',
        prefixIcon: Icon(Icons.lock_outline),
      ),
      validator: (value) =>
          value == _password.text ? null : 'Las contraseñas deben coincidir.',
    ),
    const SizedBox(height: 24),
    _actionButton(label: 'Actualizar contraseña', action: _resetPassword),
  ];

  Widget _actionButton({
    required String label,
    required VoidCallback? action,
  }) => FilledButton(
    key: const Key('mobile-password-recovery-submit'),
    onPressed: _busy ? null : action,
    child: _busy
        ? Semantics(liveRegion: true, child: const Text('Procesando…'))
        : Text(label),
  );
}
