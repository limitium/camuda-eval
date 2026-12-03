/**
 * A finished test run as a verdict: it passes only when every case passes and the run itself did not
 * fail (a run that stops with an error can still report the cases it reached as passing).
 */
export function verdictOf(status) {
  const tests = status?.tests || [];
  return {
    passed: status?.result === 'passed' && !status?.error,
    failed: tests.filter((t) => !t.passed).length,
    total: tests.length,
    tests,
    error: status?.error || null
  };
}

/* A test failure in the engine's words, said as what to do about it. */
export function plainFailure(error) {
  const text = String(error || '').split('\n')[0];
  const name = text.match(/no variable found for name '([^']+)'/);
  if (name) {
    return `“${name[1]}” is read as the name of a value, and nothing gives one by that name. If it is meant as text, write it in quotes in the table: "${name[1]}".`;
  }
  const differ = text.match(/^AssertionError: (\S+): Values differ: expected=(.*), actual=(.*)$/);
  if (differ) return `${differ[1]}: expected ${differ[2]}, the table gave ${differ[3]}.`;
  // Said in words already by the runner: what was expected, and what the table gave.
  const said = text.match(/^AssertionError: (.*)$/);
  if (said) return `${said[1]}.`;
  return text
    .replace(/^\w+(Exception|Error): /, '')
    .replace(/^Error evaluating decision: \S+ -> /, '')
    .replace(/^\w+(Exception|Error): /, '');
}
