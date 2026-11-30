import { mount } from 'svelte';
import 'virtual:sos-tokens.css';
import './styles.css';
import './native.css';
import './content.css';
import Gallery from './Gallery.svelte';

mount(Gallery, { target: document.getElementById('app')! });
