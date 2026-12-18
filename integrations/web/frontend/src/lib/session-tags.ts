const tagsKey = 'sos.web.sessionTags';

export function splitTags(value: string) {
  return [...new Set(value.toLowerCase().split(/\s+/).filter(Boolean))];
}

// Old browser-only tags are a draft until the user explicitly saves this conversation.
export function legacyTags(id: string) {
  try {
    const value = JSON.parse(localStorage.getItem(tagsKey) ?? '{}')[id];
    if (typeof value === 'string') return splitTags(value);
  } catch { /* Browser storage is optional. */ }
  return [];
}

export function forgetLegacyTags(id: string) {
  try {
    const stored = JSON.parse(localStorage.getItem(tagsKey) ?? '{}');
    if (!Object.hasOwn(stored, id)) return;
    delete stored[id];
    if (Object.keys(stored).length) localStorage.setItem(tagsKey, JSON.stringify(stored));
    else localStorage.removeItem(tagsKey);
  } catch { /* Browser storage is optional. */ }
}
