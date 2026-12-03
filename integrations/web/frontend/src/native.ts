import { mount } from 'svelte';
import 'virtual:sos-tokens.css';
import './styles.css';
import './content.css';
import './implementation.css';
import './native.css';
import './tokens.css';
import './typography.css';
import './motion.css';
import './components.css';
import { installMotion } from './lib/ui/motion';
import LiveApp from './LiveApp.svelte';

installMotion();
if (import.meta.env.DEV && location.pathname === '/__design') {
  void import('./dev/Playground.svelte').then(({ default: Playground }) => mount(Playground, { target: document.getElementById('app')! }));
} else if (import.meta.env.DEV && location.pathname === '/__screens') {
  void import('./dev/Screens.svelte').then(({ default: Screens }) => mount(Screens, { target: document.getElementById('app')! }));
} else mount(LiveApp, { target: document.getElementById('app')! });
