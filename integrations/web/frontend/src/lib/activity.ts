import type { Payload } from './daemon';

// Closed historical groups already carry these flags. Never fetch bodies for dots.
export function activityKinds(entries: Payload[], summary: string[] = []) {
  const kinds = new Set(summary);
  for (const entry of entries) {
    if (entry.kind === 'reasoning') kinds.add('reasoning');
    else if (entry.toolName === 'read') kinds.add('read');
    else if (entry.toolName === 'skill') kinds.add('skill');
    else kinds.add('tools');
    if (entry.result?.metadata?.refused_message_id) kinds.add('refused');
  }
  return [...kinds];
}
