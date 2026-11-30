import { mount } from 'svelte';
import 'virtual:sos-tokens.css';
import './styles.css';
import NativeContract from './NativeContract.svelte';

mount(NativeContract, { target: document.getElementById('app')! });
