<template>
  <div class="page-body wide screen pt-5">
    <div v-if="loadError" class="notice notice-needs">
      <p><strong>{{ file }} could not be opened.</strong> {{ loadError }}</p>
    </div>

    <TableMerge v-else-if="merge" :file="file" :merge="merge" @choose="choose" @focus="focus" />

    <p v-else-if="!decisions.length && !loaded" class="loading">Opening {{ file }}…</p>
    <template v-else-if="decisions.length || loaded">
      <div class="mb-5 flex items-end gap-0.5 overflow-x-auto border-b border-rule" role="tablist" aria-label="Tables in this domain">
        <button
          v-for="d in decisions"
          :key="d.id"
          type="button"
          role="tab"
          :aria-selected="tab === d.id"
          :class="tabClass(tab === d.id, { flagged: tabFlagged(d), edited: tabEdited(d) })"
          @click="tab = d.id"
        >
          <span v-if="tabEdited(d)" class="size-1.5 rounded-full bg-edit" aria-hidden="true"></span>{{ d.name }}<span v-if="tabFlagged(d)" class="size-1.5 rounded-full bg-needs" aria-hidden="true"></span>
          <span v-if="tabEdited(d) || tabFlagged(d)" class="sr-only">{{ [tabEdited(d) && 'changed', tabFlagged(d) && 'has problems'].filter(Boolean).join(', ') }}</span>
        </button>
        <button type="button" role="tab" :aria-selected="tab === 'relations'" :class="tabClass(tab === 'relations')" @click="tab = 'relations'">
          <Workflow :size="16" :stroke-width="1.75" aria-hidden="true" /> How they connect
        </button>
        <button type="button" :class="[tabClass(false), 'add ml-auto !text-ink-3 hover:!text-ink']" @click="addDecision"><Plus :size="16" :stroke-width="1.75" aria-hidden="true" /> Table</button>
      </div>

      <template v-if="tab === 'relations'">
      <RelationsView
        :decisions="decisions"
        :relations="relations"
        @open="(id) => (tab = id)"
        @use-result="useResult"
        @disconnect="disconnect"
        @rename-result="renameResult"
      />
      <EvaluatePanel
        v-if="decisions.some((d) => d.tabular)"
        class="overview-try mt-9"
        :decisions="decisions"
        :decision="overviewEnd"
        :ends="decisions.filter((d) => d.tabular).map((d) => d.id)"
        :start-at="overviewEnd.id"
        default-scope="whole"
        :xml="() => doc.serialize()"
        :blocks="blocks"
        :edited="dmnDirty"
        @answer="(a) => (answer = a)"
      />
      <TestSets
        class="overview-sets mt-9"
        :decisions="decisions"
        :blocks="blocks"
        :saved-blocks="savedBlocks"
        :results="lastRun?.tests || null"
        :stale="!!lastRun?.stale"
        :problems="problems"
        @edit-tests="editTests"
      />
      </template>

      <section v-else-if="decision" class="decision grid gap-4">
        <header class="flex flex-wrap items-center gap-x-7 gap-y-3">
          <input
            class="dname -ml-[7px] w-auto min-w-0 rounded border border-transparent bg-transparent px-1.5 py-0.5 text-xl font-bold tracking-[-0.012em] [field-sizing:content] hover:border-rule focus:border-ink focus:bg-ground focus:outline-none"
            :value="decision.name"
            aria-label="Table name"
            spellcheck="false"
            @change="edit(() => doc.renameDecision(decision.id, $event.target.value.trim() || decision.name))"
          />
          <div v-if="decision.tabular" class="flex items-center gap-2">
            <label class="meta" :for="`hp-${decision.id}`">When several rules match</label>
            <select :id="`hp-${decision.id}`" class="field h-8 w-auto" :value="decision.hitPolicy" @change="edit(() => doc.setHitPolicy(decision.id, $event.target.value, decision.aggregation))">
              <option v-for="p in HIT_POLICIES.filter((p) => p.runs !== false || p.value === decision.hitPolicy)" :key="p.value" :value="p.value">{{ p.runs === false ? `${p.label} (not run by this engine)` : p.label }}</option>
            </select>
            <select v-if="decision.hitPolicy === 'COLLECT'" class="field h-8 w-auto" :value="decision.aggregation" aria-label="How collected results are combined" @change="edit(() => doc.setHitPolicy(decision.id, 'COLLECT', $event.target.value))">
              <option v-for="a in AGGREGATIONS" :key="a.value" :value="a.value">{{ a.label }}</option>
            </select>
          </div>
          <div class="ml-auto flex items-center gap-2.5 @max-[900px]:ml-0">
            <span v-if="decision.requires.length" class="meta">Uses {{ decision.requires.map(nameOf).join(', ') }}</span>
            <button v-if="decision.tabular" type="button" class="btn btn-small" aria-haspopup="dialog" @click="syntaxOpen = true"><BookOpen aria-hidden="true" /> DMN syntax</button>
            <button v-if="ws && app.info.gitEnabled" type="button" class="btn btn-small" :aria-pressed="historyOpen" aria-controls="history-title" @click="toggleHistory"><History aria-hidden="true" /> History</button>
            <template v-if="confirmRemove === decision.id">
              <span class="meta">Remove {{ decision.name }}?</span>
              <button type="button" class="btn btn-small btn-danger" @click="removeDecision(decision.id)">Remove</button>
              <button type="button" class="btn btn-small btn-quiet" @click="confirmRemove = null">Keep</button>
            </template>
            <button v-else-if="decisions.length > 1" type="button" class="btn btn-small btn-quiet" @click="confirmRemove = decision.id">Remove table</button>
          </div>
        </header>

        <p v-if="edits.count || testChanges.count" class="edited-line state state-edit -mt-1">{{ changeLine }} — shown in blue</p>

        <p v-if="!decision.tabular" class="notice">{{ decision.name }} is a single expression, not a table, so it is not edited here. Its result is still shown in how the tables connect.</p>

        <!-- With the history open, it sits beside the grid; a cell picked in the grid is offered to it, not read. -->
        <div v-else :class="historyOpen ? 'grid grid-cols-[minmax(0,1fr)_minmax(300px,400px)] items-start gap-5 @max-[1180px]:grid-cols-1' : 'contents'">
        <RuleGrid
          :decision="decision"
          :fed-by="fedBy"
          :feeds="feeds"
          :cell-states="edits.cells"
          :column-states="edits.columns"
          :row-states="rowMarks"
          :sources="sourcesFor(decision.id)"
          :selected="historyOpen ? historyTarget : null"
          @select="onPick"
          @cell="(r, side, c, v) => edit(() => doc.setCell(decision.id, r, side, c, v))"
          @description="(r, v) => edit(() => doc.setDescription(decision.id, r, v))"
          @add-rule="(after) => edit(() => doc.addRule(decision.id, after))"
          @remove-rule="(r) => edit(() => doc.removeRule(decision.id, r), `Removed rule ${r + 1} from ${decision.name}.`)"
          @move-rule="(r, delta) => edit(() => doc.moveRule(decision.id, r, delta))"
          @column="(side, i, v) => changeColumn(decision, side, i, v)"
          @add-column="(side) => edit(() => (side === 'in' ? doc.addInput(decision.id, { expression: nextName('input'), typeRef: 'string' }) : doc.addOutput(decision.id, { name: nextName('result'), typeRef: 'string' })))"
          @remove-column="(side, i) => edit(() => doc.removeColumn(decision.id, side, i), 'Removed the column. Its cells in every rule went with it.')"
        />
        <HistoryPanel
          v-if="historyOpen"
          class="sticky top-4 max-h-[calc(100vh-150px)] overflow-auto @max-[1180px]:static @max-[1180px]:max-h-none"
          :domain="file"
          :ws="ws"
          :decision="decision"
          :selection="pick"
          :unsaved="historyUnsaved"
          :reload-key="historyReload"
          @target="(t) => (historyTarget = t)"
          @close="historyOpen = false"
        />
        </div>

        <EvaluatePanel
          v-if="decision.tabular"
          :decisions="decisions"
          :decision="decision"
          :xml="() => doc.serialize()"
          :blocks="blocks"
          :edited="dmnDirty"
          @answer="(a) => (answer = a)"
        />

        <TestSets
          v-if="decision.tabular"
          class="tests mt-7"
          :decisions="decisions"
          :blocks="blocks"
          :saved-blocks="savedBlocks"
          :results="lastRun?.tests || null"
          :stale="!!lastRun?.stale"
          :problems="problems"
          :ends="[decision.id]"
          @edit-tests="editTests"
        />
      </section>
    </template>

    <SyntaxSheet v-if="syntaxOpen" :decision="decision" @close="syntaxOpen = false" />
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { BookOpen, History, Plus, Workflow } from 'lucide-vue-next';
import EvaluatePanel from '../components/EvaluatePanel.vue';
import HistoryPanel from '../components/HistoryPanel.vue';
import TableMerge from '../components/TableMerge.vue';
import TestSets from '../components/TestSets.vue';
import RelationsView from '../components/RelationsView.vue';
import RuleGrid from '../components/RuleGrid.vue';
import SyntaxSheet from '../components/SyntaxSheet.vue';
import { api } from '../lib/api';
import { useBar } from '../lib/bar';
import { AGGREGATIONS, HIT_POLICIES } from '../lib/dmnModel';
import { verdictOf } from '../lib/failures';
import { tabClass } from '../lib/names';
import { space } from '../lib/space';
import { blockFor, expectationColumn, expectationName, isExpectation, parseSpec, serializeSpec, SCENARIO, toCellText } from '../lib/testSpec';
import { useAssistant } from '../lib/assistant';
import { useDomainEditor, useHistoryPick } from '../lib/useDomainEditor';
import { useTableSave } from '../lib/useTableSave';
import { app, spaceIdFromRoute, spacePath } from '../store';

// Unsaved edits survive leaving the screen: a draft is never thrown away by navigation.
const drafts = window.__camundaEvalDrafts || (window.__camundaEvalDrafts = new Map());

const route = useRoute();
const router = useRouter();
const ws = spaceIdFromRoute(route.params);
const file = route.params.file;
const draftKey = `${ws || ''}|${file}`;

// What was read, and the version a save must present.
const base = reactive({ dmn: { content: '', etag: null }, tests: { content: '', etag: null } });
const dmnDirty = ref(false);
const testsDirty = ref(false);
const dirty = computed(() => dmnDirty.value || testsDirty.value);
const loaded = ref(false);
const loadError = ref(null);
const syntaxOpen = ref(false);
const hints = ref([]);
const problems = ref([]);
const running = ref(false);
const confirmRemove = ref(null);

const verdict = computed(() => app.verdictsFor(ws)[file] || null);
// The last run's results stay on screen after an edit, marked as from before it, until the next run;
// the verdict itself is dropped, so nothing counts as tested until it is run again.
const lastRun = ref(null);
watch(verdict, (v) => { if (v) lastRun.value = { tests: v.tests, stale: false }; }, { immediate: true });
const markStale = () => { if (lastRun.value) lastRun.value = { ...lastRun.value, stale: true }; };

// Everything changed since the last save, in blue: compared rule by rule against what is stored.
const editor = useDomainEditor({
  savedDmn: () => base.dmn.content,
  savedTests: () => base.tests.content,
  // What was tested is no longer what is here.
  onEdit: () => { dmnDirty.value = true; app.forgetVerdict(ws, file); markStale(); },
  onTestsEdit: () => { testsDirty.value = true; app.forgetVerdict(ws, file); markStale(); }
});
const {
  doc, decisions, blocks, tab, answer, savedBlocks, edits, rowMarks, decision, relations, overviewEnd, nameOf, tabEdited,
  blockOf, testChanges, fedBy, feeds, sourcesFor, edit, editTests, changeColumn, renameResult, useResult, disconnect, nextName
} = editor;

// --- history: of the domain, a table, a rule, a column or one cell ---------------------------------
const { historyOpen, historyTarget, pick, toggleHistory, onPick } = useHistoryPick(tab);
const historyReload = ref(0);
// Edits not saved are not history yet: said when what is followed has some.
const historyUnsaved = computed(() => {
  const d = decision.value;
  const e = edits.value;
  const r = historyTarget.value?.ruleId;
  const c = historyTarget.value?.columnId;
  const later = 'They join the history once saved.';
  switch (historyTarget.value?.level) {
    case 'CELL':
      return r && c && e.cells[`${r}|${c}`] ? `This cell has a change not saved yet, shown in blue. ${later}` : null;
    case 'RULE':
      if (r && e.rows[r] === 'new') return 'This rule is new and not saved yet, so it has no history.';
      return r && Object.keys(e.cells).some((k) => k.startsWith(`${r}|`)) ? `This rule has changes not saved yet, shown in blue. ${later}` : null;
    case 'COLUMN':
      return c && (e.columns[c] || Object.keys(e.cells).some((k) => k.endsWith(`|${c}`))) ? `This column has changes not saved yet, shown in blue. ${later}` : null;
    case 'TABLE':
      return d && tabEdited(d) ? `This table has changes not saved yet, shown in blue. ${later}` : null;
    default:
      return dirty.value ? `${file} has changes not saved yet. ${later}` : null;
  }
});

// --- saving, with the version check and the merge when it fails ------------------------------------
const { saving, merge, merging, unanswered, save, finishMerge, choose, focus } = useTableSave({
  ws, file, editor, base, dmnDirty, testsDirty, verdict,
  onSaved: () => {
    historyReload.value++;
    refreshChecks();
    if (ws) space.refresh().catch(() => {}); // a failed read is said above the steps
  }
});

const changeLine = computed(() => {
  const parts = [];
  const n = edits.value.count;
  const t = testChanges.value.count;
  if (n) parts.push(`${n} ${n === 1 ? 'change' : 'changes'} to the rules${edits.value.removedRules ? ` (${edits.value.removedRules} removed)` : ''}`);
  if (t) parts.push(`${t} ${t === 1 ? 'change' : 'changes'} to the test cases`);
  return `${parts.join(' and ')} not saved`;
});
const hintFor = (id) => hints.value.find((h) => h.decision === id) || null;
const problemsFor = (id) => {
  const name = nameOf(id);
  return problems.value.filter((p) => p.decision === id || p.decision === name);
};
const tabFlagged = (d) => problemsFor(d.id).some((p) => p.severity === 'ERROR');

function addDecision() {
  let id;
  edit(() => { id = doc.value.addDecision(`Table ${decisions.value.length + 1}`); }, 'Added a table to this domain. Name it, then give it conditions and results.');
  if (id) tab.value = id;
}

function removeDecision(id) {
  const name = nameOf(id);
  confirmRemove.value = null;
  if (!edit(() => doc.value.removeDecision(id), `Removed ${name}. Tables that used its results no longer do.`)) return;
  editTests(() => { blocks.value = blocks.value.filter((b) => b.decision !== id && b.decision !== name); });
}

// --- loading ---------------------------------------------------------------------------------------

// Left before the reads answered: nothing is shown or said, and a draft kept for this table stays kept.
let unmounted = false;

async function load() {
  try {
    if (ws) space.open(ws).catch(() => {}); // a failed read is said above the steps
    const [dmn, tests] = await Promise.all([api.readDmn(ws, file), api.readTests(ws, file)]);
    if (unmounted) return;
    const draft = drafts.get(draftKey);
    let fixedIds;
    if (draft) {
      // Restore unsaved work against the versions it was built on; a save will reconcile if they moved.
      fixedIds = editor.adopt(draft.xml);
      blocks.value = parseSpec(draft.tests);
      Object.assign(base, draft.base);
      dmnDirty.value = draft.dmnDirty;
      testsDirty.value = draft.testsDirty;
    } else {
      fixedIds = editor.adopt(dmn.content);
      base.dmn = dmn;
      base.tests = tests;
      blocks.value = parseSpec(tests.content);
    }
    // A file may arrive with repeated ids, or with half-connections (a table checking another's result
    // without using it): put them right now, visibly, as an unsaved change.
    const synced = doc.value.syncRequirements();
    if (fixedIds || synced.added.length || synced.removed.length) dmnDirty.value = true;
    // The overview of how the file's tables connect is where a file opens.
    tab.value = 'relations';
    editor.reread();
    editor.sayConnections(synced);
    loaded.value = true;
    if (draft) {
      drafts.delete(draftKey);
      app.say(`Your unsaved edits to ${file} are back where you left them.`);
    }
    refreshChecks();
  } catch (error) {
    if (!unmounted) loadError.value = error.status === 404 ? 'There is no such table in this work space.' : error.message;
  }
}

async function refreshChecks() {
  const [h, p] = await Promise.all([api.testHints(ws, file), api.testProblems(ws, file)]);
  if (unmounted) return;
  hints.value = h;
  problems.value = p.problems;
}

// --- tests -----------------------------------------------------------------------------------------

async function runTests() {
  if (running.value) return;
  running.value = true;
  app.say(`Running the tests for ${file}…`);
  try {
    const testedXml = doc.value.serialize();
    const testedSpec = serializeSpec(blocks.value);
    const v = verdictOf(await api.runTests(file, testedXml, testedSpec));
    // The verdict belongs to exactly what was tested: kept across a save of the same content.
    app.recordVerdict(ws, file, { ...v, content: testedXml + '\u0000' + testedSpec });
    if (v.error && !v.total) {
      app.say(`The tests for ${file} could not run: ${String(v.error).split('\n')[0]}`, 'needs');
    } else if (v.passed) {
      app.say(`All ${v.total} test ${v.total === 1 ? 'case passes' : 'cases pass'} for ${file}.`, 'clean');
    } else {
      app.say(`${v.failed} of ${v.total} test cases fail for ${file}. The failing rows are marked.`, 'needs');
    }
  } catch (error) {
    app.say(`The tests for ${file} did not run: ${error.message}`, 'needs');
  } finally {
    running.value = false;
  }
}

// --- the bar ---------------------------------------------------------------------------------------

useBar(() => {
  const back = { label: ws ? 'Back to the work space' : 'All tables', quiet: true, run: () => router.push(spacePath(ws)) };
  if (loadError.value) return { secondary: [back] };
  if (merge.value) {
    const open = unanswered.value;
    return {
      primary: { label: open ? `${open} still to answer` : 'Merge and save', run: finishMerge, disabled: open > 0, busy: merging.value }
    };
  }
  if (dirty.value) {
    // Tests run on what is on screen, so they can be run before anything is saved.
    return {
      secondary: [back, { label: running.value ? 'Running the tests…' : verdict.value ? 'Run the tests again' : 'Run the tests', run: runTests, disabled: running.value }],
      primary: { label: 'Save', run: save, busy: saving.value }
    };
  }
  // A table untouched since the last commit is not the next thing to do; the work space's step is.
  const untouched = ws && !space.changeOf(file) && !verdict.value;
  // Merged and kept, there is nothing to merge: no step to send it on to.
  if (untouched && ['try', 'land'].includes(space.current) && !space.info?.saved?.landed) {
    const step = space.steps.find((s) => s.key === space.current);
    return {
      secondary: [back, { label: 'Run the tests', run: runTests, disabled: running.value }],
      primary: { label: step.label, run: () => router.push(spacePath(ws, step.to)) }
    };
  }
  if (!verdict.value || !verdict.value.passed) {
    return { secondary: [back], primary: { label: verdict.value ? 'Run the tests again' : 'Run the tests', run: runTests, busy: running.value } };
  }
  if (ws && space.current === 'version') {
    return { secondary: [back], primary: { label: 'Review and commit changes', run: () => router.push(spacePath(ws, '/version')) } };
  }
  if (ws && space.current === 'test') {
    return { secondary: [back], primary: { label: 'Test the other changed tables', run: () => router.push(spacePath(ws, '/test')) } };
  }
  return { secondary: [{ ...back, quiet: false }] };
});

// Cmd/Ctrl+S saves. While a merge is open it merges and saves, once every conflict is answered: a save
// past the merge would only meet the other version again, and start the merge over without the answers.
function onKey(event) {
  if (!((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's')) return;
  event.preventDefault();
  if (merge.value) {
    if (!unanswered.value) finishMerge();
    return;
  }
  save();
}

function onUnload(event) {
  if (dirty.value) {
    event.preventDefault();
    event.returnValue = '';
  }
}

onMounted(() => {
  load();
  window.addEventListener('keydown', onKey);
  window.addEventListener('beforeunload', onUnload);
});

onBeforeUnmount(() => {
  unmounted = true;
  window.removeEventListener('keydown', onKey);
  window.removeEventListener('beforeunload', onUnload);
  if (dirty.value && doc.value) {
    drafts.set(draftKey, {
      xml: doc.value.serialize(),
      tests: serializeSpec(blocks.value),
      base: JSON.parse(JSON.stringify(base)),
      dmnDirty: dmnDirty.value,
      testsDirty: testsDirty.value
    });
    app.say(`Your edits to ${file} are not saved yet. They are kept here until you come back and save.`, 'live');
  }
});

// --- the assistant ---------------------------------------------------------------------------------
// What it is told: every table of the domain as on screen (saved or not), with its test cases; and
// the two things it may add, each through the same edits as a hand edit — one rule, or one case.
const simpleName = (e) => /^[A-Za-z_][\w.]*$/.test(String(e || '').trim());
useAssistant(() => {
  if (!doc.value) return { domain: file };
  const runs = lastRun.value?.tests || [];
  return {
    now: `${tab.value === 'relations' ? `The overview of how ${file}’s tables connect is open` : `The table “${decision.value?.name}” of ${file} is open`}; ${dirty.value ? `${changeLine.value} (shown in blue)` : 'nothing is unsaved'}.`,
    domain: file,
    tabOpen: tab.value === 'relations' ? 'How they connect' : decision.value?.name || null,
    openTable: tab.value === 'relations' ? null : tab.value,
    unsavedChanges: dirty.value ? changeLine.value : 'none',
    tables: decisions.value.map((d) => {
      const b = blockOf(d);
      // A result names its case, not its table: this table's results are its own cases'.
      const names = new Set(b ? b.rows.map((row) => row[b.columns.indexOf(SCENARIO)]) : []);
      const mine = runs.filter((t) => names.has(t.name));
      const failing = mine.filter((t) => !t.passed);
      const from = {};
      for (const l of relations.value.links) if (l.to === d.id) for (const v of l.via) from[v] = nameOf(l.from);
      return {
        id: d.id,
        name: d.name,
        open: d.id === tab.value,
        tabular: d.tabular,
        hitPolicy: d.hitPolicy,
        aggregation: d.aggregation,
        inputs: d.inputs.map((i) => ({ key: simpleName(i.expression) ? i.expression.trim() : i.label || i.expression, label: i.label, expression: i.expression, type: i.typeRef, from: from[i.expression.trim()] || '' })),
        outputs: d.outputs.map((o) => ({ name: o.name, label: o.label, type: o.typeRef })),
        rules: d.rules.map((r) => ({ inputs: r.inputs, outputs: r.outputs, description: r.description })),
        uses: d.requires.map(nameOf),
        supplied: hintFor(d.id)?.suppliedVariables || d.inputs.map((i) => i.expression),
        tests: b ? { columns: b.columns, rows: b.rows } : null,
        results: mine.length ? `${mine.length - failing.length} of ${mine.length} cases pass${lastRun.value?.stale ? ' (run before the last edit)' : ''}${failing.length ? `; failing: ${failing.map((t) => `${t.name || t.testName}: ${t.error || t.errorMessage || ''}`).join('; ')}` : ''}` : null,
        problems: problemsFor(d.id).map((p) => p.message)
      };
    }),
    xml: doc.value.serialize()
  };
}, {
  add_rule(p) {
    const d = decisions.value.find((x) => x.id === p.table);
    if (!d) throw new Error(`${p.tableName} is no longer in ${file}: nothing was added.`);
    if (d.inputs.length !== p.inputs.length || d.outputs.length !== p.outputs.length) {
      throw new Error(`${d.name}’s columns changed since the rule was proposed: nothing was added. Ask again.`);
    }
    const at = Math.max(1, Math.min(d.rules.length + 1, p.position)) - 1;
    edit(() => {
      doc.value.addRule(d.id, at - 1);
      p.inputs.forEach((v, c) => doc.value.setCell(d.id, at, 'in', c, v));
      p.outputs.forEach((v, c) => doc.value.setCell(d.id, at, 'out', c, v));
      if (p.description) doc.value.setDescription(d.id, at, p.description);
    }, `Added rule ${at + 1} to ${d.name}, as the assistant proposed. It is not saved yet.`);
    tab.value = d.id;
  },
  add_test(p) {
    const d = decisions.value.find((x) => x.id === p.table);
    if (!d) throw new Error(`${p.tableName} is no longer in ${file}: nothing was added.`);
    editTests(() => {
      let b = blockOf(d);
      if (!b) {
        const hint = hintFor(d.id) || { suppliedVariables: d.inputs.map((i) => i.expression), outputs: d.outputs.map((o) => o.name) };
        b = { ...blockFor({ ...hint, decision: d.id }), rows: [] };
        blocks.value.push(b);
      }
      // A value or a result the set has no column for gets one, where a hand-added column would go.
      for (const name of Object.keys(p.given)) {
        if (b.columns.includes(name)) continue;
        const first = b.columns.findIndex((c) => isExpectation(c));
        const at = first < 0 ? b.columns.length : first;
        b.columns.splice(at, 0, name);
        b.rows.forEach((row) => row.splice(at, 0, ''));
      }
      for (const name of Object.keys(p.expect)) {
        if (b.columns.includes(expectationColumn(name))) continue;
        b.columns.push(expectationColumn(name));
        b.rows.forEach((row) => row.push(''));
      }
      b.rows.push(b.columns.map((c) => (c === SCENARIO ? p.scenario
        : isExpectation(c) ? toCellText(p.expect[expectationName(c)])
          : toCellText(p.given[c]))));
    });
    app.say(`Added the test case “${p.scenario}” to ${d.name}, as the assistant proposed. It is not saved yet.`);
    tab.value = d.id;
  },
  change_cell(p) {
    const d = decisions.value.find((x) => x.id === p.table);
    const rule = d?.rules[p.rule - 1];
    if (!rule) throw new Error(`${p.tableName} has no rule ${p.rule} any more: nothing was changed.`);
    // The cell must still be what the card showed; otherwise the person is confirming something else.
    const now = (p.side === 'in' ? rule.inputs : rule.outputs)[p.index] ?? '';
    if (now.trim() !== String(p.before).trim()) throw new Error(`rule ${p.rule}’s ${p.column} changed since it was proposed: nothing was changed. Ask again.`);
    edit(() => doc.value.setCell(d.id, p.rule - 1, p.side, p.index, p.value), `Changed rule ${p.rule} of ${d.name}: ${p.column} is ${p.value} now, as the assistant proposed. It is not saved yet.`);
    tab.value = d.id;
  },
  remove_rule(p) {
    const d = decisions.value.find((x) => x.id === p.table);
    const rule = d?.rules[p.rule - 1];
    if (!rule || JSON.stringify(rule.inputs) !== JSON.stringify(p.inputs) || JSON.stringify(rule.outputs) !== JSON.stringify(p.outputs)) {
      throw new Error(`rule ${p.rule} of ${p.tableName} is not the rule that was proposed for removal any more: nothing was removed. Ask again.`);
    }
    edit(() => doc.value.removeRule(d.id, p.rule - 1), `Removed rule ${p.rule} from ${d.name}, as the assistant proposed. It is not saved yet.`);
    tab.value = d.id;
  }
});
</script>
