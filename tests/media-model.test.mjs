import test from 'node:test';
import assert from 'node:assert/strict';
import {canCancel, canPause, createSpeedMeter, formatSpeed, formatSize, mediaKind, mediaLine, canOpen} from '../src/core/media-model.mjs';
import {formatDuration, isVoiceNote} from '../src/core/media-model.mjs';

test('sizes read like people say them', () => {
  assert.equal(formatSize(900), '900 B');
  assert.equal(formatSize(12 * 1024), '12 KB');
  assert.equal(formatSize(3.25 * 1024 * 1024), '3,3 MB');
});

test('kinds follow the mime type', () => {
  assert.equal(mediaKind('image/jpeg'), 'Foto');
  assert.equal(mediaKind('video/mp4'), 'Video');
  assert.equal(mediaKind('audio/ogg'), 'Audio');
  assert.equal(mediaKind('application/pdf'), 'PDF');
  assert.equal(mediaKind('application/zip'), 'Archivo');
});

test('progress shows only while receiving', () => {
  const media = {mime: 'image/png', size: 2 * 1024 * 1024, state: 'receiving', received: 1024 * 1024};
  assert.equal(mediaLine({media}), 'Foto · recibiendo 1,0 MB de 2,0 MB');
  assert.equal(mediaLine({media: {...media, state: 'complete'}}), 'Foto · 2,0 MB');
  assert.equal(mediaLine({media: {...media, state: 'refused'}}), 'Foto · 2,0 MB · no se pudo transferir');
  assert.equal(mediaLine({body: 'hola'}), '');
});

test('a file opens once complete, or always for the sender', () => {
  assert.equal(canOpen({media: {state: 'receiving'}}), false);
  assert.equal(canOpen({media: {state: 'complete'}}), true);
  assert.equal(canOpen({outgoing: true, media: {state: 'sending'}}), true);
  assert.equal(canOpen({outgoing: false, media: {state: 'refused'}}), false);
  assert.equal(canOpen({body: 'hola'}), false);
});

test('cancel and pause only where they make sense', () => {
  assert.equal(canCancel({outgoing: true, delivered: false, media: {state: 'sending'}}), true);
  assert.equal(canCancel({outgoing: true, delivered: true, media: {state: 'sending'}}), false);
  assert.equal(canCancel({outgoing: false, media: {state: 'paused'}}), true);
  assert.equal(canCancel({outgoing: false, media: {state: 'complete'}}), false);
  assert.equal(canPause({outgoing: false, media: {state: 'receiving'}}), true);
  assert.equal(canPause({outgoing: true, media: {state: 'sending'}}), false);
});

test('speed comes from two real samples', () => {
  let clock = 1000;
  const measure = createSpeedMeter(() => clock);
  const message = received => ({id: 'm', media: {state: 'receiving', received, size: 10_000_000}});
  assert.equal(measure(message(0)), 0);
  clock += 2000;
  assert.equal(measure(message(200_000)), 100_000);
  clock += 100;
  assert.equal(measure(message(210_000)), 100_000);
  assert.equal(formatSpeed(100_000), '98 KB/s');
  assert.equal(formatSpeed(0), '');
  assert.equal(measure({id: 'm', media: {state: 'complete'}}), 0);
});

test('paused and cancelled lines', () => {
  assert.match(mediaLine({media: {state: 'paused', mime: 'video/mp4', size: 2048, received: 1024}}), /en pausa · 1 KB de 2 KB/);
  assert.match(mediaLine({media: {state: 'cancelled', mime: 'image/png', size: 10}}), /cancelado/);
  assert.match(mediaLine({media: {state: 'receiving', mime: 'image/png', size: 2048, received: 1024}}, 2048), /2 KB\/s/);
});

test('voice notes are named as such and their time reads as m:ss', () => {
  const note = {body: 'Nota de voz 0:07.m4a', media: {mime: 'audio/mp4', size: 30000, state: 'complete'}};
  assert.equal(isVoiceNote(note), true);
  assert.equal(mediaLine(note), 'Nota de voz · 29 KB');
  assert.equal(isVoiceNote({body: 'cancion.m4a', media: {mime: 'audio/mp4'}}), false);
  assert.equal(isVoiceNote({body: 'Nota de voz 0:07.m4a', media: {mime: 'audio/mpeg'}}), false);
  assert.equal(formatDuration(0), '0:00');
  assert.equal(formatDuration(65_400), '1:05');
  assert.equal(formatDuration(400_000, 300_000), '5:00');
  assert.equal(formatDuration(-5), '0:00');
});

test('photos show and audio plays inside the chat once the whole file is here', async () => {
  const {canPreview, canPlay} = await import('../src/core/media-model.mjs');
  const photo = {outgoing: false, media: {mime: 'image/jpeg', size: 10, state: 'complete'}};
  assert.equal(canPreview(photo), true);
  assert.equal(canPlay(photo), false);
  assert.equal(canPreview({...photo, media: {...photo.media, state: 'receiving'}}), false);
  const song = {outgoing: true, media: {mime: 'audio/mpeg', size: 10, state: 'sending'}};
  assert.equal(canPlay(song), true);
  assert.equal(canPreview(song), false);
});

test('once-only voice notes play inside WESH and never open elsewhere', async () => {
  const {ONCE_MIME, isOnce, canPlay} = await import('../src/core/media-model.mjs');
  const note = {body: 'Nota de voz 0:07.m4a', outgoing: false, media: {mime: ONCE_MIME, size: 2048, state: 'complete'}};
  assert.equal(isOnce(note), true);
  assert.equal(isVoiceNote(note), true);
  assert.equal(canPlay(note), true);
  assert.equal(canOpen(note), false);
  assert.equal(mediaLine(note), 'Nota de voz · una escucha · 2 KB');
  const played = {...note, media: {...note.media, played: true}};
  assert.equal(canPlay(played), false);
  assert.equal(mediaLine(played), 'Nota de voz · escuchada');
  assert.equal(canOpen({...note, media: {...note.media, mime: 'audio/mp4'}}), true);
});

test('the sender sees how much the other phone took, and how fast', async () => {
  const sending = {body: 'video.mp4', outgoing: true, delivered: false, media: {mime: 'video/mp4', size: 4 * 1024 * 1024, state: 'sending', sent: 1024 * 1024}};
  assert.equal(mediaLine(sending), 'Video · enviando 1,0 MB de 4,0 MB');
  assert.equal(mediaLine(sending, 512 * 1024), 'Video · enviando 1,0 MB de 4,0 MB · 512 KB/s');
  assert.equal(mediaLine({...sending, media: {...sending.media, sent: 4 * 1024 * 1024}}), 'Video · 4,0 MB · comprobando en el otro teléfono');
  assert.equal(mediaLine({...sending, delivered: true}), 'Video · 4,0 MB');
  assert.equal(mediaLine({...sending, media: {...sending.media, sent: 0}}), 'Video · 4,0 MB');
  let time = 0;
  const measure = createSpeedMeter(() => time);
  assert.equal(measure(sending), 0);
  time = 1000;
  assert.equal(measure({...sending, media: {...sending.media, sent: 2 * 1024 * 1024}}), 1024 * 1024);
});

test('a photo for one view never shows a preview or opens elsewhere, and says when it was seen', async () => {
  const {ONCE_IMAGE_MIME, isOnce, isOnceImage, canPreview, canPlay, isVideo} = await import('../src/core/media-model.mjs');
  const photo = {body: 'Foto de una vista.jpg', outgoing: false, media: {mime: ONCE_IMAGE_MIME, size: 90000, state: 'complete'}};
  assert.equal(isOnce(photo), true);
  assert.equal(isOnceImage(photo), true);
  assert.equal(canPreview(photo), true);
  assert.equal(canOpen(photo), false);
  assert.equal(canPlay(photo), false);
  assert.equal(mediaLine(photo), 'Foto · una vista · 88 KB');
  assert.equal(mediaLine({...photo, outgoing: true, media: {...photo.media, state: 'sending', played: true}}), 'Foto · vista');
  assert.equal(canPreview({...photo, media: {...photo.media, played: true}}), false);
  assert.equal(isVideo({media: {mime: 'video/mp4'}}), true);
  assert.equal(canPreview({outgoing: false, media: {mime: 'video/mp4', size: 1, state: 'complete'}}), true);
});
