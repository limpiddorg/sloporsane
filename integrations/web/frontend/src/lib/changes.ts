import type { ChangesView, DirectoryView } from './protocol';

export interface ChangeRow {
  path: string; label: string; depth: number; directory: boolean; open: boolean;
  changed?: ChangesView['files'][number]; hidden?: number; compacted?: boolean;
}

// Structural projection only: snapshot selection, required neighbors and file targets come from Python.
export function changeRows(changes: ChangesView, loaded: Record<string, DirectoryView>,
  opened: Set<string>, showAll: boolean, lastOpened: string): ChangeRow[] {
  const children = new Map<string, Map<string, boolean>>();
  const changed = new Map(changes.files.map(file => [file.path, file]));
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
    const entries = [...(children.get(parent) ?? [])].sort(([a, ad], [b, bd]) => Number(bd) - Number(ad) || a.localeCompare(b));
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
    if (loaded[parent]?.hidden) result.push({ path: `${parent}/…`, label: `${loaded[parent].hidden} hidden neighbors`,
      depth, directory: false, open: false, hidden: loaded[parent].hidden });
  }
  visit('', 0);
  return result;
}

export function compactDirectoryLabel(label: string) {
  return label.length > 34 ? `${label.slice(0, 15)}…${label.slice(-16)}` : label;
}
