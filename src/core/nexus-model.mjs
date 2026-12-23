// Pure presentation rules for the Nexus 2.0 radar (WESH NEXT Block A).
// The radar shows people, never radios: no transport, address, fingerprint or PHY appears here.

const signals = {
  cerca: 'Muy cerca',
  media: 'Cerca',
  lejos: 'Lejos · acércate',
  red: 'En tu misma red Wi-Fi'
};

export function signalText(signal) {
  return signals[signal] || 'Cerca';
}

/** One radar row. `canConnect` is false when tapping would only produce an error. */
export function personRow(person) {
  const name = String(person?.name || 'Teléfono cercano').slice(0, 40);
  const contact = person?.contact === true;
  const open = person?.open === true;
  const reachable = person?.connectable !== false;
  let subtitle;
  if (contact) subtitle = `Contacto · ${signalText(person.signal)}`;
  else if (open) subtitle = `Nuevo · ${signalText(person.signal)}`;
  else subtitle = 'Nuevo · no acepta contactos ahora';
  return {
    key: String(person?.key || ''),
    name,
    contact,
    subtitle,
    canConnect: Boolean(person?.key) && reachable && (contact || open),
    action: contact ? 'Abrir chat' : 'Agregar'
  };
}

/** People ordered for the list: contacts first, then everyone else as Android sent them. */
export function peopleRows(people) {
  const rows = (Array.isArray(people) ? people : []).map(personRow).filter(row => row.key);
  return [...rows.filter(row => row.contact), ...rows.filter(row => !row.contact)];
}

export function radarSummary({active, count, bluetooth}) {
  if (!active) return 'Abre el radar para buscar personas cerca';
  if (count === 1) return '1 persona cerca';
  if (count > 1) return `${count} personas cerca`;
  if (bluetooth === 'denied') return 'Buscando en tu red Wi-Fi · Bluetooth sin permiso';
  if (bluetooth === 'off') return 'Buscando en tu red Wi-Fi · Bluetooth apagado';
  return 'Buscando personas cerca…';
}

/**
 * The comparison both people make before a new contact is stored. Null when nothing is pending.
 * The code is shown exactly as Android formatted it ("482 913"); only digits and one space pass.
 */
export function pairingPrompt(session, expected = '') {
  if (session?.status !== 'pairing' || typeof session.code !== 'string') return null;
  if (!/^\d{3} \d{3}$/.test(session.code)) return null;
  const name = String(session.peerAlias || '').trim().slice(0, 18) || 'la otra persona';
  // A contact code scanned before only tells who to expect; the six digits still decide.
  const scan = !expected || typeof session.peerFingerprint !== 'string' || !session.peerFingerprint ? null
    : session.peerFingerprint === expected
      ? {ok: true, text: 'Es la persona cuyo código QR escaneaste. Igual comprueba los seis números.'}
      : {ok: false, text: 'No es la persona cuyo código QR escaneaste. Si esperabas a otra persona, toca “No coinciden”.'};
  return {
    code: session.code,
    title: 'Comprueba el código',
    question: `¿Ves estos mismos números en el teléfono de ${name}?`,
    hint: 'Si no coinciden, alguien podría estar en medio. Toca “No coinciden”.',
    scan
  };
}

/** Advanced diagnostics only. */
const transportNames = {
  BLE_GATT: 'Bluetooth LE (GATT)', BLE_L2CAP: 'Bluetooth LE (L2CAP)', BT_CLASSIC: 'Bluetooth clásico',
  WIFI_DIRECT: 'Wi-Fi Direct', WIFI_AWARE: 'Wi-Fi Aware', LAN: 'Red local (Wi-Fi o Ethernet)',
  LOCAL_HOTSPOT: 'Punto de acceso local', NEARBY: 'Nearby Connections', NFC: 'NFC', QR: 'Código QR',
  USB: 'USB', ETHERNET: 'Ethernet', LORA: 'LoRa (accesorio)', INTERNET: 'Internet'
};
const availabilityNames = {
  AVAILABLE: 'disponible', RADIO_OFF: 'apagado o sin red', NO_PERMISSION: 'sin permiso',
  UNSUPPORTED: 'este teléfono no lo admite', NOT_IMPLEMENTED: 'todavía no implementado', PAUSED: 'en pausa'
};

export function transportLines(transports) {
  return (Array.isArray(transports) ? transports : []).map(({transport, availability}) =>
    `${transportNames[transport] || transport}: ${availabilityNames[availability] || availability}`);
}
