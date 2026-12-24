/**
 * Records are encrypted before committing to IndexedDB. A fresh, non-extractable
 * key protects each revision. This prevents plaintext persistence, not scripts
 * running in this origin. Never load third-party scripts on these pages.
 */
const databaseName = "ritoma-account";
type Envelope = {
  key: CryptoKey;
  nonce: Uint8Array<ArrayBuffer>;
  bytes: ArrayBuffer;
};

async function openVault() {
  return new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open(databaseName, 1);
    request.onupgradeneeded = () => request.result.createObjectStore("records");
    request.onsuccess = () => resolve(request.result);
    request.onblocked = request.onerror = () =>
      reject(new Error("Cannot open private storage"));
  });
}

async function transaction(
  name: string,
  edit?: (store: IDBObjectStore) => void,
): Promise<Envelope | undefined> {
  const db = await openVault();
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction("records", edit ? "readwrite" : "readonly", {
        durability: "strict",
      });
      const store = tx.objectStore("records");
      const read = edit ? undefined : store.get(name);
      tx.oncomplete = () => resolve(read?.result);
      tx.onabort = tx.onerror = () =>
        reject(new Error("Private storage transaction failed"));
      edit?.(store);
    });
  } finally {
    db.close();
  }
}

export function record<T>(name: string) {
  const additionalData = new TextEncoder().encode(name);
  return {
    async read(): Promise<T | undefined> {
      const item = await transaction(name);
      if (!item) return;
      const plain = await crypto.subtle.decrypt(
        { name: "AES-GCM", iv: item.nonce, additionalData },
        item.key,
        item.bytes,
      );
      return JSON.parse(new TextDecoder().decode(plain));
    },
    async save(value: T, remove: string[] = []) {
      const key = await crypto.subtle.generateKey(
        { name: "AES-GCM", length: 256 },
        false,
        ["encrypt", "decrypt"],
      );
      const nonce = crypto.getRandomValues(new Uint8Array(12));
      const bytes = await crypto.subtle.encrypt(
        { name: "AES-GCM", iv: nonce, additionalData },
        key,
        new TextEncoder().encode(JSON.stringify(value)),
      );
      await transaction(name, (store) => {
        store.put({ key, nonce, bytes } satisfies Envelope, name);
        for (const other of remove) store.delete(other);
      });
    },
    async clear(remove: string[] = []) {
      await transaction(name, (store) => {
        store.delete(name);
        for (const other of remove) store.delete(other);
      });
    },
  };
}

export async function exclusively<T>(
  perform: () => Promise<T>,
  lock = databaseName,
): Promise<T> {
  return await navigator.locks.request(lock, perform);
}
