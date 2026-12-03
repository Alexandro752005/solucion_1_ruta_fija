import { describe, expect, it } from 'vitest';
import { COMMERCIAL_PLANS, COMMERCIAL_WHATSAPP_BASE, SUPPORT_WHATSAPP_MESSAGE, whatsappHref } from './commercial-contact';

describe('commercial WhatsApp contact contract', () => {
  it('keeps exactly the approved plans and commercial values', () => {
    expect(COMMERCIAL_PLANS.map(({ name, monthlyPrice, vehicles, drivers }) => ({ name, monthlyPrice, vehicles, drivers }))).toEqual([
      { name: 'Básico', monthlyPrice: 49, vehicles: 10, drivers: 20 },
      { name: 'Profesional', monthlyPrice: 99, vehicles: 30, drivers: 60 },
      { name: 'Empresarial', monthlyPrice: 199, vehicles: 100, drivers: 200 },
    ]);
    expect(COMMERCIAL_PLANS.map(plan => plan.whatsappMessage)).toEqual([
      'Hola, estoy interesado en el plan Básico de RutaFija, de S/ 49 mensuales, para hasta 10 vehículos y 20 conductores. Quisiera recibir más información sobre su contratación.',
      'Hola, estoy interesado en el plan Profesional de RutaFija, de S/ 99 mensuales, para hasta 30 vehículos y 60 conductores. Quisiera recibir más información sobre su contratación.',
      'Hola, estoy interesado en el plan Empresarial de RutaFija, de S/ 199 mensuales, para hasta 100 vehículos y 200 conductores. Quisiera recibir más información sobre su contratación.',
    ]);
  });

  it('encodes the approved messages and includes no account or session data', () => {
    for (const plan of COMMERCIAL_PLANS) {
      const url = new URL(whatsappHref(plan.whatsappMessage));
      expect(`${url.origin}${url.pathname}`).toBe(COMMERCIAL_WHATSAPP_BASE);
      expect(url.searchParams.get('text')).toBe(plan.whatsappMessage);
      expect(url.href).not.toMatch(/token|jwt|password|account|organization|email/i);
    }
    const support = new URL(whatsappHref(SUPPORT_WHATSAPP_MESSAGE));
    expect(SUPPORT_WHATSAPP_MESSAGE).toBe('Hola, necesito soporte técnico para RutaFija. Quisiera recibir ayuda con el uso de la plataforma.');
    expect(support.searchParams.get('text')).toBe(SUPPORT_WHATSAPP_MESSAGE);
    expect(support.href).not.toMatch(/token|jwt|password|account|organization|email/i);
  });
});
