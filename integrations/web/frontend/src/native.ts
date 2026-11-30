import { mount } from 'svelte';
import 'virtual:sos-tokens.css';
import './styles.css';
import './content.css';
import './implementation.css';
import './native.css';
import NativeApp from './NativeApp.svelte';

mount(NativeApp, { target: document.getElementById('app')! });
