// WESH Everywhere backups: the checks and plain words the screen needs. The passphrase rules match
// BackupFormat.passphraseProblem on the phone, which checks them again before sealing anything.

export const MIN_PASSPHRASE = 12;
export const MAX_PASSPHRASE = 256;

export function passphraseProblem(text, repeat) {
  const value = String(text ?? '');
  const length = [...value].length;
  if (length < MIN_PASSPHRASE) return 'Usa una frase de al menos 12 caracteres.';
  if (length > MAX_PASSPHRASE) return 'La frase no puede pasar de 256 caracteres.';
  if (new Set(value).size === 1) return 'La frase repite un solo carácter. Elige otra.';
  if (repeat !== undefined && value !== repeat) return 'Las dos frases no coinciden.';
  return '';
}

function count(value, one, many) {
  const n = Number.isInteger(value) && value >= 0 ? value : 0;
  return `${n} ${n === 1 ? one : many}`;
}

export function summaryLine(summary) {
  if (!summary) return '';
  return `La copia tendría ${count(summary.contacts, 'contacto', 'contactos')}, ${count(summary.messages, 'mensaje', 'mensajes')} de chats individuales y ${count(summary.notes, 'nota', 'notas')}.`;
}

export function restoredLine(result) {
  if (!result?.restored) return 'No elegiste ningún archivo.';
  const added = `Se añadieron ${count(result.contacts, 'contacto', 'contactos')}, ${count(result.messages, 'mensaje', 'mensajes')} y ${count(result.notes, 'nota', 'notas')}.`;
  const skipped = result.skipped > 0 ? ` ${count(result.skipped, 'elemento no se pudo', 'elementos no se pudieron')} añadir porque no coincidían con lo que ya tienes.` : '';
  const verify = result.contacts > 0 ? ' Los contactos nuevos aparecen cuando vuelvas a verificarlos en persona.' : '';
  return added + skipped + verify;
}
