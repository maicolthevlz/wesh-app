import {createIdentity, editIdentity} from './profile.mjs';

function openDatabase() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open('wesh-profile', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('identity');
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    request.onblocked = () => reject(new Error('Cierra las otras ventanas de WESH e inténtalo de nuevo.'));
  });
}

function access(database, mode, update) {
  return new Promise((resolve, reject) => {
    const transaction = database.transaction('identity', mode);
    const store = transaction.objectStore('identity');
    const request = store.get('local');
    let result;
    transaction.oncomplete = () => resolve(result);
    transaction.onabort = () => reject(transaction.error || new Error('No se pudo guardar el perfil.'));
    request.onsuccess = () => {
      try {
        result = update ? update(request.result) : request.result;
        if (update) store.put(result, 'local');
      } catch (error) {
        transaction.abort();
        reject(error);
      }
    };
  });
}

export async function openWebProfile() {
  if (!globalThis.crypto?.subtle) throw new Error('Abre WESH desde localhost o HTTPS.');
  const database = await openDatabase();
  const toProfile = ({alias, fingerprint}) => ({alias, fingerprint});
  try {
    if (!await access(database, 'readonly')) {
      const candidate = await createIdentity();
      await access(database, 'readwrite', existing => existing ?? candidate);
    }
  } catch (error) {
    database.close();
    throw error;
  }
  return {
    getProfile: async () => toProfile(await access(database, 'readonly')),
    setAlias: async ({alias}) =>
      toProfile(await access(database, 'readwrite', identity => editIdentity(identity, alias)))
  };
}
