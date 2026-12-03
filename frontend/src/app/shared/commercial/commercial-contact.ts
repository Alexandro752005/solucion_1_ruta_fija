export interface CommercialPlan {
  readonly id: 'basico' | 'profesional' | 'empresarial';
  readonly name: string;
  readonly monthlyPrice: number;
  readonly vehicles: number;
  readonly drivers: number;
  readonly whatsappMessage: string;
}

export const COMMERCIAL_WHATSAPP_BASE = 'https://wa.me/51959901759';

export const COMMERCIAL_PLANS: readonly CommercialPlan[] = [
  {
    id: 'basico', name: 'Básico', monthlyPrice: 49, vehicles: 10, drivers: 20,
    whatsappMessage: 'Hola, estoy interesado en el plan Básico de RutaFija, de S/ 49 mensuales, para hasta 10 vehículos y 20 conductores. Quisiera recibir más información sobre su contratación.',
  },
  {
    id: 'profesional', name: 'Profesional', monthlyPrice: 99, vehicles: 30, drivers: 60,
    whatsappMessage: 'Hola, estoy interesado en el plan Profesional de RutaFija, de S/ 99 mensuales, para hasta 30 vehículos y 60 conductores. Quisiera recibir más información sobre su contratación.',
  },
  {
    id: 'empresarial', name: 'Empresarial', monthlyPrice: 199, vehicles: 100, drivers: 200,
    whatsappMessage: 'Hola, estoy interesado en el plan Empresarial de RutaFija, de S/ 199 mensuales, para hasta 100 vehículos y 200 conductores. Quisiera recibir más información sobre su contratación.',
  },
] as const;

export const SUPPORT_WHATSAPP_MESSAGE = 'Hola, necesito soporte técnico para RutaFija. Quisiera recibir ayuda con el uso de la plataforma.';

export function whatsappHref(message: string): string {
  return `${COMMERCIAL_WHATSAPP_BASE}?text=${encodeURIComponent(message)}`;
}

\n