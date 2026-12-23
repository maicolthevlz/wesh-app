// WESH Optical on screen: draws codes with qrcode-generator (MIT) and reads them with jsQR
// (Apache-2.0), both copied into the app at build time. The camera is opened only after a tap,
// shows a visible "camera on" line while it runs, and stops on Close, on a result, or when the
// app goes to the background. No frame is stored or sent anywhere.
import {parseScan, fragment, createAssembler, scanMessage, qrSvgMarkup} from './qr-model.mjs';

const SINGLE_LIMIT = 300;
const FRAME_MS = 450;
let jsQRReady = null;

/** An SVG drawing of `text`, dark modules on a light square with the quiet zone the scanners need. */
export async function qrSvg(text) {
  const {default: qrcode} = await import('../vendor/qrcode.mjs');
  const code = qrcode(0, 'M');
  code.addData(text);
  code.make();
  return qrSvgMarkup(code.getModuleCount(), (row, col) => code.isDark(row, col));
}

function loadJsQR() {
  if (globalThis.jsQR) return Promise.resolve(globalThis.jsQR);
  jsQRReady ||= new Promise((resolve, reject) => {
    const script = document.createElement('script');
    script.src = 'js/jsQR.js';
    script.onload = () => globalThis.jsQR ? resolve(globalThis.jsQR) : reject(new Error('jsQR'));
    script.onerror = () => { jsQRReady = null; reject(new Error('jsQR')); };
    document.head.append(script);
  });
  return jsQRReady;
}

function sheet(title) {
  const previous = document.activeElement;
  const box = document.createElement('div');
  box.className = 'qr-sheet';
  box.setAttribute('role', 'dialog');
  box.setAttribute('aria-modal', 'true');
  box.setAttribute('aria-labelledby', 'qr-title');
  box.innerHTML = `<div class="qr-card stack"><div class="rline"><h2 id="qr-title">${esc(title)}</h2>
    <button class="ico" type="button" data-qr-close aria-label="Cerrar">${ic('x')}</button></div><div class="qr-body stack"></div></div>`;
  document.body.append(box);
  const cleanups = [];
  const close = () => {
    cleanups.splice(0).forEach(run => { try { run(); } catch {} });
    box.remove();
    previous?.focus?.();
  };
  box.addEventListener('click', event => { if (event.target === box || event.target.closest('[data-qr-close]')) close(); });
  box.addEventListener('keydown', event => { if (event.key === 'Escape') close(); });
  box.querySelector('[data-qr-close]').focus();
  return {box, body: box.querySelector('.qr-body'), close, onClose: run => cleanups.push(run)};
}

/**
 * Shows `text` as a code. Short texts are one static code; longer ones become an animated code
 * that loops its frames until the sheet closes or the frames expire.
 */
export async function showCode({title, text, hint}) {
  const view = sheet(title);
  view.body.innerHTML = `<div class="qr-frame" aria-live="off"></div><p class="mut sm">${esc(hint || '')}</p>
    <p class="mut sm" id="qr-progress" role="status"></p>`;
  const frame = view.body.querySelector('.qr-frame');
  try {
    if (new TextEncoder().encode(text).length <= SINGLE_LIMIT) {
      frame.innerHTML = await qrSvg(text);
      return view;
    }
    const frames = await fragment(text);
    const drawn = await Promise.all(frames.map(qrSvg));
    let index = 0;
    const tick = () => {
      frame.innerHTML = drawn[index];
      view.body.querySelector('#qr-progress').textContent = `Código animado: parte ${index + 1} de ${drawn.length}. Mantén la cámara quieta hasta que termine.`;
      index = (index + 1) % drawn.length;
    };
    tick();
    const timer = setInterval(tick, FRAME_MS);
    view.onClose(() => clearInterval(timer));
  } catch (error) {
    frame.innerHTML = `<p class="cor">${esc(error.message || 'No se pudo dibujar el código.')}</p>`;
  }
  return view;
}

/**
 * Opens the camera and reads codes until one is a WESH contact or zone invitation. `accept` lists
 * the kinds this screen wants; the result goes to `onResult` and the camera stops. Nothing read is
 * acted on here: the caller decides, and anything else is only described.
 */
export async function scanCode({title = 'Escanear código', accept = ['contact', 'zone'], onResult}) {
  const view = sheet(title);
  view.body.innerHTML = `<div class="qr-camera"><video playsinline muted aria-hidden="true"></video></div>
    <p class="qr-live" hidden>${ic('foto')} Cámara encendida. Se apaga al cerrar.</p>
    <p class="mut sm" id="qr-status" role="status">Pidiendo acceso a la cámara…</p>`;
  const video = view.body.querySelector('video');
  const status = view.body.querySelector('#qr-status');
  const say = text => { status.textContent = text; };
  if (!navigator.mediaDevices?.getUserMedia) {
    say('Este dispositivo no permite usar la cámara aquí. Puedes escribir el código a mano.');
    return view;
  }
  let stream, timer = 0, stopped = false;
  const stop = () => {
    stopped = true;
    clearTimeout(timer);
    stream?.getTracks().forEach(track => track.stop());
    stream = null;
    document.removeEventListener('visibilitychange', hidden);
  };
  const hidden = () => { if (document.hidden) view.close(); };
  view.onClose(stop);
  try {
    const [decoder, media] = await Promise.all([loadJsQR(), navigator.mediaDevices.getUserMedia({
      audio: false, video: {facingMode: {ideal: 'environment'}, width: {ideal: 1280}, height: {ideal: 720}}})]);
    if (stopped) { media.getTracks().forEach(track => track.stop()); return view; }
    stream = media;
    document.addEventListener('visibilitychange', hidden);
    video.srcObject = stream;
    await video.play().catch(() => {});
    view.body.querySelector('.qr-live').hidden = false;
    say('Apunta al código de la otra persona.');
    const canvas = document.createElement('canvas');
    const context = canvas.getContext('2d', {willReadFrequently: true});
    const assembler = createAssembler();
    let lastNote = '';
    const read = async () => {
      if (stopped) return;
      if (video.readyState >= 2 && video.videoWidth) {
        const scale = Math.min(1, 640 / video.videoWidth);
        canvas.width = Math.round(video.videoWidth * scale);
        canvas.height = Math.round(video.videoHeight * scale);
        context.drawImage(video, 0, 0, canvas.width, canvas.height);
        const image = context.getImageData(0, 0, canvas.width, canvas.height);
        const found = decoder(image.data, image.width, image.height, {inversionAttempts: 'dontInvert'});
        if (found?.data) {
          let result = parseScan(found.data);
          let note = '';
          if (result.kind === 'fragment') {
            const step = await assembler.add(result.text);
            if (step.status === 'done') {
              result = parseScan(step.payload);
              if (result.kind === 'fragment') result = {kind: 'unknown'};
            } else { note = scanMessage(step); result = null; }
          }
          if (result && accept.includes(result.kind)) {
            if (navigator.vibrate) navigator.vibrate(15);
            view.close();
            onResult?.(result);
            return;
          }
          if (result) note = result.kind === 'unknown' ? 'Ese código no es de WESH.'
            : result.kind === 'zone' ? 'Es una invitación a una zona. Ábrela desde Zonas, en Entrar con un código.'
            : 'Es el código de una persona. Escanéalo desde Radar.';
          if (note && note !== lastNote) { lastNote = note; say(note); }
        }
      }
      timer = setTimeout(read, 160);
    };
    read();
  } catch (error) {
    stop();
    say(error?.name === 'NotAllowedError'
      ? 'WESH no tiene permiso para usar la cámara. Puedes darlo en los ajustes de Android o escribir el código a mano.'
      : error?.message === 'jsQR' ? 'No se pudo cargar el lector de códigos.'
      : 'No se pudo abrir la cámara. Puedes escribir el código a mano.');
  }
  return view;
}
