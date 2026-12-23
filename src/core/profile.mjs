export function normalizeAlias(value) {
  if (typeof value !== 'string') throw new Error('Introduce un alias válido.');
  const alias = value.trim();
  if (!alias || alias.length > 18 || /[\u0000-\u001f\u007f]/u.test(alias)) {
    throw new Error('El alias debe tener entre 1 y 18 caracteres visibles.');
  }
  return alias;
}

export async function createIdentity(cryptoProvider = globalThis.crypto) {
  const {subtle} = cryptoProvider;
  const keys = await subtle.generateKey(
    {name: 'ECDSA', namedCurve: 'P-256'}, false, ['sign', 'verify']);
  const publicKey = await subtle.exportKey('spki', keys.publicKey);
  const digest = await subtle.digest('SHA-256', publicKey);
  const fingerprint = Array.from(new Uint8Array(digest), byte =>
    byte.toString(16).padStart(2, '0')).join('');
  return {...keys, fingerprint, alias: 'Sin alias'};
}

export function editIdentity(identity, value) {
  return {...identity, alias: normalizeAlias(value)};
}
