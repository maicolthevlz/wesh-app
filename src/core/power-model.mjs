// WESH Power Engine (WESH NEXT §22) and Station (Block F): plain words for what the native plan
// decided. The decision itself is made on the phone by PowerEngine (nexus/PowerEngine.kt).

export const POWER_CHOICES = [
  {id: 'auto', label: 'Automático', note: 'WESH ahorra cuando queda poca batería o el teléfono está en ahorro.'},
  {id: 'saver', label: 'Ahorrar batería', note: 'Busca a tus contactos con menos frecuencia. Los mensajes pueden tardar más.'},
  {id: 'max', label: 'Máxima conectividad', note: 'Busca más seguido y usa más batería. Con 30 % o menos y sin cargador vuelve a lo normal.'}
];

const MODES = {
  normal: 'Ritmo normal',
  saver: 'Ahorrando batería',
  max: 'Máxima conectividad',
  station: 'Estación activa',
  zero: 'WESH Zero'
};

const REASONS = {
  chosen: 'como lo elegiste',
  system_saver: 'porque el ahorro de batería del teléfono está activo',
  low_battery: 'porque queda poca batería',
  hot: 'porque el teléfono está caliente',
  critical: 'porque la batería está crítica: solo busca si hay mensajes por enviar',
  charging: 'porque el teléfono está cargando',
  protect: 'para cuidar la batería, que está en 30 % o menos'
};

export function batteryLine(state) {
  if (!Number.isInteger(state?.level) || state.level < 0) return state?.charging ? 'Cargando' : '';
  return `Batería ${state.level} %${state.charging ? ' · cargando' : ''}`;
}

/** One sentence about what WESH is doing now, or why it is doing nothing. */
export function powerLine(state) {
  if (!state) return '';
  if (!state.alwaysOn) return 'Siempre conectado está apagado. Esta preferencia se usará cuando lo actives.';
  const mode = MODES[state.mode];
  if (!mode) return '';
  const reason = REASONS[state.reason];
  return `${mode}${reason ? `, ${reason}` : ''}.${state.running ? '' : ' Siempre conectado está en pausa.'}`;
}

export function stationNote(state) {
  if (!state?.station) return '';
  return state.charging ? 'Este teléfono funciona como estación mientras siga cargando.' : 'Cuando lo conectes al cargador, funcionará como estación.';
}
