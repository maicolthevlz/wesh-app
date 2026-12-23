/**
 * WESH NEXT onboarding (§26): welcome, alias, a plain explanation, permissions, visibility and Always
 * On, then straight to the radar. Pure helpers, so the order and the wording are testable.
 */
export const ONBOARDING_KEY = 'wesh.onboarding';
export const VISIBILITY_KEY = 'wesh.visibility';
export const DEFAULT_ALIAS = 'Sin alias';

/** The steps this device can show. A step with nothing to ask is left out. */
export function onboardingSteps({nearby = false, notifications = false, visibility = false, alwaysOn = false} = {}) {
  return ['welcome', 'alias', 'how',
    ...(nearby || notifications ? ['permissions'] : []),
    ...(visibility || alwaysOn ? ['visibility'] : [])];
}

/**
 * Whether to show the onboarding. Someone who already chose an alias and answered Always On before
 * this flow existed is not sent through it again.
 */
export function needsOnboarding({stored, alias, alwaysOnDecided = false, alwaysOnSupported = false}) {
  if (stored === 'done') return false;
  const named = typeof alias === 'string' && alias.trim() && alias !== DEFAULT_ALIAS;
  return !(named && (alwaysOnDecided || !alwaysOnSupported));
}

/** "Paso 2 de 5", counting only the steps this device shows. */
export function stepLabel(step, steps) {
  const index = steps.indexOf(step);
  return index < 0 ? '' : `Paso ${index + 1} de ${steps.length}`;
}

/** The step after this one, or 'radar' when the flow is done. */
export function nextStep(step, steps) {
  const index = steps.indexOf(step);
  return index < 0 || index === steps.length - 1 ? 'radar' : steps[index + 1];
}

export function previousStep(step, steps) {
  const index = steps.indexOf(step);
  return index > 0 ? steps[index - 1] : '';
}

/** 'nearby' opens this phone to introductions while WESH is on screen; 'contacts' keeps it to contacts. */
export function readVisibility(value) {
  return value === 'contacts' ? 'contacts' : 'nearby';
}

export const HOW_LINES = [
  'Tu teléfono busca personas cerca por Bluetooth y por tu Wi-Fi, sin pasar por internet.',
  'Para hablar con alguien nuevo, los dos comparan un código de seis cifras. WESH no confía en nadie por sí solo.',
  'Tus mensajes se cifran en tu teléfono. WESH no los guarda en ningún servidor.',
  'Reenviar mensajes de otras personas es voluntario y hoy está apagado.'
];

export function permissionLine(kind, value) {
  if (kind === 'nearby') {
    return value === 'granted' ? 'Permitido. El radar puede buscar por Bluetooth.'
      : value === 'denied' ? 'Sin permiso. El radar seguirá buscando por tu Wi-Fi.'
        : 'Para encontrar teléfonos cerca por Bluetooth.';
  }
  return value === 'granted' ? 'Permitido. Te avisaremos de mensajes nuevos.'
    : value === 'denied' ? 'Sin permiso. Verás los mensajes al abrir WESH.'
      : 'Para avisarte cuando llegue un mensaje.';
}
