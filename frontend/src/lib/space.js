import { reactive } from 'vue';
import { api } from './api';
import { app } from '../store';

/*
 * The open space: which tables it holds, what changed since its last commit, and therefore
 * which step of the journey it is on. The step is derived, never stored, so the trail cannot drift
 * from what is actually true of the files.
 */
// Per commit, kept for the session: reopening a work space shows the known answer at once.
const savedVerdicts = new Map((() => {
  try {
    return JSON.parse(sessionStorage.getItem('saved-verdicts') || '[]');
  } catch {
    return [];
  }
})());
function rememberVerdict(head, passed) {
  savedVerdicts.set(head, passed);
  try {
    sessionStorage.setItem('saved-verdicts', JSON.stringify([...savedVerdicts].slice(-300)));
  } catch {
    // a private window: remembered for this page only
  }
}

// Reads overlap (a screen opens the space while a save refreshes it): only the newest one may write
// what is shown. An older one, once it answers, waits for the newest instead.
let reads = 0;
let newest = null;

export const space = reactive({
  id: null,
  info: null,
  files: [], // [{ name, modified }]
  changes: [], // [{ path, change }]
  loading: false,
  missing: false,
  // Why the last read failed (cleared by the next one that works): what is shown may be out of date.
  error: null,
  // The last commit's own tests: the evidence for "Test" once nothing uncommitted is left to test.
  savedVerdict: null, // { head, passed }

  /** Opens a space (or the shared folder, for null) and reads it; rejects when it cannot be read. */
  open(id) {
    if (this.id !== id) {
      this.id = id;
      this.info = null;
      this.files = [];
      this.changes = [];
      this.missing = false;
      this.error = null;
    }
    return this.refresh();
  },

  /** Reads the open space again; rejects when it cannot be read, and says why in `error`. */
  refresh() {
    const read = readSpace(this, ++reads, this.id);
    newest = read;
    return read;
  },

  /** Records the last commit's tests as known (just committed from files whose tests all passed). */
  seedSaved(head, passed) {
    rememberVerdict(head, passed);
  },

  /** Runs the last commit's tests once per commit (a commit never changes, so neither does the answer). */
  checkSaved() {
    const head = this.info?.head;
    if (!head || this.changes.length || this.savedVerdict?.head === head) return;
    this.savedVerdict = null;
    const cached = savedVerdicts.get(head);
    if (cached !== undefined) {
      this.savedVerdict = { head, passed: cached };
      return;
    }
    api.commitTests(head)
      .then((r) => {
        rememberVerdict(head, r.passed && r.total > 0);
        if (this.info?.head === head) this.savedVerdict = { head, passed: r.passed && r.total > 0 };
      })
      .catch(() => {});
  },

  get tables() {
    return this.files.map((f) => f.name.replace(/\.dmn$/i, '')).sort();
  },

  /** How each table stands against the last commit. */
  changeOf(table) {
    const hits = this.changes.filter((c) => c.path === `dmn/${table}.dmn` || c.path === `yaml/${table}.yaml`);
    if (!hits.length) return null;
    if (hits.some((c) => c.path.startsWith('dmn/') && c.change === 'ADDED')) return 'new';
    if (hits.some((c) => c.path.startsWith('dmn/') && c.change === 'REMOVED')) return 'removed';
    return 'changed';
  },

  get changedTables() {
    const names = new Set(this.changes.map((c) => c.path.replace(/^(dmn|yaml)\//, '').replace(/\.(dmn|yaml)$/, '')));
    return [...names].sort();
  },

  get tryAvailable() {
    return !!this.id && app.info.allowDraftPublish;
  },

  get steps() {
    const env = app.info.env;
    const all = [
      { key: 'edit', label: 'Edit', to: '' },
      { key: 'test', label: 'Test', to: '/test' }
    ];
    if (this.id) {
      all.push({ key: 'version', label: 'Commit changes', to: '/version' });
      if (this.tryAvailable) all.push({ key: 'try', label: `Try in ${env}`, to: '/try' });
      all.push({ key: 'land', label: 'Merge', to: '/land' });
    }
    const current = this.current;
    const changed = this.changes.length > 0;
    const landed = !changed && !!this.info?.saved?.landed;
    const versioned = !changed && ((this.info?.ahead || 0) > 0 || landed);
    // A check mark is a claim; each one needs its own evidence, never just its place in the order.
    const done = {
      edit: changed || versioned,
      // Uncommitted changes: tested here. Nothing uncommitted: the last commit's own tests are the evidence.
      test: changed ? this.testedOk : versioned && this.savedVerdict?.head === this.info?.head && this.savedVerdict.passed,
      version: versioned,
      try: false,
      land: landed
    };
    // The last commit's tests are being checked: say so, rather than showing it as not done.
    const checking = { test: !changed && versioned && !landed && this.savedVerdict?.head !== this.info?.head };
    // ...and when they fail, say that: it is why nothing after it can happen.
    const failing = { test: this.savedFails };
    return all.map((s) => ({ ...s, current: s.key === current && !landed, done: !!done[s.key] && (s.key !== current || landed), checking: !!checking[s.key], failing: !!failing[s.key] }));
  },

  /** Nothing uncommitted, and the last commit's own tests fail. */
  get savedFails() {
    return !this.changes.length && !this.info?.saved?.landed && (this.info?.ahead || 0) > 0
      && this.savedVerdict?.head === this.info?.head && this.savedVerdict.passed === false;
  },

  get testedOk() {
    const verdicts = app.verdictsFor(this.id);
    const tables = this.id ? this.changedTables.filter((t) => this.changeOf(t) !== 'removed') : this.tables;
    return tables.length > 0 && tables.every((t) => verdicts[t]?.passed);
  },

  get current() {
    const changed = this.changes.length > 0;
    if (!this.id) return this.testedOk ? 'test' : 'edit';
    if (!changed && this.info?.saved?.landed) return 'land';
    const versioned = !changed && (this.info?.ahead || 0) > 0;
    if (!changed && !versioned) return 'edit';
    if (this.savedFails) return 'test';
    if (changed && !this.testedOk) return 'test';
    if (changed) return 'version';
    return this.tryAvailable ? 'try' : 'land';
  }
});

/*
 * One read of the open space. What it found is written only if no newer read started meanwhile;
 * otherwise it hands over to the newest, so whoever waits on it goes on with the newest state.
 */
async function readSpace(s, token, id) {
  const superseded = () => token !== reads;
  s.loading = true;
  try {
    let found;
    if (id) {
      const info = (await api.spaces()).find((x) => x.id === id) || null;
      if (superseded()) return newest;
      const [files, changes] = info ? await Promise.all([api.files(id), api.changes(id)]) : [[], []];
      if (superseded()) return newest;
      found = { info, missing: !info, files, changes };
    } else {
      const files = await api.files(null);
      if (superseded()) return newest;
      found = { info: null, missing: false, files, changes: [] };
    }
    Object.assign(s, found, { error: null });
    s.checkSaved();
  } catch (error) {
    if (superseded()) return newest;
    s.error = error.message;
    throw error;
  } finally {
    if (!superseded()) s.loading = false;
  }
}
