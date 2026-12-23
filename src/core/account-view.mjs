import {QA_BUILD} from '../release-policy.mjs';
const htmlEscape = value => String(value ?? '').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const passwordField = (label='Contraseña', min=1) => `<label>${label}<div class="account-password"><input name="password" type="password" minlength="${min}" maxlength="128" autocomplete="${min>1?'new-password':'current-password'}" required><button type="button" class="btn q" data-act="toggle-password" aria-label="Mostrar contraseña">Mostrar</button></div></label>`;
const emailField = '<label>Correo electrónico<input type="email" name="email" autocomplete="email" required maxlength="254"></label>';
const button = (action,label,kind='q') => `<button type="button" class="btn ${kind}" data-act="${action}">${label}</button>`;
export function createAccountView(account, ads, chat) {
  let root, route='home', session={}, profile=null, avatar='', notice='', generation=0, consent={}, deviceList=[], identities=[], blocked=[], legalVersions=[], selectedLegal=null;
  let pending=false, adListener;
  const isHere = () => root?.isConnected;
  function setNotice(message) { notice=message; if(isHere()) root.querySelector('#account-status').textContent=message; }
  async function context(screen) {
    if (!ads?.setContext) return;
    try { await ads.hide(); await ads.setContext({screen,busy:screen!=='settings'}); } catch {}
  }
  async function refresh() {
    if (!account?.status) return;
    try { session = await account.status(); } catch { session={}; }
  }
  async function loadProfile() {
    if (!session.signedIn) return;
    try { const value=await account.getProfile(); profile=value.profile; avatar=value.avatar || ''; }
    catch { setNotice('No se pudo actualizar el perfil remoto. Tus funciones locales están disponibles.'); }
  }
  async function navigate(next) {
    const run=++generation;
    route=next; notice=''; pending=false;
    await context(next==='settings'?'settings':next==='home'?'profile':next==='privacy'?'privacy':next==='legal'?'legal':'auth');
    if (!isHere() || run!==generation) return;
    paint();
    if(next==='account') { await refresh(); await loadProfile(); }
    if(next==='devices' && session.signedIn) {
      try { deviceList=(await account.linkedDevices()).devices; identities=(await account.identities()).identities; } catch { setNotice('Conecta Internet para consultar los vínculos.'); }
    }
    if(next==='blocked' && chat?.listContacts) { try { blocked=(await chat.listContacts()).contacts.filter(p=>p.blocked); } catch {} }
    if(next==='legal' && account?.legalVersions && session.configured) { try { legalVersions=(await account.legalVersions()).documents; } catch {} }
    if(next==='consent'  && ads?.getStatus) { try { consent=await ads.getStatus(); } catch {} }
    if(run===generation && isHere()) { paint(); if(next==='settings') await placeBanner(run); }
  }
  async function placeBanner(run) {
    if(!ads?.getStatus || run!==generation || route!=='settings') return;
    try {
      const state=await ads.getStatus();
      if(!state.allowed || !state.configured || !state.online || run!==generation || !isHere()) return;
      const slot=root.querySelector('#settings-ad');
      if(!slot) return;
      slot.hidden=false;
      // Slot stays labelled and reserved only while the native view is pending/visible.
      const rect=slot.getBoundingClientRect();
      const width=Math.min(320,Math.floor(rect.width));
      if(width<320 || rect.top<0 || rect.bottom>innerHeight) { slot.hidden=true; return; }
      const result=await ads.show({placement:'settings_banner',rect:{x:Math.round(rect.left+(rect.width-width)/2),y:Math.round(rect.top+20),width,height:50}});
      if(!result.accepted || run!==generation) { slot.hidden=true; await ads.hide(); }
    } catch { const slot=root?.querySelector('#settings-ad'); if(slot) slot.hidden=true; }
  }
  function paint() {
    if(!isHere()) return;
    const back=route==='home'?'':button('home','Volver a Tú');
    const configNote=session.configured===false?'<p class="mut sm">Cuenta remota aún no configurada. WESH local funciona normalmente.</p>':'';
    const form=(name,fields,label)=>`<form class="stack account-form" data-form="${name}">${fields}<button type="submit" class="btn p">${label}</button></form>`;
    const menu=(title,description,action)=>`<button type="button" data-act="${action}" class="account-row"><span><strong>${title}</strong><small>${description}</small></span><span aria-hidden="true">›</span></button>`;
    const legal='<div class="stack">'+['privacy','terms','advertising','community','deletion','data-treatment','licenses'].map((key,i)=>`<button class="btn q" data-act="read-offline" data-id="${key}">${['Política de privacidad','Términos y condiciones','Política de publicidad','Normas comunitarias','Eliminación de datos','Tratamiento de datos personales','Licencias'][i]}</button>`).join('')+'</div>';
    let content='';
    switch(route) {
      case 'home': content = `<h2>Cuenta y ajustes</h2><p class="mut sm">Tu identidad local es independiente de la cuenta remota.</p>
          ${menu(session.signedIn?'Mi cuenta':'Iniciar sesión o registrarse','Cuenta opcional · Neon','account')}
          ${menu('Ajustes','Privacidad y seguridad','settings')}`; break;
      case 'account': content = `<h2>Mi cuenta</h2>${configNote}${session.signedIn ?
        `<p class="mut sm">${htmlEscape(session.email)} · sesión guardada en este dispositivo</p>
        ${avatar.startsWith('data:image/png;base64,')?`<img class="cloud-avatar" alt="Avatar" src="${htmlEscape(avatar)}">`:''}
        ${form('profile',`<label>Usuario único<input name="username" pattern="[a-z0-9_]{3,24}" required maxlength="24" autocomplete="username" value="${htmlEscape(profile?.username)}"></label>
        <label>Nombre visible<input name="displayName" maxlength="60" required value="${htmlEscape(profile?.display_name)}"></label><label>Biografía<textarea name="bio" maxlength="240">${htmlEscape(profile?.bio)}</textarea></label>`,'Guardar perfil remoto')}
        ${profile?'<label>Avatar privado<input type="file" id="account-avatar-file" accept="image/png,image/jpeg,image/webp"></label>':''}
        ${button('logout','Cerrar sesión')}${button('privacy','Privacidad y seguridad')}` :
        `<p class="mut">Inicia con correo o nombre de usuario y contraseña. Configura tu nombre de usuario después de verificar el correo.</p>
        ${form('login','<label>Correo o nombre de usuario<input type="text" name="email" autocomplete="username" required maxlength="254"></label>'+passwordField(),'Iniciar sesión')}
        ${QA_BUILD?button('signup','Crear cuenta')+button('verify','Verificar correo'):'<p class="mut sm">El registro público está pendiente de la validación de correo y de la aprobación legal.</p>'}${button('recovery','Recuperar contraseña')}${button('home','Continuar sin cuenta')}`}`; break;
      case 'signup': if(!QA_BUILD) {content='<p>Registro público aún no habilitado.</p>';break;} content=`<h2>Crear cuenta</h2>${configNote}<p class="mut sm">Verifica tu correo antes de escoger el nombre de usuario. Cuenta opcional; no se sincronizan chats ni claves privadas.</p>
        ${form('register',emailField+passwordField('Contraseña (mínimo 12 caracteres)',12)+'<label class="checkline"><input type="checkbox" name="terms" required> He leído los términos y la política de privacidad (borradores en esta compilación)</label>','Enviar verificación')}${button('legal','Documentos legales')}${button('account','Ya tengo cuenta')}`; break;
      case 'verify': content=`<h2>Verifica tu correo</h2><p class="mut sm">Introduce el código de confirmación recibido por correo.</p>${form('verify',emailField+'<label>Código de confirmación<input name="code" inputmode="numeric" pattern="[0-9]{6,10}" required autocomplete="one-time-code"></label>','Confirmar correo')}${button('account','Volver a iniciar sesión')}`; break;
      case 'recovery': content=`<h2>Recuperar contraseña</h2><p class="mut sm">Solicita un código de recuperación por correo. Si la cuenta existe, recibirás instrucciones.</p>${form('recovery',emailField,'Enviar código')}
        ${form('reset',emailField+'<label>Código de recuperación<input name="code" inputmode="numeric" pattern="[0-9]{6,10}" required autocomplete="one-time-code"></label>'+passwordField('Nueva contraseña',12),'Actualizar contraseña')}`; break;
      case 'settings': content=`<h2>Ajustes</h2>${menu('Privacidad y seguridad','Consentimiento, permisos y datos','privacy')}
        ${menu('Cuenta remota','Perfil y sesión','account')}<div id="settings-ad" hidden><small class="mut">Publicidad</small><div style="height:50px"></div></div>`; break;
      case 'privacy': content=`<h2>Privacidad y seguridad</h2>
        ${menu('Documentos legales','Políticas, normas y licencias · offline','legal')}
        ${menu('Preferencias publicitarias','Gestionar consentimiento','consent')}
        ${menu('Gestionar permisos','Ajustes de Android','permissions')}
        ${menu('Dispositivos vinculados','Vinculación remota opcional','devices')}
        ${menu('Exportar mis datos','Archivo local o de mi cuenta','export')}
        ${menu('Eliminar datos locales','Borrar identidad, chats y ajustes del teléfono','local-delete')}
        ${menu('Eliminar cuenta','Eliminar datos remotos; conserva identidad local','delete')}
        ${menu('Reportar usuarios / soporte','Envío voluntario de reporte remoto','report')}
        ${menu('Usuarios bloqueados','Gestionar contactos locales','blocked')}
        ${button('settings','Volver a Ajustes')}`; break;
      case 'legal': content=`<h2>Documentos legales</h2><p class="mut sm">Borradores bilingües disponibles sin Internet. Pendientes de datos del responsable y revisión de publicación.</p>${legal}${legalVersions.length?'<h3>Versiones publicadas</h3>'+legalVersions.map(d=>`<button type=button class='btn q' data-act='read-legal' data-id='${htmlEscape(d.kind)}' data-version='${htmlEscape(d.version)}'>${htmlEscape(d.title)} · ${htmlEscape(d.version)}</button>`).join(''):''}`; break;
      case 'legal-document': content=`<h2>${htmlEscape(selectedLegal?.title)}</h2><p style='white-space:pre-wrap'>${htmlEscape(selectedLegal?.body)}</p>${selectedLegal?.version&&session.signedIn?button('accept-legal','Aceptar esta versión'):''}${button('legal','Volver a documentos')}`; break;
      case 'consent': content=`<h2>Preferencias publicitarias</h2><p>La publicidad es opcional. Start.io permanece desactivado sin App ID propio, consentimiento y configuración válida. No se le entregan chats, contactos ni claves.</p>
        <p class="mut sm">Estado: ${consent.consent?.granted?'preferencia otorgada':'sin autorización'} · ${consent.allowed?'elegible para pruebas':'sin anuncios'}</p>
        ${form('consent','<label class="checkline"><input type="checkbox" name="adult" required> Confirmo ser mayor de edad</label><label>Región<select name="region" required><option value="unknown">No determinada / prefiero no decir</option><option value="outside_eea_uk">Fuera de EEE y Reino Unido</option><option value="eea_uk">EEE o Reino Unido</option></select></label><label class="checkline"><input type="checkbox" name="granted" required> Autorizo voluntariamente publicidad de prueba conforme a la política</label>','Guardar preferencia')}
        ${button('withdraw','Retirar consentimiento')}${session.signedIn?button('sync-privacy','Guardar mi preferencia publicitaria en mi cuenta'):''}${button('privacy','Volver a privacidad')}`; break;
      case 'devices': content=`<h2>Dispositivos vinculados</h2><p class="mut">Estos vínculos no permiten recuperar claves privadas ni leer mensajes.</p>${!session.signedIn?button('account','Iniciar sesión'):form('link','<label>Nombre del dispositivo<input name="label" required maxlength="60" value="Mi Android"></label>','Vincular este dispositivo')+
        deviceList.map(d=>`<div class="account-row"><span>${htmlEscape(d.label)}</span><button class="btn q" data-act="unlink-device" data-id="${htmlEscape(d.id)}">Desvincular</button></div>`).join('')+
        button('link-identity','Autorizar huella pública')+identities.map(i=>`<div class="stack"><code style="overflow-wrap:anywhere">${htmlEscape(i.fingerprint)}</code><button class="btn q" data-act="unlink-identity" data-id="${htmlEscape(i.fingerprint)}">Desvincular huella</button></div>`).join('')}`; break;
      case 'export': content=`<h2>Exportar datos</h2><p class="mut">La exportación local incluye conversaciones y zonas en texto legible. Guárdala solo donde confíes. No exporta claves privadas ni tokens.</p>${button('export-local','Guardar datos locales')}${button('export-account','Guardar datos de cuenta (Internet)')}`; break;
      case 'local-delete': content=`<h2>Eliminar datos locales</h2><p>Elimina definitivamente la instalación, identidad criptográfica, mensajes, zonas, preferencias y sesión local. No elimina la cuenta remota ni las copias en otros dispositivos.</p>
        ${form('clear','<label>Escribe BORRAR<input name="confirmation" pattern="BORRAR" required autocomplete="off"></label>','Borrar datos del teléfono')}`; break;
      case 'delete': content=`<h2>Eliminar cuenta</h2><p>Elimina cuenta, avatar, perfil y datos remotos. Conserva los datos y la identidad local. Esta operación es irreversible.</p>${session.signedIn?form('delete',passwordField()+'<label>Escribe ELIMINAR<input name="confirmation" pattern="ELIMINAR" required autocomplete="off"></label>','Eliminar cuenta remota'):button('account','Iniciar sesión para verificar identidad')}`; break;
      case 'report': content=`<h2>Reportes y soporte</h2><p class="mut">Solo se envía lo que escribas. No adjuntes conversaciones, contraseñas ni datos sensibles. El canal humano de soporte está pendiente de confirmación.</p>${session.signedIn?form('report','<label>Categoría<select name="category"><option value="abuse">Abuso</option><option value="security">Seguridad</option><option value="bug">Error</option><option value="support">Soporte</option><option value="other">Otro</option></select></label><label>Detalle<textarea name="details" required maxlength="2000"></textarea></label>','Enviar reporte'):button('account','Iniciar sesión para reportar')}`; break;
      case 'blocked': content=`<h2>Usuarios bloqueados</h2>${blocked.length?blocked.map(p=>`<div class="account-row"><span>${htmlEscape(p.alias)}</span><button class="btn q" data-act="unblock" data-id="${htmlEscape(p.fingerprint)}">Desbloquear</button></div>`).join(''):'<p class="mut">No hay contactos bloqueados.</p>'}`; break;
    }
    root.innerHTML=`<section class="account-panel stack">${back}${content}<p id="account-status" role="status" class="mut sm">${htmlEscape(notice)}</p></section>`;
  }
  async function submit(event) {
    const form=event.target.closest('[data-form]'); if(!form) return;
    event.preventDefault(); if(pending) return;
    const values=Object.fromEntries(new FormData(form)); const action=form.dataset.form;
    const run= generation; pending=true; form.querySelector('button[type=submit]').disabled=true;
    try {
      if (!account && action!=='consent') throw Error('Función disponible en Android.');
      switch(action) {
        case 'login': await account.login(values); await navigate('account'); break;
        case 'register': await account.register({email:values.email,password:values.password}); await navigate('verify'); setNotice('Revisa tu correo para verificar la cuenta.'); break;
        case 'verify': await account.verifyEmail(values); await navigate('account'); setNotice('Correo verificado. Inicia sesión con tu contraseña.'); break;
        case 'recovery': await account.recovery(values); setNotice('Si la cuenta existe, recibirás instrucciones.'); break;
        case 'reset': await account.resetPassword(values); await navigate('account'); setNotice('Contraseña actualizada. Inicia sesión de nuevo.'); break;
        case 'profile': await account.saveProfile(values); await navigate('account'); setNotice('Perfil sincronizado.'); break;
        case 'link': await account.linkDevice(values); await navigate('devices'); setNotice('Dispositivo vinculado.'); break;
        case 'report': await account.report(values); form.reset(); setNotice('Reporte registrado.'); break;
        case 'delete': if(confirm('¿Eliminar definitivamente tu cuenta remota?')) { await account.deleteAccount(values); profile=null; avatar=''; await refresh(); await navigate('home'); setNotice('Cuenta remota eliminada.'); } break;
        case 'clear': if(confirm('¿Eliminar todos los datos locales? No podrás recuperar las claves ni los chats.')) await account.clearLocal(values); break;
        case 'consent': if(!ads?.setConsent) throw Error('Disponible en Android.'); await ads.setConsent({adult:values.adult==='on',granted:values.granted==='on',region:values.region}); await navigate('consent'); setNotice('Preferencia guardada.'); break;
      }
    } catch(e) { if(run===generation) setNotice(e.message || 'Operación no disponible.'); }
    finally { form.querySelectorAll('input[name=password]').forEach(el=>el.value=''); if(run===generation) { pending=false; const btn=form.querySelector('button[type=submit]'); if(btn) btn.disabled=false; } }
  }
  async function click(event) {
    const btn=event.target.closest('[data-act]'); if(!btn) return;
    const act=btn.dataset.act;
    if(['home','settings','privacy','legal','account','signup','verify','recovery','consent','devices','export','local-delete','delete','report','blocked'].includes(act)) { await navigate(act); return; }
    if(act==='toggle-password') { const field=btn.previousElementSibling; field.type=field.type==='password'?'text':'password'; btn.textContent=field.type==='password'?'Mostrar':'Ocultar'; return; }
    if(pending) return; pending=true;
    try {
      switch(act){
        case 'read-offline': {
          const files={privacy:'privacy.html',terms:'terms.html',advertising:'advertising.html',community:'community.html',deletion:'deletion.html','data-treatment':'data-treatment.html',licenses:'licenses.html'};
          if(!files[btn.dataset.id]) break;
          selectedLegal=null;
          await context('legal');
          route='legal-document'; ++generation;
          root.innerHTML=`<section class="account-panel stack"><button class="btn q" data-act="legal">Volver a documentos</button><iframe title="Documento legal offline" sandbox="allow-same-origin" src="legal/${files[btn.dataset.id]}" style="width:100%;height:65vh;border:1px solid var(--g3);border-radius:10px"></iframe><p id="account-status" role="status"></p></section>`;
          break;
        }
        case 'read-legal': {
          const result=await account.readLegalVersion({kind:btn.dataset.id,version:btn.dataset.version});
          if(!result.document) throw Error('Documento no disponible.');
          selectedLegal=result.document; await navigate('legal-document'); break;
        }
        case 'accept-legal': if(selectedLegal&&confirm('¿Aceptas esta versión del documento?')) { await account.acceptLegal({kind:selectedLegal.kind,version:selectedLegal.version,confirmed:true}); setNotice('Aceptación registrada.'); } break;
        case 'sync-privacy': if(confirm('¿Guardar solo la preferencia publicitaria en Neon? No incluye región ni edad.')) { await account.savePrivacy({advertisingOptIn:consent.consent?.granted===true}); setNotice('Preferencia remota guardada.'); } break;
        case 'permissions': if(account) await account.openPermissions(); else throw Error('Disponible en Android.'); break;
        case 'logout': { const r=await account.logout(); profile=null; avatar=''; await refresh(); await navigate('home'); setNotice(r.revoked?'Sesión cerrada.':'Sesión local cerrada, revocación remota no confirmada.'); break; }
        case 'withdraw': if(ads?.setConsent) { await ads.setConsent({granted:false,adult:false,region:'unknown'}); await navigate('consent'); setNotice('Consentimiento retirado.'); } break;
        case 'unlink-device': if(confirm('¿Quitar el vínculo remoto? No borra el teléfono.')) { await account.unlinkDevice({id:btn.dataset.id}); await navigate('devices'); } break;
        case 'link-identity': if(confirm('¿Compartir únicamente la clave pública y huella con tu cuenta?')) { await account.linkIdentity({confirmed:true}); await navigate('devices'); } break;
        case 'unlink-identity': if(confirm('¿Quitar el vínculo público remoto? Tu identidad local sigue intacta.')) { await account.unlinkIdentity({fingerprint:btn.dataset.id}); await navigate('devices'); } break;
        case 'unblock': await chat.setBlocked({fingerprint:btn.dataset.id,blocked:false}); await navigate('blocked'); break;
        case 'export-local': case 'export-account':
          if(!account) throw Error('Disponible en Android.');
          if(confirm('El archivo contiene datos personales. ¿Deseas guardarlo?')) { const r=await account.exportData({confirmed:true,mode:act==='export-local'?'local':'account'}); if(r.saved) setNotice('Archivo guardado.'); } break;
      }
    } catch(e) { setNotice(e.message || 'Operación no disponible.'); } finally { pending=false; }
  }
  async function change(event) {
    if(event.target.id!=='account-avatar-file') return;
    const file=event.target.files?.[0]; if(!file) return;
    if(file.size>2000000) { setNotice('Selecciona una imagen menor de 2 MB.'); return; }
    try { const base64=await new Promise((resolve,reject)=>{ const reader=new FileReader(); reader.onload=()=>resolve(String(reader.result).split(',')[1]); reader.onerror=reject; reader.readAsDataURL(file); }); await account.uploadAvatar({base64}); await navigate('account'); setNotice('Avatar actualizado.'); } catch(e) { setNotice(e.message || 'No se pudo cargar la imagen.'); }
  }
  const hideOnScroll=()=>{ if(route==='settings' && root?.querySelector('#settings-ad:not([hidden])')) { root.querySelector('#settings-ad').hidden=true; ads?.hide?.().catch(()=>{}); } };
  return {
    async mount(el) {
      root=el; document.addEventListener('scroll',hideOnScroll,true); window.addEventListener('resize',hideOnScroll); route='home'; notice=''; ++generation;
      root.addEventListener('click',click); root.addEventListener('submit',submit); root.addEventListener('change',change);
      paint(); await refresh(); if(isHere()) paint();
      if(ads?.addListener && !adListener) { adListener=await ads.addListener('adStateChanged',value=>{ if(!isHere()||route!=='settings') return; const slot=root.querySelector('#settings-ad'); if(slot && (value.state==='failed'||value.state==='hidden'||value.state==='unavailable')) slot.hidden=true; }); }
    },
    unmount() { document.removeEventListener('scroll',hideOnScroll,true); window.removeEventListener('resize',hideOnScroll); if(root) { root.removeEventListener('click',click); root.removeEventListener('submit',submit); root.removeEventListener('change',change); } root=null; ++generation; }
  };
}
