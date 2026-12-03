<template>
  <div class="page-body wide screen pt-6">
    <p v-if="loadError" class="notice notice-needs">{{ loadError }}</p>
    <p v-else-if="!entry" class="loading">Reading {{ name }} {{ asWhat }}…</p>

    <template v-else>
      <header class="mb-5 grid gap-3.5">
        <div>
          <h1 class="text-xl">{{ name }} <span class="font-normal text-ink-2">{{ asWhat }}</span></h1>
          <p class="mt-1.5 flex flex-wrap items-baseline gap-x-2.5 gap-y-1">
            <span v-for="v in entry.versions" :key="v" class="tag">{{ v }}</span>
            <span>“{{ plainMessage(entry.message.split('\n')[0]) }}”</span>
            <span class="meta">{{ entry.author }} · <span class="text-xs text-ink-3">{{ whenText(entry.when) }}</span> ·</span>
            <router-link :to="`/commit/${entry.sha}`" class="mono text-sm">{{ entry.shortSha }}</router-link>
          </p>
          <p v-if="entry.domains.length > 1" class="mt-1 flex flex-wrap gap-x-2.5 gap-y-1 text-sm">
            <span class="meta">Other domains here:</span>
            <router-link v-for="d in entry.domains.filter((x) => x !== name)" :key="d" :to="`/commit/${entry.sha}/${d}`">{{ d }}</router-link>
          </p>
        </div>
        <p
          class="max-w-[90ch] rounded border px-3.5 py-2.5 text-sm"
          :class="edits.count || testsEdited ? 'edited border-edit bg-edit-tint text-ink' : 'border-dashed border-rule-strong text-ink-2'"
        >
          <template v-if="edits.count || testsEdited">
            <span class="state state-edit">{{ changeText }}</span>
            Only here, for trying. Nothing is saved; the commit is unchanged.
          </template>
          <template v-else-if="locked">This instance only deploys: look at the tables, run the tests and try values. Nothing here can be changed.</template>
          <template v-else>Change anything to try it: nothing here is saved or shipped.</template>
        </p>
        <!-- Started, but the changes did not get into it: it exists, holding the commit as it was. -->
        <p v-if="startedEmpty" class="notice notice-needs max-w-[90ch]">
          The work space {{ startedEmpty.name }} was started, but {{ startedEmpty.missing }} could not be put in it, so it holds {{ name }} {{ startedEmpty.partly ? 'only partly changed' : 'as it was' }}. Your changes are still here.
          <router-link :to="spacePath(startedEmpty.id, `/table/${name}`)" class="ml-1 font-semibold">Open {{ startedEmpty.name }}</router-link>
        </p>
      </header>

      <div class="mb-5 flex items-end gap-0.5 overflow-x-auto border-b border-rule" role="tablist" aria-label="Tables in this domain">
        <button
          v-for="d in decisions"
          :key="d.id"
          type="button"
          role="tab"
          :aria-selected="tab === d.id"
          :class="tabClass(tab === d.id, { edited: tabEdited(d) })"
          @click="tab = d.id"
        ><span v-if="tabEdited(d)" class="size-1.5 rounded-full bg-edit" aria-hidden="true"></span>{{ d.name }}<span v-if="tabEdited(d)" class="sr-only"> (changed)</span></button>
        <button type="button" role="tab" :aria-selected="tab === 'relations'" :class="tabClass(tab === 'relations')" @click="tab = 'relations'">
          <Workflow :size="16" :stroke-width="1.75" aria-hidden="true" /> How they connect
        </button>
      </div>

      <template v-if="tab === 'relations'">
        <RelationsView :decisions="decisions" :relations="relations" :readonly="locked" @open="(id) => (tab = id)" @use-result="useResult" @disconnect="disconnect" @rename-result="renameResult" />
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
          :edited="edits.count > 0"
          @answer="(a) => (answer = a)"
        />
        <TestSets
          :readonly="locked"
          class="overview-sets mt-9"
          :decisions="decisions"
          :blocks="blocks"
          :saved-blocks="savedBlocks"
          :results="verdict?.tests || null"
          :stale="!!verdict?.stale"
          :problems="[]"
          @edit-tests="editTests"
        />
      </template>

      <section v-else-if="decision" class="decision grid gap-6">
        <p v-if="!decision.tabular" class="notice">{{ decision.name }} is a single expression, not a table.</p>
        <template v-else>
          <div class="-mb-3 flex justify-end">
            <button type="button" class="btn btn-small" :aria-pressed="historyOpen" aria-controls="history-title" @click="toggleHistory"><History aria-hidden="true" /> History</button>
          </div>
          <!-- With the history open, it sits beside the grid; a cell picked in the grid is offered to it, not read. -->
          <div :class="historyOpen ? 'grid grid-cols-[minmax(0,1fr)_minmax(300px,400px)] items-start gap-5 @max-[1180px]:grid-cols-1' : 'contents'">
          <RuleGrid
            :decision="decision"
            :readonly="locked"
            :selectable="locked && historyOpen"
            :selected="historyOpen ? historyTarget : null"
            :cell-states="edits.cells"
            :column-states="edits.columns"
            :row-states="rowMarks"
            @select="onPick"
            @cell="(r, side, c, v) => edit(() => doc.setCell(decision.id, r, side, c, v))"
            @description="(r, v) => edit(() => doc.setDescription(decision.id, r, v))"
            @add-rule="(after) => edit(() => doc.addRule(decision.id, after))"
            @remove-rule="(r) => edit(() => doc.removeRule(decision.id, r))"
            @move-rule="(r, delta) => edit(() => doc.moveRule(decision.id, r, delta))"
            @column="(side, i, v) => changeColumn(decision, side, i, v)"
            @add-column="(side) => edit(() => (side === 'in' ? doc.addInput(decision.id, { expression: nextName('input'), typeRef: 'string' }) : doc.addOutput(decision.id, { name: nextName('result'), typeRef: 'string' })))"
            @remove-column="(side, i) => edit(() => doc.removeColumn(decision.id, side, i))"
          />
          <HistoryPanel
            v-if="historyOpen"
            class="sticky top-4 max-h-[calc(100vh-150px)] overflow-auto @max-[1180px]:static @max-[1180px]:max-h-none"
            :domain="name"
            :rev="entry.sha"
            :decision="decision"
            :selection="pick"
            :unsaved="tabEdited(decision) ? 'Changes made here are only for trying; they are not part of the history.' : null"
            @target="(t) => (historyTarget = t)"
            @close="historyOpen = false"
          />
          </div>

          <EvaluatePanel
            :decisions="decisions"
            :decision="decision"
            :xml="() => doc.serialize()"
            :blocks="blocks"
            :edited="edits.count > 0"
            @answer="(a) => (answer = a)"
          />

          <TestSets
            class="tests"
            :readonly="locked"
            :decisions="decisions"
            :blocks="blocks"
            :saved-blocks="savedBlocks"
            :results="verdict?.tests || null"
            :stale="!!verdict?.stale"
            :problems="[]"
            :ends="[decision.id]"
            @edit-tests="editTests"
          />
        </template>
      </section>
    </template>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { History, Workflow } from 'lucide-vue-next';
import EvaluatePanel from '../components/EvaluatePanel.vue';
import HistoryPanel from '../components/HistoryPanel.vue';
import TestSets from '../components/TestSets.vue';
import RelationsView from '../components/RelationsView.vue';
import RuleGrid from '../components/RuleGrid.vue';
import { api } from '../lib/api';
import { useBar } from '../lib/bar';
import { DmnDocument } from '../lib/dmnModel';
import { verdictOf } from '../lib/failures';
import { shortSha, stampedName, tabClass } from '../lib/names';
import { parseSpec, serializeSpec } from '../lib/testSpec';
import { useDomainEditor, useHistoryPick } from '../lib/useDomainEditor';
import { app, plainMessage, spacePath, whenText } from '../store';

/*
 * A domain exactly as it was at any commit (/commit/:sha/:domain) — what an application runs opens
 * here too, since a deploy names its commit — to look at and try. Edits here are a scratch copy:
 * coloured as they are made, evaluated and tested on the spot, never saved — until someone chooses to
 * start a work space from them.
 */
// A deploy-only instance (production) changes nothing, not even a scratch copy to try.
const locked = computed(() => !app.author);
const route = useRoute();
const router = useRouter();
const name = String(route.params.domain);
const sha = String(route.params.sha);
const asWhat = `at ${shortSha(sha)}`;

const entry = ref(null);
const loadError = ref(null);
const original = ref({ dmn: '', yaml: '' });
const verdict = ref(null);
const running = ref(false);
const starting = ref(false);
// A work space started from here that the changes did not get into: { id, name, missing, partly }.
const startedEmpty = ref(null);

// A result from before an edit stays on screen, marked as such, until the next run.
const markStale = () => { if (verdict.value) verdict.value = { ...verdict.value, stale: true }; };
const {
  doc, decisions, blocks, tab, answer, savedBlocks, edits, rowMarks, decision, relations, overviewEnd, tabEdited,
  adopt, reread, edit, editTests, changeColumn, renameResult, useResult, disconnect, nextName
} = useDomainEditor({
  savedDmn: () => original.value.dmn,
  savedTests: () => original.value.yaml,
  onEdit: markStale,
  onTestsEdit: markStale,
  scratch: true
});
const { historyOpen, historyTarget, pick, toggleHistory, onPick } = useHistoryPick(tab);

const testsEdited = computed(() => serializeSpec(blocks.value) !== serializeSpec(parseSpec(original.value.yaml)));
const changeText = computed(() => {
  const n = edits.value.count;
  const parts = [];
  if (n) parts.push(`${n} ${n === 1 ? 'change' : 'changes'} to the rules`);
  if (testsEdited.value) parts.push('test cases changed');
  return parts.join(', ');
});

function reset() {
  adopt(original.value.dmn);
  blocks.value = parseSpec(original.value.yaml);
  answer.value = null;
  markStale();
  reread();
  app.say(`Back to ${name} exactly ${asWhat}.`);
}

async function load() {
  try {
    const [domain, info] = await Promise.all([api.commitDomain(sha, name), api.commit(sha)]);
    // Repeated ids get fresh ones once, here, so what edits are compared with has the same ids.
    const opened = new DmnDocument(domain.dmn || '');
    original.value = { dmn: opened.ensureUniqueIds() ? opened.serialize() : domain.dmn || '', yaml: domain.yaml || '' };
    adopt(original.value.dmn);
    blocks.value = parseSpec(original.value.yaml);
    tab.value = 'relations';
    reread();
    entry.value = info;
  } catch (error) {
    loadError.value = error.message;
  }
}

async function runTests() {
  running.value = true;
  try {
    const v = verdictOf(await api.runTests(name, doc.value.serialize(), serializeSpec(blocks.value)));
    verdict.value = v;
    const what = edits.value.count || testsEdited.value ? 'with your changes' : asWhat;
    if (v.error && !v.total) app.say(`The tests could not run: ${String(v.error).split('\n')[0]}`, 'needs');
    else if (!v.passed) app.say(`${v.failed} of ${v.total} test cases fail for ${name} ${what}.`, 'needs');
    else app.say(`All ${v.total} test cases pass for ${name} ${what}.`, 'clean');
  } catch (error) {
    app.say(`The tests did not run: ${error.message}`, 'needs');
  } finally {
    running.value = false;
  }
}

/*
 * Turning a try into work: a work space built on exactly this commit — a fix to its tag, when it has
 * one — holding these changes, uncommitted, ready to be tested and committed properly.
 */
async function startSpace() {
  starting.value = true;
  startedEmpty.value = null;
  let created = null;
  let rulesIn = false;
  try {
    const baseline = entry.value.versions[0] || entry.value.sha;
    created = await api.createSpace(stampedName(name), baseline);
    const [dmn, tests] = await Promise.all([api.readDmn(created.id, name), api.readTests(created.id, name)]);
    await api.writeDmn(created.id, name, doc.value.serialize(), dmn.etag);
    rulesIn = true;
    if (testsEdited.value) await api.writeTests(created.id, name, serializeSpec(blocks.value), tests.etag);
    app.say(`Started ${created.name} on ${entry.value.versions[0] || entry.value.shortSha}, with your changes in it. Test them and commit them when ready.`, 'clean');
    router.push(spacePath(created.id, `/table/${name}`));
  } catch (error) {
    if (created) {
      const missing = rulesIn ? 'your changes to the test cases' : 'your changes';
      startedEmpty.value = { id: created.id, name: created.name, missing, partly: rulesIn };
      app.say(`Started ${created.name}, but ${missing} could not be put in it: ${error.message}. They are still here.`, 'needs');
    } else {
      app.say(`No work space was started: ${error.message}. Your changes are still here.`, 'needs');
    }
  } finally {
    starting.value = false;
  }
}

onMounted(load);

useBar(() => {
  const secondary = [{ label: 'Back', quiet: true, run: () => router.push('/') }];
  if (!entry.value) return { secondary };
  if (edits.value.count > 0 || testsEdited.value) {
    secondary.push({ label: 'Undo my changes', run: reset });
    const fixOf = entry.value.versions[0];
    if (app.author) secondary.push({ label: fixOf ? `Start a fix to ${fixOf} with these changes` : 'Start a work space with these changes', run: startSpace, disabled: starting.value });
  }
  return {
    secondary,
    primary: { label: verdict.value ? 'Run the tests again' : 'Run the tests', run: runTests, busy: running.value }
  };
});
</script>
