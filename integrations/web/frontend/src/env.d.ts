declare module 'virtual:sos-tokens.css';
declare const __SOS_VERSION__: string;
declare module 'virtual:sos-screens' { const examples: import('./lib/daemon').Payload[]; export default examples; }
declare module '*.png' { const url: string; export default url; }
declare module '*.webp' { const url: string; export default url; }
declare module '*.webp?inline' { const url: string; export default url; }
declare module '*?raw' { const text: string; export default text; }
declare module '*?url' { const url: string; export default url; }
interface ImportMeta { readonly env: { readonly DEV: boolean }; }
