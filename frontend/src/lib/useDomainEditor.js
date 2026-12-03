import { computed, markRaw, ref, shallowRef, watch } from 'vue';
import { DmnDocument, chainEnds, editStates, relationsOf } from './dmnModel';
import { expectationColumn, parseSpec, testEdits } from './testSpec';
import { app } from '../store';

/*
 * One domain's tables on screen, edited in place: the document, the tables read from it, their test
 * cases, the open tab, and every edit the grid, the overview and the assistant make — each marked in
 * blue against what it is compared with. The table screen saves what is edited; a commit's domain
 * keeps it only for trying (`scratch`). What an edit means beyond the screen (dirty, a verdict no
 * longer true) is the caller's: `onEdit` after a rule edit, `onTestsEdit` after a test case edit.
 *
 *   savedDmn, savedTests: () => the content edits are compared with
 */
export function useDomainEditor({ savedDmn, savedTests, onEdit = () => {}, onTestsEdit = () => {}, scratch = false }) {
  const doc = shallowRef(null);
  const decisions = ref([]);
  const blocks = ref([]);
  const tab = ref(null);
  // The last evaluation: the rules that answered are marked in the grid.
  const answer = ref(null);

  const savedDecisions = computed(() => {
    try {
      const xml = savedDmn();
      return xml ? new DmnDocument(xml).read() : [];
    } catch {
      return [];
    }
  });
  const savedBlocks = computed(() => {
    try {
      return parseSpec(savedTests() || '');
    } catch {
      return [];
    }
  });

  const edits = computed(() => editStates(savedDecisions.value, decisions.value));
  const rowMarks = computed(() => {
    const marks = { ...edits.value.rows };
    const add = (id, mark) => { marks[id] = marks[id] ? `${marks[id]} ${mark}` : mark; };
    if (answer.value?.overlap?.length) answer.value.overlap.forEach((id) => add(id, 'overlap'));
    else (answer.value?.matched || []).forEach((m) => add(m.rule, 'matched'));
    return marks;
  });
  const decision = computed(() => decisions.value.find((d) => d.id === tab.value) || null);
  const relations = computed(() => relationsOf(decisions.value));
  const overviewEnd = computed(() => chainEnds(decisions.value)[0] || decisions.value.filter((d) => d.tabular).slice(-1)[0] || decisions.value[0]);
  const nameOf = (id) => decisions.value.find((d) => d.id === id)?.name || id;
  const tabEdited = (d) => !!edits.value.decisions[d.id]
    || d.rules.some((r) => edits.value.rows[r.id] === 'new' || Object.keys(edits.value.cells).some((k) => k.startsWith(`${r.id}|`)))
    || [...d.inputs, ...d.outputs].some((c) => edits.value.columns[c.id]);

  // A table's test cases: its block, found by id or (in older files) by name.
  const blockIn = (list, d) => list.find((b) => b.decision === d.id) || list.find((b) => b.decision === d.name) || null;
  const blockOf = (d) => blockIn(blocks.value, d);
  const block = computed(() => (decision.value ? blockOf(decision.value) : null));
  // The open table's test cases changed since they were compared, in blue like the rules.
  const testChanges = computed(() => testEdits(decision.value ? blockIn(savedBlocks.value, decision.value) : null, block.value));

  // Which table produces the value an input checks, and which tables read a result.
  const fedBy = computed(() => {
    const map = {};
    const d = decision.value;
    if (!d) return map;
    for (const l of relations.value.links) if (l.to === d.id) for (const v of l.via) map[v] = nameOf(l.from);
    return map;
  });
  const feeds = computed(() => {
    const map = {};
    const d = decision.value;
    if (!d) return map;
    for (const l of relations.value.links) {
      if (l.from !== d.id) continue;
      for (const v of l.via) map[v] = map[v] ? `${map[v]}, ${nameOf(l.to)}` : nameOf(l.to);
    }
    return map;
  });
  // Results of the file's other tables, offered when choosing what a condition checks. Tables that use
  // this one are left out: checking their result would make a loop.
  const sourcesFor = (id) => {
    const usesMe = (d, seen = new Set()) => !seen.has(d.id) && (seen.add(d.id), d.requires.includes(id) || d.requires.some((r) => {
      const next = decisions.value.find((x) => x.id === r);
      return next && usesMe(next, seen);
    }));
    return decisions.value
      .filter((d) => d.id !== id && d.tabular && !usesMe(d))
      .flatMap((d) => d.outputs.map((o) => ({ name: o.name, typeRef: o.typeRef, label: o.label, from: d.id, fromName: d.name })));
  };

  /** Takes content as the document on screen. Repeated ids get fresh ones here, once; returns how many. */
  function adopt(xml) {
    const next = new DmnDocument(xml);
    const fixed = next.ensureUniqueIds();
    doc.value = markRaw(next);
    return fixed;
  }

  function reread() {
    decisions.value = doc.value.read();
    if (!decisions.value.some((d) => d.id === tab.value) && tab.value !== 'relations') {
      tab.value = decisions.value[0]?.id || null;
    }
  }

  // Connections follow names, so say when an edit made or broke one.
  function sayConnections({ added, removed }) {
    for (const a of added) app.say(`${nameOf(a.to)} now uses ${nameOf(a.from)}’s result.`);
    for (const r of removed) app.say(`${nameOf(r.to)} no longer uses ${nameOf(r.from)}: it checks none of its results.`);
  }

  /** One edit of the rules: made, put in step with what the tables check, shown, said. False if refused. */
  function edit(change, note) {
    try {
      change();
    } catch (error) {
      app.say(error.message, 'needs');
      return false;
    }
    onEdit();
    const synced = doc.value.syncRequirements();
    reread();
    if (note) app.say(note);
    sayConnections(synced);
    return true;
  }

  function editTests(change) {
    change();
    onTestsEdit();
  }

  // Where it is said that an edit here is only for trying.
  const here = scratch ? ' — here only, for trying' : '';

  // Renaming a result also renames what its tests expect, so nothing silently stops checking it.
  function renameExpectations(d, oldName, newName) {
    editTests(() => {
      for (const b of blocks.value) {
        if (b.decision !== d.id && b.decision !== d.name) continue;
        const c = b.columns.indexOf(expectationColumn(oldName));
        if (c >= 0) b.columns[c] = expectationColumn(newName);
      }
    });
  }

  /*
   * Changing a column: when what a condition checks, or what a result is called, is renamed, the test
   * cases follow — the column supplying that value, or expecting that result — so the tests keep
   * testing the same thing instead of silently no longer matching the table.
   */
  function changeColumn(d, side, i, v) {
    if (side === 'out') {
      const before = d.outputs[i]?.name;
      if (edit(() => doc.value.updateOutput(d.id, i, v)) && before && v.name && v.name.trim() !== before) renameExpectations(d, before, v.name.trim());
      return;
    }
    const before = d.inputs[i]?.expression?.trim();
    if (!edit(() => doc.value.updateInput(d.id, i, v))) return;
    const after = v.expression?.trim();
    if (!before || !after || before === after) return;
    // Another table may still check the old name: then only this table's own test sets follow.
    const stillChecked = decisions.value.some((x) => x.id !== d.id && x.inputs.some((inp) => inp.expression.trim() === before));
    let renamed = 0;
    editTests(() => {
      for (const b of blocks.value) {
        if (stillChecked && b.decision !== d.id && b.decision !== d.name) continue;
        const c = b.columns.indexOf(before);
        if (c >= 0 && !b.columns.includes(after)) {
          b.columns[c] = after;
          renamed++;
        }
      }
    });
    if (renamed) app.say(`The test cases now supply ${after} instead of ${before}.`);
  }

  function renameResult(decisionId, oldName, newName, quiet = false) {
    const d = decisions.value.find((x) => x.id === decisionId);
    const index = d.outputs.findIndex((o) => o.name === oldName);
    if (index < 0) return;
    if (edit(() => doc.value.updateOutput(decisionId, index, { name: newName }), quiet ? null : `${d.name} now gives ${newName} instead of ${oldName}${here}.`)) {
      renameExpectations(d, oldName, newName);
    }
  }

  // A result picked in the overview, dropped on a table: that table gets a condition checking it.
  function useResult(from, output, typeRef, to) {
    // Another table already gives this name, and names decide connections: give this one its own first.
    const source = decisions.value.find((d) => d.id === from);
    // Only a later table giving the name is renamed; the first one is what tables checking it already use.
    const first = decisions.value.find((d) => d.tabular && d.outputs.some((o) => o.name === output));
    if (first && first.id !== from) {
      const fresh = doc.value.uniqueResultName(`${output}${source.name.replace(/[^A-Za-z0-9]/g, '')}`);
      renameResult(from, output, fresh, true);
      app.say(`${source.name}’s ${output} is now called ${fresh}, because another table also gives ${output}.`);
      output = fresh;
    }
    const target = decisions.value.find((d) => d.id === to);
    if (target.inputs.some((i) => i.expression.trim() === output)) {
      app.say(`${target.name} already checks ${output}.`);
      return;
    }
    edit(() => doc.value.addInput(to, { label: output, expression: output, typeRef: typeRef || 'string' }), scratch
      ? `${target.name} now checks ${output} from ${nameOf(from)}${here}.`
      : `${target.name} now has a condition checking ${output} from ${nameOf(from)}. Every rule accepts any value until you say otherwise.`);
  }

  // Disconnecting is removing the condition that checks the other table's result.
  function disconnect(to, via) {
    const target = decisions.value.find((d) => d.id === to);
    const index = target.inputs.findIndex((i) => i.expression.trim() === via);
    if (index >= 0) edit(() => doc.value.removeColumn(to, 'in', index), `${target.name} no longer checks ${via}${here}.`);
  }

  /** A column name no table of the domain uses yet: input1, result2… */
  function nextName(prefix) {
    const used = new Set(decisions.value.flatMap((d) => [...d.inputs.map((i) => i.expression), ...d.outputs.map((o) => o.name)]));
    let n = 1;
    while (used.has(`${prefix}${n}`)) n++;
    return `${prefix}${n}`;
  }

  return {
    doc, decisions, blocks, tab, answer,
    savedBlocks, edits, rowMarks, decision, relations, overviewEnd, nameOf, tabEdited,
    blockOf, block, testChanges, fedBy, feeds, sourcesFor,
    adopt, reread, edit, editTests, sayConnections, changeColumn, renameResult, useResult, disconnect, nextName
  };
}

/*
 * The history beside a table: opened only on request. Picking a cell (to edit it, or to read it on a
 * screen that only looks) offers it to the panel; the panel reads only what it is asked for, and
 * what it shows is outlined. A new tab offers nothing yet.
 */
export function useHistoryPick(tab) {
  const historyOpen = ref(false);
  const historyTarget = ref(null);
  const pick = ref(null);
  watch(tab, () => { pick.value = null; });
  return {
    historyOpen,
    historyTarget,
    pick,
    toggleHistory: () => { historyOpen.value = !historyOpen.value; },
    onPick: (ruleId, columnId) => { pick.value = { ruleId, columnId }; }
  };
}
