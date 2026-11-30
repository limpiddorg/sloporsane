declare module 'virtual:sos-tokens.css';
declare module 'virtual:sos-gallery' {
  const examples: { state: import('./lib/protocol').PreviewState;
    details: Record<string, import('./lib/protocol').ActivityDetail[]> }[];
  export default examples;
}
