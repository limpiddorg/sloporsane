import type { ChangesView, DirectoryView } from './protocol';
import type { Payload } from './daemon';

export function repositoryPath(path: string, root = '') {
  const prefix = root.replace(/\/$/, '') + '/';
  return root && path.startsWith(prefix) ? path.slice(prefix.length) : path;
}

export function relativeDirectory(path: string) {
  return path === '' || (!path.startsWith('/') && path.split('/').every(part => part && part !== '.' && part !== '..'));
}

export function liveChanges(built: Payload | undefined, step: number, substep = -1): ChangesView {
  const parts: Payload[] = built?.substeps ?? [];
  const targets = new Map<string, { step: number; substep: number; diff: number }>();
  parts.forEach((part, partIndex) => {
    if (!built?.whole?.complete || !part.complete || part.unnecessary) return;
    (part.diffs ?? []).forEach((diff: Payload, index: number) => {
      const path = repositoryPath(diff.path, built?.repository_root);
      if (!targets.has(path) || partIndex === substep) targets.set(path, { step, substep: partIndex, diff: index });
    });
  });
  const diffs: Payload[] = parts[substep]?.diffs ?? built?.whole?.diffs ?? parts.flatMap(part => part.diffs ?? []);
  const ancestors = new Set<string>(), finals = new Set<string>();
  const files = diffs.map(diff => {
    const path = repositoryPath(diff.path, built?.repository_root);
    let parent = path.includes('/') ? path.slice(0, path.lastIndexOf('/')) : '';
    finals.add(parent);
    while (parent) { ancestors.add(parent); parent = parent.includes('/') ? parent.slice(0, parent.lastIndexOf('/')) : ''; }
    const patch = diff.patch ?? '';
    const added = diff.added ?? (/^\+(?!\+\+)/m.test(patch) || patch.includes('new file mode'));
    const removed = diff.removed ?? (/^-(?!--)/m.test(patch) || patch.includes('deleted file mode'));
    return { path, added: added || (!!patch && !removed), removed: removed || (!!patch && !added), target: targets.get(path) ?? null };
  });
  return { snapshot: built?.repository_tree || null, files, ancestors: [...ancestors],
    initial_directories: built?.repository_tree ? [...new Set(['', ...finals])].filter(relativeDirectory) : [] };
}

export interface ChangeRow {
  path: string; label: string; depth: number; directory: boolean; open: boolean;
  changed?: ChangesView['files'][number]; hidden?: number; compacted?: boolean;
}

// Structural projection only: hosts select immutable snapshots and provide file targets.
export function changeRows(changes: ChangesView, loaded: Record<string, DirectoryView>,
  opened: Set<string>, showAll: boolean, lastOpened: string): ChangeRow[] {
  const children = new Map<string, Map<string, boolean>>();
  const changed = new Map(changes.files.map(file => [file.path, file]));
  const finals = new Set(changes.files.map(file => file.path.includes('/') ? file.path.slice(0, file.path.lastIndexOf('/')) : ''));
  function add(path: string, directory: boolean) {
    if (!path) return;
    const slash = path.lastIndexOf('/');
    const parent = slash < 0 ? '' : path.slice(0, slash);
    if (!children.has(parent)) children.set(parent, new Map());
    children.get(parent)!.set(path, directory);
    if (parent) add(parent, true);
  }
  for (const path of changes.ancestors) add(path, true);
  for (const file of changes.files) add(file.path, false);
  for (const listing of Object.values(loaded)) for (const entry of listing.entries) {
    add(listing.path ? `${listing.path}/${entry.name}` : entry.name, entry.directory);
  }
  const result: ChangeRow[] = [];
  function visit(parent: string, depth: number) {
    let entries = [...(children.get(parent) ?? [])].sort(([a, ad], [b, bd]) => Number(bd) - Number(ad) || a.localeCompare(b));
    let hidden = loaded[parent]?.hidden ?? 0;
    if (!showAll && finals.has(parent)) {
      const required = new Set(entries.filter(([path]) => changed.has(path) || changes.ancestors.includes(path)).map(([path]) => path));
      let remaining = Math.max(0, 5 - required.size);
      const visible = entries.filter(([path]) => required.has(path) || remaining-- > 0);
      hidden += entries.length - visible.length;
      entries = visible;
    }
    for (const [original, directory] of entries) {
      let path = original;
      if (directory && !showAll) {
        while (opened.has(path) && path !== lastOpened) {
          const items = [...(children.get(path) ?? [])];
          if (items.length !== 1 || !items[0][1] || !opened.has(items[0][0]) || loaded[path]?.hidden) break;
          path = items[0][0];
        }
      }
      const label = path.slice(parent ? parent.length + 1 : 0);
      result.push({ path, label, depth, directory, open: opened.has(path), changed: changed.get(path), compacted: path !== original });
      if (directory && opened.has(path)) visit(path, depth + 1);
    }
    if (hidden) result.push({ path: `${parent}/…`, label: `${hidden} hidden neighbors`,
      depth, directory: false, open: false, hidden });
  }
  visit('', 0);
  return result;
}

export function compactDirectoryLabel(label: string) {
  return label.length > 34 ? `${label.slice(0, 15)}…${label.slice(-16)}` : label;
}
