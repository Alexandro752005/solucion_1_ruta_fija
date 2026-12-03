import { provideHttpClient, withInterceptors } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { SKIP_AUTH_REFRESH } from '../../core/auth/auth-http-context';
import { authInterceptor } from '../../core/auth/auth.interceptor';
import { LoginPage } from './login.page';

const API = '/api/v1/auth/password-recovery';
const EMAIL = 'operador@example.test';
const CHALLENGE = '715c9be5-6289-44ec-bd5d-d83aced068fd';
const REPLACEMENT = 'd6dea3c3-1326-42aa-8b31-379a3bfbbfa0';
const CODE = '012345';
const TOKEN = 'test-reset-token';
const PASSWORD = '  Clave de prueba 2026  ';

describe('Recuperación de contraseña desde el CRM', () => {
  let fixture: ComponentFixture<LoginPage>;
  let http: HttpTestingController;
  let root: HTMLElement;

  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [LoginPage],
      providers: [
        provideHttpClient(withInterceptors([authInterceptor])),
        provideHttpClientTesting(),
        provideRouter([]),
      ],
    }).compileComponents();
    http = TestBed.inject(HttpTestingController);
    fixture = TestBed.createComponent(LoginPage);
    root = fixture.nativeElement;
    fixture.detectChanges();
  });

  afterEach(() => {
    fixture.destroy();
    http.verify();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  function field(id: string): HTMLInputElement {
    return root.querySelector<HTMLInputElement>('#' + id)!;
  }

  function button(id: string): HTMLButtonElement {
    return root.querySelector<HTMLButtonElement>('#' + id)!;
  }

  function enter(id: string, value: string): void {
    const input = field(id);
    input.value = value;
    input.dispatchEvent(new Event('input', { bubbles: true }));
    fixture.detectChanges();
  }

  function click(id: string): void {
    button(id).click();
    fixture.detectChanges();
  }

  function requestCode(): void {
    click('forgot-password');
    enter('recovery-email', EMAIL);
    click('recovery-request');
    http.expectOne(API + '/request').flush({ challengeId: CHALLENGE }, { status: 202, statusText: 'Accepted' });
    fixture.detectChanges();
  }

  function verifyCode(): void {
    enter('recovery-code', CODE);
    click('recovery-verify');
    http.expectOne(API + '/verify').flush({ resetToken: TOKEN });
    fixture.detectChanges();
  }

  function fillPasswords(value: string, confirmation = value): void {
    enter('recovery-password', value);
    enter('recovery-confirmation', confirmation);
  }

  it('recorre solicitud, verificación, cambio confirmado y retorno sin iniciar sesión ni persistir secretos', () => {
    const storeValue = vi.spyOn(Storage.prototype, 'setItem');
    expect(root.querySelector('a[href="/admin-activation"]')).not.toBeNull();
    enter('email', '  OPERADOR@Example.Test  ');
    enter('password', 'previous-test-password');
    click('forgot-password');

    expect(root.querySelector('section')?.getAttribute('aria-labelledby')).toBe('recovery-title');
    expect(document.activeElement?.id).toBe('recovery-title');
    expect(field('recovery-email').value).toBe(EMAIL);

    click('recovery-request');
    expect(button('recovery-request').disabled).toBe(true);
    expect(root.querySelector('form')?.getAttribute('aria-busy')).toBe('true');
    const request = http.expectOne({ method: 'POST', url: API + '/request' });
    expect(request.request.context.get(SKIP_AUTH_REFRESH)).toBe(true);
    expect(request.request.body).toEqual({ email: EMAIL, platform: 'CRM' });
    request.flush({ challengeId: CHALLENGE }, { status: 202, statusText: 'Accepted' });
    fixture.detectChanges();

    expect(root.textContent).toContain('Si el correo está asociado a una cuenta habilitada para la recuperación');
    expect(button('recovery-resend').disabled).toBe(true);
    enter('recovery-code', CODE);
    click('recovery-verify');
    const verify = http.expectOne({ method: 'POST', url: API + '/verify' });
    expect(verify.request.body).toEqual({ challengeId: CHALLENGE, code: CODE });
    expect(field('recovery-code').value).toBe('');
    verify.flush({ resetToken: TOKEN });
    fixture.detectChanges();

    fillPasswords(PASSWORD);
    const toggle = root.querySelector<HTMLButtonElement>('button[aria-label="Mostrar nueva contraseña"]')!;
    expect(field('recovery-password').type).toBe('password');
    toggle.click();
    fixture.detectChanges();
    expect(toggle.getAttribute('aria-pressed')).toBe('true');
    expect(field('recovery-password').type).toBe('text');
    expect(field('recovery-confirmation').type).toBe('password');

    click('recovery-reset');
    const reset = http.expectOne({ method: 'POST', url: API + '/reset' });
    expect(reset.request.body).toEqual({ challengeId: CHALLENGE, resetToken: TOKEN, newPassword: PASSWORD });
    reset.flush(null, { status: 204, statusText: 'No Content' });
    fixture.detectChanges();

    expect(root.querySelector('h1')?.textContent?.trim()).toBe('Contraseña actualizada');
    expect(document.activeElement?.id).toBe('recovery-title');
    expect(field('recovery-password')).toBeNull();
    expect(root.textContent).not.toContain(TOKEN);
    click('recovery-return');
    expect(root.querySelector('h1')?.textContent?.trim()).toBe('Iniciar sesión');
    expect(document.activeElement?.id).toBe('forgot-password');
    expect(field('password').value).toBe('');
    expect(root.querySelector('a[href="/admin-activation"]')).not.toBeNull();
    expect(storeValue).not.toHaveBeenCalled();
    http.expectNone('/api/v1/auth/login');
    http.expectNone('/api/v1/auth/refresh');
  });

  it('valida correo, código, límite UTF-8 y confirmación antes de enviar', () => {
    click('forgot-password');
    enter('recovery-email', 'sin-arroba');
    click('recovery-request');
    expect(field('recovery-email').getAttribute('aria-invalid')).toBe('true');
    expect(document.activeElement?.id).toBe('recovery-email');
    http.expectNone(API + '/request');

    enter('recovery-email', EMAIL);
    click('recovery-request');
    http.expectOne(API + '/request').flush({ challengeId: CHALLENGE });
    fixture.detectChanges();

    enter('recovery-code', '123');
    click('recovery-verify');
    expect(field('recovery-code').getAttribute('aria-invalid')).toBe('true');
    expect(document.activeElement?.id).toBe('recovery-code');
    http.expectNone(API + '/verify');
    verifyCode();

    fillPasswords(' '.repeat(12));
    click('recovery-reset');
    expect(root.textContent).toContain('La contraseña debe incluir un carácter distinto de espacio.');
    http.expectNone(API + '/reset');

    fillPasswords('é'.repeat(37));
    click('recovery-reset');
    expect(field('recovery-password').getAttribute('aria-invalid')).toBe('true');
    expect(document.activeElement?.id).toBe('recovery-password');
    http.expectNone(API + '/reset');

    fillPasswords(PASSWORD, 'Confirmación diferente de prueba');
    click('recovery-reset');
    expect(root.textContent).toContain('Las contraseñas deben coincidir.');
    expect(document.activeElement?.id).toBe('recovery-confirmation');
    http.expectNone(API + '/reset');
  });

  it('espera el reenvío explícito, usa el nuevo desafío y bloquea la verificación tras cinco minutos', () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    let time = Date.now();
    vi.spyOn(Date, 'now').mockImplementation(() => time);
    const passSeconds = (seconds: number): void => {
      time += seconds * 1_000;
      vi.advanceTimersByTime(seconds * 1_000);
      fixture.detectChanges();
    };

    requestCode();
    passSeconds(59);
    click('recovery-resend');
    http.expectNone(API + '/request');

    passSeconds(1);
    expect(button('recovery-resend').disabled).toBe(false);
    http.expectNone(API + '/request');
    click('recovery-resend');
    http.expectOne(API + '/request').flush({ challengeId: REPLACEMENT }, { status: 202, statusText: 'Accepted' });
    fixture.detectChanges();

    enter('recovery-code', CODE);
    click('recovery-verify');
    const verify = http.expectOne(API + '/verify');
    expect(verify.request.body.challengeId).toBe(REPLACEMENT);
    verify.flush(
      { status: 400, code: 'PASSWORD_RECOVERY_INVALID', message: 'Detalle interno de prueba' },
      { status: 400, statusText: 'Bad Request' },
    );
    fixture.detectChanges();
    expect(root.textContent).toContain('No se pudo verificar el código.');
    expect(root.textContent).not.toContain('Detalle interno de prueba');

    passSeconds(300);
    expect(button('recovery-verify').disabled).toBe(true);
    expect(root.textContent).toContain('El plazo para ingresar el código terminó.');
    click('recovery-verify');
    http.expectNone(API + '/verify');
    http.expectNone(API + '/request');
  });

  it('da un error genérico al vencer la espera de respuesta y no repite el envío', () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    click('forgot-password');
    enter('recovery-email', EMAIL);
    click('recovery-request');
    const request = http.expectOne(API + '/request');
    vi.advanceTimersByTime(15_000);
    expect(request.cancelled).toBe(true);
    fixture.detectChanges();
    expect(root.querySelector('[role="alert"]')?.textContent).toContain('No se pudo confirmar la solicitud.');
    expect(button('recovery-request').disabled).toBe(true);
    click('recovery-request');
    http.expectNone(API + '/request');
    http.expectNone('/api/v1/auth/refresh');
  });

  it('pide un código nuevo si la respuesta de verificación se pierde', () => {
    requestCode();
    enter('recovery-code', CODE);
    click('recovery-verify');
    http.expectOne(API + '/verify').error(new ProgressEvent('error'));
    fixture.detectChanges();
    expect(root.textContent).toContain('No se pudo confirmar la verificación.');
    expect(field('recovery-code')).toBeNull();
    expect(button('recovery-request').disabled).toBe(true);
    http.expectNone(API + '/verify');
    http.expectNone(API + '/request');
  });

  it('permite corregir una contraseña rechazada y vuelve a solicitud si no hay confirmación de cambio', () => {
    requestCode();
    verifyCode();
    fillPasswords(PASSWORD);
    click('recovery-reset');
    http.expectOne(API + '/reset').flush(
      { status: 400, code: 'PASSWORD_RECOVERY_PASSWORD_POLICY', message: 'Detalle interno de prueba' },
      { status: 400, statusText: 'Bad Request' },
    );
    fixture.detectChanges();
    expect(root.querySelector('[role="alert"]')?.textContent).toContain('72 bytes en UTF-8');
    expect(root.textContent).not.toContain('Detalle interno de prueba');

    click('recovery-reset');
    http.expectOne(API + '/reset').error(new ProgressEvent('error'));
    fixture.detectChanges();
    expect(root.textContent).toContain('No se pudo confirmar el cambio.');
    expect(field('recovery-password')).toBeNull();
    expect(button('recovery-request')).not.toBeNull();
    http.expectNone(API + '/reset');
    http.expectNone(API + '/request');
  });

  it('cancela una recuperación pendiente al volver y conserva el acceso a verificación de correo existente', () => {
    click('forgot-password');
    enter('recovery-email', EMAIL);
    click('recovery-request');
    const request = http.expectOne(API + '/request');
    click('recovery-return');
    expect(request.cancelled).toBe(true);
    expect(root.querySelector('h1')?.textContent?.trim()).toBe('Iniciar sesión');

    fixture.componentInstance.awaitingEmailVerification.set(true);
    fixture.detectChanges();
    expect(root.querySelector('h1')?.textContent?.trim()).toBe('Verifica tu correo');
    expect(field('otp-code')).not.toBeNull();
    expect(button('forgot-password')).toBeNull();
  });
});
