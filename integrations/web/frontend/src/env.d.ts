declare module 'virtual:sos-tokens.css';
declare module 'virtual:sos-gallery' {
  const examples: { state: import('./lib/protocol').PreviewState;
    details: Record<string, import('./lib/protocol').ActivityDetail[]> }[];
  export default examples;
  export const implementations: { title: string; state: import('./lib/protocol').PreviewState;
    details: Record<string, import('./lib/protocol').ActivityDetail[]>;
    directories: Record<string, import('./lib/protocol').DirectoryView>;
    syntax: Record<string, import('./lib/protocol').SyntaxLines> }[];
}
