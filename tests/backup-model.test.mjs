import test from 'node:test';
import assert from 'node:assert/strict';
import {passphraseProblem, summaryLine, restoredLine} from '../src/core/backup-model.mjs';

test('passphrase rules match the phone and compare the repeat', () => {
  assert.equal(passphraseProblem('corta'), 'Usa una frase de al menos 12 caracteres.');
  assert.equal(passphraseProblem('aaaaaaaaaaaaaa'), 'La frase repite un solo carácter. Elige otra.');
  assert.equal(passphraseProblem('mi perro come arepas', 'mi perro come arepa'), 'Las dos frases no coinciden.');
  assert.equal(passphraseProblem('mi perro come arepas', 'mi perro come arepas'), '');
  assert.equal(passphraseProblem('x'.repeat(257)), 'La frase no puede pasar de 256 caracteres.');
});

test('summary and restore lines count plainly and never claim more', () => {
  assert.equal(summaryLine({contacts: 1, messages: 0, notes: 2}), 'La copia tendría 1 contacto, 0 mensajes de chats individuales y 2 notas.');
  assert.equal(restoredLine({restored: false}), 'No elegiste ningún archivo.');
  assert.equal(restoredLine({restored: true, contacts: 0, messages: 3, skipped: 0, notes: 1}), 'Se añadieron 0 contactos, 3 mensajes y 1 nota.');
  assert.match(restoredLine({restored: true, contacts: 2, messages: 1, skipped: 1}), /1 elemento no se pudo añadir.*verificarlos en persona/);
});
