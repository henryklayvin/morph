/**
 * Publishes the errors of a Maven build saved to a file as GitHub Actions annotations, so that they can be read
 * without access to the logs.
 *
 *   node scripts/maven-errors.mjs <log file> <title>
 */
import { readFileSync } from 'node:fs';
import { annotateMavenErrors } from './annotate.mjs';

const [file, title = 'Maven build'] = process.argv.slice(2);
annotateMavenErrors(title, readFileSync(file, 'utf8'));
