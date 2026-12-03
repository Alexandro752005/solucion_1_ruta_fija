import { HttpClient, HttpContext } from '@angular/common/http';
import {
  ChangeDetectionStrategy,
  Component,
  DestroyRef,
  ElementRef,
  Injector,
  OnInit,
  afterNextRender,
  computed,
  inject,
  input,
  output,
  signal,
} from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormControl, FormGroup, ReactiveFormsModule, Validators } from '@angular/forms';
import { finalize, interval, timeout } from 'rxjs';

import { ApiErrorService } from '../../core/api/api-error.service';
import { SKIP_AUTH_REFRESH } from '../../core/auth/auth-http-context';
import { RuntimeConfigService } from '../../core/config/runtime-config.service';

const CODE_LIFETIME_MS = 5 * 60_000;
const RESEND_WAIT_MS = 60_000;
const RESPONSE_TIMEOUT_MS = 15_000;
const PASSWORD_MIN_LENGTH = 12;
const PASSWORD_MAX_BYTES = 72;
// Coincide con String.isBlank() del backend, que admite los espacios no separables.
const PASSWORD_ONLY_WHITESPACE = /^[\u0009-\u000d\u001c-\u0020\u1680\u2000-\u2006\u2008-\u200a\u2028\u2029\u205f\u3000]+$/u;
const CODE_REQUEST_ERROR = 'No se pudo confirmar la solicitud. Espera antes de volver a pedir un código.';
const CODE_INVALID_ERROR = 'No se pudo verificar el código. Revísalo o solicita uno nuevo.';
const CODE_UNCONFIRMED_ERROR = 'No se pudo confirmar la verificación. Solicita un código nuevo.';
const PASSWORD_POLICY_ERROR = 'Usa al menos 12 caracteres y como máximo 72 bytes en UTF-8. Incluye un carácter distinto de espacio.';
const RESET_INVALID_ERROR = 'No se pudo completar el cambio. Solicita un código nuevo.';
const RESET_UNCONFIRMED_ERROR = 'No se pudo confirmar el cambio. Puedes intentar iniciar sesión con tu nueva contraseña o solicitar otro código.';

type RecoveryStage = 'request' | 'verify' | 'reset' | 'completed';

@Component({
  selector: 'rf-password-recovery',
  imports: [ReactiveFormsModule],
  templateUrl: './password-recovery.component.html',
  styleUrl: './password-recovery.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class PasswordRecoveryComponent implements OnInit {
  private readonly http = inject(HttpClient);
  private readonly runtimeConfig = inject(RuntimeConfigService);
  private readonly apiErrors = inject(ApiErrorService);
  private readonly destroyRef = inject(DestroyRef);
  private readonly injector = inject(Injector);
  private readonly host: ElementRef<HTMLElement> = inject(ElementRef);

  readonly initialEmail = input('');
  readonly returnToLogin = output<void>();
  readonly stage = signal<RecoveryStage>('request');
  readonly submitting = signal(false);
  readonly error = signal('');
  readonly passwordVisible = signal(false);
  readonly confirmationVisible = signal(false);

  private challengeId = '';
  private resetToken = '';
  private readonly codeExpiresAt = signal(0);
  private readonly nextRequestAt = signal(0);
  private readonly now = signal(Date.now());
  readonly codeExpired = computed(() => this.now() >= this.codeExpiresAt());
  readonly resendSeconds = computed(() => Math.max(0, Math.ceil((this.nextRequestAt() - this.now()) / 1_000)));
  readonly passwordRequirements = PASSWORD_POLICY_ERROR;

  readonly emailForm = new FormGroup({
    email: new FormControl('', {
      nonNullable: true,
      validators: [Validators.required, Validators.email, Validators.maxLength(180)],
    }),
  });
  readonly codeForm = new FormGroup({
    code: new FormControl('', {
      nonNullable: true,
      validators: [Validators.required, Validators.pattern(/^\d{6}$/)],
    }),
  });
  readonly passwordForm = new FormGroup(
    {
      password: new FormControl('', {
        nonNullable: true,
        validators: [
          Validators.required,
          Validators.minLength(PASSWORD_MIN_LENGTH),
          (control) => PASSWORD_ONLY_WHITESPACE.test(control.value) ? { passwordBlank: true } : null,
          (control) => new TextEncoder().encode(control.value).length > PASSWORD_MAX_BYTES
            ? { passwordBytes: true }
            : null,
        ],
      }),
      confirmation: new FormControl('', {
        nonNullable: true,
        validators: [Validators.required],
      }),
    },
    {
      validators: (form) => {
        const { password, confirmation } = form.value;
        return confirmation && password !== confirmation ? { passwordMismatch: true } : null;
      },
    },
  );

  constructor() {
    interval(1_000).pipe(takeUntilDestroyed()).subscribe(() => this.now.set(Date.now()));
    this.destroyRef.onDestroy(() => this.clearChallenge());
  }

  ngOnInit(): void {
    this.emailForm.controls.email.setValue(this.initialEmail().trim().toLowerCase());
    this.focusHeading();
  }

  requestCode(): void {
    const startedAt = Date.now();
    this.now.set(startedAt);
    if (this.submitting() || this.nextRequestAt() > startedAt) return;
    this.error.set('');

    if (this.emailForm.invalid) {
      this.emailForm.markAllAsTouched();
      this.focus('#recovery-email');
      return;
    }

    this.nextRequestAt.set(startedAt + RESEND_WAIT_MS);
    this.post<{ challengeId: string }>('request', {
      email: this.emailForm.controls.email.value.trim().toLowerCase(),
      platform: 'CRM',
    }).subscribe({
      next: (response) => {
        if (!response?.challengeId) {
          this.error.set(CODE_REQUEST_ERROR);
          return;
        }
        this.challengeId = response.challengeId;
        this.codeExpiresAt.set(startedAt + CODE_LIFETIME_MS);
        this.codeForm.reset();
        this.stage.set('verify');
        this.focusHeading();
      },
      error: () => this.error.set(CODE_REQUEST_ERROR),
    });
  }

  verifyCode(): void {
    const now = Date.now();
    this.now.set(now);
    if (this.submitting() || !this.challengeId || this.codeExpired()) return;
    this.error.set('');

    if (this.codeForm.invalid) {
      this.codeForm.markAllAsTouched();
      this.focus('#recovery-code');
      return;
    }

    const code = this.codeForm.controls.code.value;
    this.codeForm.reset();
    this.post<{ resetToken: string }>('verify', { challengeId: this.challengeId, code }).subscribe({
      next: (response) => {
        if (!response?.resetToken) {
          this.restartAfterUnconfirmedCode();
          return;
        }
        this.resetToken = response.resetToken;
        this.stage.set('reset');
        this.focusHeading();
      },
      error: (error: unknown) => {
        if (this.apiErrors.toUiError(error).code === 'PASSWORD_RECOVERY_INVALID') {
          this.error.set(CODE_INVALID_ERROR);
          this.focus('#recovery-code');
        } else {
          this.restartAfterUnconfirmedCode();
        }
      },
    });
  }

  resetPassword(): void {
    if (this.submitting() || !this.resetToken) return;
    this.error.set('');

    if (this.passwordForm.invalid) {
      this.passwordForm.markAllAsTouched();
      this.focus(this.passwordForm.controls.password.invalid ? '#recovery-password' : '#recovery-confirmation');
      return;
    }

    this.post<void>('reset', {
      challengeId: this.challengeId,
      resetToken: this.resetToken,
      newPassword: this.passwordForm.controls.password.value,
    }).subscribe({
      next: () => {
        this.clearChallenge();
        this.emailForm.reset();
        this.stage.set('completed');
        this.focusHeading();
      },
      error: (error: unknown) => {
        const problem = this.apiErrors.toUiError(error);
        if (problem.code === 'PASSWORD_RECOVERY_PASSWORD_POLICY') {
          this.error.set(PASSWORD_POLICY_ERROR);
          this.focus('#recovery-password');
          return;
        }
        this.clearChallenge();
        this.stage.set('request');
        this.error.set(
          problem.code === 'PASSWORD_RECOVERY_INVALID' ? RESET_INVALID_ERROR : RESET_UNCONFIRMED_ERROR,
        );
        this.focusHeading();
      },
    });
  }

  private post<T>(action: 'request' | 'verify' | 'reset', body: Record<string, string>) {
    this.submitting.set(true);
    return this.http.post<T>(this.runtimeConfig.apiUrl('/auth/password-recovery/' + action), body, {
      context: new HttpContext().set(SKIP_AUTH_REFRESH, true),
    }).pipe(
      timeout({ first: RESPONSE_TIMEOUT_MS }),
      takeUntilDestroyed(this.destroyRef),
      finalize(() => this.submitting.set(false)),
    );
  }

  private clearChallenge(): void {
    this.challengeId = '';
    this.resetToken = '';
    this.codeForm.reset();
    this.passwordForm.reset();
    this.passwordVisible.set(false);
    this.confirmationVisible.set(false);
  }

  private restartAfterUnconfirmedCode(): void {
    this.clearChallenge();
    this.stage.set('request');
    this.error.set(CODE_UNCONFIRMED_ERROR);
    this.focusHeading();
  }

  private focusHeading(): void {
    afterNextRender(() => this.focus('#recovery-title'), { injector: this.injector });
  }

  private focus(selector: string): void {
    this.host.nativeElement.querySelector<HTMLElement>(selector)?.focus();
  }
}
