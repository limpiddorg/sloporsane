export const tagsKey = 'sos.web.sessionTags';

export function splitTags(value: string) {
  return [...new Set(value.toLowerCase().split(/\s+/).filter(Boolean))];
}

export function readTags() {
  const tags = new Map<string, string[]>();
  try {
    const stored = JSON.parse(localStorage.getItem(tagsKey) ?? '{}');
    for (const [id, value] of Object.entries(stored)) {
      if (typeof value === 'string') tags.set(id, splitTags(value));
    }
  } catch { /* Invalid preferences must not block the sidebar. */ }
  return tags;
}

export function saveTags(current: Map<string, string[]>, id: string, tags: string[]) {
  const next = new Map(current);
  if (tags.length) next.set(id, tags); else next.delete(id);
  try {
    const stored = Object.fromEntries([...next].map(([key, words]) => [key, words.join(' ')]));
    localStorage.setItem(tagsKey, JSON.stringify(stored));
  } catch { /* Keep tags usable on this page if browser storage is unavailable. */ }
  return next;
}
