import test from 'node:test';
import assert from 'node:assert/strict';
import {readdir, readFile} from 'node:fs/promises';

// The Android helper splits every migration on ';' and runs each piece. A ';' inside a comment
// would hand SQLite half a sentence, and the upgrade would fail on people's phones.
test('every piece of a native migration is a SQL statement', async () => {
  const folder = 'native/sqlite/migrations';
  for (const name of (await readdir(folder)).filter(file => file.endsWith('.sql'))) {
    const pieces = (await readFile(`${folder}/${name}`, 'utf8')).split(';').map(piece => piece.trim()).filter(Boolean);
    for (const piece of pieces) {
      const code = piece.split('\n').filter(line => !line.trim().startsWith('--')).join('\n').trim();
      assert.ok(code === '' || /^(CREATE|ALTER|INSERT|UPDATE|DELETE|DROP|PRAGMA|END|BEGIN|SELECT|WITH|REPLACE)\b/i.test(code),
        `${name}: "${code.slice(0, 60)}" is not a statement`);
    }
  }
});

test('the native database version matches the last migration', async () => {
  const names = (await readdir('native/sqlite/migrations')).filter(file => file.endsWith('.sql')).sort();
  const last = Number(names.at(-1).slice(0, 3));
  const helper = await readFile('android/app/src/main/java/com/wesh/app/WeshProfilePlugin.kt', 'utf8');
  assert.match(helper, new RegExp(`SQLiteOpenHelper\\(context, databaseName, null, ${last}\\)`));
  assert.ok(helper.includes(`applyMigration(db, "${names.at(-1)}")`));
});
