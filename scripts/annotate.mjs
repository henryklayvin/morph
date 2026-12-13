/**
 * GitHub Actions annotations: they appear on the run page and, unlike logs, can be read without signing in. Elsewhere
 * these functions add nothing to the output.
 */
export function annotate(level, title, message) {
  if (!process.env.GITHUB_ACTIONS) return;
  const escape = (text) => text.replaceAll('%', '%25').replaceAll('\r', '%0D').replaceAll('\n', '%0A');
  const property = escape(title).replaceAll(':', '%3A').replaceAll(',', '%2C');
  console.log(`::${level} title=${property}::${escape(message)}`);
}

/** Publishes whatever ends the script unexpectedly; the error is still printed and the exit code is still 1. */
export function annotateCrashes(title) {
  process.on('uncaughtException', (e) => {
    console.error(e);
    annotate('error', title, String(e?.stack ?? e).split('\n').slice(0, 12).join('\n'));
    process.exit(1);
  });
}

/** Publishes the [ERROR] lines of a Maven build, or its last lines when there are none. */
export function annotateMavenErrors(title, output) {
  const noise = /Re-run Maven|To see the full stack|For more information|\[Help 1\]|After correcting|mvn <args>|^\[ERROR\]\s*$/;
  const lines = output.split(/\r?\n/);
  const errors = lines.filter((l) => l.startsWith('[ERROR]') && !noise.test(l));
  annotate('error', title, (errors.length ? errors : lines.slice(-30)).slice(0, 40).join('\n'));
}
