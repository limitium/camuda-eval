/*
 * Small things every screen shows the same way: a commit by its short id, as git does; the name a new
 * work space gets before the person gives it one; a tab in a row of tabs.
 */

/** A commit's short id, as git shows it. */
export function shortSha(sha) {
  return String(sha || '').slice(0, 7);
}

/** A name for a new work space: what it starts from, and when — the day, or the day and the minute. */
export function stampedName(from, toTheMinute = true) {
  const now = new Date().toISOString();
  return `${from}-${(toTheMinute ? now.slice(5, 16) : now.slice(5, 10)).replace(/[-T:]/g, '')}`;
}

/** A tab in a row of tabs (the tables of a domain, what to make at a commit): its look, open or not. */
export function tabClass(active, extra = {}) {
  return [
    'tab -mb-px inline-flex h-[38px] items-center gap-1.5 border-b-2 px-3.5 whitespace-nowrap',
    active ? 'active border-ink font-bold text-ink' : 'border-transparent font-medium text-ink-2 hover:text-ink',
    extra
  ];
}
