import assert from 'node:assert/strict';
import {test} from 'node:test';
import {webcrypto} from 'node:crypto';
import {createIdentity, editIdentity, normalizeAlias} from '../src/core/profile.mjs';

test('aliases reject empty, control and oversized input', () => {
  assert.equal(normalizeAlias('  Medellín  '), 'Medellín');
  for (const invalid of [null, '', '   ', 'first\nsecond', 'a'.repeat(19)]) {
    assert.throws(() => normalizeAlias(invalid));
  }
});

test('each identity has a SHA-256 fingerprint and a non-exportable signing key', async () => {
  const first = await createIdentity(webcrypto);
  const second = await createIdentity(webcrypto);
  assert.match(first.fingerprint, /^[0-9a-f]{64}$/);
  assert.notEqual(first.fingerprint, second.fingerprint);
  await assert.rejects(webcrypto.subtle.exportKey('pkcs8', first.privateKey));
  const hello = new TextEncoder().encode('wesh');
  const options = {name: 'ECDSA', hash: 'SHA-256'};
  const signature = await webcrypto.subtle.sign(options, first.privateKey, hello);
  assert.equal(await webcrypto.subtle.verify(options, first.publicKey, signature, hello), true);
});

test('renaming preserves both keys and the fingerprint', async () => {
  const original = await createIdentity(webcrypto);
  const updated = editIdentity(original, '  Luna  ');
  assert.equal(updated.alias, 'Luna');
  assert.equal(updated.fingerprint, original.fingerprint);
  assert.equal(updated.privateKey, original.privateKey);
  assert.equal(updated.publicKey, original.publicKey);
});
