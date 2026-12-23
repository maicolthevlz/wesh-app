import test from 'node:test';
import assert from 'node:assert/strict';
import {activeOffer, formatBytes, isHttpsUrl, linkDetail, linkHeadline, normalizeUrl, parseLink} from '../src/core/link-model.mjs';

test('Link messages parse exactly as the native side writes them', () => {
  assert.deepEqual(parseLink('[WESH Link] Pedido\nhttps://example.org/news'), {kind: 'request', url: 'https://example.org/news'});
  assert.deepEqual(parseLink('[WESH Link] Disponible\nSitios: example.org, wikipedia.org\nHasta 20 pedidos al día'),
    {kind: 'offer', sites: ['example.org', 'wikipedia.org'], dailyRequests: 20});
  assert.deepEqual(parseLink('[WESH Link] Respuesta\nhttps://example.org/\nEstado: 200 · 1234 bytes de texto'),
    {kind: 'answer', url: 'https://example.org/', status: 200, bytes: 1234});
  assert.deepEqual(parseLink('[WESH Link] No se pudo\nhttps://x.org/\nMotivo: Ya usaste lo que te corresponde hoy'),
    {kind: 'refused', url: 'https://x.org/', reason: 'Ya usaste lo que te corresponde hoy'});
  assert.deepEqual(parseLink('[WESH Link] Ya no disponible'), {kind: 'withdraw'});
  for (const body of ['[WESH Link] Pedido\nhttp://example.org/', '[WESH Link] Pedido\nhttps://example.org/\nmás', 'Hola',
    '[WESH Link] Disponible\nSitios: \nHasta 0 pedidos al día', null]) assert.equal(parseLink(body), null);
});

test('only https names on the standard port can be asked for', () => {
  assert.equal(isHttpsUrl('https://es.wikipedia.org/wiki/Bogotá'), true);
  for (const url of ['http://example.org', 'https://user@example.org', 'https://example.org:8443/', 'https://10.0.0.1/',
    'https://[::1]/', 'https://intranet/', 'javascript:alert(1)', 'https://a b.org']) assert.equal(isHttpsUrl(url), false, url);
  assert.equal(normalizeUrl(' wikipedia.org/wiki/WESH '), 'https://wikipedia.org/wiki/WESH');
  assert.equal(normalizeUrl('http://x.org'), 'http://x.org');
});

test('the latest offer counts, and a later withdrawal cancels it', () => {
  const offer = {id: 'a', outgoing: false, body: '[WESH Link] Disponible\nSitios: example.org\nHasta 5 pedidos al día'};
  const withdraw = {id: 'b', outgoing: false, body: '[WESH Link] Ya no disponible'};
  const mine = {id: 'c', outgoing: true, body: '[WESH Link] Disponible\nSitios: mine.org\nHasta 5 pedidos al día'};
  assert.equal(activeOffer([offer]).id, 'a');
  assert.equal(activeOffer([offer, withdraw]), null);
  assert.equal(activeOffer([withdraw, offer, mine]).sites[0], 'example.org');
  assert.equal(activeOffer([{...offer, deleted: true}]), null);
});

test('Link lines say what happened from each side', () => {
  assert.equal(linkHeadline({kind: 'request'}, true), 'Pediste una página por WESH Link');
  assert.equal(linkHeadline({kind: 'answer'}, false), 'Llegó la página que pediste');
  assert.equal(linkDetail({kind: 'answer', url: 'https://x.org/', status: 200, bytes: 2048}),
    'https://x.org/. Llega como archivo de texto de 2 KB, sin imágenes ni código.');
  assert.equal(formatBytes(2 * 1024 * 1024), '2 MB');
  assert.equal(formatBytes(512 * 1024), '512 KB');
});
