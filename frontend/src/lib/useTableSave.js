import { computed, ref } from 'vue';
import { api } from './api';
import { mergeSpecs, parseSpec, serializeSpec } from './testSpec';
import { app } from '../store';

/*
 * Saving a domain: its tables, then its test cases, each only if it is still the version it was read
 * as. When someone saved first nothing is overwritten: their version and these edits are merged three
 * ways, against the version both started from. What only one side changed is kept; where both changed
 * the same thing, `merge` holds the conflicts until the person has picked which one stays, and
 * `finishMerge` saves the result.
 *
 *   editor: the domain on screen (useDomainEditor)
 *   base: { dmn: { content, etag }, tests: { content, etag } } — what was read, and its versions
 *   verdict: the test verdict on screen; it stays green when exactly what was tested is saved
 *   onSaved(): something was stored
 */
export function useTableSave({ ws, file, editor, base, dmnDirty, testsDirty, verdict, onSaved }) {
  const saving = ref(false);
  // { kind: 'dmn'|'tests', conflicts, resolutions: { [id]: key }, focused, theirs, ours (dmn) | merger (tests) }
  const merge = ref(null);
  const merging = ref(false);
  const unanswered = computed(() => (merge.value ? merge.value.conflicts.filter((c) => !merge.value.resolutions[c.id]).length : 0));

  // Someone saved in between (412), or created a file that did not exist when it was read (428: no
  // version could be presented).
  const raced = (error) => error.status === 412 || error.status === 428;

  async function save() {
    if (saving.value || merge.value || !(dmnDirty.value || testsDirty.value)) return;
    saving.value = true;
    const done = [];
    // What is being saved, exactly as it would be tested: a green result for this content stays green.
    const savingContent = editor.doc.value.serialize() + '\u0000' + serializeSpec(editor.blocks.value);
    try {
      if (dmnDirty.value) {
        const xml = editor.doc.value.serialize();
        try {
          const { etag } = await api.writeDmn(ws, file, xml, base.dmn.etag);
          base.dmn = { content: xml, etag };
          dmnDirty.value = false;
          done.push('the table');
        } catch (error) {
          if (raced(error)) return await beginDmnMerge(xml);
          throw error;
        }
      }
      if (testsDirty.value) {
        const text = serializeSpec(editor.blocks.value);
        try {
          const stored = await api.writeTests(ws, file, text, base.tests.etag);
          base.tests = { content: stored.content, etag: stored.etag };
          editor.blocks.value = parseSpec(stored.content);
          testsDirty.value = false;
          done.push('its test cases');
        } catch (error) {
          if (raced(error)) return await beginTestsMerge(text, done.length ? `Saved the table for ${file}. ` : '');
          throw error;
        }
      }
      if (verdict.value?.content !== savingContent) app.forgetVerdict(ws, file);
      app.say(`Saved ${done.join(' and ')} for ${file}.${ws ? ' Only you can see this until you commit your changes.' : ''}`, 'clean');
    } catch (error) {
      // Said as it is: the table may be stored while its test cases are not.
      app.say(done.length
        ? `Saved the table for ${file}, but not its test cases: ${error.message}. Your changes to them are still here.`
        : `${file} was not saved: ${error.message}. Your edits are still here.`, 'needs');
    } finally {
      saving.value = false;
      if (done.length) onSaved();
    }
  }

  async function beginDmnMerge(oursXml) {
    const theirs = await api.readDmn(ws, file);
    const result = await api.mergePreview(base.dmn.content, oursXml, theirs.content, {});
    if (result.clean) {
      editor.adopt(result.mergedXml);
      base.dmn = theirs;
      editor.reread();
      app.say(`Someone else saved ${file} while you worked. You changed different things, so both are merged — save once more to store the merged result.`, 'live');
      return;
    }
    merge.value = { kind: 'dmn', conflicts: result.conflicts, resolutions: {}, focused: result.conflicts[0]?.id || null, theirs, ours: oursXml };
    app.say(`Someone else saved ${file} while you worked. Nothing was overwritten; ${result.conflicts.length} ${result.conflicts.length === 1 ? 'place needs' : 'places need'} your answer.`, 'needs');
  }

  async function beginTestsMerge(oursText, before = '') {
    const theirs = await api.readTests(ws, file);
    const m = mergeSpecs(base.tests.content, oursText, theirs.content);
    if (!m.conflicts.length) {
      editor.blocks.value = parseSpec(m.build({}));
      base.tests = theirs;
      app.say(`${before}Someone else saved the test cases for ${file}. You changed different cases, so both are kept — save once more to store them.`, 'live');
      return;
    }
    merge.value = { kind: 'tests', conflicts: m.conflicts, resolutions: {}, focused: m.conflicts[0].id, theirs, merger: m };
    app.say(`${before}Someone else saved the test cases for ${file}. Nothing was overwritten; ${m.conflicts.length} ${m.conflicts.length === 1 ? 'case needs' : 'cases need'} your answer.`, 'needs');
  }

  /** Every conflict answered: merges with the answers and saves; new conflicts (or a refusal) keep the merge open. */
  async function finishMerge() {
    const m = merge.value;
    if (!m || merging.value || unanswered.value) return;
    merging.value = true;
    try {
      if (m.kind === 'tests') {
        editor.blocks.value = parseSpec(m.merger.build(m.resolutions));
        base.tests = m.theirs;
        testsDirty.value = true;
        merge.value = null;
        return await save();
      }
      let result;
      try {
        result = await api.mergePreview(base.dmn.content, m.ours, m.theirs.content, m.resolutions);
      } catch (error) {
        app.say(`Nothing was merged or saved: ${error.message}. Your answers are kept — try again.`, 'needs');
        return;
      }
      if (!result.clean) {
        // Kinds whose answers the server cannot apply yet come back unresolved; say which, keep everything.
        const open = result.conflicts.filter((c) => m.resolutions[c.id]);
        app.say(open.length
          ? `${open.length} of these answers can’t be merged automatically yet (${[...new Set(open.map((c) => c.kind.toLowerCase().replace(/_/g, ' ')))].join(', ')}). Nothing was saved; ask the colleague and re-apply one side by hand.`
          : 'New conflicts appeared — someone saved again. Answer the new ones.', 'needs');
        merge.value = { ...m, conflicts: result.conflicts, resolutions: Object.fromEntries(Object.entries(m.resolutions).filter(([id]) => result.conflicts.some((c) => c.id === id))) };
        return;
      }
      editor.adopt(result.mergedXml);
      base.dmn = m.theirs;
      dmnDirty.value = true;
      merge.value = null;
      editor.reread();
      return await save();
    } finally {
      merging.value = false;
    }
  }

  // The person's answers, from the conflict list.
  const choose = (id, key) => { merge.value.resolutions[id] = key; };
  const focus = (id) => { merge.value.focused = id; };

  return { saving, merge, merging, unanswered, save, finishMerge, choose, focus };
}
