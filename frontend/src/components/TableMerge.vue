<template>
  <!-- Someone saved first: the three-way merge. There is no overwrite anywhere. -->
  <section class="merge">
    <header class="max-w-[80ch]">
      <h1 class="text-xl">{{ merge.kind === 'dmn' ? `${file} was saved by someone else while you worked` : `The test cases for ${file} were saved by someone else while you worked` }}</h1>
      <p class="lede">Nothing was overwritten, and your edits are all still here. Everything you changed in different places is merged. Where you both changed the same thing, it is a conflict: pick which one stays.</p>
    </header>
    <div class="mt-7 grid grid-cols-[minmax(300px,380px)_minmax(0,1fr)] items-start gap-8 @max-[900px]:grid-cols-1">
      <ConflictList
        class="merge-list sticky top-0 @max-[900px]:static"
        :conflicts="merge.conflicts"
        :resolutions="merge.resolutions"
        :focused="merge.focused"
        @choose="(id, key) => emit('choose', id, key)"
        @focus="(id) => emit('focus', id)"
      />
      <div v-if="merge.kind === 'dmn' && focusedDecision" class="merge-table grid min-w-0 gap-3">
        <h3>{{ focusedDecision.name }} <span class="meta font-normal">— your version, the contested cells marked</span></h3>
        <RuleGrid
          :decision="focusedDecision"
          readonly
          :cell-states="cellStates"
          :focus-rule="focusedConflict?.ruleId"
        />
      </div>
      <div v-else class="merge-table meta grid min-w-0 gap-3">
        <p>Each case is shown in the list with both versions of what it expects.</p>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed } from 'vue';
import ConflictList from './ConflictList.vue';
import RuleGrid from './RuleGrid.vue';
import { DmnDocument } from '../lib/dmnModel';

/*
 * A domain saved by someone else while it was edited here: the conflicts to answer, and beside them
 * the table they are in — this side's version, the contested cells marked.
 */
const props = defineProps({
  file: { type: String, required: true },
  // { kind: 'dmn'|'tests', conflicts, resolutions, focused, ours (dmn) } — see useTableSave
  merge: { type: Object, required: true }
});
const emit = defineEmits(['choose', 'focus']);

const focusedConflict = computed(() => props.merge.conflicts.find((c) => c.id === props.merge.focused) || props.merge.conflicts[0] || null);
const focusedDecision = computed(() => {
  if (props.merge.kind !== 'dmn') return null;
  const ours = new DmnDocument(props.merge.ours).read();
  const id = focusedConflict.value?.decisionId;
  return ours.find((d) => d.id === id) || ours[0] || null;
});
const cellStates = computed(() => {
  const states = {};
  for (const c of props.merge.conflicts) {
    if (c.ruleId && c.columnId) states[`${c.ruleId}|${c.columnId}`] = props.merge.resolutions[c.id] ? 'resolved' : 'contested';
  }
  return states;
});
</script>
